package dev.fatter.gpp.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GridLabProtocolTest {
    @Test
    fun requestRoundTrips() {
        val request = GridLabRequest(
            runId = "run-1",
            lat = 45.4642,
            lon = 9.1900,
            label = "center",
            firstN = 24,
            columns = 3,
            rows = 3,
            deviceId = "a",
            windowId = "window-1",
            hostStartedAtMs = 1_700_000_000_000,
        )

        val parsed = GridLabRequest.fromJson(request.toJson().toString())

        assertEquals(request, parsed)
    }

    @Test
    fun requestDefaultsWhenOptionalFieldsMissing() {
        val parsed = GridLabRequest.fromJson(
            """{"runId":"run-2","lat":1.0,"lon":2.0}"""
        )

        assertNotNull(parsed)
        assertEquals("run-2", parsed!!.runId)
        assertEquals(1.0, parsed.lat, 0.0)
        assertEquals(2.0, parsed.lon, 0.0)
        assertEquals(24, parsed.firstN)
        assertEquals(3, parsed.columns)
        assertEquals(3, parsed.rows)
        assertEquals("", parsed.deviceId)
        assertEquals("", parsed.windowId)
        assertEquals(0L, parsed.hostStartedAtMs)
    }

    @Test
    fun requestRejectsMissingCoordinates() {
        assertNull(GridLabRequest.fromJson("""{"runId":"run-3","lat":1.0}"""))
        assertNull(GridLabRequest.fromJson("not json"))
    }

    @Test
    fun eventRoundTripsAllFields() {
        val event = GridLabEvent(
            type = "cascade_grid_item",
            runId = "run-1",
            seq = 7,
            ts = 1_700_000_000_000,
            activity = "com.grindrapp.android.HomeActivityOriginal",
            forced = "45.4642,9.1900",
            profileId = "123456",
            displayName = "Test",
            distance = 512.5,
            distanceText = "513 m",
            isRoaming = false,
            refreshTimestamp = 1_700_000_000,
            fuzzedLat = 45.4642,
            fuzzedLon = 9.1900,
            isRightNow = false,
            isFavorite = true,
            isPopular = false,
            unreadCount = 2,
            onlineUntil = 1_700_000_100,
            uiId = 123456,
            key = "profile:123456",
            pageIndex = 2,
            name = "Test",
            nameRaw = "Dynamic(value=Test)",
            bottomText = "513 m",
            bottomTextRaw = "CascadeProfileBottomText(text=513 m)",
            captionText = "Online",
            contentType = "profile-item",
            isOnline = true,
            isVisiting = false,
            deviceId = "a",
            windowId = "window-1",
        )

        val parsed = GridLabEvent.fromJson(event.toJson().toString())

        assertEquals(event, parsed)
    }

    @Test
    fun eventOmitsNullFields() {
        val event = GridLabEvent(
            type = "cascade_ui_data",
            runId = "run-1",
            seq = 1,
            ts = 2,
            profileId = "42",
        )
        val json = event.toJson()

        assertTrue(json.has("profileId"))
        assertFalse(json.has("distance"))
        assertFalse(json.has("activity"))
        assertFalse(json.has("deviceId"))
        assertFalse(json.has("windowId"))
    }

    @Test
    fun eventParsesLegacyLineWithoutDeviceFields() {
        val parsed = GridLabEvent.fromJson(
            """{"type":"cascade_grid_item","runId":"run-1","seq":1,"ts":2,"uiId":42}"""
        )

        assertNotNull(parsed)
        assertEquals("run-1", parsed!!.runId)
        assertEquals(42L, parsed.uiId)
        assertNull(parsed.deviceId)
        assertNull(parsed.windowId)
    }

    @Test
    fun eventRejectsMalformedLines() {
        assertNull(GridLabEvent.fromJson("{"))
        assertNull(GridLabEvent.fromJson("""{"type":"cascade_ui_data"}"""))
        assertNull(GridLabEvent.fromJson("""{"runId":"x","seq":1,"ts":2}"""))
    }
}
