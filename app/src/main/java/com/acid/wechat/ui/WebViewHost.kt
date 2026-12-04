package com.acid.wechat.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.acid.wechat.core.AcidLogger
import com.acid.wechat.core.HostContext
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Shared WebView asset loader and dialog lifecycle helper used by both [SettingsDialog]
 * and floating overlay sheets ([com.acid.wechat.ui.overlay.FloatingSheetDialog]).
 */
object WebViewHost {
    private const val TAG = "WebViewHost"
    val DARK_PAGE_BG_COLOR: Int = Color.parseColor("#111111")
    val DARK_SURFACE_COLOR: Int = Color.parseColor("#191919")
    val DARK_BORDER_COLOR: Int = Color.parseColor("#2E2E30")
    private val assetCache = ConcurrentHashMap<String, String>()

    fun isDarkMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun injectThemeAttr(html: String, isDark: Boolean): String {
        val theme = if (isDark) "dark" else "light"
        val idx = html.indexOf("<html")
        if (idx < 0) return html
        val close = html.indexOf('>', idx)
        if (close < 0) return html
        return buildString(html.length + 20) {
            append(html, 0, close)
            append(" data-theme=\"")
            append(theme)
            append("\"")
            append(html, close, html.length)
        }
    }

    fun loadAsset(assetPath: String): String? {
        assetCache[assetPath]?.let { return it }
        val modPath = HostContext.modulePath
        if (modPath.isBlank()) return null
        return runCatching {
            ZipFile(modPath).use { zip ->
                val entry = zip.getEntry(assetPath) ?: error("$assetPath not found in $modPath")
                zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.also { assetCache[assetPath] = it }
        }.onFailure {
            AcidLogger.e(TAG, "loadAsset($assetPath) failed", it)
        }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun showHtmlDialog(
        activity: Activity,
        assetPath: String,
        bridgeName: String,
        styleResId: Int,
        softInputMode: Int = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN,
        windowSetup: (Dialog) -> Unit,
        bridgeFactory: (Dialog, WebView) -> Any,
        requestInterceptor: ((Uri) -> WebResourceResponse?)? = null,
        containerFactory: (WebView, Dialog) -> View = { wv, _ -> wv },
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val html = loadAsset(assetPath) ?: run {
            Toast.makeText(activity, "$assetPath 加载失败", Toast.LENGTH_SHORT).show()
            return null
        }

        val isDark = isDarkMode(activity)
        val themedHtml = injectThemeAttr(html, isDark)

        val dialog = Dialog(activity, styleResId)
        windowSetup(dialog)
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            @Suppress("DEPRECATION")
            setSoftInputMode(softInputMode)
        }

        val webView = WebView(activity).apply {
            setBackgroundColor(if (isDark) DARK_SURFACE_COLOR else Color.WHITE)
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            if (requestInterceptor != null) {
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val url = request?.url ?: return null
                        return runCatching { requestInterceptor(url) }.getOrNull()
                    }
                }
            }
        }

        val bridge = bridgeFactory(dialog, webView)
        webView.addJavascriptInterface(bridge, bridgeName)
        webView.loadDataWithBaseURL("https://acid.local/", themedHtml, "text/html", "UTF-8", null)

        dialog.setOnDismissListener {
            runCatching {
                webView.removeJavascriptInterface(bridgeName)
                webView.stopLoading()
                webView.destroy()
            }
        }

        dialog.setContentView(containerFactory(webView, dialog))
        dialog.show()
        return dialog
    }
}
