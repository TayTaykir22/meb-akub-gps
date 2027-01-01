@file:Suppress("DEPRECATION")

package tr.akub.field

import android.annotation.SuppressLint
import android.bluetooth.*
import android.os.SystemClock
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sign
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal fun crc16(bytes: ByteArray): String {
    var crc = 65535
    for (b in bytes) {
        crc = crc xor ((b.toInt() and 255) shl 8)
        repeat(8) { crc = ((crc shl 1) xor if (crc and 32768 != 0) 0x1021 else 0) and 65535 }
    }
    return "%04X".format(crc)
}

internal fun radioFrame(
    kind: String,
    room: String,
    sender: String,
    seconds: Long,
    parts: List<String>,
): ByteArray? {
    if (parts.any { it.isBlank() || '|' in it || it.any(Char::isISOControl) }) return null
    val s = "A1|$kind|${room.take(12)}|$sender|$seconds|" + parts.joinToString("|")
    return (s + "|" + crc16(s.toByteArray())).toByteArray().takeIf { it.size <= 120 }
}

internal fun compact(op: Operation, row: Entry): ByteArray? {
    val p = decode(row)?.packet ?: return null
    val who = sha(op.memberUid ?: return null).take(8)
    fun coord(n: Double) = (n.sign * floor(abs(n) * 1e6 + 0.5)).toLong().toString()
    val site = p.site
    val gps = p.location
    val person = p.profile
    val (kind, parts) =
        when {
            row.kind == "sos" -> {
                val point = p.attached
                val quality=when(p.quality) {
                    "NO_FIX" -> listOf("N")
                    "STALE" -> listOf("S"+p.ageSec)
                    "FRESH" -> listOf("F"+p.ageSec)
                    else -> emptyList()
                }
                val parts = listOf(person.name,person.role,point?.let {coord(it.lat)} ?: "-",
                    point?.let {coord(it.lon)} ?: "-","Acil",p.sosId!!)+quality
                return radioFrame("SOS",op.room,who,row.time/1000,parts)
                    ?: radioFrame("SOS",op.room,who,row.time/1000,listOf(who,"SAR")+parts.drop(2))
            }
            site != null ->
                "SEC" to
                    listOf(
                        site.code,
                        site.asr.toString(),
                        site.triage.name,
                        coord(site.point.lat),
                        coord(site.point.lon),
                        site.state.name,
                    )
            gps != null && op.mode != null ->
                "LOC" to
                    listOf(
                        person.name,
                        person.role,
                        coord(gps.point.lat),
                        coord(gps.point.lon),
                        gps.point.h?.toInt()?.toString() ?: "-",
                        gps.battery.takeIf { it >= 0 }?.toString() ?: "-",
                        if (op.mode == OperationMode.DRILL) "D" else "R",
                        person.status,
                    )
            p.message != null -> "MSG" to listOf(p.message)
            else -> return null
        }
    return radioFrame(kind, op.room, who, row.time / 1000, parts)
}

private fun varint(value: Int): ByteArray {
    var n = value
    val bytes = java.io.ByteArrayOutputStream()
    while (n >= 128) {
        bytes.write((n and 127) or 128)
        n = n ushr 7
    }
    bytes.write(n)
    return bytes.toByteArray()
}

private fun field(tag: Int, data: ByteArray) = byteArrayOf(tag.toByte()) + varint(data.size) + data

internal fun toRadio(payload: ByteArray, channel:Int=0, packetId:ByteArray?=null): ByteArray {
    require(channel in 0..7)
    val channelField=if(channel==0) byteArrayOf() else byteArrayOf(24,channel.toByte())
    val data = byteArrayOf(8) + varint(256) + field(18, payload)
    val id = packetId ?: digest(String(payload, Charsets.UTF_8)).copyOf(4)
    return field(10, byteArrayOf(21, -1, -1, -1, -1) + channelField + field(34, data) + byteArrayOf(53) + id)
}

@SuppressLint("MissingPermission")
class MeshBridge(private val app: FieldApp) {
    private val adapter
        get() = if(app.sync.meshOnly) app.getSystemService(BluetoothManager::class.java)?.adapter else null

    private val sent = mutableMapOf<String, Long>()
    @Volatile private var link: BluetoothGatt? = null
    private var last = 0L

    fun paired() =
        runCatching {
                adapter?.bondedDevices.orEmpty().map { it.address to (it.name ?: "Meshtastic") }
            }
            .getOrDefault(emptyList())

    fun select(address: String) {
        close()
        app.prefs.edit().putString("meshDevice", address).apply()
    }

    fun close() {
        val old = link
        link = null
        runCatching { old?.close() }
    }

    private val service = UUID.fromString("6ba1b218-15a8-461f-9fa8-5dcae273eafd")
    private val from = UUID.fromString("2c55e69e-4993-11ed-b878-0242ac120002")
    @Volatile private var received = byteArrayOf()
    private val to = UUID.fromString("f75c76d2-129e-4dad-a1dd-7866124401e7")
    @Volatile private var ready = false
    val connected get() = ready && link != null
    private var mtu = 23
    private val channels = mutableMapOf<Int,Boolean>()
    private var busyUntil = 0L
    private var ownNode:Int?=null
    private var events = Channel<Int>(8)

    private suspend fun connect(address: String): BluetoothGatt {
        link
            ?.takeIf { ready }
            ?.let {
                return it
            }
        close()
        ready = false
        channels.clear()
        ownNode=null
        val chan = Channel<Int>(8)
        events = chan
        val callback =
            object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                    if (status == 0 && state == BluetoothProfile.STATE_CONNECTED) chan.trySend(1)
                    else {
                        if (link === g) {
                            link = null
                            ready = false
                        }
                        g.close()
                        chan.close()
                    }
                }

