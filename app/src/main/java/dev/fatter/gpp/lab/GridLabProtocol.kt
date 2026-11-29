package dev.fatter.gpp.lab

import org.json.JSONObject

/**
 * Wire format shared by the on-device grid observer and the host-side lab tool.
 *
 * Keep this file free of Android imports so it can be unit-tested on the JVM
 * (Robolectric supplies [org.json]). The module writes one JSON object per line;
 * the host tool parses those lines with the same field names.
 */
data class GridLabRequest(
    val runId: String,
    val lat: Double,
    val lon: Double,
    val label: String = "",
    val firstN: Int = 24,
    val columns: Int = 3,
    val rows: Int = 3,
    val deviceId: String = "",
    val windowId: String = "",
    val hostStartedAtMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("runId", runId)
        put("lat", lat)
        put("lon", lon)
        put("label", label)
        put("firstN", firstN)
        put("columns", columns)
        put("rows", rows)
        put("deviceId", deviceId)
        put("windowId", windowId)
        put("hostStartedAtMs", hostStartedAtMs)
    }

    companion object {
        fun fromJson(raw: String): GridLabRequest? = runCatching {
            val json = JSONObject(raw)
            val runId = json.stringOrNull("runId") ?: return null
            val lat = json.doubleOrNull("lat") ?: return null
            val lon = json.doubleOrNull("lon") ?: return null
            GridLabRequest(
                runId = runId,
                lat = lat,
                lon = lon,
                label = json.stringOrNull("label").orEmpty(),
                firstN = json.intOrNull("firstN") ?: 24,
                columns = json.intOrNull("columns") ?: 3,
                rows = json.intOrNull("rows") ?: 3,
                deviceId = json.stringOrNull("deviceId").orEmpty(),
                windowId = json.stringOrNull("windowId").orEmpty(),
                hostStartedAtMs = json.longOrNull("hostStartedAtMs") ?: 0L,
            )
        }.getOrNull()
    }
}

/**
 * One observation emitted by the module. `type` is either
 * `cascade_ui_data` (numeric distance source) or `cascade_grid_item`
 * (grid order / cell source).
 */
data class GridLabEvent(
    val type: String,
    val runId: String = "",
    val seq: Long = 0,
    val ts: Long = 0,
    val activity: String? = null,
    val forced: String? = null,
    val profileId: String? = null,
    val displayName: String? = null,
    val distance: Double? = null,
    val distanceText: String? = null,
    val isRoaming: Boolean? = null,
    val refreshTimestamp: Long? = null,
    val fuzzedLat: Double? = null,
    val fuzzedLon: Double? = null,
    val isRightNow: Boolean? = null,
    val isFavorite: Boolean? = null,
    val isPopular: Boolean? = null,
    val unreadCount: Int? = null,
    val onlineUntil: Long? = null,
    val uiId: Long? = null,
    val key: String? = null,
    val pageIndex: Int? = null,
    val name: String? = null,
    val nameRaw: String? = null,
    val bottomText: String? = null,
    val bottomTextRaw: String? = null,
    val captionText: String? = null,
    val contentType: String? = null,
    val isOnline: Boolean? = null,
    val isVisiting: Boolean? = null,
    val deviceId: String? = null,
    val windowId: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("runId", runId)
        put("seq", seq)
        put("ts", ts)
        putIfNotNull("activity", activity)
        putIfNotNull("forced", forced)
        putIfNotNull("profileId", profileId)
        putIfNotNull("displayName", displayName)
        putIfNotNull("distance", distance)
        putIfNotNull("distanceText", distanceText)
        putIfNotNull("isRoaming", isRoaming)
        putIfNotNull("refreshTimestamp", refreshTimestamp)
        putIfNotNull("fuzzedLat", fuzzedLat)
        putIfNotNull("fuzzedLon", fuzzedLon)
        putIfNotNull("isRightNow", isRightNow)
        putIfNotNull("isFavorite", isFavorite)
        putIfNotNull("isPopular", isPopular)
        putIfNotNull("unreadCount", unreadCount)
        putIfNotNull("onlineUntil", onlineUntil)
        putIfNotNull("uiId", uiId)
        putIfNotNull("key", key)
        putIfNotNull("pageIndex", pageIndex)
        putIfNotNull("name", name)
        putIfNotNull("nameRaw", nameRaw)
        putIfNotNull("bottomText", bottomText)
        putIfNotNull("bottomTextRaw", bottomTextRaw)
        putIfNotNull("captionText", captionText)
        putIfNotNull("contentType", contentType)
        putIfNotNull("isOnline", isOnline)
        putIfNotNull("isVisiting", isVisiting)
        putIfNotNull("deviceId", deviceId)
        putIfNotNull("windowId", windowId)
    }

    companion object {
        fun fromJson(raw: String): GridLabEvent? = runCatching {
            val json = JSONObject(raw)
            val type = json.stringOrNull("type") ?: return null
            val runId = json.stringOrNull("runId") ?: return null
            val seq = json.longOrNull("seq") ?: return null
            val ts = json.longOrNull("ts") ?: return null
            GridLabEvent(
                type = type,
                runId = runId,
                seq = seq,
                ts = ts,
                activity = json.stringOrNull("activity"),
                forced = json.stringOrNull("forced"),
                profileId = json.stringOrNull("profileId"),
                displayName = json.stringOrNull("displayName"),
                distance = json.doubleOrNull("distance"),
                distanceText = json.stringOrNull("distanceText"),
                isRoaming = json.booleanOrNull("isRoaming"),
                refreshTimestamp = json.longOrNull("refreshTimestamp"),
                fuzzedLat = json.doubleOrNull("fuzzedLat"),
                fuzzedLon = json.doubleOrNull("fuzzedLon"),
                isRightNow = json.booleanOrNull("isRightNow"),
                isFavorite = json.booleanOrNull("isFavorite"),
                isPopular = json.booleanOrNull("isPopular"),
                unreadCount = json.intOrNull("unreadCount"),
                onlineUntil = json.longOrNull("onlineUntil"),
                uiId = json.longOrNull("uiId"),
                key = json.stringOrNull("key"),
                pageIndex = json.intOrNull("pageIndex"),
                name = json.stringOrNull("name"),
                nameRaw = json.stringOrNull("nameRaw"),
                bottomText = json.stringOrNull("bottomText"),
                bottomTextRaw = json.stringOrNull("bottomTextRaw"),
                captionText = json.stringOrNull("captionText"),
                contentType = json.stringOrNull("contentType"),
                isOnline = json.booleanOrNull("isOnline"),
                isVisiting = json.booleanOrNull("isVisiting"),
                deviceId = json.stringOrNull("deviceId"),
                windowId = json.stringOrNull("windowId"),
            )
        }.getOrNull()
    }
}

private fun JSONObject.putIfNotNull(name: String, value: Any?) {
    if (value != null) put(name, value)
}

private fun JSONObject.stringOrNull(name: String): String? =
    if (has(name) && !isNull(name)) getString(name) else null

private fun JSONObject.doubleOrNull(name: String): Double? =
    if (has(name) && !isNull(name)) getDouble(name) else null

private fun JSONObject.longOrNull(name: String): Long? =
    if (has(name) && !isNull(name)) getLong(name) else null

private fun JSONObject.intOrNull(name: String): Int? =
    if (has(name) && !isNull(name)) getInt(name) else null

private fun JSONObject.booleanOrNull(name: String): Boolean? =
    if (has(name) && !isNull(name)) getBoolean(name) else null
