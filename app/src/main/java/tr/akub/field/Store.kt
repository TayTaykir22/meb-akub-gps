package tr.akub.field

import android.app.Application
import androidx.room.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

enum class Kind(val label: String, val color: Long, val symbol: String) {
    INCIDENT("Enkaz / Müdahale", 0xffff9955, "E"),
    BASE("Toplanma / Üs", 0xff64bcff, "Ü"),
    CLUE("Kazazede / Bulgu", 0xffffdb5e, "K"),
    HAZARD("Tehlike / Engel", 0xffff6578, "!"),
    OTHER("Diğer nokta", 0xffc2b1ff, "N"),
    TEAM("Ekip", 0xff59e2cf, "●"),
}

enum class Stage(val label: String, val color: Long) {
    PENDING("Taranacak", 0xffffca59),
    ACTIVE("Taranıyor", 0xff64bcff),
    DONE("Tamamlandı", 0xff58e2ac),
}

@Entity
data class Pin(
    val name: String,
    val kind: Kind,
    @Embedded val point: Pos,
    val note: String = "",
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val roomId: String? = null,
    val creatorUid: String? = null,
)

@Entity
data class Report(
    val member: String,
    val status: String,
    @Embedded val point: Pos,
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
) {
    fun pin() = Pin(member, Kind.TEAM, point, status, -id)
}

@Entity
data class Path(
    val name: String,
    val stage: Stage? = null,
    @PrimaryKey val uid: String = UUID.randomUUID().toString(),
    val roomId: String? = null,
    val creatorUid: String? = null,
)

@Entity(
    foreignKeys =
        [
            ForeignKey(
                entity = Path::class,
                parentColumns = ["uid"],
                childColumns = ["pathId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index("pathId")],
)
data class Vertex(
    val pathId: String,
    @Embedded val point: Pos,
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
)

data class Shape(val path: Path, val points: List<Pos>)

data class Dataset(
    val pins: List<Pin> = emptyList(),
    val shapes: List<Shape> = emptyList(),
    val sites: List<Worksite> = emptyList(),
)

@Dao
abstract class FieldDao {
    @Query("SELECT * FROM Pin ORDER BY id DESC") abstract fun pins(): Flow<List<Pin>>

    @Query("SELECT * FROM Report ORDER BY time DESC,id DESC")
    abstract fun reports(): Flow<List<Report>>

    @Query("SELECT * FROM Path ORDER BY rowid DESC") abstract fun paths(): Flow<List<Path>>

    @Query("SELECT * FROM Vertex ORDER BY seq") abstract fun vertices(): Flow<List<Vertex>>

    @Query("SELECT * FROM Pin ORDER BY id DESC") abstract suspend fun allPins(): List<Pin>

    @Query("SELECT * FROM Path ORDER BY rowid DESC") abstract suspend fun allPaths(): List<Path>

    @Query("SELECT * FROM Vertex ORDER BY seq") abstract suspend fun allVertices(): List<Vertex>

    @Insert abstract suspend fun add(pin: Pin): Long

    @Insert abstract suspend fun add(report: Report)

    @Insert abstract suspend fun add(site: Worksite)

    @Insert abstract suspend fun add(path: Path)

    @Query("DELETE FROM Vertex WHERE pathId=:id") abstract suspend fun clearSectorVertices(id: String)
    @Insert abstract suspend fun append(vertices: List<Vertex>)

    @Update abstract suspend fun update(path: Path)

    @Query("DELETE FROM Path WHERE uid=:id AND stage IS NULL AND roomId=:room AND creatorUid=:uid")
    abstract suspend fun removeTrack(id: String, room: String, uid: String): Int

    @Query("DELETE FROM Pin WHERE id=:id AND roomId=:room AND creatorUid=:uid")
    abstract suspend fun removePin(id: Long, room: String, uid: String): Int

    @Query("SELECT * FROM Pin WHERE id=:id") abstract suspend fun pin(id: Long): Pin?

    @Transaction
    open suspend fun importData(data: Dataset) {
        data.pins.forEach { add(it) }
        data.shapes.forEach { shape ->
            add(shape.path)
            append(shape.points.map { Vertex(shape.path.uid, it) })
        }
        data.sites.forEach { add(it) }
    }
}

@RenameTable(fromTableName = "Pending", toTableName = "outbox_events")
class QueueMigration : androidx.room.migration.AutoMigrationSpec

@Database(
    entities =
        [
            Pin::class,
            Report::class,
            Path::class,
            Vertex::class,
            Worksite::class,
            WeatherCache::class,
            Operation::class,
            Entry::class,
            Pending::class,
            Tombstone::class,
        ],
    version = 5,
    autoMigrations =
        [
            AutoMigration(from = 1, to = 2),
            AutoMigration(from = 2, to = 3),
            AutoMigration(from = 3, to = 4),
            AutoMigration(from = 4, to = 5, spec = QueueMigration::class),
        ],
)
abstract class FieldDb : RoomDatabase() {
    abstract fun dao(): FieldDao

    abstract fun coordination(): CoordinationDao
}

class MissionRepository(private val db: FieldDb) {
    private val dao = db.dao()

    private fun assemble(pins: List<Pin>, paths: List<Path>, vertices: List<Vertex>): Dataset {
        val groups = vertices.groupBy({ it.pathId }, { it.point })
        return Dataset(pins, paths.map { Shape(it, groups[it.uid].orEmpty()) })
    }

    val changes =
        combine(dao.pins(), dao.paths(), dao.vertices(), ::assemble).flowOn(Dispatchers.Default)

    suspend fun snapshot() =
        db.withTransaction {
            assemble(dao.allPins(), dao.allPaths(), dao.allVertices())
                .copy(sites = db.coordination().snapshotSites())
        }
}

class FieldApp : Application() {
    val db by lazy { Room.databaseBuilder(this, FieldDb::class.java, "akub.db").build() }
    val dao
        get() = db.dao()

    val mission by lazy { MissionRepository(db) }
    val ops
        get() = db.coordination()

    val sync by lazy { TeamSyncRepository(this) }
    val gps by lazy { Telemetry(this) }
    val geoid by lazy { Geoid(assets.open("egm96.gtx")) }
    val prefs by lazy { getSharedPreferences("field", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        sync.start()
        org.osmdroid.config.Configuration.getInstance().apply {
            userAgentValue = "MEB-AKUB/1.0 ($packageName)"
            osmdroidBasePath = filesDir.resolve("osm").apply { mkdirs() }
            osmdroidTileCache = osmdroidBasePath.resolve("tiles").apply { mkdirs() }
        }
    }
}