                override fun onMtuChanged(g: BluetoothGatt, n: Int, status: Int) {
                    mtu = n
                    chan.trySend(if (status == 0) 2 else -1)
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    chan.trySend(if (status == 0) 3 else -1)
                }

                override fun onCharacteristicRead(
                    g: BluetoothGatt,
                    ch: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    received = ch.value?.clone() ?: byteArrayOf()
                    chan.trySend(if (status == 0) 5 else -1)
                }

                override fun onCharacteristicWrite(
                    g: BluetoothGatt,
                    ch: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    chan.trySend(if (status == 0) 4 else -1)
                }
            }
        val device = requireNotNull(adapter?.bondedDevices?.find { it.address == address })
        val g =
            requireNotNull(device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE))
        link = g
        check(chan.receive() == 1 && g.requestMtu(247) && chan.receive() == 2)
        check(
            g.discoverServices() &&
                chan.receive() == 3 &&
                g.getService(service)?.getCharacteristic(to) != null
        )
        val tx = g.getService(service).getCharacteristic(to)
        tx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        tx.value = byteArrayOf(24, 1)
        check(g.writeCharacteristic(tx) && chan.receive() == 4)
        ready = true
        return g
    }

    suspend fun forward(
        op: Operation,
        rows: List<Entry>,
        sharing: Boolean,
        onSent: suspend (Entry) -> Unit,
        incoming: suspend (List<Entry>) -> Unit,
    ): Boolean {
        if(!app.sync.meshOnly) return false
        val channel=app.sync.channel(op.room)
        val address = app.prefs.getString("meshDevice", "").orEmpty()
        if (address.isEmpty()) return false
        return try {
            withTimeout(9000) {
                val g = connect(address)
                val read = g.getService(service).getCharacteristic(from)
                val grant=app.prefs.getLong("cmd."+op.room,0)
                val trusted=trustedSince(grant,System.currentTimeMillis())
                val peers=meshPeers(app.prefs.getString("peers."+op.room,"").orEmpty()).mapValues {
                    if(trusted) it.value else it.value.removeSuffix(":cmd")
                }
                val frames = mutableListOf<Entry>()
                for (i in 1..12) {
                    check(g.readCharacteristic(read) && events.receive() == 5)
                    if (received.isEmpty()) break
                    radioChannel(received)?.let { (index,enabled) -> channels[index]=enabled }
                    localNode(received)?.let { ownNode=it }
                    if (radioBackpressure(received,ownNode)) busyUntil=SystemClock.elapsedRealtime()+30000
                    fromRadio(received,op,peers,channel,app.sync::report)?.let { frames.add(it) }
                }
                if (app.sync.room.value!=op.room || channel!=app.sync.channel(op.room) || g!==link) return@withTimeout false
                if (!trustedSince(grant,System.currentTimeMillis()) || grant!=app.prefs.getLong("cmd."+op.room,0))
                    frames.removeAll { it.kind=="sos_state" }
                if (frames.isNotEmpty()) incoming(frames)
                if (channels[channel]==false) {
                    app.sync.report("LoRa kanalı uyuşmuyor • Telsizde $channel kapalı")
                    return@withTimeout false
                }
                if (SystemClock.elapsedRealtime()<busyUntil) {
                    app.sync.report("Telsiz veya kanal yoğun • Gönderim bekliyor")
                    return@withTimeout false
                }
                val now = SystemClock.elapsedRealtime()
                if (last != 0L && now - last < 15000) return@withTimeout false
                val wall=System.currentTimeMillis()
                if (wall-app.prefs.getLong("lastMeshTx",0) in 0..14999) return@withTimeout false
                sent.entries.removeAll { now - it.value > 180000 }
                for (row in rows.sortedWith(compareByDescending<Entry> { it.kind=="sos" }.thenByDescending { queuePriority(it) }.thenBy { it.kind=="live" })) {
                    if (
                        row.kind == "live" &&
                            (!sharing || System.currentTimeMillis() - row.time !in 0..30000)
                    )
                        continue
                    val data = compact(op, row)?.takeIf { it.isNotEmpty() } ?: continue
                    val k = eventKey(op.room, row.key, row.time)
                    if (row.kind!="sos" && k in sent) continue
                    if(row.kind=="sos" && !app.sync.sosDue(row)) continue
                    val bytes = toRadio(data,channel,if(row.kind=="sos") kotlin.random.Random.nextBytes(4) else null)
                    if (bytes.size > mtu - 3) {
                        app.sync.report("LoRa paketi MTU sınırını aşıyor • "+row.kind)
                        continue
                    }
                    if (g!==link || channel!=app.sync.channel(op.room) || app.sync.room.value!=op.room) return@withTimeout false
                    val ch = g.getService(service).getCharacteristic(to)
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ch.value = bytes
                    check(g.writeCharacteristic(ch) && events.receive() == 4)
                    last = now
                    app.prefs.edit().putLong("lastMeshTx",System.currentTimeMillis()).apply()
                    sent[k] = now
                    onSent(row)
                    return@withTimeout true
                }
                false
            }
        } catch (e: Exception) {
            close()
            currentCoroutineContext().ensureActive()
            app.sync.report("LoRa bağlantı hatası • "+e.javaClass.simpleName)
            false
        }
    }
}
