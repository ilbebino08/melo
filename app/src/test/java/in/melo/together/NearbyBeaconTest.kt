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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyBeaconTest {
    private val server = "https://together.example.com"

    @Test fun carriesTheRoomsCode() {
        assertEquals("ABC123", NearbyBeacon.roomCode(NearbyBeacon.room("ABC123", server), server))
        assertEquals("ABC123", NearbyBeacon.roomCode(NearbyBeacon.room("ABC123", "$server/"), server))
    }

    /** A legacy advertisement holds 31 bytes, and the service's id with its header takes 18. */
    @Test fun fitsALegacyAdvertisement() = assertTrue(NearbyBeacon.room("ABC123", server)!!.size <= 31 - 18)

    @Test fun leavesOutRoomsOnAnotherServer() =
        assertNull(NearbyBeacon.roomCode(NearbyBeacon.room("ABC123", server), "https://other.example.com"))

    @Test fun refusesWhatIsNotARoom() {
        val good = NearbyBeacon.room("ABC123", server)!!
        assertNull(NearbyBeacon.roomCode(null, server))
        assertNull(NearbyBeacon.roomCode(ByteArray(0), server))
        assertNull(NearbyBeacon.roomCode(good.dropLast(1).toByteArray(), server))
        assertNull(NearbyBeacon.roomCode(good + 0, server))
        assertNull(NearbyBeacon.roomCode(good.clone().also { it[0] = 9 }, server))
        assertNull(NearbyBeacon.roomCode(good.clone().also { it[5] = '/'.code.toByte() }, server))
        assertNull(NearbyBeacon.room("../ABC", server))
    }

    @Test fun tellsAPersonFromARoom() {
        val person = NearbyBeacon.person(server)
        assertTrue(NearbyBeacon.isPerson(person, server))
        assertNull(NearbyBeacon.roomCode(person, server))
        assertTrue(!NearbyBeacon.isPerson(NearbyBeacon.room("ABC123", server), server))
        assertTrue(!NearbyBeacon.isPerson(person, "https://other.example.com"))
        assertTrue(!NearbyBeacon.isPerson(null, server))
    }
}

class NearbyCardTest {
    @Test fun readsBackWhatItSays() {
        val card = NearbyCard("Ada", "Song", "Band", "ABC123")
        assertEquals(card, NearbyCard.decode(card.encode()))
        assertNull(NearbyCard.decode(NearbyCard("Ada").encode())!!.code)
        assertEquals("", NearbyCard.decode(NearbyCard("Ada", code = "").encode())!!.code)
    }

    /** An attribute holds 512 bytes; the answer has to survive whatever the song is called. */
    @Test fun alwaysFitsAnAttribute() {
        val long = NearbyCard("\u0001".repeat(80), "\"".repeat(200), "\uD83C\uDFB5".repeat(100), "ABC123")
        assertTrue(long.encode().size <= NearbyCard.MAX_BYTES)
        assertEquals("ABC123", NearbyCard.decode(long.encode())!!.code)
    }

    @Test fun distrustsAStrangersCard() {
        assertNull(NearbyCard.decode(null))
        assertNull(NearbyCard.decode("nonsense".toByteArray()))
        assertNull(NearbyCard.decode(ByteArray(600) { 'a'.code.toByte() }))
        assertEquals("", NearbyCard.decode("""{"name":"Ada","code":"https://evil.example/invite/ABC123"}""".toByteArray())!!.code)
        assertEquals("Ada", NearbyCard.decode("{\"name\":\"Ada\\n\"}".toByteArray())!!.name)
    }
}

class NearbyLetInTest {
    @Test fun letsInWithoutAskingOnlyAsChosen() {
        assertEquals(listOf(false, false), listOf(false, true).map(NearbyLetIn.ASK::withoutAsking))
        assertEquals(listOf(false, true), listOf(false, true).map(NearbyLetIn.IN_CAR::withoutAsking))
        assertEquals(listOf(true, true), listOf(false, true).map(NearbyLetIn.ALWAYS::withoutAsking))
    }
}

class TogetherTrimTest {
    @Test fun closesASmallGapWithoutASeek() {
        assertEquals(null, TogetherSync.trimFor(-7))
        val (slower, ahead) = TogetherSync.trimFor(100)!!
        assertEquals(0.98f, slower)
        assertEquals(5_000.0, ahead.toDouble(), 2.0)
        assertEquals(1.02f, TogetherSync.trimFor(-100)!!.first)
    }
}
