package com.acid.wechat.features

import com.acid.wechat.core.AcidFeature
import com.acid.wechat.core.AcidLogger
import com.acid.wechat.core.ConfigSchema
import com.acid.wechat.core.DexKitLocator
import com.acid.wechat.core.FeatureRegistry
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger

/**
 * Blocks speculative `:appbrand*` background process preloading in WeChat's main process:
 * 1. `AppBrandProcessesManager.tryPreloadNextProcess` (Mini Program / Mini Game preloads)
 * 2. `AppBrandMiniProgramProcess.preload` (direct preloads such as WxAssistant)
 * 3. `MagicBrandBaseFeatureService` / `MagicEcsTLBaseFeatureService` background preload scenes
 *    (`MagicAdBrandService` / `MagicBrandService` binding `MagicBrushServiceContextBase` on `:appbrand1`)
 *
 * Real user-triggered Mini Program launches (`startApp`) and foreground Subscription Box
 * clicks (`scene=7/9/13`) are left untouched.
 */
object BlockMiniProgramPreloadFeature : AcidFeature {
    private const val TAG = "BlockMpPreload"

    // Background / cold-start preload scenes in MagicBrandBaseFeatureService & MagicEcsTLBaseFeatureService:
    // 1=notifyAdServerInfoEvent, 8=onBizMainCellExpose, 10=notifyFrameSetInfo,
    // 11=notifyResortStatus, 14=sendOftenReadSessionEvent/onOftenReadAccountChanged.
    // Foreground UI scenes (7=brandServiceBoxClick, 9=engineRecreate, 13=onAttachedToEngine) are allowed.
    private val MAGIC_PRELOAD_SCENES = setOf(1, 8, 10, 11, 14)

    override val id = ConfigSchema.DISABLE_MINIPROGRAM_PRELOAD.key
    override val spec = ConfigSchema.DISABLE_MINIPROGRAM_PRELOAD

    private lateinit var ruleTryPreloadNext: DexKitLocator.DexRule
    private lateinit var ruleProcessPreload: DexKitLocator.DexRule
    private lateinit var ruleMagicBrandCreate: DexKitLocator.DexRule
    private lateinit var ruleMagicEcsCreate: DexKitLocator.DexRule

    @Volatile private var tryPreloadTarget: String? = null
    @Volatile private var processPreloadTarget: String? = null
    @Volatile private var magicBrandTarget: String? = null
    @Volatile private var magicEcsTarget: String? = null
    @Volatile private var lastBlockedSummary: String? = null
    @Volatile private var lastAllowedMagicSummary: String? = null

    private val tryPreloadBlocked = AtomicInteger(0)
    private val processPreloadBlocked = AtomicInteger(0)
    private val magicPreloadBlocked = AtomicInteger(0)

    override fun registerDexRules() {
        ruleTryPreloadNext = DexKitLocator.registerMethod(
            id = "mp_preload_try_next_v1",
            description = "AppBrandProcessesManager.tryPreloadNextProcess(LuggageServiceType, PreloadScene)",
        ) {
            searchPackages("com.tencent.mm.plugin.appbrand.task")
            matcher {
                usingEqStrings(
                    "MicroMsg.AppBrandProcessesManager",
                    "tryPreloadNextProcess(service:",
                    "), skip when app in background",
                )
                returnType = "void"
                paramCount(2)
            }
        }

        ruleProcessPreload = DexKitLocator.registerMethod(
            id = "mp_preload_process_dispatch_v1",
            description = "AppBrandMiniProgramProcess.preload(int, boolean, PreloadScene)",
        ) {
            searchPackages("com.tencent.mm.plugin.appbrand.task")
            matcher {
                usingEqStrings(
                    "preloadProfiler",
                    "EXTRA_KEY_AGGRESSIVE",
                    "EXTRA_KEY_LEVEL",
                    "EXTRA_KEY_TRIGGER_TIME",
                    "EXTRA_KEY_PRELOAD_SCENE",
                )
                returnType = "void"
                paramCount(3)
            }
        }

        ruleMagicBrandCreate = registerMagicCreateRule(
            id = "mp_preload_magic_brand_create_v1",
            description = "MagicBrandBaseFeatureService.createBrandServiceBiz(int)",
            classLogPrefix = "MicroMsg.MagicBrandBaseFeatureService.",
        )

        ruleMagicEcsCreate = registerMagicCreateRule(
            id = "mp_preload_magic_ecs_create_v1",
            description = "MagicEcsTLBaseFeatureService.createBrandServiceBiz(int)",
            classLogPrefix = "MicroMsg.MagicEcsTLBaseFeatureService.",
        )
    }

    private fun registerMagicCreateRule(
        id: String,
        description: String,
        classLogPrefix: String,
    ): DexKitLocator.DexRule = DexKitLocator.registerMethod(id = id, description = description) {
        matcher {
            declaredClass { usingStrings(classLogPrefix) }
            usingEqStrings(
                "has created, skip biz create, scene: ",
                "createBrandServiceBiz scene:",
                "create not open!",
            )
            returnType = "boolean"
            paramTypes("int")
        }
    }

