package tr.akub.field

import com.google.gson.Gson
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.sf.geographiclib.Geodesic
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.Streaming
import retrofit2.http.Url

enum class TravelMode(val label: String, val endpoint: String) {
    DRIVE("Araç", "https://router.project-osrm.org/route/v1/driving/"),
    WALK("Yaya", "https://routing.openstreetmap.de/routed-foot/route/v1/foot/"),
}

data class Destination(
    val pin: Pin,
    val owner: String? = null,
    val site: String? = null,
    val sharedKey: String? = null,
)

data class Road(val points: List<Pos>, val meters: Double, val seconds: Double)

internal data class RouteProgress(val next: Int, val deviation: Double) {
    fun remaining(origin: Pos, points: List<Pos>) = buildList {
        add(origin)
        for (i in next until points.size) add(points[i])
    }
}

// Project onto each segment in local metres, including the antimeridian.
internal fun Road.progress(p: Pos, first: Int = 0): RouteProgress {
    val scale = Math.toRadians(1.0) * 6371008.8
    val east = scale * kotlin.math.cos(Math.toRadians(p.lat))
    var best = Double.POSITIVE_INFINITY
    var next = points.size
    for (i in first until points.lastIndex) {
        val a = points[i]
        val b = points[i + 1]
        val x = Math.IEEEremainder(a.lon - p.lon, 360.0) * east
        val y = (a.lat - p.lat) * scale
        val dx = Math.IEEEremainder(b.lon - a.lon, 360.0) * east
        val dy = (b.lat - a.lat) * scale
        val size = dx * dx + dy * dy
        val t = if (size == 0.0) 1.0 else (-(x * dx + y * dy) / size).coerceIn(0.0, 1.0)
        val distance = (x + t * dx) * (x + t * dx) + (y + t * dy) * (y + t * dy)
        if (distance < best) {
            best = distance
            next = i + if (t == 1.0) 2 else 1
        }
    }
    return RouteProgress(next, kotlin.math.sqrt(best))
}

enum class RoutePhase {
    WAITING,
    LOADING,
    ROAD,
    DIRECT,
}

data class Trip(
    val mode: TravelMode,
    val end: Pos,
    val phase: RoutePhase,
    val road: Road? = null,
    val reason: String? = null,
)

const val OFFLINE_ROUTE = "Çevrimdışı mod: Kuş uçuşu rota gösteriliyor"
const val FAILED_ROUTE = "Yol rotası alınamadı • Kuş uçuşu rota gösteriliyor"

fun osrmUrl(mode: TravelMode, start: Pos, end: Pos): String {
    fun pair(p: Pos) = p.lon.f(6) + "," + p.lat.f(6)
    return mode.endpoint + pair(start) + ";" + pair(end) + "?overview=full&geometries=geojson"
}

internal data class OsrmResponse(val code: String?, val routes: List<OsrmRoute>?)

internal data class OsrmRoute(
    val distance: Double?,
    val duration: Double?,
    val geometry: OsrmLine?,
)

internal data class OsrmLine(val type: String?, val coordinates: List<List<Double>>?)

internal fun parseRoad(json: String): Road {
    val response = Gson().fromJson(json, OsrmResponse::class.java)
    require(response.code == "Ok")
    val r = requireNotNull(response.routes?.firstOrNull())
    val meters = requireNotNull(r.distance)
    val seconds = requireNotNull(r.duration)
    require(meters.isFinite() && meters >= 0 && seconds.isFinite() && seconds >= 0)
    val line = requireNotNull(r.geometry)
    require(line.type == "LineString")
    val pairs = requireNotNull(line.coordinates)
    require(pairs.size in 2..60000)
    return Road(
        pairs.map { pair ->
            require(pair.size >= 2)
            Pos(pair[1], pair[0], time = 0)
        },
        meters,
        seconds,
    )
}

internal interface OsrmApi {
    @Streaming
    @GET
    @Headers(
        "Accept: application/json",
        "User-Agent: MEB-AKUB/2.3.0 (https://github.com/TayTaykir22/meb-akub-gps)",
    )
    suspend fun fetch(@Url url: String): ResponseBody
}

object OsrmClient {
    private val api by lazy {
        val client =
            OkHttpClient.Builder()
                .callTimeout(14, TimeUnit.SECONDS)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(9, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .build()
        Retrofit.Builder()
            .baseUrl("https://router.project-osrm.org/")
            .client(client)
            .build()
            .create(OsrmApi::class.java)
    }
    private val requests = Mutex()
    private var lastStart: Long? = null

    // Public demo servers share a one-request-per-second budget.
    suspend fun road(mode: TravelMode, start: Pos, end: Pos): Road =
        withContext(Dispatchers.IO) {
            requests.withLock {
                val service = api
                lastStart?.let {
                    delay((1100 - (System.nanoTime() - it) / 1000000).coerceAtLeast(0))
                }
                lastStart = System.nanoTime()
                service.fetch(osrmUrl(mode, start, end)).use { body ->
                    val source = body.source()
                    require(!source.request(3000001L))
                    ensureActive()
                    parseRoad(source.readUtf8())
                }
            }
        }
}

// WGS84 geodesic sampled along the ellipsoid, independent of Web Mercator projection.
fun directLine(a: Pos, b: Pos): List<Pos> {
    val inverse = Geodesic.WGS84.Inverse(a.lat, a.lon, b.lat, b.lon)
    val steps = ceil(inverse.s12 / 5000.0).toInt().coerceIn(1, 512)
    return buildList {
        add(a)
        for (i in 1 until steps) {
            val p = Geodesic.WGS84.Direct(a.lat, a.lon, inverse.azi1, inverse.s12 * i / steps)
            add(Pos(p.lat2, p.lon2, time = 0))
        }
        add(b)
    }
}

fun roadDistance(meters: Double) =
    if (meters >= 1000) (meters / 1000).f(2) + " km" else meters.f(0) + " m"

fun roadMinutes(seconds: Double) = ceil(seconds / 60.0).toInt().coerceAtLeast(1).toString() + " dk"
