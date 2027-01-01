package tr.akub.field

import androidx.room.Entity
import androidx.room.withTransaction
import com.google.gson.Gson
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Entity(tableName = "tombstones", primaryKeys = ["room", "type", "entity"])
data class Tombstone(
    val room: String,
    val type: String,
    val entity: String,
    val deleted_at_ms: Long,
)

fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

fun sha(value: String) = digest(value).joinToString("") { "%02x".format(it) }

fun eventKey(room: String, id: String, at: Long) = sha("$room|$id|$at")

fun Tombstone.member(uid: String) =
    type == "member" && (entity == uid || entity == sha(uid).take(8) || uid == "mesh" + entity)

fun blocked(row: Entry, uid: String, marks: List<Tombstone>): Boolean {
    val owner = if (row.owner == "self") uid else row.owner
    val id = if (row.owner == "self") uid + "_" + row.key else row.key
    val packet = if (row.kind in listOf("sector","site","sec")) decode(row)?.packet else null
    val code = packet?.sec?.code ?: packet?.site?.code ?: packet?.sector?.path?.name
    return marks.any { m ->
        m.room == row.room &&
            when (m.type) {
                "room" -> true
                "entry" -> m.entity == id
                "sector" -> code?.substringBefore("-") == m.entity
                "worksite" -> code == m.entity
                "member" -> m.member(owner) && row.kind in listOf("profile", "live")
                else -> false
            }
    }
}

// A missing document is evidence only for an acknowledged row in a full server snapshot.
// Never synthesize permanent tombstones from a query result or a local cache miss.
internal suspend fun CoordinationDao.prune(room: String, uid: String, absent: Set<String>?, marks: List<Tombstone>) {
    val pending = pending().filter { it.room == room }.map { it.key }.toSet()
    val rows = rows(room)
    val missing = rows.filter { row ->
        val key = if (row.owner == "self") uid + "_" + row.key else row.key
        blocked(row,uid,marks) || (absent != null && key in absent && row.key !in pending &&
            !row.owner.startsWith("mesh") && row.owner != "radio")
    }
    for (row in missing.sortedBy { it.kind == "sector" }) {
        val p = decode(row)?.packet
        if (row.owner == "self") {
            p?.site?.let { purgeSite(room,it.id) }
            p?.pin?.let { purgePin(room,it.id) }
        }
        val sector = p?.sector
        if (sector != null) {
            if (pending.any { key -> entry(room,key)?.let { decode(it)?.packet?.site?.sector } == sector.path.uid }) continue
            purgeSector(room,sector.path.uid)
        }
        if (p?.sector != null && sector(p.sector.path.uid)?.roomId == room) continue
        discard(room,row.key)
        remove(room,row.key)
    }
}

internal suspend fun FieldDb.applyMarks(
    room: String,
    uid: String,
    received: List<Tombstone>,
): Boolean = withTransaction {
    val d = coordination()
    val previous = d.marks(room)
    val fresh = received.filter { it.room == room && it.deleted_at_ms > 0 && it !in previous }
    fresh.forEach { d.mark(it) }
    val all = previous + fresh
    val closed = all.any { it.type == "room" || it.member(uid) }
    // Same Room transaction as the purge. The archive has no cascading parent FK.
    if (fresh.isNotEmpty()) {
        for (p in d.pending().filter { it.room == room && it.kind in listOf("site","sector") }) {
            val row = d.entry(room,p.key) ?: continue
            if (closed || blocked(row,uid,all)) d.preserve(row, "Silme öncesi gönderilmemiş kayıt")
        }
    }
    if (closed) {
        d.cancelPending(room)
        d.purgeEntries(room)
        d.purgeSites(room, "", "")
        d.purgePaths(room, "")
        d.purgePins(room)
        d.purgeRoom(room)
    } else if (fresh.isNotEmpty()) {
        for (m in fresh) when (m.type) {
            "entry" -> {
                // Pin.id is local to the author. Never apply a peer's numeric ID to our Pin table.
                val prefix = uid + "_pin_"
                if (uid.isNotBlank() && m.entity.startsWith(prefix)) {
                    val id = m.entity.removePrefix(prefix).toLongOrNull()
                    if (id != null && id > 0 && m.entity == prefix + id) {
                        val pin = dao().pin(id)
                        if (pin?.roomId == room && pin.creatorUid == uid) d.purgePin(room,id)
                        d.discard(room,"pin_" + id)
                    }
                }
            }
            "sector" -> {
                d.purgeSites(room, m.entity, "")
                d.purgePaths(room, m.entity)
            }
            "worksite" -> d.purgeSites(room, "", m.entity)
        }
        d.prune(room,uid,null,all)
    }
    closed
}

