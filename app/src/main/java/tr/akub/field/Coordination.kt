package tr.akub.field

import androidx.room.*
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow

enum class Triage(val label: String, val color: Long) {
    A("Canlı kesin • 12 saatten kısa", 0xffff5264),
    B("Canlı kesin • 12 saatten uzun", 0xffff9236),
    C("Canlı olası • süre belirsiz", 0xffffd74f),
    D("Yalnızca vefat • canlı yok", 0xffaab4c0),
}

enum class SiteState(val label: String) {
    ACTIVE("Devam Ediyor"),
    PENDING("Beklemede"),
    CLEARED("Tamamlandı"),
}

val levels =
    listOf(
        "Geniş alan değerlendirmesi",
        "Sektör değerlendirmesi",
        "Hızlı arama kurtarma",
        "Tam kapsamlı teknik arama kurtarma",
    )
val hazards = listOf("Doğalgaz", "Elektrik", "Çökme Riski", "KBRN")
val roles = listOf("Lider", "Arama", "Sağlık", "Lojistik")
val statuses = listOf("Hazır", "Arama Yapıyor", "Müdahale Ediyor", "Destek Lazım")
val sectorPattern = Regex("[A-Z]{1,3}")
val sitePattern = Regex("[1-9][0-9]{0,4}[a-z]?")

@Entity(
    foreignKeys =
        [
            ForeignKey(
                entity = Path::class,
                parentColumns = ["uid"],
                childColumns = ["sector"],
                onDelete = ForeignKey.RESTRICT,
            )
        ],
    indices = [Index(value = ["sector", "code"], unique = true)],
)
data class Worksite(
    val sector: String,
    val code: String,
    @Embedded val point: Pos,
    val team: String,
    val triage: Triage,
    val asr: Int,
    val living: Int,
    val deceased: Int,
    val trapped: Int?,
    val hazardsMask: Int,
    val state: SiteState,
    val modified: Long = System.currentTimeMillis(),
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val creatorUid: String? = null,
) {
    fun hazardText() =
        hazards.filterIndexed { i, _ -> hazardsMask and (1 shl i) != 0 }.joinToString(" • ")

    fun pin() =
        Pin(
            code,
            Kind.INCIDENT,
            point.copy(time = modified),
            "$team • ASR-$asr • $triage • ${state.label}\nL $living   D $deceased   Beklenen ${trapped?:"?"}   ${hazardText()}",
        )

    fun valid() =
        code.matches(Regex("[A-Z]{1,3}-[1-9][0-9]{0,4}[a-z]?")) &&
            team.isNotBlank() &&
            team.length <= 24 &&
            asr in 1..4 &&
            living in 0..9999 &&
            deceased in 0..9999 &&
            (trapped == null || trapped in 0..9999) &&
            hazardsMask in 0..15 &&
            point.validPosition() &&
            triage in Triage.entries &&
            state in SiteState.entries
}

fun Pos.validPosition() = lat in -90.0..90.0 && lon in -180.0..180.0 && (h == null || h.isFinite())

// A boundary point belongs to each touching sector. The operator selects one.
fun containsPoint(ring: List<Pos>, p: Pos): Boolean {
    if (ring.size < 3 || !p.validPosition()) return false
    var inside = false
    var a = ring.last()
    for (b in ring) {
        val dx = b.lon - a.lon
        val dy = b.lat - a.lat
        val cross = dx * (p.lat - a.lat) - dy * (p.lon - a.lon)
        if (
            abs(cross) <= 1e-12 * (abs(dx) + abs(dy)) &&
                p.lat in minOf(a.lat, b.lat)..maxOf(a.lat, b.lat) &&
                p.lon in minOf(a.lon, b.lon)..maxOf(a.lon, b.lon)
        )
            return true
        if ((a.lat > p.lat) != (b.lat > p.lat) && p.lon < a.lon + dx * (p.lat - a.lat) / dy)
            inside = !inside
        a = b
    }
    return inside
}

data class Profile(val name: String, val role: String, val status: String, val battery: Int)

data class Broadcast(val point: Pos, val bearing: Double?, val accuracy: Float?, val battery: Int)

