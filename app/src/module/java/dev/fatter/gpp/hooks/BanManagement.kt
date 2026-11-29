package dev.fatter.gpp.hooks

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.GrindrPlus.loadClass
import dev.fatter.gpp.GrindrPlus.restartGrindr
import dev.fatter.gpp.core.Config
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.constants.GrindrApiError
import dev.fatter.gpp.core.constants.GrindrApiError.Companion.getErrorDescription
import dev.fatter.gpp.core.logd
import dev.fatter.gpp.core.loge
import dev.fatter.gpp.core.logi
import dev.fatter.gpp.core.logw
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.ui.Utils.copyToClipboard
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.RetrofitUtils
import dev.fatter.gpp.utils.RetrofitUtils.getFailValue
import dev.fatter.gpp.utils.RetrofitUtils.isFail
import dev.fatter.gpp.utils.hook
import dev.fatter.gpp.utils.hookConstructor
import dev.fatter.gpp.utils.withSuspendResult
import dev.fatter.gpp.utils.compat.XposedHelpers
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import org.json.JSONObject

class BanManagement : Hook(
    "Ban management",
    "Provides comprehensive ban management tools (detailed ban info, etc.)"
) {
    private val authServiceClass: String
        get() = MappingDictionary.resolve(
            "BanManagement.LoginRestService",
            "com.grindrapp.android.api.LoginRestService"
        ) // 'v3/users/password-validation'
    private val materialButton = "com.google.android.material.button.MaterialButton"
    private val bannedFragment: String
        get() = MappingDictionary.resolveOptional(
            "BanManagement.bannedFragment",
            "com.grindrapp.android.ui.account.banned.BannedFragment"
        )
    // Device-id utility (Ej.m / dual fingerprint) not confidently remapped on 26.16.1 — skip override
    private val deviceUtility: String
        get() = MappingDictionary.resolve("BanManagement.deviceUtility", "")
    private val bannedArgs: String
        get() = MappingDictionary.resolve("BanManagement.bannedArgs", "ak0") // 'BannedArgs(bannedType='
    private var bannedInfo: JSONObject = JSONObject()
    @SuppressLint("DiscouragedApi")
    override fun init() {
        // Empty MappingDictionary name = explicit soft-skip (scaffolding packs).
        if (authServiceClass.isEmpty()) {
            logi("Ban management: LoginRestService remap skipped (absent on this DEX)")
            return
        }

        val authService = try {
            findClass(authServiceClass)
        } catch (t: Throwable) {
            logi("Ban management: LoginRestService not found ($authServiceClass) — soft-skip")
            Logger.writeThrowable(t)
            return
        }

        RetrofitUtils.registerServiceInterceptor(authService) { call ->
            val result = call.originalResult()
            val args = call.args
            val isLogin = args != null && args.size > 1 && args[1] != null &&
                    args[1]!!::class.java.name.contains("LoginEmailRequest")
            if (isLogin && result != null) {
                withSuspendResult(args, result) { _, res ->
                    try {
                        handleLoginResult(res)
                    } catch (_: Throwable) {
                        // Ignore exceptions here
                    }

                    res
                }
            } else {
                result
            }
        }

        if (deviceUtility.isNotEmpty()) {
            // search for 'Settings.Secure.getString(context.getContentResolver(), "android_id");'
            findClass(deviceUtility).hook("g", HookStage.AFTER) { param ->
                val androidId = Config.get("android_device_id", "") as String
                if (androidId.isNotEmpty()) {
                    param.setResult(androidId)
                }
            }
        } else {
            logi("Ban management: deviceUtility remap skipped (fingerprint not found on 26.16.1)")
        }

        if (bannedArgs.isEmpty()) {
            logi("Ban management: bannedArgs remap skipped (absent on this DEX)")
            return
        }

        // ak0(bannedType, bannedReason, email, phoneNumber, dialCode, isBanAutomated, bannedSubReason, authAnalyticsParams)
        findClass(bannedArgs).hookConstructor(HookStage.AFTER) { param ->
            val args = param.args()
            val json = JSONObject()
            json.put("code", args.getOrNull(0)?.toString())
            json.put("message", args.getOrNull(1))
            json.put("mail", args.getOrNull(2))
            json.put("phoneNumber", args.getOrNull(3))
            json.put("dialCode", args.getOrNull(4))
            json.put("isBanAutomated", args.getOrNull(5))
            json.put("subReason", args.getOrNull(6))
            bannedInfo = json
        }

        if (bannedFragment.isEmpty()) {
            logi("Ban management: bannedFragment remap skipped (Compose ban screen on this DEX)")
        } else {
            hookBannedFragmentUi()
        }
    }

    private fun hookBannedFragmentUi() {
        findClass(bannedFragment)
            .hook("onViewCreated", HookStage.AFTER) { param ->
                try {
                    val view = param.args()[0] as View
                    val context = view.context

                    val manageSubscriptionId = context.resources.getIdentifier("manage_subscription", "id", context.packageName)
                    val manageSubscriptionButton = view.findViewById<View>(manageSubscriptionId)

                    val buttonLayoutId = context.resources.getIdentifier("layout_ban_screen_buttons", "id", context.packageName)
                    val buttonLayout = view.findViewById<LinearLayout>(buttonLayoutId)

                    if (manageSubscriptionButton != null && buttonLayout != null) {
                        val primaryButtonStyle = context.resources
                            .getIdentifier("PrimaryButton", "style", context.packageName)

                        val newButton = loadClass(materialButton).getDeclaredConstructor(
                            Context::class.java,
                            loadClass("android.util.AttributeSet"),
                            Int::class.java
                        ).newInstance(context, null, primaryButtonStyle) as View

                        safeCallMethod(newButton, "setLayoutParams", manageSubscriptionButton.layoutParams)
                        safeCallMethod(newButton, "setBackground", safeCallMethod(manageSubscriptionButton, "getBackground"))
                        safeCallMethod(newButton, "setTextColor", safeCallMethod(manageSubscriptionButton, "getTextColors"))
                        safeCallMethod(newButton, "setBackgroundTintList", safeCallMethod(manageSubscriptionButton, "getBackgroundTintList"))

                        try {
                            val horizontalPadding = safeCallMethod(manageSubscriptionButton, "getPaddingLeft") as? Int ?: dpToPx(context, 8)
                            val verticalPadding = dpToPx(context, 14)
                            safeCallMethod(newButton, "setPadding", horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
                        } catch (e: Exception) {
                            loge("Error copying padding: ${e.message}")
                        }

                        safeCallMethod(newButton, "setCornerRadius", safeCallMethod(manageSubscriptionButton, "getCornerRadius"))
                        safeCallMethod(newButton, "setRippleColor", safeCallMethod(manageSubscriptionButton, "getRippleColor"))
                        safeCallMethod(newButton, "setStrokeColor", safeCallMethod(manageSubscriptionButton, "getStrokeColor"))
                        safeCallMethod(newButton, "setStrokeWidth", safeCallMethod(manageSubscriptionButton, "getStrokeWidth"))
                        safeCallMethod(newButton, "setElevation", safeCallMethod(manageSubscriptionButton, "getElevation"))

                        safeCallMethod(newButton, "setTextAlignment", safeCallMethod(manageSubscriptionButton, "getTextAlignment"))
                        safeCallMethod(newButton, "setGravity", safeCallMethod(manageSubscriptionButton, "getGravity"))
                        safeCallMethod(newButton, "setMinHeight", dpToPx(context, 38))
                        safeCallMethod(newButton, "setText", "Show Ban Details")

                        safeCallMethod(newButton, "setOnClickListener", View.OnClickListener {
                            if (bannedInfo.length() == 0) {
                                Toast.makeText(context, "No ban details available", Toast.LENGTH_SHORT).show()
                            } else {
                                createBanDetailsDialog(context, bannedInfo)
                            }
                        })

                        buttonLayout.addView(newButton)
                    }
                } catch (e: Exception) {
                    loge("BannedFragment: Error in hook: ${e.message}")
                    Logger.writeThrowable(e)
                }
            }
    }

    private fun handleLoginResult(result: Any) {
        if (result.isFail()) {
            val body = JSONObject(getObjectField(
                result.getFailValue(), "b") as String)
            if (body.has("reason")) {
                logi("Intercepted a banned response!")
                bannedInfo = body
            } else {
                logw("User is not banned, but failed to login?")
            }
        } else {
            logd("User is not banned, login should be successful")
        }
    }

    private fun createBanDetailsDialog(context: Context, bannedInfo: JSONObject) {
        val message = StringBuilder()
        message.append("Your account has been banned from " +
                "Grindr and the server replied with the following information:\n\n")

        val mappings = mapOf(
            "code" to "Details",
            "message" to "Message",
            "profileId" to "Profile ID",
            "type" to "Type",
            "reason" to "Reason",
            "isBanAutomated" to "Automated Ban",
            "thirdPartyUserIdToShow" to "Third Party User ID",
            "subReason" to "Sub Reason",
            "mail" to "Mail",
            "phoneNumber" to "Phone Number",
            "dialCode" to "Dial Code"
        )

        val isDeviceBan = bannedInfo.optString("code", "").let { code ->
            code.isNotEmpty() && GrindrApiError.isErrorType(
                code.toIntOrNull() ?: code, GrindrApiError.ERR_DEVICE_BANNED)
        }

        mappings.forEach { (key, label) ->
            if (bannedInfo.has(key) && !bannedInfo.isNull(key)) {
                val value = when (key) {
                    "isBanAutomated" -> if (bannedInfo.getBoolean(key)) "Yes" else "No"
                    "code" -> {
                        val codeValue = bannedInfo.getString(key)
                        getErrorDescription(codeValue.toIntOrNull() ?: codeValue)
                    }
                    else -> bannedInfo.getString(key)
                }

                if (value != null && value.isNotEmpty() && value != "null") {
                    message.append("• $label: $value\n")
                }
            }
        }

        if (isDeviceBan) {
            message.append("\nYour device has been banned rather than just your account. " +
                    "This may or may not mean your account is also banned. " +
                    "You can bypass this restriction by generating different device information.")
        }

        val dialog = android.app.AlertDialog.Builder(GrindrPlus.currentActivity)
            .setTitle("Ban Details")
            .setMessage(message.toString())
            .setPositiveButton("OK") { dialog, _ -> dialog.dismiss() }

        if (isDeviceBan) {
            dialog.setNeutralButton("Generate New Device ID") { _, _ ->
                GrindrPlus.executeAsync {
                    val uuid = java.util.UUID.randomUUID()
                    val newDeviceId = uuid.toString().replace("-", "")
                    Config.put("android_device_id", newDeviceId)
                    restartGrindr(1500, "New device ID generated. Grindr will restart now.")
                }
            }
        } else {
            dialog.setNeutralButton("Copy JSON") { _, _ ->
                copyToClipboard("Ban Details", bannedInfo.toString(2))
                Toast.makeText(
                    GrindrPlus.currentActivity,
                    "Ban details copied to clipboard",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        GrindrPlus.currentActivity?.runOnUiThread {
            dialog.create().show()
        }
    }

    private fun dpToPx(context: Context, dp: Int): Int {
        val density = context.resources.displayMetrics.density
        return (dp * density).toInt()
    }

    private fun safeCallMethod(obj: Any?, methodName: String, vararg args: Any?): Any? {
        if (obj == null) return null

        return try {
            XposedHelpers.callMethod(obj, methodName, *args)
        } catch (e: Exception) {
            loge("Failed to call method: $methodName: ${e.message}")
            null
        }
    }
}
