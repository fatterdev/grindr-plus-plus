package dev.fatter.gpp.persistence.mappers

import dev.fatter.gpp.GrindrPlus
import dev.fatter.gpp.core.Logger
import dev.fatter.gpp.core.mapping.MappingDictionary
import dev.fatter.gpp.persistence.model.AlbumContentEntity
import dev.fatter.gpp.persistence.model.AlbumEntity
import dev.fatter.gpp.utils.compat.XposedHelpers.getObjectField
import java.lang.Long.parseLong

private const val ALBUM_CLASS = "com.grindrapp.android.chat.domain.model.Album"
private const val ALBUM_BRIEF_CLASS = "com.grindrapp.android.model.albums.AlbumBrief"
private const val ALBUM_CONTENT_CLASS = "com.grindrapp.android.chat.domain.model.AlbumContent"

/**
 * Pack-driven field name for a model property. [legacy] is used when the active pack has no
 * entry for [key], so older packs keep working. An empty resolution is an explicit pack skip:
 * throw instead of persisting a placeholder row built from bogus data.
 */
private fun mappedField(key: String, legacy: String): String {
    val resolved = MappingDictionary.resolveOptional(key, legacy)
    if (resolved.isEmpty()) {
        throw IllegalStateException("AlbumMapper: empty remap for $key")
    }
    return resolved
}

fun Any.asAlbumToAlbumEntity(): AlbumEntity {
    return try {
        val id = getObjectField(
            this,
            mappedField("UnlimitedAlbums.Album.albumId", "albumId")
        ) as Long
        val name = getObjectField(
            this,
            mappedField("UnlimitedAlbums.Album.albumName", "albumName")
        ) as String?
        val profileId = getObjectField(
            this,
            mappedField("UnlimitedAlbums.Album.profileId", "profileId")
        ) as Long
        val createdAt = getObjectField(
            this,
            mappedField("UnlimitedAlbums.Album.createdAt", "createdAt")
        ) as String
        val updatedAt = getObjectField(
            this,
            mappedField("UnlimitedAlbums.Album.updatedAt", "updatedAt")
        ) as String

        AlbumEntity(
            id = id,
            albumName = name,
            createdAt = createdAt,
            profileId = profileId,
            updatedAt = updatedAt
        )
    } catch (e: Throwable) {
        Logger.e("Error converting Album to AlbumEntity: ${e.message}")
        throw e
    }
}

fun Any.asAlbumBriefToAlbumEntity(): AlbumEntity {
    return try {
        val id = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumBrief.albumId", "albumId")
        ) as Long
        val profileIdObj = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumBrief.profileId", "profileId")
        )

        val profileId = when (profileIdObj) {
            is String -> parseLong(profileIdObj)
            is Long -> profileIdObj
            else -> 0L
        }

        val name = try { getObjectField(this, "albumName") as String? } catch (_: Throwable) { null }
        val createdAt = try { getObjectField(this, "createdAt") as String } catch (_: Throwable) { "" }
        val updatedAt = try { getObjectField(this, "updatedAt") as String } catch (_: Throwable) { "" }

        AlbumEntity(
            id = id,
            albumName = name,
            createdAt = createdAt,
            profileId = profileId,
            updatedAt = updatedAt
        )
    } catch (e: Throwable) {
        Logger.e("Error converting AlbumBrief to AlbumEntity: ${e.message}")
        throw e
    }
}

fun Any.toAlbumContentEntity(albumId: Long): AlbumContentEntity {
    return try {
        val id = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumContent.contentId", "contentId")
        ) as Long
        val contentType = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumContent.contentType", "contentType")
        ) as String?
        val coverUrl = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumContent.coverUrl", "coverUrl")
        ) as String?
        val thumbUrl = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumContent.thumbUrl", "thumbUrl")
        ) as String?
        val url = getObjectField(
            this,
            mappedField("UnlimitedAlbums.AlbumContent.url", "url")
        ) as String?

        AlbumContentEntity(
            id = id,
            albumId = albumId,
            contentType = contentType,
            coverUrl = coverUrl,
            thumbUrl = thumbUrl,
            url = url
        )
    } catch (e: Throwable) {
        Logger.e("Error converting AlbumContent to AlbumContentEntity: ${e.message}")
        throw e
    }
}