data class Packet(
    val profile: Profile,
    val message: String? = null,
    val location: Broadcast? = null,
    val pin: Pin? = null,
    val site: Worksite? = null,
    val sector: Shape? = null,
    val attached: Pos? = null,
)

const val ROOM_LIFE = 72L * 60 * 60 * 1000

fun stale(time: Long, now: Long) = now - time > 120000 || time > now + 30000

fun due(previous: Pos?, current: Pos, elapsed: Long) =
    previous == null ||
        elapsed >= 15000 ||
        (elapsed >= 1000 && route(previous, current).meters > 10)

fun roomKey(code: String): String {
    require(code.matches(Regex("AKUB-[A-Z0-9]{4,24}")))
    return MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") {
        "%02x".format(it)
    }
}

@Entity
data class WeatherCache(
    @PrimaryKey val slot: Int = 1,
    val latitude: Double,
    val longitude: Double,
    val fetched: Long,
    val body: String,
)

enum class OperationMode {
    DRILL,
    REAL,
}

@Entity
data class Operation(
    @PrimaryKey val room: String,
    val code: String,
    val creator: Boolean,
    val expires: Long,
    val joined: Boolean = false,
    val mode: OperationMode? = null,
    val ownerUid: String? = null,
    val memberUid: String? = null,
    val creationApproved: Boolean? = null,
) {
    fun active(id: String?, uid: String?, now: Long = System.currentTimeMillis()) =
        room.isNotBlank() &&
            room == id &&
            joined &&
            !uid.isNullOrBlank() &&
            memberUid == uid &&
            expires > now

    fun permitsDeletion(
        id: String?,
        uid: String?,
        author: String?,
        now: Long = System.currentTimeMillis(),
    ) = false
}

@Entity(primaryKeys = ["room", "key"])
data class Entry(
    val room: String,
    val key: String,
    val owner: String,
    val kind: String,
    val body: String,
    val time: Long,
    val inactive: Boolean? = null,
)

@Entity(tableName = "outbox_events", primaryKeys = ["room", "key"])
data class Pending(
    val room: String,
    val key: String,
    val kind: String,
    val revision: String = UUID.randomUUID().toString(),
    val actor: String? = null,
)

data class DisplayEntry(val row: Entry, val packet: Packet)

data class Crew(val owner: String, val profile: Profile, val fix: Broadcast?) {
    fun marker(now: Long): Pin? =
        fix?.let {
            Pin(
                profile.name,
                Kind.TEAM,
                it.point,
                profile.role +
                    " • " +
                    profile.status +
                    " • %" +
                    profile.battery +
                    if (stale(it.point.time, now)) " • Çevrimdışı - Son Konum" else "",
            )
        }
}

@Dao
abstract class CoordinationDao {

    @Query("SELECT * FROM Operation WHERE joined=1 ORDER BY expires DESC")
    abstract fun saved(): Flow<List<Operation>>

    @Query("SELECT * FROM tombstones WHERE room=:room")
    abstract suspend fun marks(room: String): List<Tombstone>

    @Upsert abstract suspend fun mark(t: Tombstone)

    @Query("SELECT * FROM Entry WHERE room=:room")
    abstract suspend fun rows(room: String): List<Entry>

    @Query("DELETE FROM outbox_events WHERE room=:room AND `key`=:key")
    abstract suspend fun discard(room: String, key: String)

    @Query(
        "DELETE FROM Worksite WHERE sector IN (SELECT uid FROM Path WHERE roomId=:room AND (:code='' OR name=:code)) AND (:site='' OR code=:site)"
    )
    abstract suspend fun purgeSites(room: String, code: String, site: String)

    @Query(
        "DELETE FROM Path WHERE roomId=:room AND (:code='' OR (name=:code AND stage IS NOT NULL))"
    )
    abstract suspend fun purgePaths(room: String, code: String)

    @Query("DELETE FROM Pin WHERE roomId=:room AND id=:id")
    abstract suspend fun purgePin(room: String, id: Long)

    @Query("DELETE FROM Worksite WHERE id=:id AND sector IN (SELECT uid FROM Path WHERE roomId=:room)")
    abstract suspend fun purgeSite(room: String, id: String)

