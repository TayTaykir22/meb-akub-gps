package tr.akub.field

import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CoordinationTest {
    private val p = Pos(41.0, 26.0, 51.0, 1000000L)
    private val profile = Profile("MEB-1", "Lider", "Hazır", 70)

    @Test
    fun lifetimeAndArchive() {
        val legacy = Operation("r","AKUB-1234",false,100,true,OperationMode.REAL,"pc","member")
        assertTrue(legacy.active("r","member", 100 + 96L * 3600000))
        assertFalse(legacy.copy(expires = 0).active("r","member", 101))
        val drill = legacy.copy(mode = OperationMode.DRILL)
        assertFalse(drill.active("r","member",100))
        assertTrue(drill.copy(expires = 200).active("r","member",101))
        assertFalse(drill.copy(expires = 0).writable(1))
    }

    @Test
    fun authorAndActiveRoomPolicy() {
        val op =
            Operation("r", "AKUB-1234", false, 100, true, OperationMode.DRILL, "owner", "author")
        assertFalse(op.permitsDeletion("r", "author", "author", 99))
        assertFalse(op.permitsDeletion("r", "author", "owner", 99))
        assertFalse(op.permitsDeletion("r", "owner", "author", 99))
        assertFalse(op.permitsDeletion("r", "author", null, 99))
        assertFalse(op.permitsDeletion("r", "author", "author", 100))
        assertFalse(op.active("other", "author", 99))
        assertFalse(op.active("r", null, 99))
        assertFalse(op.copy(joined = false).active("r", "author", 99))
        assertFalse(op.copy(memberUid = null).active("r", "author", 99))
        assertFalse(op.copy(mode = null).permitsDeletion("r", "author", "author", 99))
        assertFalse(op.copy(mode = OperationMode.REAL).permitsDeletion("r", "author", "author", 99))
    }

    @Test
    fun releases() {
        assertTrue(newerRelease("v2.10.0", "2.9.9"))
        assertFalse(newerRelease("2.2", "2.2.0"))
        assertFalse(newerRelease("2.1.8", "2.2.0"))
        assertFalse(newerRelease("v3.0.0-rc1", "2.2.0"))
        val url = "https://github.com/$RELEASE_REPO/releases/download/v2.3.1/a.apk"
        val body =
            """{"tag_name":"v2.3.1","body":"Yeni","assets":[{"browser_download_url":"$url"}]}"""
        assertEquals(url, releaseInfo(body, "2.2.0")?.apk)
        assertNull(releaseInfo(body.replace("github.com", "example.org"), "2.2.0")?.apk)
        assertNull(releaseInfo(body, "2.3.1"))
        assertNull(releaseInfo("invalid", "2.2.0"))
    }

    @Test
    fun concaveSector() {
        val polygon =
            listOf(Pos(0.0, 0.0), Pos(0.0, 2.0), Pos(2.0, 2.0), Pos(1.0, 1.0), Pos(2.0, 0.0))
        assertTrue(containsPoint(polygon, Pos(.5, 1.0)))
        assertTrue(containsPoint(polygon.reversed(), Pos(.5, 1.0)))
        assertFalse(containsPoint(polygon, Pos(1.6, 1.0)))
        assertTrue(containsPoint(polygon, Pos(0.0, 1.1)))
        assertTrue(containsPoint(polygon, polygon.last()))
        assertFalse(containsPoint(emptyList(), p))
    }

    @Test
    fun worksiteIdsAndHazards() {
        val site = Worksite("id", "B-4a", p, "AKUB", Triage.B, 4, 2, 1, null, 9, SiteState.CLEARED)
        assertTrue(site.valid())
        assertEquals("Doğalgaz • KBRN", site.hazardText())
        assertFalse(site.copy(code = "B-0").valid())
        assertFalse(site.copy(asr = 0).valid())
        assertFalse(site.copy(trapped = -1).valid())
        assertTrue(site.copy(code = "A-1").valid())
    }

    @Test
    fun worksiteInterchange() {
        val geoid = Geoid(File("src/main/assets/egm96.gtx").inputStream())
        val sector =
            Shape(
                Path("B", Stage.ACTIVE),
                listOf(Pos(40.9, 25.9), Pos(40.9, 26.1), Pos(41.2, 26.0)),
            )
        val site =
            Worksite(
                sector.path.uid,
                "B-4a",
                p,
                "AKUB",
                Triage.B,
                4,
                2,
                1,
                null,
                9,
                SiteState.CLEARED,
            )
        for (kml in listOf(false, true)) {
            val out = java.io.ByteArrayOutputStream()
            Gis.write(Dataset(shapes = listOf(sector), sites = listOf(site)), kml, out, geoid)
            val data = Gis.read(out.toByteArray().inputStream(), geoid)
            assertTrue(data.pins.isEmpty())
            val imported = data.sites.single()
            assertEquals(data.shapes.single().path.uid, imported.sector)
            assertEquals(site, imported.copy(sector = site.sector, id = site.id))
        }
    }

    @Test
    fun sharingCadence() {
        assertTrue(due(null, p, 0))
        assertFalse(due(p, p, 14999))
        assertTrue(due(p, p, 15000))
        assertTrue(due(p, p.copy(lat = 41.0002), 1100))
        assertFalse(due(p, p.copy(lat = 41.00001), 10000))
        assertFalse(stale(p.time, p.time + 120000))
        assertTrue(stale(p.time, p.time + 120001))
    }

    @Test
    fun roomCodes() {
        val keys = (1..200).map { roomKey("AKUB-" + it.toString().padStart(6, '0')) }
        assertEquals(200, keys.toSet().size)
        assertEquals(64, roomKey("AKUB-2204").length)
        assertThrows(IllegalArgumentException::class.java) { roomKey("AKUB-../room") }
    }

    @Test
    fun packetValidation() {
        val json = Gson()
        val row =
            Entry(
                "room",
                "id",
                "other",
                "live",
                json.toJson(Packet(profile, location = Broadcast(p, 42.0, 2f, 55))),
                p.time,
            )
        assertNull(decode(row.copy(body = "{}")))
        assertNull(decode(row.copy(body = row.body.replace("41.0", "92.0"))))
        assertNull(decode(row.copy(kind = "site")))
        val member = crews(listOf(decode(row)!!)).single()
        assertEquals(p, member.marker(p.time)!!.point)
        assertTrue(member.marker(p.time + 125000)!!.note.contains("Çevrimdışı - Son Konum"))
        assertTrue(crews(listOf(decode(row.copy(owner = "self"))!!)).isEmpty())
    }

    @Test
    fun thresholdsAreStrict() {
        val base = Conditions(0, 4.0, 4.0, 30, 60, 35.0, 0.0, 1000.0, 1)
        assertTrue(advisories(base).isEmpty())
        assertEquals(3, advisories(base.copy(temp = 3.99, wind = 35.01, rain = 61)).size)
    }

    @Test
    fun forecastStructure() {
        val file = System.getenv("AKUB_FORECAST_FIXTURE")
        val fixture =
            if (file != null) File(file).readText()
            else {
                val values =
                    mapOf(
                        "temperature_2m" to 3.0,
                        "apparent_temperature" to 2.0,
                        "relative_humidity_2m" to 70.0,
                        "precipitation_probability" to 65.0,
                        "wind_speed_10m" to 40.0,
                        "wind_direction_10m" to 124.0,
                        "surface_pressure" to 1012.0,
                        "weather_code" to 1.0,
                    )
                val hourly =
                    values.mapValues { (_, v) -> List(24) { v } } +
                        ("time" to List(24) { it * 3600.0 })
                Gson().toJson(mapOf("hourly" to hourly, "current" to (values + ("time" to 0.0))))
            }
        val data = JsonParser.parseString(fixture).asJsonObject
        val forecast = parseWeather(data)
        assertEquals(24, forecast.hours.size)
        assertEquals(forecast.hours.first().rain, forecast.now.rain)
        data.getAsJsonObject("hourly").getAsJsonArray("time").remove(2)
        assertTrue(runCatching { parseWeather(data) }.isFailure)
    }
}
