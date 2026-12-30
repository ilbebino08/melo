/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.components

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** When a change of track mixes the next cover in and when it changes over whole; the loading is a double. */
@OptIn(ExperimentalCoroutinesApi::class)
class CoverMixWaitTest {
    @Test fun aCoverInMemoryMixesAtOnce() = runTest {
        var asked: String? = null
        assertTrue(awaitCoverMix("old", "new") { asked = it; true })
        assertEquals("new", asked)
        assertEquals(0L, currentTime)
    }

    @Test fun theMixWaitsForTheCover() = runTest {
        assertTrue(awaitCoverMix("old", "new") { delay(COVER_MIX_WAIT_MS - 1); true })
        assertEquals(COVER_MIX_WAIT_MS - 1, currentTime)
    }

    @Test fun aSlowCoverChangesOverWholeAndItsLoadingStops() = runTest {
        var stopped = false
        assertFalse(awaitCoverMix("old", "new") { try { awaitCancellation() } finally { stopped = true } })
        assertEquals(COVER_MIX_WAIT_MS, currentTime)
        assertTrue(stopped)
    }

    @Test fun aFailedCoverChangesOverWholeWithoutWaitingLonger() = runTest {
        assertFalse(awaitCoverMix("old", "new") { delay(200); false })
        assertFalse(awaitCoverMix("old", "new") { throw IOException("no network") })
        assertEquals(200L, currentTime)
    }

    @Test fun aSongWithNoCoverChangesOverWholeWithNothingLoaded() = runTest {
        var asked = 0
        for ((outgoing, incoming) in listOf<Pair<String?, String?>>("old" to null, "old" to " ", null to "new", "" to "new")) {
            assertFalse(awaitCoverMix(outgoing, incoming) { asked++; true })
        }
        assertEquals(0, asked)
        assertEquals(0L, currentTime)
    }

    @Test fun aSkipDuringTheWaitCancelsItInsteadOfChangingOver() = runTest {
        var answered = false
        var stopped = false
        val job = launch {
            awaitCoverMix("old", "new") { try { awaitCancellation() } finally { stopped = true } }
            answered = true
        }
        runCurrent()
        job.cancelAndJoin()
        assertTrue(stopped)
        assertFalse(answered)
        assertEquals(0L, currentTime)
    }
}
