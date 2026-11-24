package dev.fatter.gpp.hooks

import android.widget.Toast
import androidx.room.withTransaction
import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.logd
import dev.fatter.gpp.core.loge
import dev.fatter.gpp.core.logi
import dev.fatter.gpp.core.logw
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.persistence.mappers.asAlbumBriefToAlbumEntity
import dev.fatter.gpp.persistence.mappers.asAlbumToAlbumEntity
import dev.fatter.gpp.persistence.mappers.toAlbumContentEntity
import dev.fatter.gpp.persistence.mappers.toGrindrAlbum
import dev.fatter.gpp.persistence.mappers.toGrindrAlbumBrief
import dev.fatter.gpp.persistence.mappers.toGrindrAlbumContent
import dev.fatter.gpp.persistence.mappers.toGrindrAlbumWithoutContent
import dev.fatter.gpp.persistence.model.AlbumContentEntity
import dev.fatter.gpp.persistence.model.AlbumEntity
import dev.fatter.gpp.utils.Hook
import dev.fatter.gpp.utils.HookStage
import dev.fatter.gpp.utils.RetrofitUtils
import dev.fatter.gpp.utils.RetrofitUtils.createSuccess
import dev.fatter.gpp.utils.RetrofitUtils.getFailValue
import dev.fatter.gpp.utils.RetrofitUtils.getSuccessValue
import dev.fatter.gpp.utils.RetrofitUtils.isFail
import dev.fatter.gpp.utils.RetrofitUtils.isGET
import dev.fatter.gpp.utils.RetrofitUtils.isPUT
import dev.fatter.gpp.utils.RetrofitUtils.isResult
import dev.fatter.gpp.utils.RetrofitUtils.isSuccess
import dev.fatter.gpp.utils.hook
import dev.fatter.gpp.utils.hookConstructor
import dev.fatter.gpp.utils.withSuspendResult
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import dev.fatter.gpp.utils.compat.XposedHelpers.setObjectField
import java.io.Closeable
import java.io.IOException
import java.lang.reflect.Constructor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * 26.25.0 (197500): `AlbumsRestService` is `s31`, every album model field is R8-renamed,
 * GET `v2/albums/shares` is gone (it is a POST with a different return type), and
 * `SpankBankAlbum` was replaced by `SpankBankAlbumContent` / `FreshContent`.
 *
 * The service proxies are created eagerly on 197500, so the legacy `hookService` /
 * `Retrofit#create` path never saw them. Interception goes through
 * [RetrofitUtils.registerServiceInterceptor] instead.
 */
class UnlimitedAlbums : Hook("Unlimited albums", "Allow to be able to view unlimited albums") {
    private val albumsService: String
        get() = MappingDictionary.resolve(
            "UnlimitedAlbums.AlbumsRestService",
            "com.grindrapp.android.api.albums.AlbumsRestService"
        ) // 'v1/albums/red-dot'

    /** 26.16.1: `com.grindrapp.android.network.http.HttpExceptionResponse`; 197500: `z5g`. */
    private val httpExceptionResponse: String
        get() = MappingDictionary.resolveOptional(
            "UnlimitedAlbums.HttpExceptionResponse",
            "com.grindrapp.android.network.http.HttpExceptionResponse"
        )

    private val albumsListConstructor: Constructor<*>? by lazy {
        mappedClass(
            "UnlimitedAlbums.AlbumsList",
            "com.grindrapp.android.model.AlbumsList"
        )?.let { findListConstructor(it) }
    }

    private val sharedAlbumsBriefConstructor: Constructor<*>? by lazy {
        mappedClass(
            "UnlimitedAlbums.SharedAlbumsBrief",
            "com.grindrapp.android.model.albums.SharedAlbumsBrief"
        )?.let { findListConstructor(it) }
    }

