package tr.akub.field

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class FieldTest {
    @Test fun sharedGridAndSectorGuard() {
        assertEquals(Grid("35N (T) 463020 E 4614025 N","35T MG 63019 14024"),grid(Pos(41.677129,26.555715)))
        assertEquals("56S (H) 313153 E 6346936 N",grid(Pos(-33.0,151.0))!!.utm)
        val polygon=Shape(Path("A",Stage.ACTIVE,roomId="h"),listOf(Pos(40.0,29.0),Pos(41.0,29.0),Pos(40.0,30.0)))
        val rows=listOf(polygon)
        assertEquals(rows,pointSectors(rows,"h",Pos(40.1,29.1)))
        assertTrue(pointSectors(rows,"other",Pos(40.1,29.1)).isEmpty())
        assertTrue(pointSectors(rows,"h",Pos(42.0,29.1)).isEmpty())
        assertTrue(pointSectors(emptyList(),"h",Pos(40.1,29.1)).isEmpty())
        assertEquals(setOf(Kind.BASE,Kind.CLUE,Kind.HAZARD,Kind.OTHER),pointPaths.keys)
    }
    private val p = Pos(41.677129, 26.555715, 42.0, 1700000000000)
    private val geoid by lazy { Geoid(File("src/main/assets/egm96.gtx").inputStream()) }

    @Test
    fun coordinates() {
        assertEquals("41.677129° N, 26.555715° E", dd(p))
        assertEquals("41°40'37.7\"N 26°33'20.6\"E", dms(p))
        assertEquals("13°00'00.0\"S 180°00'00.0\"W", dms(Pos(-12.99999999, -180.0)))
        assertEquals("31U DQ 48251 11932", grid(Pos(48.8582, 2.2945))!!.mgrs)
        assertEquals("31N EA 00000 00000", grid(Pos(0.0, 3.0))!!.mgrs)
        assertTrue(grid(Pos(60.0, 5.0))!!.utm.startsWith("32N"))
        assertTrue(grid(Pos(78.0, 18.0))!!.utm.startsWith("33N"))
        assertTrue(grid(Pos(-33.0, 151.0))!!.utm.startsWith("56S"))
        assertNull(grid(Pos(85.0, 0.0)))
    }

    @Test
    fun geodesics() {
        val r = route(Pos(0.0, 0.0, 20.0), Pos(0.0, 1.0, 10.0))
        assertEquals(111319.490793, r.meters, 0.001)
        assertEquals(90.0, r.bearing, 0.00001)
        assertEquals(-10.0, r.delta!!, 0.0)
        assertTrue(route(Pos(0.0, 0.0), Pos(0.0, 180.0)).meters.isFinite())
        val box = listOf(Pos(0.0, 0.0), Pos(0.0, 1.0), Pos(1.0, 1.0), Pos(1.0, 0.0))
        assertEquals(12308778361.47, area(box).area, 0.1)
        assertTrue(validSector(box))
        assertFalse(validSector(listOf(box[0], box[2], box[1], box[3])))
    }

    @Test
    fun messages() {
        val s = payload("Lider1", "AKTIF", p)
        assertEquals(p, parseReport(s).point)
        assertEquals(
            42.0,
            parseReport("AKUB|ID:Lider1|41.6771,26.5557|ALT:42m|DURUM:AKTIF").point.h!!,
            0.0,
        )
        assertNull(parseReport(payload("Üs", "Hazır", p.copy(h = null))).point.h)
        listOf(
                "bad",
                s.replace("41.677129", "NaN"),
                s.replace("26.555715", "181"),
                s + "|a",
                s.replace("42.0", "Infinity"),
            )
            .forEach { assertThrows(IllegalArgumentException::class.java) { parseReport(it) } }
    }

    @Test
    fun egm96() {
        assertEquals(17.16, geoid.offset(Pos(0.0, 0.0)), 0.02)
        assertEquals(geoid.offset(Pos(90.0, 180.0)), geoid.offset(Pos(90.0, -180.0)), 0.0)
        assertTrue(geoid.offset(p) in 25.0..60.0)
    }

    @Test fun gpx() = roundTrip(false)

    @Test fun kml() = roundTrip(true)

    private fun roundTrip(kml: Boolean) {
        val points =
            listOf(p, p.copy(lat = 41.68), p.copy(lon = 26.56, h = null, time = p.time + 12000))
        val source =
            Dataset(
                listOf(Pin("A & B", Kind.BASE, p, "Üs <1>")),
                listOf(Shape(Path("İz"), points), Shape(Path("Alan", Stage.ACTIVE), points)),
            )
        val out = ByteArrayOutputStream()
        Gis.write(source, kml, out, geoid)
        val d = Gis.read(out.toByteArray().inputStream(), geoid)
        assertEquals(source.pins.first().note, d.pins.first().note)
        assertEquals(Kind.BASE, d.pins.first().kind)
        assertEquals(Stage.ACTIVE, d.shapes.last().path.stage)
        assertEquals(3, d.shapes.last().points.size)
        assertEquals(points.last(), d.shapes.first().points.last())
        assertEquals(42.0, d.pins.first().point.h!!, 0.001)
    }

    @Test
    fun rejectUnsafeXml() {
        assertTrue(
            runCatching {
                    Gis.read(
                        """<!DOCTYPE gpx [<!ENTITY x "text">]><gpx><wpt lat="1" lon="1"/></gpx>"""
                            .byteInputStream(),
                        geoid,
                    )
                }
                .isFailure
        )
    }
}