fun AlbumEntity.toGrindrAlbum(dbContent: List<AlbumContentEntity>): Any {
    try {
        val albumConstructor = GrindrPlus.loadClass(ALBUM_CLASS).constructors.first()
        return albumConstructor.newInstance(
            id, // albumId
            profileId, // profileId
            0, // sharedCount
            dbContent.map { it.toGrindrAlbumContent() }, // content
            false, // isSelected
            false, // isPromoAlbum
            null, // promoAlbumName
            null, // promoAlbumProfileImage
            null, // promoAlbumData
            false, // hasUnseenContent
            true, // albumViewable
            true, // isShareable
            Long.MAX_VALUE, // viewableUntil
            albumName, // albumName
            0, // albumNumber
            0, // totalAlbumsShared
            null, // contentCount
            createdAt, // createdAt
            updatedAt, // updatedAt
            emptyList<Any>() // sharedWithProfileIds
        )
    } catch (e: Throwable) {
        Logger.e("Error creating Album instance: ${e.message}")
        Logger.writeThrowable(e)

        try {
            val albumClass = GrindrPlus.loadClass(ALBUM_CLASS)
            val constructors = albumClass.constructors
            Logger.d("Available constructors for Album: ${constructors.size}")
            constructors.forEachIndexed { index, constructor ->
                Logger.d("Constructor $index: ${constructor.parameterTypes.joinToString()}")
            }
        } catch (e2: Throwable) {
            Logger.e("Failed to inspect Album constructors: ${e2.message}")
        }

        throw e
    }
}

fun AlbumEntity.toGrindrAlbumBrief(dbContent: AlbumContentEntity): Any {
    try {
        val albumBriefConstructor = GrindrPlus.loadClass(ALBUM_BRIEF_CLASS).constructors.first()
        return albumBriefConstructor.newInstance(
            id, // albumId
            profileId.toString(), // profileId
            dbContent.toGrindrAlbumContent(), // content
            false, // hasUnseenContent
            true, // albumViewable
            0, // albumNumber
            0, // totalAlbumsShared
            null // contentCount
        )
    } catch (e: Throwable) {
        Logger.e("Error creating AlbumBrief instance: ${e.message}")

        try {
            val albumBriefClass = GrindrPlus.loadClass(ALBUM_BRIEF_CLASS)
            val constructors = albumBriefClass.constructors
            Logger.d("Available constructors for AlbumBrief: ${constructors.size}")
            constructors.forEachIndexed { index, constructor ->
                Logger.d("Constructor $index: ${constructor.parameterTypes.joinToString()}")
            }
        } catch (e2: Throwable) {
            Logger.e("Failed to inspect AlbumBrief constructors: ${e2.message}")
        }

        throw e
    }
}

fun AlbumContentEntity.toGrindrAlbumContent(): Any {
    try {
        val albumContentConstructor = GrindrPlus.loadClass(ALBUM_CONTENT_CLASS).constructors.first()
        return albumContentConstructor.newInstance(
            id, // contentId
            contentType, // contentType
            url, // url
            false, // isProcessing
            thumbUrl, // thumbUrl
            coverUrl, // coverUrl
            -1 // remainingViews
        )
    } catch (e: Throwable) {
        Logger.e("Error creating AlbumContent instance: ${e.message}")

        try {
            val albumContentClass = GrindrPlus.loadClass(ALBUM_CONTENT_CLASS)
            val constructors = albumContentClass.constructors
            Logger.d("Available constructors for AlbumContent: ${constructors.size}")
            constructors.forEachIndexed { index, constructor ->
                Logger.d("Constructor $index: ${constructor.parameterTypes.joinToString()}")
            }
        } catch (e2: Throwable) {
            Logger.e("Failed to inspect AlbumContent constructors: ${e2.message}")
        }

        throw e
    }
}

fun AlbumEntity.toGrindrAlbumWithoutContent(): Any {
    try {
        val albumConstructor = GrindrPlus.loadClass(ALBUM_CLASS).constructors.first()
        return albumConstructor.newInstance(
            id, // albumId
            profileId, // profileId
            0, // sharedCount
            emptyList<Any>(), // content
            false, // isSelected
            false, // isPromoAlbum
            null, // promoAlbumName
            null, // promoAlbumProfileImage
            null, // promoAlbumData
            false, // hasUnseenContent
            true, // albumViewable
            true, // isShareable
            Long.MAX_VALUE, // viewableUntil
            albumName, // albumName
            0, // albumNumber
            0, // totalAlbumsShared
            null, // contentCount
            createdAt, // createdAt
            updatedAt, // updatedAt
            emptyList<Any>() // sharedWithProfileIds
        )
    } catch (e: Throwable) {
        Logger.e("Error creating Album instance without content: ${e.message}")
        Logger.writeThrowable(e)
        throw e
    }
}