enum class Pathway(val title: String) {
    LAN("Merkez Sunucu"),
    CLOUD("Firebase"),
    MESH("LoRa Mesh"),
    OFF("Çevrimdışı Kuyruk"),
}

internal suspend fun routeSync(
    transport: Transport,
    cloud: suspend () -> Boolean,
    mesh: suspend () -> Boolean,
    report: (String) -> Unit = {},
): Pathway {
    suspend fun attempt(f: suspend () -> Boolean) =
        try {
            f()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(syncError(e))
            false
        }
    return when(transport) {
        Transport.FIREBASE_ONLY -> if(attempt(cloud)) Pathway.CLOUD else Pathway.OFF
        Transport.LORA_MESH_ONLY -> if(attempt(mesh)) Pathway.MESH else Pathway.OFF
    }
}

internal fun offlineRoom(code: String, saved: Operation?, uid: String?, scanned: Boolean,
                         marks: List<Tombstone>, now: Long, provisional: String): Operation {
    val h = roomKey(code)
    require(marks.none { it.room == h && (it.type == "room" || it.type == "member" &&
        (uid == null || it.member(uid))) })
    if (saved != null) {
        require(saved.code == code && saved.active(h, uid, now))
        return saved
    }
    require(scanned)
    // A code-only QR conveys no Firebase authority. Never infer a mode or publish before join.
    return Operation(h, code, false, Long.MAX_VALUE, joined = true, memberUid = uid ?: provisional)
}

internal fun queuePriority(row: Entry): Int {
    if (row.kind == "sos" || (row.kind == "profile" && decode(row)?.packet?.profile?.status == "Destek Lazım")) return 1
    if (row.kind != "chat") return 0
    val text = decode(row)?.packet?.message?.trimStart() ?: return 0
    return if (text.startsWith("SOS", true) || text.startsWith("ACİL", true) ||
        text.startsWith("Destek gerekli", true) || text.startsWith("Sağlık ekibi gerekli", true)) 1 else 0
}

// -1 is a durable quarantine. Transient transport errors never discard a revision.
internal fun retryAt(attempt: Int, permanent: Boolean, now: Long): Long =
    if (permanent && attempt >= 3) -1L else now + minOf(60_000L, 1000L shl (attempt - 1).coerceIn(0, 6))

internal fun syncError(e: Throwable): String = "Eşitleme hatası • " +
    ((e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code?.name ?: e.javaClass.simpleName)

class RoomSyncCoordinator(
    private val scope: CoroutineScope,
    private val report: (String) -> Unit,
    private val cycle: suspend () -> Boolean,
) {
    private val wake =
        kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    fun signal() {
        wake.trySend(Unit)
    }

    fun start() {
        scope.launch {
            while (isActive) {
                try {
                    cycle()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { report(syncError(e)) }
                withTimeoutOrNull(4000) { wake.receive() }
            }
        }
    }
}

internal data class LanReply(
    val status: String,
    val expires: Long,
    val mode: OperationMode?,
    val rows: List<Entry>?,
    val marks: List<Tombstone>?,
    val ack: List<String>?,
    val after: Long,
    val more: Boolean,
)

internal class DesktopClient(private val app: FieldApp) {
    private val gson = Gson()

    suspend fun exchange(h: String, uid: String, events: List<Entry>, after: Long): LanReply? =
        withContext(Dispatchers.IO) {
            val host = app.prefs.getString("lanHost", "").orEmpty()
            val secret = app.prefs.getString("lanKey.$h", "").orEmpty()
            if (host.isBlank() || !secret.matches(Regex("[a-f0-9]{32}"))) return@withContext null
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, 38194), 1200)
                    s.soTimeout = 4000
                    val out = DataOutputStream(s.getOutputStream())
                    val input = DataInputStream(s.getInputStream())
                    out.write(h.toByteArray())
                    val challenge = ByteArray(16).also { input.readFully(it) }
                    val key = SecretKeySpec(digest("AKUB-LAN-1|$h|$secret"), "AES")
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, key)
                    cipher.updateAAD(challenge + 1.toByte())
                    val payload =
                        gson
                            .toJson(mapOf("uid" to uid, "after" to after, "events" to events))
                            .toByteArray()
                    val msg = cipher.iv + cipher.doFinal(payload)
                    out.writeInt(msg.size)
                    out.write(msg)
                    out.flush()
                    val size = input.readInt()
                    require(size in 28..8000000)
                    val bytes = ByteArray(size).also { input.readFully(it) }
                    cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
                    cipher.updateAAD(challenge + 2.toByte())
                    gson.fromJson(
                        String(cipher.doFinal(bytes, 12, size - 12), Charsets.UTF_8),
                        LanReply::class.java,
                    )
                }
            } catch (_: java.io.IOException) {
                null
            }
        }
}