    override fun init() {
        val albumsServiceClass = findClass(albumsService)

        // 197500 builds its service proxies eagerly (DI graph) before hooks run, so the
        // legacy Retrofit#create wrapping would miss them. registerServiceInterceptor
        // hooks the proxy InvocationHandler on the new stack and wraps create() on legacy.
        RetrofitUtils.registerServiceInterceptor(albumsServiceClass) { call ->
            // Exactly one original invocation per call: handlers may replace the result,
            // and COROUTINE_SUSPENDED must be passed through untouched.
            val result = call.originalResult()
            val args = call.args

            if (result == null || !result.isResult() || args == null) {
                result
            } else {
                try {
                    when {
                        call.method.isGET("v2/albums/{albumId}") -> handleGetAlbum(args, result)
                        call.method.isGET("v1/albums") -> handleGetAlbums(args, result)
                        call.method.isGET("v2/albums/shares/{profileId}") ->
                            handleGetAlbumsSharesProfileId(args, result)
                        call.method.isGET("v3/albums/{albumId}/view") ->
                            handleGetAlbumsViewAlbumId(args, result)
                        call.method.isPUT("v1/albums/{albumId}/shares/remove") ->
                            handleRemoveAlbumShares(args, result)
                        else -> result
                    }
                } catch (t: Throwable) {
                    loge("Error handling album request: ${t.message}")
                    Logger.writeThrowable(t)
                    result
                }
            }
        }

        hookAlbumConstructor()
        hookSpankBankAlbumConstructor()
        hookSpankBankContentConstructors()
    }

    /**
     * Pack-driven model member name. `null` means the active pack explicitly soft-skips
     * the key (empty remap): the caller must skip that read/mutation.
     */
    private fun mappedField(key: String, legacy: String): String? {
        val name = MappingDictionary.resolveOptional(key, legacy)
        if (name.isEmpty()) {
            logi("UnlimitedAlbums: $key soft-skip (empty remap)")
            return null
        }
        return name
    }

    /**
     * Pack-driven model class name. `null` means the active pack explicitly soft-skips
     * the key (empty remap): the caller must skip the corresponding hook.
     */
    private fun mappedClass(key: String, legacy: String): String? {
        val name = MappingDictionary.resolveOptional(key, legacy)
        if (name.isEmpty()) {
            logi("UnlimitedAlbums: $key soft-skip (empty remap)")
            return null
        }
        return name
    }

    /**
     * The 197500 model fields are R8-renamed, so a stale pack raises [NoSuchFieldError] —
     * an `Error`, not an `Exception`. Keep the host constructor alive and log a soft-skip.
     */
    private fun hookAlbumConstructor() {
        runCatching {
            val className = mappedClass(
                "UnlimitedAlbums.Album",
                "com.grindrapp.android.chat.domain.model.Album"
            ) ?: return
            val albumViewable =
                mappedField("UnlimitedAlbums.Album.albumViewable", "albumViewable") ?: return
            val viewableUntil =
                mappedField("UnlimitedAlbums.Album.viewableUntil", "viewableUntil") ?: return

            findClass(className).hookConstructor(HookStage.AFTER) { param ->
                runCatching {
                    setObjectField(param.thisObject(), albumViewable, true)
                    setObjectField(param.thisObject(), viewableUntil, Long.MAX_VALUE)
                }.onFailure { err ->
                    loge("UnlimitedAlbums: could not make Album viewable: ${err.message}")
                }
            }
        }.onFailure { err ->
            logw("UnlimitedAlbums: Album constructor hook soft-skipped: ${err.message}")
        }
    }

    private fun hookSpankBankAlbumConstructor() {
        val className = mappedClass(
            "UnlimitedAlbums.SpankBankAlbum",
            "com.grindrapp.android.albums.spankbank.domain.model.SpankBankAlbum"
        ) ?: return

        runCatching {
            findClass(className).hookConstructor(HookStage.AFTER) { param ->
                runCatching {
                    setObjectField(param.thisObject(), "albumViewable", true)
                    setObjectField(param.thisObject(), "expiresAt", Long.MAX_VALUE)
                }.onFailure { err ->
                    loge("UnlimitedAlbums: could not make SpankBankAlbum viewable: ${err.message}")
                }
            }
        }.onFailure { err ->
            logw("UnlimitedAlbums: SpankBankAlbum constructor hook soft-skipped: ${err.message}")
        }
    }

