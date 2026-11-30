package app.revanced.patches.dcinside

import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method

private const val LIST = "Ljava/util/List;"
private const val ARRAY_LIST = "Ljava/util/ArrayList;"
private const val STRING = "Ljava/lang/String;"
private const val ADPIE_SDK = "Lcom/gomfactory/adpie/sdk/AdPieSDK;"
private const val MOBILE_ADS = "Lcom/google/android/gms/ads/MobileAds;"

private val AD_NETWORK_NAMES = setOf("dc", "admob", "adfit", "naver", "adpie", "gfa", "cauly")
private val QUEUE_TYPES = setOf(
    "Ljava/util/LinkedList;",
    "Ljava/util/ArrayDeque;",
    "Lkotlin/collections/ArrayDeque;",
)
private val QUEUE_POLL_METHODS = setOf("pollFirst", "removeFirst", "removeFirstOrNull")
private val AD_SDK_PACKAGES = listOf(
    "Lcom/gomfactory/adpie/",
    "Lcom/google/android/gms/",
    "Lcom/nasmedia/",
)
/**
 * Hides the two ad-only decorations of the gallery post list's bottom banner slot.
 *
 * `list_quick_ad_wrap` (50dp) and its `_divider` are laid out visible and are only ever *hidden* by the
 * post-list fragment (its quick-ad setup path, and the `list_quick_menu_ad_enable` branch); the banner
 * they frame is gone after [removeAdsPatch], so the wrapper would linger as an empty 50dp strip pinned
 * over the bottom of every list. Nothing in the app makes either view visible again.
 */
val removeAdsResourcePatch = resourcePatch(
    name = "Remove advertisements resources",
    description = "Collapses the empty quick-menu banner slot at the bottom of the post list.",
    use = false,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    dependsOn(fixDanglingAttributesResourcePatch)

    apply {
        document("res/layout/fragment_post_list.xml").use { doc ->
            // "list_quick_ad_wrap_bg" is a distinct id, so the ad container itself (a child of the
            // wrapper) is deliberately left untouched.
            for (id in listOf("list_quick_ad_wrap", "list_quick_ad_wrap_divider")) {
                val element = checkNotNull(doc.elementById(id)) {
                    "$id not found in fragment_post_list.xml — the post list layout changed"
                }
                element.androidAttr("visibility", "gone")
            }
        }
    }
}

/**
 * Removes every advertisement: the AdMob / Kakao AdFit / NASMedia AdMixer / AdPie / Cauly banners and
 * native ads, DCInside's own server-delivered WebView script ads, and the Naver PowerLink ads in the
 * feed, post-read and search screens.
 *
 * DCInside funnels all of them through one waterfall pipeline (see local/notes/com.dcinside.md):
 *
 *     RemoteConfig `<slot>_ad_*`  ->  AdConfig.selectAds(config)  ->  AdSequence(loaders, host)
 *                                                                 ->  AdSequential*.load() per network
 *
 * so the patch cuts it in two places, both of which the app already exercises when nothing fills:
 *
 *  1. `AdConfig.selectAds` returns an EMPTY list. Every call site — including the headless
 *     reply-native loaders and the main-feed row gate — then builds no loader at all, so no SDK
 *     object is constructed and no ad request is issued. `AdSequence`'s constructor takes its own
 *     `if (list.isEmpty()) return` path, which is important: it fires neither `onAdChanged` (host
 *     reserves slot height) nor `onAdSequenceConsumed` (host retries the whole waterfall on a
 *     timer), so nothing reserves space and nothing loops.
 *  2. Every ad-slot setup method — resolved structurally as the non-constructor methods that
 *     construct an `AdSequence` (directly or via its factory) — returns immediately. Those methods
 *     make their container visible and give it a minimum height *before* consulting the config, so
 *     skipping them is what actually keeps the layout free of blank strips; the containers stay in
 *     the collapsed state their layout declares. Every one of them is ad-only: the feed row's
 *     page-number label and the post-read footer's own content are set elsewhere and are untouched.
 *
 * Ad-SDK initialisation (`AdUtil.adInitialize`) is skipped as well, so the SDKs never start or
 * phone home.
 *
 * `AdSequence`'s own constructors and the main-feed ad holder's constructor are intentionally left
 * alone — a constructor cannot be skipped without breaking the object, and step 1 already leaves
 * both with an empty waterfall.
 *
 * Starting in 5.3.32, DCInside strips SMAP (`SourceDebugExtension`) metadata and repackages R8
 * classes into the root package, so every target is resolved purely by bytecode structure.
 */
