package dev.fatter.gpp.lab

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.lang.reflect.Modifier
import org.json.JSONObject

private const val TAG = "GppPairIpSeedDump"
private const val DUMP_DELAY_MS = 20_000L

/**
 * LAB ONLY (197500 Morphe B): dump the PairIP static-String bags from the **stock**
 * Play app after startup, so the values can seed the clone when the startup VM is
 * skipped. The stock app runs with the real Play identity; the clone cannot run the
 * startup VM (tamper branch at `libpairipcore+0x8b124`).
 *
 * Holder list: classes with >=3 `static String` fields and <=1 method in the 197500
 * DEX (see `tmp-grid-lab/pairip-197500/pairip_bags_197500.json`). The 195444 lab used
 * a Frida dump; PairIP's native VM detects Frida on 197500 (same `+0x8b124` crash on
 * the stock process), so the dump runs inside the Vector/Alloy module instead.
 *
 * Output: `<external files>/pairip-seeds-197500.json` in the same
 * `{class: {field: value}}` shape as `pairip-seeds-195444.json`.
 */
fun schedulePairIpSeedDump(packageName: String) {
    if (packageName != "com.grindrapp.android") return
    Log.i(TAG, "scheduled in ${DUMP_DELAY_MS}ms")
    Handler(Looper.getMainLooper()).postDelayed({
        runCatching { dumpPairIpSeedBags() }.onFailure {
            Log.e(TAG, "dump failed: ${it.javaClass.name}: ${it.message}")
        }
    }, DUMP_DELAY_MS)
}

private fun dumpPairIpSeedBags() {
    val activityThread = Class.forName("android.app.ActivityThread")
    val app = activityThread.getDeclaredMethod("currentApplication")
        .invoke(null) as? Application ?: run {
        Log.w(TAG, "no current application")
        return
    }
    val loader = app.classLoader
    val out = JSONObject()
    var fields = 0
    var classes = 0
    for (name in HOLDERS) {
        val clazz = runCatching { Class.forName(name, false, loader) }.getOrNull()
            ?: continue
        val values = JSONObject()
        var count = 0
        for (field in clazz.declaredFields) {
            if (field.type != String::class.java) continue
            if (!Modifier.isStatic(field.modifiers)) continue
            runCatching {
                field.isAccessible = true
                val value = field.get(null) as? String ?: return@runCatching
                values.put(field.name, value)
                count++
                fields++
            }
        }
        if (count > 0) {
            out.put(name, values)
            classes++
        }
    }
    val dir = app.getExternalFilesDir(null) ?: app.filesDir
    val file = File(dir, "pairip-seeds-197500.json")
    file.writeText(out.toString(1))
    Log.i(TAG, "wrote ${file.absolutePath} classes=$classes fields=$fields")
}

