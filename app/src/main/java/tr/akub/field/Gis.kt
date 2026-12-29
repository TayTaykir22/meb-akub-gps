package tr.akub.field

import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

fun stamp(time: Long) =
    DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(time))

object Gis {
    private val gson = com.google.gson.Gson()
    private const val SITE_TAG = "AKUB-SITE/1 "

    fun write(data: Dataset, kml: Boolean, out: OutputStream, geoid: Geoid, audit: List<String>? = null) {
        val exportPins =
            data.pins +
                data.sites.map { site ->
                    val pin = site.pin()
                    pin.copy(note = pin.note + "\n" + SITE_TAG + gson.toJson(site))
                }
        val w = XmlPullParserFactory.newInstance().newSerializer()
        w.setOutput(out, "UTF-8")
        w.startDocument("UTF-8", true)
        fun tag(name: String, body: () -> Unit) {
            w.startTag(null, name)
            body()
            w.endTag(null, name)
        }
        fun text(name: String, value: String) = tag(name) { w.text(value) }
        fun attr(key: String, value: String) {
            w.attribute(null, key, value)
        }
        fun time(p: Pos) = Instant.ofEpochMilli(p.time).toString()
        fun msl(p: Pos) = p.h?.let { (it - geoid.offset(p)).f(3) }
        fun gpxPoint(name: String, p: Pos, pin: Pin? = null) =
            tag(name) {
                attr("lat", p.lat.f(8))
                attr("lon", p.lon.f(8))
                msl(p)?.let { text("ele", it) }
                text("time", time(p))
                text("geoidheight", geoid.offset(p).f(3))
                if (pin != null) {
                    text("name", pin.name)
                    text("desc", pin.note)
                    text("type", pin.kind.name)
                }
            }
        fun kmlItem(name: String, note: String, type: String, geometry: String, points: List<Pos>) =
            tag("Placemark") {
                text("name", name)
                text("description", note)
                tag("ExtendedData") {
                    tag("Data") {
                        attr("name", "akub")
                        text("value", type)
                    }
                    tag("Data") {
                        attr("name", "times")
                        text("value", points.joinToString(",") { it.time.toString() })
                    }
                }
                fun coordinates() {
                    text("altitudeMode", "absolute")
                    text(
                        "coordinates",
                        points.joinToString(" ") { p ->
                            "${p.lon.f(8)},${p.lat.f(8)}" + (msl(p)?.let { ",$it" } ?: "")
                        },
                    )
                }
                tag(geometry) {
                    if (geometry == "Polygon")
                        tag("outerBoundaryIs") { tag("LinearRing") { coordinates() } }
                    else coordinates()
                }
            }
        fun ring(s: Shape) = if (s.path.stage != null) s.points + s.points.first() else s.points
        if (kml)
            tag("kml") {
                attr("xmlns", "http://www.opengis.net/kml/2.2")
                tag("Document") {
                    audit?.let { text("description", it.joinToString("\n")) }
                    exportPins.forEach {
                        kmlItem(it.name, it.note, it.kind.name, "Point", listOf(it.point))
                    }
                    data.shapes
                        .filter { it.points.isNotEmpty() }
                        .forEach {
                            val stage = it.path.stage
                            kmlItem(
                                it.path.name,
                                "",
                                stage?.name ?: "TRACK",
                                when {
                                    stage != null -> "Polygon"
                                    it.points.size == 1 -> "Point"
                                    else -> "LineString"
                                },
                                ring(it),
                            )
                        }
                }
            }
        else
            tag("gpx") {
                attr("xmlns", "http://www.topografix.com/GPX/1/1")
                attr("version", "1.1")
                attr("creator", "MEB AKUB")
                audit?.let { tag("metadata") { text("desc", it.joinToString("\n")) } }
                exportPins.forEach { gpxPoint("wpt", it.point, it) }
                data.shapes
                    .filter { it.points.isNotEmpty() }
                    .forEach { s ->
                        tag("trk") {
                            text("name", s.path.name)
                            text("type", s.path.stage?.let { "AKUB:$it" } ?: "TRACK")
                            tag("trkseg") { ring(s).forEach { gpxPoint("trkpt", it) } }
                        }
                    }
            }
        w.endDocument()
        w.flush()
    }