    private fun hookSpankBankContentConstructors() {
        hookContentConstructor(
            "UnlimitedAlbums.SpankBankAlbumContent",
            "com.grindrapp.android.albums.spankbank.domain.model.SpankBankAlbumContent",
            "UnlimitedAlbums.SpankBankAlbumContent.albumViewable",
        )
        hookContentConstructor(
            "UnlimitedAlbums.FilteredSpankBankAlbumContent",
            "com.grindrapp.android.albums.spankbank.domain.model.FilteredSpankBankAlbumContent",
            "UnlimitedAlbums.FilteredSpankBankAlbumContent.albumViewable",
        )
        hookContentConstructor(
            "UnlimitedAlbums.FreshContent",
            "com.grindrapp.android.albums.data.model.fresh.FreshContent",
            "UnlimitedAlbums.FreshContent.albumViewable",
        )
    }

    private fun hookContentConstructor(classKey: String, legacyClass: String, fieldKey: String) {
        val className = mappedClass(classKey, legacyClass) ?: return
        val albumViewable = mappedField(fieldKey, "albumViewable") ?: return

        runCatching {
            findClass(className).hookConstructor(HookStage.AFTER) { param ->
                runCatching {
                    setObjectField(param.thisObject(), albumViewable, true)
                }.onFailure { err ->
                    loge("UnlimitedAlbums: could not make $className viewable: ${err.message}")
                }
            }
        }.onFailure { err ->
            logw("UnlimitedAlbums: $className constructor hook soft-skipped: ${err.message}")
        }
    }

