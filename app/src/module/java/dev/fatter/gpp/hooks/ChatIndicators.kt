package dev.fatter.gpp.hooks

import dev.fatter.gpp.core.Obfuscation
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.RetrofitUtils
import dev.fatter.gpp.utils.RetrofitUtils.isPOST

class ChatIndicators : Hook(
    "Chat indicators",
    "Don't show chat markers / indicators to others"
) {
    private val typingPath = "v4/chatstatus/typing"

    override fun init() {
        val chatRestServiceClass = findClass(Obfuscation.G.ChatIndicators.CHAT_REST_SERVICE)

        RetrofitUtils.registerServiceInterceptor(chatRestServiceClass) { call ->
            if (call.method.isPOST(typingPath)) {
                RetrofitUtils.createSuccess(Unit)
            } else {
                RetrofitUtils.UNHANDLED
            }
        }
    }
}
