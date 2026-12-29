package tr.akub.field

import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.*
import net.sf.geographiclib.Geodesic
import net.sf.geographiclib.PolygonArea

data class Pos(
    val lat: Double,
    val lon: Double,
    val h: Double? = null,
    val time: Long = System.currentTimeMillis(),
) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0 && (h == null || h.isFinite()))
    }
}

fun Double.f(n: Int = 1) = String.format(Locale.US, "%.${n}f", this)

fun wrap(a: Double) = (a % 360 + 360) % 360

fun dd(p: Pos) =
    "${abs(p.lat).f(6)}° ${if(p.lat<0) "S" else "N"}, ${abs(p.lon).f(6)}° ${if(p.lon<0) "W" else "E"}"

fun dms(p: Pos): String {
    fun part(v: Double, dir: String): String {
        val t = (abs(v) * 36000).roundToInt()
        return "%d°%02d'%04.1f\"%s"
            .format(Locale.US, t / 36000, t / 600 % 60, t % 600 / 10.0, dir[if (v < 0) 1 else 0])
    }
    return part(p.lat, "NS") + " " + part(p.lon, "EW")
}

data class Grid(val utm: String, val mgrs: String)

// WGS84 transverse Mercator, Krüger series through order 4 in third flattening.
fun grid(p: Pos): Grid? {
    val (lat, lon) = p
    if (lat !in -80.0..84.0) return null
    var zone = ((lon + 180) / 6).toInt().coerceAtMost(59) + 1
    if (lat >= 56 && lat < 64 && lon >= 3 && lon < 12) zone = 32
    if (lat >= 72 && lon >= 0 && lon < 42)
        zone =
            when {
                lon < 9 -> 31
                lon < 21 -> 33
                lon < 33 -> 35
                else -> 37
            }
    val n = 1 / (2 * 298.257223563 - 1)
    val e = 2 * sqrt(n) / (1 + n)
    val a = 6378137.0 / (1 + n) * (1 + n * n / 4 + n.pow(4) / 64)
    val alpha =
        doubleArrayOf(
            n / 2 - 2 * n * n / 3 + 5 * n.pow(3) / 16 + 41 * n.pow(4) / 180,
            13 * n * n / 48 - 3 * n.pow(3) / 5 + 557 * n.pow(4) / 1440,
            61 * n.pow(3) / 240 - 103 * n.pow(4) / 140,
            49561 * n.pow(4) / 161280,
        )
    val phi = Math.toRadians(lat)
    val l = Math.toRadians(lon - (6 * zone - 183))
    val t = sinh(asinh(tan(phi)) - e * atanh(e * sin(phi)))
    val u = atan2(t, cos(l))
    val v = asinh(sin(l) / hypot(t, cos(l)))
    var x = v
    var y = u
    alpha.forEachIndexed { i, c ->
        val k = 2 * (i + 1)
        x += c * cos(k * u) * sinh(k * v)
        y += c * sin(k * u) * cosh(k * v)
    }
    val east = 500000 + 0.9996 * a * x
    val north = (if (lat < 0) 10000000 else 0) + 0.9996 * a * y
    val band = "CDEFGHJKLMNPQRSTUVWXX"[((lat + 80) / 8).toInt()]
    val col = "ABCDEFGHJKLMNPQRSTUVWXYZ"[(zone - 1) % 3 * 8 + east.toInt() / 100000 - 1]
    val row = "ABCDEFGHJKLMNPQRSTUV"[(north.toInt() / 100000 + if (zone % 2 == 0) 5 else 0) % 20]
    return Grid(
        "%02d%s (%c) %d E %d N".format(Locale.US, zone, if (lat<0) "S" else "N", band, east.roundToInt(), north.roundToInt()),
        "%02d%c %c%c %05d %05d"
            .format(Locale.US, zone, band, col, row, east.toInt() % 100000, north.toInt() % 100000),
    )
}

data class Route(val meters: Double, val bearing: Double, val delta: Double?)

fun route(a: Pos, b: Pos): Route {
    val r = Geodesic.WGS84.Inverse(a.lat, a.lon, b.lat, b.lon)
    return Route(r.s12, wrap(r.azi1), if (a.h != null && b.h != null) b.h - a.h else null)
}

fun area(points: List<Pos>) =
    PolygonArea(Geodesic.WGS84, false)
        .apply { points.forEach { AddPoint(it.lat, it.lon) } }
        .Compute(false, true)

class Geoid(input: InputStream) {
    private val data = ByteBuffer.wrap(input.use { it.readBytes() })

    init {
        require(
            data.capacity() == 4153000 &&
                data.double == -90.0 &&
                data.double == -180.0 &&
                data.double == 0.25 &&
                data.double == 0.25 &&
                data.int == 721 &&
                data.int == 1440
        )
    }

    fun offset(p: Pos): Double {
        val x = (p.lon + 180) * 4
        val y = (p.lat + 90) * 4
        val i = x.toInt()
        val j = y.toInt().coerceAtMost(719)
        fun z(r: Int, c: Int) = data.getFloat(40 + 4 * (1440 * r + c % 1440)).toDouble()
        fun line(r: Int) = z(r, i) * (1 - (x - i)) + z(r, i + 1) * (x - i)
        return line(j) + (line(j + 1) - line(j)) * (y - j)
    }
}

// Local, simple search rings. Reject ambiguous dateline crossings.
fun validSector(v: List<Pos>): Boolean {
    if (
        v.size !in 3..1000 ||
            v.maxOf { it.lon } - v.minOf { it.lon } >= 180 ||
            v.distinctBy { it.lat to it.lon }.size != v.size ||
            abs(area(v).area) < 0.01
    )
        return false
    fun cross(a: Pos, b: Pos, c: Pos) =
        (b.lon - a.lon) * (c.lat - a.lat) - (b.lat - a.lat) * (c.lon - a.lon)
    fun overlap(a: Double, b: Double, c: Double, d: Double) =
        max(min(a, b), min(c, d)) <= min(max(a, b), max(c, d))
    for (i in v.indices) {
        val a = v[i]
        val b = v[(i + 1) % v.size]
        for (j in i + 2 until v.size) {
            if (i == 0 && j == v.lastIndex) continue
            val c = v[j]
            val d = v[(j + 1) % v.size]
            if (
                overlap(a.lat, b.lat, c.lat, d.lat) &&
                    overlap(a.lon, b.lon, c.lon, d.lon) &&
                    cross(a, b, c) * cross(a, b, d) <= 0 &&
                    cross(c, d, a) * cross(c, d, b) <= 0
            )
                return false
        }
    }
    return true
}