    override fun onInit() {
        installBeforeHook(ruleTryPreloadNext, ::isExpectedTryPreloadMethod, { tryPreloadTarget = it }) { param ->
            param.result = null
            recordBlocked(tryPreloadBlocked, "tryPreloadNext(${param.args?.getOrNull(0)}, ${param.args?.getOrNull(1)})")
        }
        installBeforeHook(ruleProcessPreload, ::isExpectedProcessPreloadMethod, { processPreloadTarget = it }) { param ->
            param.result = null
            recordBlocked(
                processPreloadBlocked,
                "processPreload(level=${param.args?.getOrNull(0)}, aggressive=${param.args?.getOrNull(1)}, scene=${param.args?.getOrNull(2)})",
            )
        }
        hookMagicBrandPreload(ruleMagicBrandCreate, "magicBrand") { magicBrandTarget = it }
        hookMagicBrandPreload(ruleMagicEcsCreate, "magicEcs") { magicEcsTarget = it }
    }

    private fun hookMagicBrandPreload(
        rule: DexKitLocator.DexRule,
        label: String,
        onTarget: (String) -> Unit,
    ) {
        installBeforeHook(rule, ::isExpectedMagicCreateMethod, onTarget) { param ->
            val scene = (param.args?.getOrNull(0) as? Int) ?: return@installBeforeHook
            val clsSimple = param.thisObject?.javaClass?.simpleName ?: label
            val summary = "$label:$clsSimple(scene=$scene)"
            if (scene !in MAGIC_PRELOAD_SCENES) {
                lastAllowedMagicSummary = summary
                return@installBeforeHook
            }
            param.result = false
            recordBlocked(magicPreloadBlocked, summary)
        }
    }

    private fun installBeforeHook(
        rule: DexKitLocator.DexRule,
        validator: (Method) -> Boolean,
        onTarget: (String) -> Unit,
        onBefore: (XC_MethodHook.MethodHookParam) -> Unit,
    ) {
        val method = rule.resolveMethod() ?: run {
            AcidLogger.w(TAG, "${rule.id} not resolved")
            return
        }
        if (!validator(method)) {
            AcidLogger.w(TAG, "unexpected signature for ${rule.id}: ${method.toGenericString()}")
            return
        }
        runCatching {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    runCatching {
                        if (!FeatureRegistry.isEnabled(this@BlockMiniProgramPreloadFeature)) return
                        onBefore(param)
                    }.onFailure {
                        FeatureRegistry.recordError(id, it)
                        AcidLogger.w(TAG, "${rule.id} hook callback failed", it)
                    }
                }
            })
            val targetName = "${method.declaringClass.name}.${method.name}"
            onTarget(targetName)
            AcidLogger.i(TAG, "hooked ${rule.id}: $targetName")
        }.onFailure {
            FeatureRegistry.recordError(id, it)
            AcidLogger.e(TAG, "failed hooking ${rule.id}", it)
        }
    }

    private fun recordBlocked(counter: AtomicInteger, summary: String) {
        val count = counter.incrementAndGet()
        FeatureRegistry.recordHit(id)
        lastBlockedSummary = summary
        if (count <= 20 || count % 25 == 0) {
            AcidLogger.i(TAG, "blocked #$count: $summary")
        }
    }

    private fun isExpectedTryPreloadMethod(method: Method): Boolean {
        val params = method.parameterTypes
        return isConcreteInstanceMethod(method) &&
            method.returnType == Void.TYPE &&
            params.size == 2 &&
            params[0].name.endsWith("LuggageServiceType")
    }

    private fun isExpectedProcessPreloadMethod(method: Method): Boolean {
        val params = method.parameterTypes
        return isConcreteInstanceMethod(method) &&
            method.returnType == Void.TYPE &&
            params.size == 3 &&
            params[0] == Int::class.javaPrimitiveType &&
            params[1] == Boolean::class.javaPrimitiveType
    }

    private fun isExpectedMagicCreateMethod(method: Method): Boolean {
        val params = method.parameterTypes
        return isConcreteInstanceMethod(method) &&
            method.returnType == Boolean::class.javaPrimitiveType &&
            params.size == 1 &&
            params[0] == Int::class.javaPrimitiveType
    }

    private fun isConcreteInstanceMethod(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) && !Modifier.isAbstract(method.modifiers)

    override fun statusJson(): JSONObject = JSONObject().apply {
        put("tryPreloadHooked", tryPreloadTarget != null)
        put("tryPreloadTarget", tryPreloadTarget ?: JSONObject.NULL)
        put("tryPreloadBlocked", tryPreloadBlocked.get())
        put("processPreloadHooked", processPreloadTarget != null)
        put("processPreloadTarget", processPreloadTarget ?: JSONObject.NULL)
        put("processPreloadBlocked", processPreloadBlocked.get())
        put("magicBrandHooked", magicBrandTarget != null)
        put("magicBrandTarget", magicBrandTarget ?: JSONObject.NULL)
        put("magicEcsHooked", magicEcsTarget != null)
        put("magicEcsTarget", magicEcsTarget ?: JSONObject.NULL)
        put("magicPreloadBlocked", magicPreloadBlocked.get())
        put("lastBlocked", lastBlockedSummary ?: JSONObject.NULL)
        put("lastAllowedMagic", lastAllowedMagicSummary ?: JSONObject.NULL)
    }
}