val removeAdsPatch = bytecodePatch(
    name = "Remove advertisements",
    description = "Removes all advertisements: banners, native ads, in-feed ad rows, DCInside's own " +
        "script ads and Naver PowerLink. No ad SDK is initialised and no ad is ever requested.",
    use = true,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    dependsOn(removeAdsResourcePatch)

    apply {
        // 1. AdConfig.selectAds(List<AdConfig>): List/ArrayList — the weighted waterfall picker
        //    every ad slot calls. Handing back a fresh ArrayList matches the method's own empty
        //    return (and R8's narrowed ArrayList return type in 5.3.32+).
        val adType = singleClass("AdType enum") { classDef ->
            classDef.superclass == "Ljava/lang/Enum;" &&
                classDef.methods.any { method ->
                    method.name == "<clinit>" &&
                        AD_NETWORK_NAMES.count(method::referencesString) >= 3
                }
        }

        val adConfig = singleClass("AdConfig") { classDef ->
            val instanceFieldTypes = classDef.fields
                .filter { !AccessFlags.STATIC.isSet(it.accessFlags) }
                .map { it.type }
                .toSet()
            adType.type in instanceFieldTypes &&
                STRING in instanceFieldTypes &&
                "I" in instanceFieldTypes &&
                classDef.methods.any { it.name == "<init>" && adType.type in it.parameterTypeNames() }
        }

        val (selectAdsClass, selectAdsMethod) = singleMethod("AdConfig.selectAds (ad slot picker)") { _, method ->
            method.parameterTypeNames() == listOf(LIST) &&
                (method.returnType == LIST || method.returnType == ARRAY_LIST) &&
                method.referencesClass(adConfig.type) &&
                method.referencesClass(adType.type) &&
                method.invokes(ARRAY_LIST, "<init>")
        }

        classDefs.getOrReplaceMutable(selectAdsClass)
            .findMethod(selectAdsMethod)
            .addInstructions(
                0,
                """
                    new-instance v0, $ARRAY_LIST
                    invoke-direct { v0 }, $ARRAY_LIST-><init>()V
                    return-object v0
                """,
            )

        // 2. AdUtil.adInitialize — skip every app-level ad SDK bootstrap (AdPieSDK.initialize and
        //    the MobileAds.initialize call or its coroutine launcher). Taking the union survives
        //    DCInside retiring either SDK or moving init into/out of a coroutine.
        val adInitTargets = linkedMapOf<MethodSignature, Pair<ClassDef, Method>>()
        fun recordVoidInit(classDef: ClassDef, method: Method) {
            if (method.returnType == "V" && method.name != "<init>") {
                adInitTargets.putIfAbsent(method.signature(), classDef to method)
            }
        }
        for (classDef in classDefs) {
            if (AD_SDK_PACKAGES.any(classDef.type::startsWith)) continue
            for (method in classDef.methods) {
                if (method.invokes(ADPIE_SDK, "initialize")) {
                    recordVoidInit(classDef, method)
                }
                if (method.invokes(MOBILE_ADS, "initialize")) {
                    if (method.returnType == "V") {
                        recordVoidInit(classDef, method)
                    } else if (method.name == "invokeSuspend") {
                        val coroutineInits = classDef.methods
                            .filter { it.name == "<init>" }
                            .map(Method::signature)
                        for (launcherClass in classDefs) {
                            if (launcherClass.type == classDef.type) continue
                            if (AD_SDK_PACKAGES.any(launcherClass.type::startsWith)) continue
                            for (launcherMethod in launcherClass.methods) {
                                if (coroutineInits.any(launcherMethod::invokes)) {
                                    recordVoidInit(launcherClass, launcherMethod)
                                }
                            }
                        }
                    }
                }
            }
        }
        check(adInitTargets.isNotEmpty()) {
            "AdUtil.adInitialize (ad SDK bootstrap) not found — the app's ad SDK init changed"
        }
        adInitTargets.values.groupBy({ it.first }, { it.second }).forEach { (classDef, methods) ->
            val mutableClass = classDefs.getOrReplaceMutable(classDef)
            methods.forEach { mutableClass.findMethod(it).addInstructions(0, "return-void") }
        }

        // 3. Every ad-slot setup method, i.e. everything that starts an AdSequence waterfall
        //    (directly via AdSequence.<init>, or via its Companion factory in 5.3.32+).
        //    Factory expansion tracks exact MethodSignature so R8 method-name overloading cannot
        //    false-match unrelated methods.
        val adSequence = singleClass("AdSequence (ad waterfall)") { classDef ->
            val queueFieldTypes = classDef.fields.map { it.type }.filter { it in QUEUE_TYPES }
            queueFieldTypes.isNotEmpty() &&
                classDef.methods.any { method ->
                    method.name == "<init>" &&
                        method.parameterTypeNames().firstOrNull() == LIST &&
                        queueFieldTypes.any { q -> method.invokes(q, "<init>") }
                } &&
                classDef.methods.any { method ->
                    queueFieldTypes.any { q -> QUEUE_POLL_METHODS.any { poll -> method.invokes(q, poll) } }
                } &&
                classDef.methods.any { it.name == "onDestroy" && it.parameterTypes.isEmpty() && it.returnType == "V" } &&
                classDef.methods.any { it.name == "onPause" && it.parameterTypes.isEmpty() && it.returnType == "V" } &&
                classDef.methods.any { it.name == "onResume" && it.parameterTypes.isEmpty() && it.returnType == "V" }
        }

        val initSigs = adSequence.methods.filter { it.name == "<init>" }.map(Method::signature)
        val queue = ArrayDeque(initSigs)
        val visited = initSigs.toMutableSet()
        val setups = linkedMapOf<MethodSignature, Pair<ClassDef, Method>>()

        while (queue.isNotEmpty()) {
            val targetSig = queue.removeFirst()
            for (classDef in classDefs) {
                if (classDef.type == adSequence.type) continue
                for (method in classDef.methods) {
                    // A constructor cannot return early; step 1 leaves those waterfalls empty instead.
                    if (method.name == "<init>" || !method.invokes(targetSig)) continue
                    val callerSig = method.signature()
                    if (method.returnType == adSequence.type) {
                        if (visited.add(callerSig)) queue.addLast(callerSig)
                    } else {
                        setups.putIfAbsent(callerSig, classDef to method)
                    }
                }
            }
        }

        check(setups.isNotEmpty()) { "no ad slot setup found — the app's ad framework changed" }

        setups.values.groupBy({ it.first }, { it.second }).forEach { (classDef, methods) ->
            val mutableClass = classDefs.getOrReplaceMutable(classDef)

            methods.forEach { method ->
                // Every known setup returns void. A non-void one would need its own return value, so
                // fail loudly instead of silently leaving an ad slot live.
                check(method.returnType == "V") {
                    "${classDef.type}->${method.name} returns ${method.returnType}; " +
                        "ad slot setup must be revisited for this app version"
                }

                mutableClass.findMethod(method).addInstructions(0, "return-void")
            }
        }
    }
}