/** 197500 DEX classes with >=3 `static String` fields and <=1 method. */
private val HOLDERS = listOf(
    "android.support.v4.graphics.drawable.MI.VZxrrgagGRMM",
    "androidx.appcompat.view.menu.pBYQ.uJrPTKEt",
    "androidx.core.view.insets.LS.trPxBpwaQYURc",
    "androidx.customview.view.SK.Byjik",
    "androidx.fragment.app.strictmode.UHY.gzRvaklvpwcQ",
    "com.android.billingclient.api.BillingClient\$FeatureType",
    "com.android.billingclient.api.GetBillingChoiceInfoParams\$ImageLayout",
    "com.applovin.mediation.adapters.bidmachine.BuildConfig",
    "com.applovin.mediation.adapters.facebook.BuildConfig",
    "com.applovin.mediation.adapters.google.BuildConfig",
    "com.applovin.mediation.adapters.googleadmanager.BuildConfig",
    "com.applovin.mediation.adapters.inmobi.BuildConfig",
    "com.applovin.mediation.adapters.inneractive.BuildConfig",
    "com.applovin.mediation.adapters.mintegral.BuildConfig",
    "com.applovin.mediation.adapters.pubmatic.BuildConfig",
    "com.applovin.mediation.adapters.unityads.BuildConfig",
    "com.applovin.mediation.adapters.verve.BuildConfig",
    "com.applovin.mediation.adapters.vungle.BuildConfig",
    "com.applovin.sdk.AppLovinEventParameters",
    "com.applovin.sdk.AppLovinEventTypes",
    "com.applovin.sdk.AppLovinMediationProvider",
    "com.applovin.shadow.okhttp3.internal.connection.dKv.BPwUWfXczNtz",
    "com.appsflyer.AFInAppEventParameterName",
    "com.appsflyer.AFInAppEventType",
    "com.braze.coroutine.cAhQ.ngNjqptKmblRa",
    "com.facebook.ads.BuildConfig",
    "com.fyber.inneractive.sdk.external.InneractiveMediationDefs",
    "com.fyber.inneractive.sdk.external.InneractiveMediationNameConsts",
    "com.fyber.inneractive.sdk.external.NativeAdContent\$ViewTag",
    "com.fyber.inneractive.sdk.rtb.watermark.qBJL.OScvxr",
    "com.google.android.gms.ads.formats.UnifiedNativeAdAssetNames",
    "com.google.android.gms.ads.nativead.NativeAdAssetNames",
    "com.google.android.gms.common.Scopes",
    "com.google.android.gms.common.internal.Constants",
    "com.google.android.gms.common.internal.ServiceSpecificExtraArgs\$GamesExtraArgs",
    "com.google.android.gms.common.util.AvQ.TugRUWlhsSsTph",
    "com.google.android.gms.internal.ads_identifier.FzFg.JFFNK",
    "com.google.firebase.crashlytics.TwtU.GyJwkKwg",
    "com.grindrapp.android.microtransactions.data.model.qwVv.vUGbAdVNMlg",
    "com.grindrapp.android.platform.airtrafficcontrol.impl.domain.inbox.model.PJDw.LgGdCbWDM",
    "com.iab.omid.library.applovin.adsession.media.LZ.AWmPTEuyhBvMg",
    "com.iab.omid.library.pubmatic.internal.KFpr.QqkQpAmvB",
    "com.iab.omid.library.vungle.messagelistener.lv.jnVoFQaUPqz",
    "com.inmobi.unification.sdk.InitializationStatus",
    "com.mbridge.msdk.config.component.common.metrics.mUgr.nIEPkoRmNo",
    "com.mbridge.msdk.config.component.common.network.us.bRTIfSY",
    "com.mbridge.msdk.config.component.load.downloader.core.lUfH.bTBSIinDbVq",
    "com.mbridge.msdk.foundation.download.Command",
    "com.mbridge.msdk.foundation.download.core.DownloadCommon",
    "com.mbridge.msdk.foundation.same.a",
    "com.mbridge.msdk.mbbid.out.BidConstants",
    "com.mbridge.msdk.mbsignalcommon.base.e",
    "com.mbridge.msdk.out.oezO.BCDmiv",
    "com.mbridge.msdk.playercommon.PlayerErrorConstant",
    "com.mbridge.msdk.reward.controller.CofA.qbYbAqv",
    "com.mbridge.msdk.setting.net.b",
    "com.mbridge.msdk.tracker.network.toolbox.bqHr.LcHnv",
    "com.mbridge.msdk.video.bt.module.listener.DWX.uDcSdlhmJ",
    "com.squareup.picasso.BuildConfig",
    "com.unity3d.ads.BuildConfig",
    "com.unity3d.ads.core.MrD.rlQxrKvc",
    "com.unity3d.ads.core.data.model.AdRefreshStateKt",
    "com.unity3d.services.core.device.MimeTypes",
    "com.unity3d.services.core.log.dpi.vbFXQqTyTRC",
    "com.vungle.ads.BuildConfig",
    "io.agora.base.internal.voiceengine.earmonitor.HardwareEarMonitorUtils\$Gsai",
    "io.agora.base.internal.voiceengine.earmonitor.HardwareEarMonitorUtils\$HonorKit",
    "io.agora.base.internal.voiceengine.earmonitor.HardwareEarMonitorUtils\$HuaweiKit",
    "io.agora.rtc2.internal.gdp.ksUu.EqdRFhFL",
    "io.bidmachine.BuildConfig",
    "io.bidmachine.ProtoExtConstants",
    "io.bidmachine.analytics.internal.g.db.RzRFFmo",
    "io.bidmachine.media3.container.zm.oYGHJWiI",
    "kotlinx.coroutines.internal.WA.uwoq",
    "net.pubnative.lite.sdk.analytics.Reporting\$AdFormat",
    "net.pubnative.lite.sdk.analytics.Reporting\$EventType",
    "net.pubnative.lite.sdk.analytics.Reporting\$Key",
    "net.pubnative.lite.sdk.contentinfo.listeners.tmu.iaZsT",
    "net.pubnative.lite.sdk.models.APIAsset",
    "net.pubnative.lite.sdk.models.APIMeta",
    "net.pubnative.lite.sdk.models.Ad\$Beacon",
    "net.pubnative.lite.sdk.models.Api",
    "net.pubnative.lite.sdk.models.Protocol",
    "net.pubnative.lite.sdk.models.RemoteConfigFeature\$AdFormat",
    "net.pubnative.lite.sdk.models.RemoteConfigFeature\$Reporting",
    "net.pubnative.lite.sdk.models.bidstream.BK.sZKU",
    "net.pubnative.lite.sdk.models.request.Macros",
    "net.pubnative.lite.sdk.mraid.MRAIDNativeFeature",
    "net.pubnative.lite.sdk.prefs.HyBidPreferences\$Key",
    "net.pubnative.lite.sdk.utils.svgparser.utils.kIKq.jgGSEgAzJgw",
    "net.pubnative.lite.sdk.viewability.Assets",
    "net.pubnative.lite.sdk.viewability.FriendlyObstructionReasonConstants",
    "net.pubnative.lite.sdk.vpaid.enums.EventConstants",
    "org.chromium.support_lib_boundary.ProcessGlobalConfigConstants",
    "siftscience.android.BuildConfig",
)
