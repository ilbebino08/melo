/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** What a listener's change to the room's queue does to the host's own. Lists hold what follows the current song. */
class PlanQueueEditsTest {
    private fun list(text: String) = text.split(" ").filter(String::isNotEmpty)

    private fun apply(rows: List<String>, plan: QueuePlan, after: List<String>): List<String> {
        if (plan.clear) return emptyList()
        val now = rows.toMutableList()
        for (edit in plan.edits) when (edit) {
            is QueueEdit.Remove -> now.removeAt(edit.at)
            is QueueEdit.Move -> now.add(edit.to, now.removeAt(edit.from))
            is QueueEdit.Insert -> now.add(edit.at, after[edit.item])
        }
        return now
    }

    private fun check(before: String, rows: String, after: String, expected: String, cap: Int = 25): QueuePlan {
        val plan = planQueueEdits(list(before), list(rows), list(after), cap)
        assertEquals(list(expected), apply(list(rows), plan, list(after)))
        return plan
    }

    @Test fun removesASong() {
        assertEquals(listOf(QueueEdit.Remove(1)), check("a b c", "a b c", "a c", "a c").edits)
    }

    @Test fun movesASongInOneStepEitherWay() {
        assertEquals(1, check("a b c d", "a b c d", "b c d a", "b c d a").edits.size)
        assertEquals(1, check("a b c d", "a b c d", "d a b c", "d a b c").edits.size)
        check("a b c d", "a b c d", "d c b a", "d c b a")
    }

    @Test fun insertsAfterTheSongItFollows() {
        assertEquals(listOf(QueueEdit.Insert(1, 1)), check("a b", "a b", "a x b", "a x b").edits)
        check("a b", "a b", "x a b", "x a b")
        check("", "", "x", "x")
        // The room's list ends where its window does: the song goes there, not after everything.
        check("a b", "a b c d", "a b x", "a b x c d")
    }

    @Test fun addsAndRemovesTogether() {
        check("a b c d", "a b c d", "d x a y c", "d x a y c")
        check("a", "a", "x", "x")
    }

    @Test fun tellsTwoCopiesApart() {
        check("a b a c", "a b a c", "a b c", "a b c")
        check("a b a c", "a b a c", "b a c", "b a c")
        check("a b", "a b", "a b a", "a b a")
        check("a b a c", "a b a c", "a a b c", "a a b c")
        // The copy past the window is another song in the queue.
        check("a b", "a b c a", "b", "b c a")
    }

    @Test fun emptiesTheWholeQueue() {
        assertTrue(planQueueEdits(list("a b"), list("a file b past"), emptyList()).clear)
        // The last song of the room, removed: what only this phone plays stays.
        assertFalse(check("a", "file a", "", "file").clear)
    }

    @Test fun keepsWhatOnlyTheHostCanPlayInPlace() {
        check("a b c", "a file b c", "a c", "a file c")
        check("a b c", "a file b c", "c a b", "c file a b")
        check("a b", "file a b", "x a b", "x file a b")
    }

    @Test fun keepsSongsPastTheWindow() {
        check("a b c", "a b c d e f", "a c", "a c d e f")
        check("a b c", "a b c d e f", "b c a", "b c a d e f")
    }

    @Test fun keepsSongsAFullRoomPushedOff() {
        check("a b c", "a b c d", "x a b", "x a b c d", cap = 3)
        check("a b c", "a b c d", "x y a", "x y a b c d", cap = 3)
        // One was removed and one added: the last one was not pushed off by that.
        check("a b c", "a b c d", "x b c", "x b c d", cap = 3)
        // Nothing was added, so nothing was pushed off.
        check("a b c", "a b c d", "a b", "a b d", cap = 2)
    }

    @Test fun leavesTheQueueAloneWhenTheRoomSaysTheSame() {
        assertEquals(QueuePlan(), planQueueEdits(list("a b"), list("b file a"), list("a b")))
        assertEquals(QueuePlan(), planQueueEdits(emptyList(), list("a"), emptyList()))
    }

    @Test fun keepsWhatTheHostDidMeanwhile() {
        // It removed b: the room's list still has it.
        check("a b c", "a c", "a b", "a")
        // It added x.
        check("a b c", "x a b c", "a c", "x a c")
        // It moved c to the front, and the listener removed it.
        check("a b c", "c a b", "a b", "a b")
        // It went on to b already.
        check("a b c", "c", "a b c y", "c y")
        check("a b c", "c", "y a b c", "y c")
    }

    @Test fun anyChangeEndsInTheRoomsOrder() {
        val random = Random(7)
        val songs = ('a'..'h').map(Char::toString)
        repeat(3_000) {
            val before = List(random.nextInt(10)) { songs.random(random) }
            val after = before.toMutableList()
            repeat(1 + random.nextInt(3)) {
                when (random.nextInt(3)) {
                    0 -> if (after.isNotEmpty()) after.removeAt(random.nextInt(after.size))
                    1 -> if (after.isNotEmpty()) after.add(random.nextInt(after.size), after.removeAt(random.nextInt(after.size)))
                    else -> after.add(random.nextInt(after.size + 1), songs.random(random))
                }
            }
            val past = List(random.nextInt(4)) { "past$it" }
            val plan = planQueueEdits(before, before + past, after)
            assertEquals("$before to $after", if (plan.clear) emptyList() else after + past, apply(before + past, plan, after))
        }
    }
}