    @Query("DELETE FROM Path WHERE roomId=:room AND uid=:id AND stage IS NOT NULL AND NOT EXISTS(SELECT 1 FROM Worksite WHERE sector=:id)")
    abstract suspend fun purgeSector(room: String, id: String)

    @Query("DELETE FROM Pin WHERE roomId=:room") abstract suspend fun purgePins(room: String)

    @Query("DELETE FROM Operation WHERE room=:room") abstract suspend fun purgeRoom(room: String)

    @Query("DELETE FROM Entry WHERE room=:room") abstract suspend fun purgeEntries(room: String)

    @Query("SELECT * FROM Worksite ORDER BY code") abstract fun sites(): Flow<List<Worksite>>

    @Query("SELECT * FROM Worksite") abstract suspend fun snapshotSites(): List<Worksite>

    @Update abstract suspend fun updateSite(site: Worksite): Int

    @Query("SELECT * FROM Operation WHERE room=:id")
    abstract fun watch(id: String): Flow<Operation?>

    @Query("SELECT * FROM Path WHERE uid=:id AND stage IS NOT NULL")
    abstract suspend fun sector(id: String): Path?

    @Query("SELECT * FROM Worksite WHERE id=:id") abstract suspend fun site(id: String): Worksite?

    @Query("SELECT * FROM Worksite WHERE sector=:sector")
    abstract suspend fun linked(sector: String): List<Worksite>

    @Query("DELETE FROM Worksite WHERE id=:id AND sector=:sector AND creatorUid=:uid")
    abstract suspend fun removeSite(id: String, sector: String, uid: String): Int

    @Query(
        "DELETE FROM Path WHERE uid=:id AND roomId=:room AND creatorUid=:uid AND stage IS NOT NULL"
    )
    abstract suspend fun removeSector(id: String, room: String, uid: String): Int

    @Query("SELECT * FROM Entry WHERE room=:room AND kind IN ('site','sector')")
    abstract suspend fun records(room: String): List<Entry>

    @Query("SELECT * FROM WeatherCache WHERE slot=1") abstract fun weather(): Flow<WeatherCache?>

    @Upsert abstract suspend fun cache(row: WeatherCache)

    @Upsert abstract suspend fun operation(op: Operation)

    @Query("SELECT * FROM Operation WHERE room=:room")
    abstract suspend fun operation(room: String): Operation?

    @Query("SELECT * FROM Entry WHERE room=:room ORDER BY time DESC")
    abstract fun entries(room: String): Flow<List<Entry>>

    @Query("SELECT * FROM Entry WHERE room=:room AND key=:key")
    abstract suspend fun entry(room: String, key: String): Entry?

    @Upsert abstract suspend fun put(row: Entry)

    @Query("DELETE FROM Entry WHERE room=:room AND key=:key")
    abstract suspend fun remove(room: String, key: String)

    @Query("SELECT * FROM Entry WHERE room=:room AND owner!='self'")
    abstract suspend fun remote(room: String): List<Entry>

    @Upsert abstract suspend fun enqueue(p: Pending)

    @Query(
        "SELECT * FROM outbox_events ORDER BY CASE kind WHEN 'stop' THEN 0 WHEN 'leave' THEN 2 ELSE 1 END,rowid"
    )
    abstract suspend fun pending(): List<Pending>

    @Query("SELECT count(*) FROM outbox_events WHERE room=:room")
    abstract fun count(room: String): Flow<Int>

    @Query("DELETE FROM outbox_events WHERE room=:room AND key=:key AND revision=:revision")
    abstract suspend fun ack(room: String, key: String, revision: String)

    @Query("DELETE FROM outbox_events WHERE room=:room")
    abstract suspend fun cancelPending(room: String)

    @Transaction
    open suspend fun stage(row: Entry, actor: String? = null) {
        require(!blocked(row, actor.orEmpty(), marks(row.room))) { "Komuta merkezi bu kaydı sildi" }
        put(row)
        enqueue(
            Pending(
                row.room,
                row.key,
                row.kind,
                revision = eventKey(row.room, actor.orEmpty() + "_" + row.key, row.time),
                actor = actor,
            )
        )
    }
}
