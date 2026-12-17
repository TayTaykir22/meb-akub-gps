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
            db.dao().remove(shape.path)
            assertTrue(db.dao().allVertices().isEmpty())
        } finally {
            db.close()
        }
    }
}