    /**
     * `AlbumsList` / `SharedAlbumsBrief` are Kotlin data classes whose `albums` argument
     * has a default value, so R8 may keep only the synthetic
     * `(List, int, DefaultConstructorMarker)` constructor. Prefer the plain `(List)` one
     * and fall back to the synthetic with mask 0 (supply every argument).
     */
    private fun findListConstructor(className: String): Constructor<*> {
        val clazz = findClass(className)
        return clazz.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == List::class.java
        } ?: clazz.declaredConstructors.first {
            it.parameterTypes.size == 3 && it.parameterTypes[0] == List::class.java
        }.also { it.isAccessible = true }
    }

    private fun Constructor<*>.newListInstance(albums: List<Any>): Any =
        if (parameterTypes.size == 1) {
            newInstance(albums) as Any
        } else {
            newInstance(albums, 0, null) as Any
        }

    /**
     * Unwraps the pack-mapped Either wrapper: `Success.successValue` or `Fail.failValue`.
     * Both resolve to the same field on 26.16.1 and 197500, but the pack stays authoritative.
     */
    private fun unwrapResult(result: Any): Any? = when {
        result.isSuccess() -> result.getSuccessValue()
        result.isFail() -> result.getFailValue()
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun saveAlbum(grindrAlbum: Any) {
        try {
            val dao = GrindrPlus.database.albumDao()

            val dbAlbum = grindrAlbum.asAlbumToAlbumEntity()
            dao.upsertAlbum(dbAlbum)

            val contentField = mappedField("UnlimitedAlbums.Album.content", "content") ?: return
            val grindrAlbumContent = getObjectField(grindrAlbum, contentField) as? List<Any> ?: return
            grindrAlbumContent.forEach {
                try {
                    val dbAlbumContent = it.toAlbumContentEntity(dbAlbum.id)
                    dao.upsertAlbumContent(dbAlbumContent)
                } catch (t: Throwable) {
                    loge("Failed to convert album content: ${t.message}")
                    Logger.writeThrowable(t)
                }
            }
        } catch (t: Throwable) {
            loge("Failed to save album: ${t.message}")
            Logger.writeThrowable(t)
        }
    }

    private suspend fun saveAlbumContent(albumId: Long, contentEntities: List<AlbumContentEntity>) {
        try {
            val dao = GrindrPlus.database.albumDao()

            val albumExists = dao.albumExists(albumId)

            if (albumExists) {
                contentEntities.forEach { content -> dao.upsertAlbumContent(content) }
            } else {
                logw("Album $albumId doesn't exist, creating placeholder")
                val currentTime = System.currentTimeMillis().toString()
                val placeholderAlbum =
                    AlbumEntity(
                        id = albumId,
                        albumName = "Unknown Album",
                        createdAt = currentTime,
                        profileId = 0L,
                        updatedAt = currentTime
                    )
                dao.upsertAlbum(placeholderAlbum)

                contentEntities.forEach { content -> dao.upsertAlbumContent(content) }
            }
        } catch (e: Exception) {
            loge("Failed to save album content: ${e.message}")
            Logger.writeThrowable(e)
        }
    }

    private fun handleRemoveAlbumShares(args: Array<Any?>, result: Any) =
        withSuspendResult(args, result) { args, result ->
            val albumId = args[0] as? Long ?: return@withSuspendResult result
            logi("Removing album shares for ID: $albumId")

            if (!result.isFail()) return@withSuspendResult result

            try {
                val deleted = runBlocking {
                    GrindrPlus.database.withTransaction {
                        val dao = GrindrPlus.database.albumDao()

                        if (dao.getAlbum(albumId) != null) {
                            dao.deleteAlbum(albumId)
                            true
                        } else {
                            false
                        }
                    }
                }

                if (deleted) {
                    // Declared type is ogb<z5g, Unit>, not the deleted album id.
                    createSuccess(Unit)
                } else {
                    logd("Album with ID $albumId not found in the database")
                    result
                }
            } catch (e: Exception) {
                loge("Failed to delete album $albumId: ${e.message}")
                Logger.writeThrowable(e)
                result
            }
        }

    private fun handleGetAlbumsViewAlbumId(args: Array<Any?>, result: Any) =
        withSuspendResult(args, result) { args, result ->
            val albumId = args[0] as? Long ?: return@withSuspendResult result
            logd("Checking if album $albumId is viewable")

            if (!result.isSuccess()) {
                logw("Album $albumId is not viewable, checking database")
                val inDatabase = runBlocking {
                    GrindrPlus.database.albumDao().getAlbum(albumId) != null
                }

                if (inDatabase) {
                    logd("Album $albumId is viewable, returning success")
                    // Declared type is ogb<z5g, Unit>.
                    return@withSuspendResult createSuccess(Unit)
                }

                logd("Album $albumId is not viewable, returning failure")
            }

            result
        }

    private fun handleGetAlbum(args: Array<Any?>, result: Any) =
        withSuspendResult(args, result) { args, result ->
            val albumId = args[0] as? Long ?: return@withSuspendResult result
            logd("Fetching album with ID: $albumId")

            try {
                GrindrPlus.httpClient
                    .sendRequest(url = "https://grindr.mobi/v1/albums/$albumId", method = "GET")
                    .use { response ->
                        val responseBody = response.body?.string()
                        if (!responseBody.isNullOrEmpty()) {
                            logd("Got ${responseBody.length} bytes for album $albumId")
                            return@withSuspendResult parseAlbumContent(
                                albumId,
                                responseBody,
                                result
                            )
                        } else {
                            loge("Empty response body for album $albumId")
                            return@withSuspendResult fetchAlbumFromDatabase(albumId, result)
                        }
                    }
            } catch (e: Exception) {
                loge("Failed to fetch album $albumId: ${e.message}")
                Logger.writeThrowable(e)
                GrindrPlus.showToast(Toast.LENGTH_LONG, "Failed to load album")
                return@withSuspendResult fetchAlbumFromDatabase(albumId, result)
            }
        }

    private fun fetchAlbumFromDatabase(albumId: Long, originalResult: Any): Any {
        val albumIdField = mappedField("UnlimitedAlbums.Album.albumId", "albumId")
            ?: return originalResult
        val contentField = mappedField("UnlimitedAlbums.Album.content", "content")
            ?: return originalResult
        val albumViewable = mappedField("UnlimitedAlbums.Album.albumViewable", "albumViewable")
            ?: return originalResult
        val viewableUntil = mappedField("UnlimitedAlbums.Album.viewableUntil", "viewableUntil")
            ?: return originalResult

        try {
            loge("Fetching album with ID: $albumId from database")
            return runBlocking {
                val dao = GrindrPlus.database.albumDao()
                val album = dao.getAlbum(albumId)
                if (album == null) {
                    logw("Album $albumId not found in database")
                    return@runBlocking originalResult
                }

                val content = dao.getAlbumContent(albumId)
                var albumObject = unwrapResult(originalResult)

                if (
                    albumObject != null && httpExceptionResponse.isNotEmpty() &&
                    albumObject.javaClass.name == httpExceptionResponse
                ) {
                    logw("Album object is HttpExceptionResponse, creating new Album from entity")
                    albumObject = album.toGrindrAlbumWithoutContent()
                }

                if (albumObject == null) {
                    loge("Album is null, cannot set content")
                    return@runBlocking originalResult
                }

                setObjectField(albumObject, albumIdField, albumId)
                setObjectField(albumObject, contentField, content.map { it.toGrindrAlbumContent() })
                setObjectField(albumObject, albumViewable, true)
                setObjectField(albumObject, viewableUntil, Long.MAX_VALUE)
                createSuccess(albumObject)
            }
        } catch (t: Throwable) {
            loge("Failed to load album $albumId from database: ${t.message}")
            Logger.writeThrowable(t)
            return originalResult
        }
    }

    private fun parseAlbumContent(albumId: Long, responseBody: String, originalResult: Any): Any {
        try {
            logd("Parsing album content for ID: $albumId")
            val jsonResponse = JSONObject(responseBody)
            jsonResponse.optJSONArray("content")?.let { contentArray ->
                logd("Content array found for album ID: $albumId")
                val albumContentEntities = mutableListOf<AlbumContentEntity>()

                for (i in 0 until contentArray.length()) {
                    try {
                        val contentJson = contentArray.getJSONObject(i)
                        val albumContentEntity =
                            AlbumContentEntity(
                                id = contentJson.optLong("contentId"),
                                albumId = albumId,
                                contentType = contentJson.optString("contentType"),
                                coverUrl = contentJson.optString("coverUrl"),
                                thumbUrl = contentJson.optString("thumbUrl"),
                                url = contentJson.optString("url")
                            )
                        albumContentEntities.add(albumContentEntity)
                    } catch (e: Exception) {
                        loge("Error parsing content item: ${e.message}")
                        Logger.writeThrowable(e)
                    }
                }

                if (albumContentEntities.isNotEmpty()) {
                    logd("Saving album content for ID: $albumId")
                    try {
                        runBlocking { saveAlbumContent(albumId, albumContentEntities) }
                    } catch (e: Exception) {
                        loge("Failed to save album content: ${e.message}")
                        Logger.writeThrowable(e)
                    }
                }

                try {
                    val contentField = mappedField("UnlimitedAlbums.Album.content", "content")
                        ?: return originalResult

                    val grindrAlbumContentList =
                        albumContentEntities.map { it.toGrindrAlbumContent() }
                    // Only a Success carries an Album; a Fail carries z5g, which has no
                    // content field — synthesize the album from the database instead.
                    val albumObject = if (originalResult.isSuccess()) {
                        originalResult.getSuccessValue()
                    } else {
                        null
                    }

                    if (albumObject != null) {
                        logd("Setting album content for ID: $albumId")
                        setObjectField(albumObject, contentField, grindrAlbumContentList)
                        return originalResult
                    }

                    loge("Album object not found in result for album ID: $albumId")
                    return fetchAlbumFromDatabase(albumId, originalResult)
                } catch (t: Throwable) {
                    loge("Error setting album content: ${t.message}")
                    Logger.writeThrowable(t)
                    return fetchAlbumFromDatabase(albumId, originalResult)
                }
            }
                ?: run {
                    loge("Failed to parse content array for album ID: $albumId")
                    return fetchAlbumFromDatabase(albumId, originalResult)
                }
        } catch (t: Throwable) {
            loge("Error parsing album content: ${t.message}")
            Logger.writeThrowable(t)
            return fetchAlbumFromDatabase(albumId, originalResult)
        }

        return originalResult
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleGetAlbums(args: Array<Any?>, result: Any) =
        withSuspendResult(args, result) { args, result ->
            if (result.isSuccess()) {
                val albumsField = mappedField("UnlimitedAlbums.AlbumsList.albums", "albums")
                val albums = albumsField?.let { field ->
                    try {
                        getObjectField(result.getSuccessValue(), field) as? List<Any>
                    } catch (t: Throwable) {
                        loge("Error reading albums: ${t.message}")
                        Logger.writeThrowable(t)
                        null
                    }
                }

                // A good response we cannot read (empty remap / stale field) must reach
                // the UI untouched: overriding it with the local list could blank it.
                if (albums == null) {
                    return@withSuspendResult result
                }

                try {
                    runBlocking {
                        GrindrPlus.database.withTransaction {
                            albums.forEach { album ->
                                try {
                                    saveAlbum(album)
                                } catch (t: Throwable) {
                                    loge("Error saving album: ${t.message}")
                                    Logger.writeThrowable(t)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    loge("Error processing albums: ${t.message}")
                    Logger.writeThrowable(t)
                }
            }

            try {
                val albums = runBlocking {
                    GrindrPlus.database.withTransaction {
                        val dao = GrindrPlus.database.albumDao()
                        val dbAlbums = dao.getAlbumsWithContent()
                        dbAlbums.mapNotNull {
                            try {
                                it.album.toGrindrAlbum(it.content)
                            } catch (e: Exception) {
                                loge("Error converting album ${it.album.id}: ${e.message}")
                                Logger.writeThrowable(e)
                                null
                            }
                        }
                    }
                }

                val constructor = albumsListConstructor
                    ?: return@withSuspendResult result
                val newValue = constructor.newListInstance(albums)
                createSuccess(newValue)
            } catch (e: Exception) {
                loge("Error creating albums list: ${e.message}")
                Logger.writeThrowable(e)
                result
            }
        }

    @Suppress("UNCHECKED_CAST")
    private fun handleGetAlbumsSharesProfileId(args: Array<Any?>, result: Any) =
        withSuspendResult(args, result) { args, result ->
            logd("Fetching shared albums for profile ID")

            val profileId = args[0] as? Long ?: return@withSuspendResult result

            if (result.isSuccess()) {
                val albumsField =
                    mappedField("UnlimitedAlbums.SharedAlbumsBrief.albums", "albums")
                val contentField = mappedField("UnlimitedAlbums.AlbumBrief.content", "content")
                val albumBriefs = albumsField?.let { field ->
                    try {
                        getObjectField(result.getSuccessValue(), field) as? List<Any>
                    } catch (t: Throwable) {
                        loge("Error reading album briefs: ${t.message}")
                        Logger.writeThrowable(t)
                        null
                    }
                }

                // A good response we cannot read (empty remap / stale field) must reach
                // the UI untouched: overriding it with the local list could blank it.
                if (albumBriefs == null) {
                    return@withSuspendResult result
                }

                try {
                    runBlocking {
                        GrindrPlus.database.withTransaction {
                            val dao = GrindrPlus.database.albumDao()
                            albumBriefs.forEach { albumBrief ->
                                try {
                                    val albumEntity = albumBrief.asAlbumBriefToAlbumEntity()
                                    dao.upsertAlbum(albumEntity)

                                    if (contentField != null) {
                                        val grindrAlbumContent =
                                            getObjectField(albumBrief, contentField)
                                        if (grindrAlbumContent != null) {
                                            val dbAlbumContent =
                                                grindrAlbumContent.toAlbumContentEntity(
                                                    albumEntity.id
                                                )
                                            dao.upsertAlbumContent(dbAlbumContent)
                                        }
                                    }
                                } catch (t: Throwable) {
                                    loge("Error processing album brief: ${t.message}")
                                    Logger.writeThrowable(t)
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    loge("Error saving album briefs: ${t.message}")
                    Logger.writeThrowable(t)
                }
            }

            try {
                val albumBriefs = runBlocking {
                    GrindrPlus.database.withTransaction {
                        val dao = GrindrPlus.database.albumDao()
                        val dbAlbums = dao.getAlbumsWithContent(profileId)
                        dbAlbums.mapNotNull {
                            try {
                                if (it.content.isNotEmpty()) {
                                    it.album.toGrindrAlbumBrief(it.content.first())
                                } else {
                                    logw("Album ${it.album.id} has no content")
                                    null
                                }
                            } catch (e: Exception) {
                                loge("Error converting album ${it.album.id} to brief: ${e.message}")
                                Logger.writeThrowable(e)
                                null
                            }
                        }
                    }
                }

                val constructor = sharedAlbumsBriefConstructor
                    ?: return@withSuspendResult result
                val newValue = constructor.newListInstance(albumBriefs)
                createSuccess(newValue)
            } catch (e: Exception) {
                loge("Error creating shared albums brief: ${e.message}")
                result
            }
        }

    private inline fun <T : Closeable?, R> T.use(block: (T) -> R): R {
        var closed = false
        try {
            return block(this)
        } catch (e: Exception) {
            closed = true
            try {
                this?.close()
            } catch (closeException: IOException) {
                e.addSuppressed(closeException)
            }
            throw e
        } finally {
            if (!closed) {
                this?.close()
            }
        }
    }
}
