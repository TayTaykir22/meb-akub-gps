package tr.akub.field

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TransportTest {
    private fun inbound(payload:ByteArray):ByteArray {
        val raw=toRadio(payload)
        require(raw[1]>=0 && raw.size<125)
        return byteArrayOf(18,(raw[1]+5).toByte(),13,1,2,3,4)+raw.drop(2).toByteArray()
    }
    @Test fun lockedSosWire() {
        val op=Operation("0123456789ab","AKUB-1111",false,Long.MAX_VALUE,memberUid="receiver")
        val peer=meshPeers("!04030201:"+sha("u").take(8))
        val t=1700000000000L
        for((fix,quality) in listOf(null to "NO_FIX",Pos(41.0,26.0,null,t-3000) to "FRESH",
            Pos(41.0,26.0,null,t-60000) to "STALE")) {
            val p=emergency(Profile("Ali","Arama","Hazır",40),"abcdef0123456789",fix,t)
            val data=compact(op.copy(memberUid="u"),Entry(op.room,"sos_1","self","sos",com.google.gson.Gson().toJson(p),t))!!
            val packet=fromRadio(inbound(data),op,peer)!!.let(::decode)!!.packet
            assertEquals(quality,packet.quality)
            assertEquals(p.ageSec,packet.ageSec)
            assertEquals(fix,packet.attached)
            var warned=false
            assertNull(fromRadio(inbound(data),op,peer,2){warned=true})
            assertTrue(warned)
            val raw=toRadio(data,2)
            val rx=byteArrayOf(18,(raw[1]+5).toByte(),13,1,2,3,4)+raw.drop(2).toByteArray()
            assertNotNull(fromRadio(rx,op,peer,2))
        }
    }
    @Test fun channelRolesAndBackpressure() {
        assertEquals(0 to true,radioChannel(byteArrayOf(82,2,24,1)))
        assertEquals(2 to false,radioChannel(byteArrayOf(82,2,8,2)))
        assertTrue(radioBackpressure(byteArrayOf(90,0)))
        assertFalse(radioBackpressure(byteArrayOf(90,2,16,3)))
    }
    @Test fun commandExpiryAndBackoff() {
        assertFalse(trustedSince(0,1))
        assertFalse(trustedSince(100,99))
        assertTrue(trustedSince(100,101))
        assertFalse(trustedSince(100,100+TRUST_MS))
        assertEquals(listOf(60000L,120000L,240000L,300000L), (0..3).map(::retrySosMs))
    }
    @Test fun meshSosAndSec() {
        val op=Operation("0123456789ab","AKUB-1111",false,Long.MAX_VALUE)
        val id="abcdef0123456789"
        val peer="!04030201:89abcdef"
        assertEquals("A1|SOS|0123456789ab|89abcdef|1700000000|Ali|Arama|41000000|26000000|Acil|abcdef0123456789|24D9",radioFrame("SOS",op.room,"89abcdef",1700000000,
            listOf("Ali","Arama","41000000","26000000","Acil",id))!!.decodeToString())
        assertEquals("A1|SACK|0123456789ab|89abcdef|1700000000|abcdef0123456789|ACKED_BY_CMD|22E4",radioFrame("SACK",op.room,"89abcdef",1700000000,
            listOf(id,"ACKED_BY_CMD"))!!.decodeToString())
        fun read(kind:String,parts:List<String>,allowed:String=peer):DisplayEntry? {
            val payload=radioFrame(kind,op.room,"89abcdef",System.currentTimeMillis()/1000,parts)!!
            return fromRadio(inbound(payload),op,meshPeers(allowed))?.let(::decode)
        }
        val sec=read("SEC",listOf("B-2","3","B","41000000","26000000","ACTIVE"))!!
        assertEquals("sec",sec.row.kind)
        assertNull(sec.packet.message)
        assertEquals("B-2",sec.packet.sec!!.code)
        assertTrue(blocked(sec.row,"me",listOf(Tombstone(op.room,"sector","B",1))))
        val parts=listOf("Ali","Arama","41000000","26000000","Acil",id)
        assertNull(read("SOS",parts,"!04030202:89abcdef"))
        assertEquals(id,read("SOS",parts)!!.packet.sosId)
        assertNull(read("SACK",listOf(id,"CLOSED")))
        val old=radioFrame("SACK",op.room,"89abcdef",1,listOf(id,"CLOSED"))!!
        assertNull(fromRadio(inbound(old),op,meshPeers(peer+":cmd")))
        assertEquals(SosPhase.DELIVERED_TO_CMD,read("SACK",listOf(id,"DELIVERED_TO_CMD"),peer+":cmd")!!.packet.phase)
        val phases=listOf("CLOSED","ACKED_BY_CMD").map { read("SACK",listOf(id,it),peer+":cmd")!! }
        assertEquals(SosPhase.CLOSED,sosPhase(phases,true))
        assertEquals(SosPhase.QUEUED,sosPhase(emptyList(),false))
        assertEquals(SosPhase.RADIO_SENT,sosPhase(emptyList(),true))
    }
    @Test
    fun incompleteAssessmentCannotBecomeZeroCounts() {
        val site = Worksite("parent","A-1",Pos(41.0,26.0),"Ekip",Triage.A,2,0,1,null,5,SiteState.ACTIVE)
        val body = com.google.gson.Gson().toJsonTree(Packet(Profile("Ali","Arama","Hazır",88),site=site)).asJsonObject
        fun row() = Entry("r","site_"+site.id,"self","site",body.toString(),100)
        assertEquals(site,decode(row())?.packet?.site)
        val fields = body.getAsJsonObject("site")
        fields.addProperty("trapped",0)
        assertEquals(0,decode(row())?.packet?.site?.trapped)
        for (k in listOf("living","deceased","hazardsMask")) {
            val before=fields.remove(k)
            assertNull(decode(row()))
            fields.add(k,before)
        }
    }

    @Test
    fun offlineAuthorization() {
        val code = "AKUB-1234"
        val h = roomKey(code)
        val saved = Operation(h, code, false, 200, true, OperationMode.DRILL, "pc", "u")
        fun open(op: Operation?, qr: Boolean = false, uid: String? = "u", marks: List<Tombstone> = emptyList()) =
            offlineRoom(code, op, uid, qr, marks, 100, "local:test")
        assertEquals(saved, open(saved))
        assertTrue(runCatching { open(null) }.isFailure)
        val temporary = open(null, true, null)
        assertTrue(temporary.active(h, "local:test", 101))
        assertNull(temporary.mode)
        assertFalse(temporary.creator)
        assertTrue(runCatching { open(saved, true, "other") }.isFailure)
        assertTrue(runCatching { open(saved.copy(expires=99), true) }.isFailure)
        assertTrue(runCatching { open(saved.copy(mode=OperationMode.REAL, expires=0), true) }.isFailure)
        for (m in listOf(Tombstone(h,"member","u",1),Tombstone(h,"room",h,1))) {
            assertTrue(runCatching { open(null,true,"u",listOf(m)) }.isFailure)
        }
    }

    @Test
    fun retryIsolationAndPriority() {
        assertEquals(1100L, retryAt(1, true, 100))
        assertEquals(-1L, retryAt(3, true, 100))
        assertEquals(60100L, retryAt(12, false, 100))
        fun chat(text: String) = Entry("h","chat_1","self","chat",
            com.google.gson.Gson().toJson(Packet(Profile("Ali","Arama","Hazır",50),message=text)), 1)
        assertTrue(queuePriority(chat("SOS • destek")) > queuePriority(chat("Rapor")))
        val failures = mutableListOf<String>()
        runBlocking {
            assertEquals(Pathway.OFF, routeSync(Transport.FIREBASE_ONLY,{ throw java.io.IOException("secret") },{true}) { failures.add(it) })
        }
        assertTrue("IOException" in failures.single() && "secret" !in failures.single())
    }

    @Test
    fun priorityAndRecovery() = runBlocking {
        var forbidden=0
        assertEquals(Pathway.CLOUD,routeSync(Transport.FIREBASE_ONLY,{true},{forbidden++;true}))
        assertEquals(Pathway.MESH,routeSync(Transport.LORA_MESH_ONLY,{forbidden++;true},{true}))
        assertEquals(Pathway.OFF,routeSync(Transport.LORA_MESH_ONLY,{forbidden++;true},{false}))
        assertEquals(Pathway.OFF,routeSync(Transport.FIREBASE_ONLY,{false},{forbidden++;true}))
        assertEquals(0,forbidden)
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
        val frame = inbound(bytes)
        val peers = meshPeers("!04030201:89abcdef")
        assertNull(fromRadio(frame,Operation("0123456789ab","AKUB-1111",false,Long.MAX_VALUE)))
        assertEquals(18, frame[0].toInt())
        assertNull(fromRadio(frame,Operation("1123456789ab","AKUB-1111",false,Long.MAX_VALUE),peers))
        val op = Operation("0123456789ab", "AKUB-1111", false, Long.MAX_VALUE)
        assertEquals("Dönüş", decode(fromRadio(frame, op,peers)!!)!!.packet.message)
        frame[17] = (frame[17].toInt() xor 1).toByte()
        assertNull(fromRadio(frame, op,peers))
        assertNull(
            radioFrame("MSG", "0123456789ab", "89abcdef", 1700000000L, listOf("Ş".repeat(100)))
        )
    }
}
