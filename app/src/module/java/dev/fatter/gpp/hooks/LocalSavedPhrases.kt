package dev.fatter.gpp.hooks

import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Obfuscation
import dev.fatter.gpp.core.logd
import dev.fatter.gpp.core.loge
import dev.fatter.gpp.core.logi
import dev.fatter.gpp.core.logs
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.persistence.model.SavedPhraseEntity
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.RetrofitUtils
import dev.fatter.gpp.utils.RetrofitUtils.isDELETE
import dev.fatter.gpp.utils.RetrofitUtils.isGET
import dev.fatter.gpp.utils.RetrofitUtils.isPOST
import dev.fatter.gpp.utils.ServiceCall
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.lang.reflect.Constructor

class LocalSavedPhrases : Hook(
    "Local saved phrases",
    "Save unlimited phrases locally"
) {
    private val phrasesRestService: String
        get() = MappingDictionary.resolve(
            "LocalSavedPhrases.PhrasesRestService",
            "com.grindrapp.android.api.PhrasesRestService"
        ) // 'v3/me/prefs'
    private val createSuccessResult = RetrofitUtils.SUCCESS_CLASS_NAME
    private val chatRestService: String
        get() = Obfuscation.G.ChatIndicators.CHAT_REST_SERVICE
    // 26.16.1+ moved under chat.data.datasource.api.model (legacy chat.api.model path is gone).
    private val addSavedPhraseResponse: String
        get() = MappingDictionary.resolve(
            "LocalSavedPhrases.AddSavedPhraseResponse",
            "com.grindrapp.android.chat.data.datasource.api.model.AddSavedPhraseResponse"
        )
    private val phrasesResponse = "com.grindrapp.android.model.PhrasesResponse"
    private val phraseModel = "com.grindrapp.android.persistence.model.Phrase"

    override fun init() {
        logi("Initializing Local Saved Phrases Hook...")

        if (addSavedPhraseResponse.isEmpty()) {
            logi("Local saved phrases: AddSavedPhraseResponse remap skipped (absent on this DEX)")
            return
        }

        if (phrasesRestService.isEmpty()) {
            logi("Local saved phrases: PhrasesRestService remap skipped (absent on this DEX)")
            return
        }

        val chatRestServiceClass = findClass(chatRestService)
        val createSuccess = findClass(createSuccessResult).constructors.firstOrNull() ?: run {
            loge("Failed to find Success result constructor (check obfuscation)")
            return
        }
        val phrasesRestServiceClass = findClass(phrasesRestService)

        RetrofitUtils.registerServiceInterceptor(chatRestServiceClass) { call ->
            handleChatCall(call, createSuccess)
        }
        RetrofitUtils.registerServiceInterceptor(phrasesRestServiceClass) { call ->
            handlePhrasesCall(call, createSuccess)
        }
    }

    private fun handleChatCall(call: ServiceCall, createSuccess: Constructor<*>): Any {
        return when {
            call.method.isPOST("v3/me/prefs/phrases") -> {
                val phrase = getPhraseText(call.args?.getOrNull(0))
                logi("Adding new local phrase")

                runBlocking {
                    val index = getCurrentPhraseIndex() + 1
                    addPhrase(index, phrase, 0, System.currentTimeMillis())
                    logs("Phrase saved locally")

                    val response = findClass(addSavedPhraseResponse)
                        .constructors.first()
                        .newInstance(index.toString())
                    createSuccess.newInstance(response)
                }
            }

            call.method.isDELETE("v3/me/prefs/phrases/{id}") -> {
                val id = call.args?.getOrNull(0) as? String ?: "unknown"
                logi("Deleting local phrase")

                runBlocking {
                    val index = id.toLongOrNull() ?: getCurrentPhraseIndex()
                    deletePhrase(index)
                    logs("Deleted local phrase")
                    createSuccess.newInstance(Unit)
                }
            }

            call.method.isPOST("v4/phrases/frequency/{id}") -> {
                val id = call.args?.getOrNull(0) as? String ?: "0"
                logd("Incrementing phrase usage frequency")

                runBlocking {
                    val index = id.toLongOrNull() ?: 0L
                    val phrase = getPhrase(index)
                    if (phrase != null) {
                        updatePhrase(
                            index,
                            phrase.text,
                            phrase.frequency + 1,
                            System.currentTimeMillis()
                        )
                    }
                    createSuccess.newInstance(Unit)
                }
            }

            else -> RetrofitUtils.UNHANDLED
        }
    }

    private fun handlePhrasesCall(call: ServiceCall, createSuccess: Constructor<*>): Any {
        if (!call.method.isGET("v3/me/prefs")) {
            return RetrofitUtils.UNHANDLED
        }

        logd("Intercepted GET v3/me/prefs - pulling from local database")
        val phraseModelConstructor = GrindrPlus.loadClass(phraseModel).constructors.first()
        val phraseResponseConstructor = findClass(phrasesResponse)
            .constructors.find { it.parameterTypes.size == 1 }

        return runBlocking {
            val currentPhrases = getPhraseList()
            logd("Loaded ${currentPhrases.size} local phrases")

            val phrases = currentPhrases.associate { phrase ->
                phrase.phraseId.toString() to phraseModelConstructor.newInstance(
                    phrase.phraseId.toString(),
                    phrase.text,
                    phrase.timestamp,
                    phrase.frequency
                )
            }
            val phrasesResponse = phraseResponseConstructor?.newInstance(phrases)
            createSuccess.newInstance(phrasesResponse)
        }
    }

    /**
     * 26.25.0 R8 renames the request field to `a`; older builds expose `phrase`.
     */
    private fun getPhraseText(request: Any?): String {
        if (request == null) return ""
        val value = runCatching { getObjectField(request, "phrase") }.getOrNull()
            ?: runCatching { getObjectField(request, "a") }.getOrNull()
        return value as? String ?: ""
    }

    private suspend fun getPhraseList(): List<SavedPhraseEntity> = withContext(Dispatchers.IO) {
        return@withContext GrindrPlus.database.savedPhraseDao().getPhraseList()
    }

    private suspend fun getPhrase(phraseId: Long): SavedPhraseEntity? = withContext(Dispatchers.IO) {
        return@withContext GrindrPlus.database.savedPhraseDao().getPhrase(phraseId)
    }

    private suspend fun getCurrentPhraseIndex(): Long = withContext(Dispatchers.IO) {
        return@withContext GrindrPlus.database.savedPhraseDao().getCurrentPhraseIndex() ?: 0L
    }

    private suspend fun addPhrase(phraseId: Long, text: String, frequency: Int, timestamp: Long) = withContext(Dispatchers.IO) {
        val phrase = SavedPhraseEntity(
            phraseId = phraseId,
            text = text,
            frequency = frequency,
            timestamp = timestamp
        )
        GrindrPlus.database.savedPhraseDao().upsertPhrase(phrase)
    }

    private suspend fun updatePhrase(phraseId: Long, text: String, frequency: Int, timestamp: Long) = withContext(Dispatchers.IO) {
        val phrase = SavedPhraseEntity(
            phraseId = phraseId,
            text = text,
            frequency = frequency,
            timestamp = timestamp
        )
        GrindrPlus.database.savedPhraseDao().upsertPhrase(phrase)
    }

    private suspend fun deletePhrase(phraseId: Long) = withContext(Dispatchers.IO) {
        GrindrPlus.database.savedPhraseDao().deletePhrase(phraseId)
    }
}
