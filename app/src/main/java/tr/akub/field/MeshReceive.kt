package tr.akub.field

import com.google.gson.Gson

// Read only the fields used by FromRadio.packet.decoded. Reject malformed lengths.
private fun protobuf(bytes: ByteArray, tag: Int): ByteArray? {
    var i = 0
    fun number(): Int {
        var n = 0
        for (s in 0..63 step 7) {
            val b = bytes[i++].toInt() and 255
            if (s < 32) n = n or ((b and 127) shl s)
            if (b < 128) return n
        }
        error("Geçersiz paket")
    }
    while (i < bytes.size) {
        val field = number()
        when (field and 7) {
            0 -> {
                val n = number()
                if (field == tag) return n.toString().toByteArray()
            }
            1 -> i += 8
            2 -> {
                val length = number()
                require(length in 0..bytes.size - i)
                if (field == tag) return bytes.copyOfRange(i, i + length)
                i += length
            }
            5 -> {
                if (field == tag) return bytes.copyOfRange(i,i+4)
                i += 4
            }
            else -> return null
        }
    }
    return null
}

// FromRadio.channel (10), Channel.index (1) and role (3). Omitted scalars are zero.
internal fun radioChannel(bytes:ByteArray):Pair<Int,Boolean>? = runCatching {
    val c=protobuf(bytes,82) ?: return null
    val index=protobuf(c,8)?.decodeToString()?.toInt() ?: 0
    require(index in 0..7)
    index to (protobuf(c,24)?.decodeToString()?.toInt() in 1..2)
}.getOrNull()

internal fun localNode(bytes:ByteArray):Int? = runCatching {
    protobuf(bytes,26)?.let { protobuf(it,8)?.decodeToString()?.toInt() }
}.getOrNull()

internal fun radioBackpressure(bytes:ByteArray, own:Int?=null):Boolean = runCatching {
    // Local QueueStatus.free, or our own NodeInfo airtime metrics.
    protobuf(bytes,90)?.let { return (protobuf(it,16)?.decodeToString()?.toInt() ?: 0)==0 }
    val info=protobuf(bytes,34) ?: return false
    if (own==null || protobuf(info,8)?.decodeToString()?.toInt()!=own) return false
    val metrics=protobuf(info,50) ?: return false
    fun value(tag:Int)=protobuf(metrics,tag)?.let {
        java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).float
    } ?: 0f
    value(29)>50f || value(37)>5f
}.getOrDefault(false)

internal fun meshPeers(value:String): Map<String,String> {
    if (value.isBlank()) return emptyMap()
    val peers = mutableMapOf<String,String>()
    for (item in value.split(',')) {
        val pair=item.trim().split(':',limit=2)
        require(pair.size==2 && pair[0].matches(Regex("![a-f0-9]{8}")) &&
            pair[1].matches(Regex("[a-f0-9]{8}(:cmd)?")) && pair[0]!="!00000000")
        require(peers.put(pair[0],pair[1])==null)
    }
    return peers
}

internal fun fromRadio(bytes: ByteArray, op: Operation, peers:Map<String,String> = emptyMap(),
    channel:Int=0, mismatch:(String)->Unit={}): Entry? =
    runCatching {
            val mesh = protobuf(bytes, 18) ?: return null
            val actual=protobuf(mesh,24)?.decodeToString()?.toInt() ?: 0
            if (actual!=channel) {
                mismatch("LoRa kanalı uyuşmuyor • Beklenen $channel, alınan $actual")
                return null
            }
            val node = "!" + (protobuf(mesh,13) ?: return null).reversed().joinToString("") { "%02x".format(it) }
            val peer = peers[node] ?: return null
            val data = protobuf(mesh, 34) ?: return null
            if (protobuf(data, 8)?.decodeToString() !in listOf("1", "256")) return null
            val payload = protobuf(data, 18) ?: return null
            require(payload.size <= 120)
            val wire = payload.decodeToString(throwOnInvalidSequence = true)
            val s = wire.split('|')
            require(
                s.first() == "A1" &&
                    s[2] == op.room.take(12) &&
                    s.last() == crc16(wire.substringBeforeLast('|').toByteArray())
            )
            val who = s[3]
            require(peer.substringBefore(':') == who && s.all { it.isNotBlank() && !it.any(Char::isISOControl) })
            require(who.matches(Regex("[a-f0-9]{8}")) && who != sha(op.memberUid.orEmpty()).take(8))
            val t = s[4].toUInt().toLong() * 1000
            require(t in 1..System.currentTimeMillis() + 300000)
            fun pos(i: Int) =
                Pos(s[i].toDouble() / 1e6, s[i + 1].toDouble() / 1e6, null, t).also {
                    require(it.validPosition())
                }
            val owner = "mesh" + who
            val profile = Profile("LoRa " + who, "Arama", "Hazır", -1)
            val packet =
                when (s[1]) {
                    "MSG" -> {
                        require(s.size == 7)
                        Packet(profile, message = s[5])
                    }
                    "SOS" -> {
                        require(s.size in 11..13)
                        val q=if(s.size==13) s[11] else null
                        val age=q?.takeUnless { it=="N" }?.drop(1)?.toLong()
                        require(age==null || age in 0..t/1000)
                        val quality=when(q?.first()) {
                            null -> null
                            'F' -> "FRESH"
                            'S' -> "STALE"
                            'N' -> { require(q=="N" && s[7]=="-" && s[8]=="-"); "NO_FIX" }
                            else -> error("GPS türü")
                        }
                        Packet(profile.copy(name=s[5]),message=s[9],
                            sosId=if(s.size>=12) s[10] else sha(wire).take(16),
                            attached=if(q=="N") null else pos(7).copy(time=t-(age?:0)*1000),
                            quality=quality,ageSec=age)
                    }
                    "SACK" -> {
                        require(s.size==8 && peer.endsWith(":cmd"))
                        require(System.currentTimeMillis()-t in -300000L..TRUST_MS)
                        Packet(profile,sosId=s[5],phase=SosPhase.valueOf(s[6]))
                    }
                    "SEC" -> {
                        require(s.size == 12)
                        Packet(
                            profile,
                            sec = SecPatch(s[5],s[6].toInt(),Triage.valueOf(s[7]),SiteState.valueOf(s[10]),pos(8)),
                        )
                    }
                    "LOC" -> {
                        require(s.size == 14 && s[11] == op.mode?.name?.take(1))
                        val b = s[10].toIntOrNull() ?: -1
                        Packet(
                            Profile(s[5], s[6], s[12], b),
                            location =
                                Broadcast(pos(7).copy(h = s[9].toDoubleOrNull()), null, null, b),
                        )
                    }
                    else -> return null
                }
            val kind = when(s[1]) {
                "LOC" -> "live"
                "SEC" -> "sec"
                "SOS" -> "sos"
                "SACK" -> "sos_state"
                else -> "chat"
            }
            val key = when(kind) {
                "live" -> "live"
                "sec" -> "sec_" + packet.sec!!.code
                "sos" -> "sos_" + packet.sosId
                else -> kind + "_" + sha(wire)
            }
            Entry(op.room, owner + "_" + key, owner, kind, Gson().toJson(packet), t).also {
                require(decode(it) != null)
            }
        }
        .getOrNull()
