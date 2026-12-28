package tr.akub.field

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TransportTest {
    @Test
    fun priorityAndRecovery() = runBlocking {
        assertEquals(Pathway.CLOUD, routeSync({ true }, { error("Unexpected fallback") }))
        assertEquals(Pathway.MESH, routeSync({ throw java.io.IOException() }, { true }))
        assertEquals(Pathway.OFF, routeSync({ false }, { false }))
    }

    @Test
    fun stableReplayKeyAndBarrier() {
        val h = roomKey("AKUB-1111")
        val row = Entry(h, "live", "self", "live", "{}", 100)
        val marker = Tombstone(h, "member", sha("owner").take(8), 101)
        assertTrue(blocked(row, "owner", listOf(marker)))
        assertFalse(blocked(row.copy(room = "another"), "owner", listOf(marker)))
        assertTrue(blocked(row, "owner", listOf(Tombstone(h, "entry", "owner_live", 101))))
        assertEquals(eventKey(h, "x", 1), eventKey(h, "x", 1))
        assertNotEquals(eventKey(h, "x", 1), eventKey(h, "x", 2))
    }

    @Test
    fun desktopMeshVector() {
        val bytes = radioFrame("MSG", "0123456789ab", "89abcdef", 1700000000L, listOf("Dönüş"))!!
        assertEquals(
            "A1|MSG|0123456789ab|89abcdef|1700000000|Dönüş|9BB3",
            String(bytes, Charsets.UTF_8),
        )
        val frame = toRadio(bytes)
        assertEquals(10, frame[0].toInt())
        frame[0] = 18
        val op = Operation("0123456789ab", "AKUB-1111", false, Long.MAX_VALUE)
        assertEquals("Dönüş", decode(fromRadio(frame, op)!!)!!.packet.message)
        frame[17] = (frame[17].toInt() xor 1).toByte()
        assertNull(fromRadio(frame, op))
        assertNull(
            radioFrame("MSG", "0123456789ab", "89abcdef", 1700000000L, listOf("Ş".repeat(100)))
        )
    }
}
