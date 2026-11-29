package dev.fatter.gpp.hooks

import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.Obfuscation
import dev.fatter.gpp.core.loge
import dev.fatter.gpp.core.logi
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.hook
import dev.fatter.gpp.utils.hookConstructor
import dev.fatter.gpp.utils.compat.XposedHelpers.newInstance
import dev.fatter.gpp.utils.compat.XposedHelpers.setObjectField

class DisableBoosting : Hook(
    "Disable boosting",
    "Get rid of all upsells related to boosting"
) {
    override fun init() {
        runCatching {
            findClass(Obfuscation.G.DisableBoosting.DRAWER_PROFILE_UI_STATE)
                .hookConstructor(HookStage.AFTER) { param ->
                    val unavailable = newInstance(
                        findClass(Obfuscation.G.DisableBoosting.BOOST_STATE_CLASS)
                    )
                    setObjectField(param.thisObject(), "showBoostMeButton", false)
                    setObjectField(param.thisObject(), "boostButtonState", unavailable)
                    setObjectField(param.thisObject(), "roamButtonState", unavailable)
                    setObjectField(param.thisObject(), "showRNBoostCard", false)
                    setObjectField(param.thisObject(), "showDayPassItem", null)
                    setObjectField(param.thisObject(), "unlimitedWeeklySubscriptionItem", null)
                    setObjectField(param.thisObject(), "isRightNowAvailable", false)
                }
        }.onFailure {
            loge("DisableBoosting drawer state: ${it.message}")
            Logger.writeThrowable(it)
        }

        val radar = Obfuscation.G.DisableBoosting.RADAR_UI_MODEL
        if (radar.isNotEmpty()) {
            runCatching {
                // dc9 RadarUiModel(roamButton=a, activeMicroSessionUi=b, …)
                findClass(radar).hookConstructor(HookStage.AFTER) { param ->
                    setObjectField(param.thisObject(), "a", null)
                    setObjectField(param.thisObject(), "b", null)
                }
            }.onFailure { loge("DisableBoosting radar: ${it.message}") }
        }

        val fab = Obfuscation.G.DisableBoosting.FAB_UI_MODEL
        if (fab.isEmpty()) {
            logi("DisableBoosting FAB soft-skip (empty remap)")
        } else {
            val isVisibleField = MappingDictionary.resolveOptional(
                "DisableBoosting.FAB_UI_MODEL.isVisibleField",
                ""
            )
            runCatching {
                findClass(fab)
                    .hookConstructor(HookStage.AFTER) { param ->
                        // 197500 FabUiModel exposes `a` (isVisible) with no getter.
                        val field = isVisibleField.ifEmpty { "isVisible" }
                        runCatching { setObjectField(param.thisObject(), field, false) }
                            .onFailure { loge("DisableBoosting FAB field '$field': ${it.message}") }
                    }
            }.onFailure { loge("DisableBoosting FAB: ${it.message}") }
        }

        runCatching {
            findClass(Obfuscation.G.DisableBoosting.RIGHT_NOW_MICROS_FAB_UI_MODEL)
                .hookConstructor(HookStage.AFTER) { param ->
                    setObjectField(param.thisObject(), "isBoostFabVisible", false)
                    setObjectField(param.thisObject(), "isClickEnabled", false)
                    setObjectField(param.thisObject(), "isFabVisible", false)
                }
        }.onFailure { loge("DisableBoosting RightNow FAB: ${it.message}") }

        // 197500 navbar ctor is (HomeRoute, int, sfg): arg 2 is a persistent route list,
        // not a java.util.List, so the SPV rebuild path only applies when a pack provides
        // both the route list class and SmallPersistentVector.
        val navbar = Obfuscation.G.DisableBoosting.NAVBAR_CLASS
        val spv = Obfuscation.G.DisableBoosting.SMALL_PERSISTENT_VECTOR
        if (navbar.isEmpty() || spv.isEmpty()) {
            logi("DisableBoosting navbar soft-skip (no persistent vector / route list remap)")
        } else {
            runCatching {
                val spvConstructor = findClass(spv).constructors[0]
                val hiddenRoute = MappingDictionary.resolveOptional(
                    "DisableBoosting.NAVBAR_CLASS.hiddenRouteName",
                    "Store"
                )

                findClass(navbar)
                    .hookConstructor(HookStage.BEFORE) { param ->
                        val routeList = param.args()[2] as? List<*> ?: return@hookConstructor
                        val newRouteArray =
                            routeList.filter { it?.javaClass?.simpleName != hiddenRoute }.toTypedArray()
                        val newRouteList = spvConstructor.newInstance(newRouteArray)
                        param.setArg(2, newRouteList)
                    }
            }.onFailure { loge("DisableBoosting navbar: ${it.message}") }
        }

        if (Obfuscation.G.DisableBoosting.SUBSCRIBE_FOR_BOOST_REDEEM.isNotEmpty()) {
            runCatching {
                findClass(Obfuscation.G.DisableBoosting.SUBSCRIBE_FOR_BOOST_REDEEM)
                    .hook("invoke", HookStage.BEFORE) { param -> param.setResult(null) }
            }.onFailure { loge("DisableBoosting boost redeem: ${it.message}") }
        }

        // ShowTapsAndViewedMeNotification: HomeActivity FlowCollector h76.emit(ynb)
        val tapsPopup = Obfuscation.G.DisableBoosting.SHOW_TAPS_AND_VIEWED_ME_POPUP
        if (tapsPopup.isNotEmpty()) {
            runCatching {
                findClass(tapsPopup).hook(
                    Obfuscation.G.DisableBoosting.SHOW_TAPS_AND_VIEWED_ME_POPUP_METHOD,
                    HookStage.BEFORE
                ) { param ->
                    val event = param.args().firstOrNull() ?: return@hook
                    if (event.javaClass.name == "xnb") {
                        param.setResult(null)
                    }
                }
            }.onFailure { loge("DisableBoosting taps popup: ${it.message}") }
        }
    }
}
