package tr.akub.field

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.tileprovider.modules.ArchiveFileFactory
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.MapTileIndex

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FieldApp

    @Test
    fun deletionPolicy() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val dao = db.coordination()
            val path = Path("A", Stage.ACTIVE, roomId = "room", creatorUid = "author")
            val p = Pos(41.0, 26.0, 30.0)
            val site =
                Worksite(
                    path.uid,
                    "A-1",
                    p,
                    "Lider",
                    Triage.A,
                    2,
                    1,
                    0,
                    null,
                    0,
                    SiteState.ACTIVE,
                    creatorUid = "author",
                )
            val other = site.copy(code = "A-2", id = java.util.UUID.randomUUID().toString())
            db.dao()
                .importData(
                    Dataset(shapes = listOf(Shape(path, listOf(p))), sites = listOf(site, other))
                )
            val op =
                Operation(
                    "room",
                    "AKUB-1111",
                    true,
                    System.currentTimeMillis() + 60000,
                    true,
                    OperationMode.DRILL,
                    "owner",
                    "author",
                )
            val one = DrillRemoval("room", path.uid, setOf(site.id))
            val pin = Pin("A", Kind.BASE, p, id = 1, roomId = "room", creatorUid = "author")
            db.dao().add(pin)
            val removePin = DrillRemoval("room", pinId = 1)
            val input = Dataset(shapes = listOf(Shape(Path("B", Stage.ACTIVE), listOf(p))))
            assertTrue(
                runCatching { db.storeMission(input, "", "author") }.exceptionOrNull()
                    is InactiveRoom
            )
            assertTrue(
                runCatching { db.saveWorksite(site, "room", "author", true) }.exceptionOrNull()
                    is InactiveRoom
            )
            dao.operation(op.copy(mode = OperationMode.REAL))
            assertTrue(runCatching { db.eraseDrill(one, "author") }.isFailure)
            assertTrue(runCatching { db.eraseDrill(removePin, "author") }.isFailure)
            assertEquals(pin, db.dao().pin(1))
            dao.operation(op.copy(memberUid = "owner"))
            assertTrue(runCatching { db.eraseDrill(one, "owner") }.isFailure)
            assertTrue(runCatching { db.eraseDrill(removePin, "owner") }.isFailure)
            dao.operation(op)
            assertTrue(runCatching { db.eraseDrill(one.copy(cascade = true), "author") }.isFailure)
            val all = one.copy(cascade = true, sites = linkedSetOf(site.id, other.id))
            dao.updateSite(other.copy(creatorUid = "someone"))
            assertTrue(runCatching { db.eraseDrill(all, "author") }.isFailure)
            dao.updateSite(other)
            assertEquals(2, dao.linked(path.uid).size)
            assertTrue(dao.pending().isEmpty())
            dao.enqueue(Pending("room", "site_" + site.id, "site"))
            assertEquals(setOf(site.id), db.eraseDrill(one, "author"))
            assertNotNull(dao.sector(path.uid))
            assertEquals(
                setOf(other.id),
                db.eraseDrill(one.copy(sites = setOf(other.id), cascade = true), "author"),
            )
            assertNull(dao.sector(path.uid))
            assertTrue(db.dao().allVertices().isEmpty())
            db.eraseDrill(removePin, "author")
            assertNull(db.dao().pin(1))
            assertEquals(4, dao.pending().size)
            assertTrue(dao.pending().all { it.kind == "erase" && it.actor == "author" })
        } finally {
            db.close()
        }
    }

    @Test
    fun offlineTiles() {
        val bytes =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()
        for (mb in listOf(true, false)) {
            val tmp = File.createTempFile("test", ".sqlite", app.cacheDir)
            SQLiteDatabase.openOrCreateDatabase(tmp, null).use { db ->
                if (mb) {
                    db.execSQL(
                        "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
                    )
                    db.execSQL("INSERT INTO tiles VALUES(2,2,2,?)", arrayOf(bytes))
                } else {
                    db.execSQL(
                        "CREATE TABLE tiles (key INTEGER PRIMARY KEY, provider TEXT, tile BLOB)"
                    )
                    db.execSQL("INSERT INTO tiles VALUES(41,'local',?)", arrayOf(bytes))
                }
            }
            val pack = inspectPack(tmp)
            assertTrue(tmp.renameTo(pack.file))
            val archive = ArchiveFileFactory.getArchiveFile(pack.file)
            try {
                archive.setIgnoreTileSource(true)
                assertArrayEquals(
                    bytes,
                    archive
                        .getInputStream(
                            TileSourceFactory.MAPNIK,
                            MapTileIndex.getTileIndex(2, 2, 1),
                        )
                        .use { it.readBytes() },
                )
            } finally {
                archive.close()
                pack.file.delete()
            }
        }
    }

    @Test
    fun missionRoundTrip() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val p = Pos(41.0, 26.0, 30.0)
            val shape =
                Shape(Path("Bölge", Stage.DONE), listOf(p, p.copy(lat = 41.1), p.copy(lon = 26.1)))
            val source = Dataset(listOf(Pin("Üs", Kind.BASE, p)), listOf(shape))
            db.dao().importData(source)
            val repo = MissionRepository(db)
            val saved = repo.snapshot()
            assertEquals(shape, saved.shapes.first())
            for (kml in listOf(false, true)) {
                val out = ByteArrayOutputStream()
                Gis.write(saved, kml, out, app.geoid)
                val restored = Gis.read(out.toByteArray().inputStream(), app.geoid)
                assertEquals(Stage.DONE, restored.shapes.first().path.stage)
                assertEquals(Kind.BASE, restored.pins.first().kind)
            }
            db.dao().removeTrack(shape.path.uid, "r", "a")
            assertEquals(shape.path, db.dao().allPaths().single())
            assertEquals(3, db.dao().allVertices().size)
        } finally {
            db.close()
        }
    }
}