class HostRowTest {
    private fun ids(vararg names: String) = names.map { if (it == "file") "local:track:1" else "spotify:track:$it" }

    @Test fun goesToTheCopyTheListenerMeant() {
        val rows = ids("a", "b", "c", "a", "d", "a")
        assertEquals(3, hostRowOf(rows, 2, "spotify:track:a", 1))
        assertEquals(5, hostRowOf(rows, 2, "spotify:track:a", 3))
        assertEquals(0, hostRowOf(rows, 2, "spotify:track:a", -2))
    }

    @Test fun skipsRowsTheRoomDoesNotKnow() {
        assertEquals(3, hostRowOf(ids("a", "file", "file", "b"), 0, "spotify:track:b", 1))
        assertEquals(0, hostRowOf(ids("a", "file", "b"), 2, "spotify:track:a", -1))
    }

    @Test fun looksForTheSongWhenTheQueuesDiffer() {
        val rows = ids("a", "b", "c", "a")
        assertEquals(3, hostRowOf(rows, 1, "spotify:track:a", null))
        assertEquals(0, hostRowOf(rows, 1, "spotify:track:a", -5))
        assertEquals(0, hostRowOf(rows, 3, "spotify:track:a", null))
        assertNull(hostRowOf(rows, 1, "spotify:track:z", 1))
        assertNull(hostRowOf(emptyList(), 0, "spotify:track:z", 1))
    }
}

class RoomQueueRowsTest {
    private val queue = RoomQueue(seq = 2, index = 2, items = listOf("p", "a", "b", "a", "c", "a").map { RoomTrack(it) })
    private val playback = RoomPlayback(track = RoomTrack("b"), queueSeq = 2, queueIndex = 2)

    @Test fun readsTheListenersRowsFromTheSongPlaying() {
        assertEquals(3, roomRowOf(queue, playback, "b", 1, "a"))
        assertEquals(5, roomRowOf(queue, playback, "b", 3, "a"))
        assertEquals(1, roomRowOf(queue, playback, "b", -1, "a"))
        assertEquals(2, roomRowOf(queue, playback, "b", 0, "b"))
    }

    @Test fun takesTheNearestCopyWhenTheRowMoved() {
        assertEquals(5, roomRowOf(queue, playback, "b", 4, "a"))
        assertEquals(-1, roomRowOf(queue, playback, "b", 1, "p"))
        assertEquals(-1, roomRowOf(queue, playback, "b", 1, "z"))
    }

    @Test fun givesWhatIsStillToCome() {
        assertEquals(listOf("a", "c", "a"), upcomingOf(queue, playback).map(RoomTrack::videoId))
        // Between a new queue and its state, the queue's own place counts.
        assertEquals(listOf("a", "c", "a"), upcomingOf(queue, playback.copy(queueSeq = 1, queueIndex = 0)).map(RoomTrack::videoId))
    }

    @Test fun leavesOutPlayedSongsFirstWhenTooLong() {
        val items = queue.items
        val size = { _: RoomTrack -> 10 }
        assertEquals(items to 2, fitRoomQueue(items, 2, 60, size))
        assertEquals(items.drop(1) to 1, fitRoomQueue(items, 2, 55, size))
        assertEquals(items.subList(2, 5) to 0, fitRoomQueue(items, 2, 30, size))
        // The current song is always sent.
        assertEquals(items.subList(2, 3) to 0, fitRoomQueue(items, 2, 1, size))
    }
}

class RoomStateTest {
    private val host = RoomMember("h", isHost = true, connected = true)
    private val guest = RoomMember("g", connected = true)

    @Test fun aHostKeepsCloseOnlyWhileSomeoneElseListens() {
        val room = Together.State(code = "ABC123", you = host, members = listOf(host, guest))
        assertTrue(room.syncMatters)
        assertFalse(room.copy(members = listOf(host)).syncMatters)
        assertFalse(room.copy(members = listOf(host, guest.copy(listening = false))).syncMatters)
        assertFalse(room.copy(members = listOf(host, guest.copy(connected = false))).syncMatters)
    }

    @Test fun aListenerKeepsCloseOnlyWhenHeard() {
        val room = Together.State(code = "ABC123", you = guest, members = listOf(host, guest))
        assertTrue(room.syncMatters)
        assertFalse(room.copy(listenHere = false).syncMatters)
    }

    @Test fun fullControlIncludesAddingSongs() {
        val room = Together.State(code = "ABC123", you = guest, guestsCanQueue = false)
        assertFalse(room.canQueue)
        assertTrue(room.copy(hostOnlyControl = false).canQueue)
        assertTrue(room.copy(hostOnlyControl = false).canControl)
        assertFalse(room.copy(you = host, hostOnlyControl = false).canControl)
    }
}