    fun read(input: InputStream, geoid: Geoid): Dataset {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(input, null)
        val pins = mutableListOf<Pin>()
        val shapes = mutableListOf<Shape>()
        var name = ""
        var note = ""
        var type = ""
        var key = ""
        var geom = ""
        var times = emptyList<Long>()
        var pts = mutableListOf<Pos>()
        var current: Pos? = null
        var ele: Double? = null
        val now = System.currentTimeMillis()
        var count = 0
        fun add(p: Pos, msl: Double?) {
            require(++count <= 150000)
            pts.add(p.copy(h = msl?.let { it + geoid.offset(p) }))
        }
        fun finish() {
            if (pts.isEmpty()) return
            require(name.length <= 256 && note.length <= 8192)
            if (times.isNotEmpty()) {
                require(times.size == pts.size)
                pts = pts.mapIndexed { i, p -> p.copy(time = times[i]) }.toMutableList()
            }
            if (geom == "Point" && type != "TRACK") {
                require(pts.size == 1)
                val kind = Kind.entries.find { it.name == type && it != Kind.TEAM } ?: Kind.OTHER
                pins.add(Pin(name.ifBlank { "Nokta" }, kind, pts.first(), note))
            } else {
                val sector = geom == "Polygon" || type.startsWith("AKUB:")
                if (
                    sector &&
                        pts.first().let { it.lat == pts.last().lat && it.lon == pts.last().lon }
                )
                    pts.removeAt(pts.lastIndex)
                val stage =
                    if (sector)
                        Stage.entries.find { it.name == type.substringAfter(':') } ?: Stage.PENDING
                    else null
                if (sector) require(validSector(pts))
                shapes.add(Shape(Path(name.ifBlank { if (sector) "Alan" else "İz" }, stage), pts))
            }
            pts = mutableListOf()
        }
        var root = ""
        var mode = ""
        var absolute = false
        var event = parser.nextToken()
        while (event != XmlPullParser.END_DOCUMENT) {
            require(event != XmlPullParser.DOCDECL && parser.depth <= 40)
            val tag = parser.name
            if (event == XmlPullParser.START_TAG) {
                if (parser.depth == 1) {
                    root = tag
                    require(root == "gpx" || root == "kml")
                }
                fun attr(k: String) = parser.getAttributeValue(null, k)
                fun value() = parser.nextText().trim()
                if (tag in listOf("wpt", "trk", "rte", "Placemark")) {
                    mode = tag
                    name = ""
                    note = ""
                    type = ""
                    times = emptyList()
                    absolute = false
                    geom = if (tag == "wpt") "Point" else ""
                }
                if (mode != "")
                    when (tag) {
                        "name" -> name = value()
                        "desc",
                        "description" -> note = value()
                        "type" -> type = value()
                        "wpt",
                        "trkpt",
                        "rtept" -> {
                            current =
                                Pos(attr("lat").toDouble(), attr("lon").toDouble(), time = now)
                            ele = null
                        }
                        "ele" -> ele = value().toDouble()
                        "time" ->
                            current = current?.copy(time = Instant.parse(value()).toEpochMilli())
                        "Data" -> key = attr("name").orEmpty()
                        "value" ->
                            when (key) {
                                "akub" -> type = value()
                                "times" -> times = value().split(",").map { it.toLong() }
                            }
                        "Point",
                        "LineString",
                        "Polygon" -> geom = tag
                        "MultiGeometry",
                        "innerBoundaryIs",
                        "Track" -> error("Geometri desteklenmiyor")
                        "altitudeMode" -> absolute = value() == "absolute"
                        "coordinates" ->
                            Regex("\\S+").findAll(value()).forEach {
                                val v = it.value.split(',')
                                require(v.size in 2..3)
                                add(
                                    Pos(v[1].toDouble(), v[0].toDouble(), time = now),
                                    if (absolute) v.getOrNull(2)?.toDouble() else null,
                                )
                            }
                    }
            } else if (event == XmlPullParser.END_TAG) {
                if (tag == "Data") key = ""
                if (tag in listOf("wpt", "trkpt", "rtept")) {
                    add(requireNotNull(current), ele)
                    current = null
                }
                if (tag == "trkseg" || tag == mode) finish()
                if (tag == mode) mode = ""
            }
            event = parser.nextToken()
        }
        require(pins.isNotEmpty() || shapes.isNotEmpty())
        val sites = mutableListOf<Worksite>()
        val sectors = shapes.filter { it.path.stage != null }.groupBy { it.path.name }
        val ordinary =
            pins.filterNot { pin ->
                if (pin.kind != Kind.INCIDENT || !pin.note.contains("\n" + SITE_TAG))
                    return@filterNot false
                val record = com.google.gson.JsonParser.parseString(pin.note.substringAfterLast("\n" + SITE_TAG)).asJsonObject
                require(completeAssessment(record))
                val site = gson.fromJson(record, Worksite::class.java)
                require(
                    site.valid() &&
                        site.code == pin.name &&
                        route(site.point, pin.point).meters < 0.05
                )
                val sector =
                    sectors[site.code.substringBefore('-')]?.firstOrNull {
                        containsPoint(it.points, site.point)
                    } ?: return@filterNot false
                sites.add(
                    site.copy(sector = sector.path.uid, id = java.util.UUID.randomUUID().toString())
                )
                true
            }
        return Dataset(ordinary, shapes, sites)
    }
}
