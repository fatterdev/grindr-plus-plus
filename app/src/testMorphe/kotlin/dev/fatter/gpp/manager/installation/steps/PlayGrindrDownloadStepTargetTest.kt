package dev.fatter.gpp.manager.installation.steps

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pure target-selection contract for the Play delivery override (lab 187695 probe).
 * The explicit request must never leak into the default product path.
 */
class PlayGrindrDownloadStepTargetTest {

    @Test
    fun explicitRequestWinsOverPackAndTip() {
        assertEquals(
            187695L,
            PlayGrindrDownloadStep.deliveryTargetVersionCode(
                requested = 187695L,
                packPreferred = 194910L,
                tip = 194910L,
            ),
        )
    }

    @Test
    fun packPreferredIsUsedWithoutExplicitRequest() {
        assertEquals(
            194910L,
            PlayGrindrDownloadStep.deliveryTargetVersionCode(
                requested = 0L,
                packPreferred = 194910L,
                tip = 194910L,
            ),
        )
    }

    @Test
    fun tipIsUsedWhenNoPackAndNoRequest() {
        assertEquals(
            194910L,
            PlayGrindrDownloadStep.deliveryTargetVersionCode(
                requested = 0L,
                packPreferred = 0L,
                tip = 194910L,
            ),
        )
    }

    @Test
    fun zeroMeansNoValidTarget() {
        assertEquals(
            0L,
            PlayGrindrDownloadStep.deliveryTargetVersionCode(
                requested = 0L,
                packPreferred = 0L,
                tip = 0L,
            ),
        )
    }
}
