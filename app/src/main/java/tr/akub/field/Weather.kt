package tr.akub.field

import android.content.Context
import android.net.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.gson.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*

@Composable
fun WeatherIcon() {
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        drawCircle(tint, 5.dp.toPx())
        repeat(8) { i ->
            val angle = i * Math.PI / 4
            val ray =
                androidx.compose.ui.geometry.Offset(
                    kotlin.math.cos(angle).toFloat(),
                    kotlin.math.sin(angle).toFloat(),
                )
            drawLine(tint, center + ray * 7.dp.toPx(), center + ray * 10.dp.toPx(), 2.dp.toPx())
        }
    }
}

fun connectivity(context: Context) =
    callbackFlow {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            fun check() {
                trySend(
                    cm.getNetworkCapabilities(cm.activeNetwork)
                        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                )
            }
            val cb =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) = check()

                    override fun onLost(network: Network) = check()
                }
            cm.registerDefaultNetworkCallback(cb)
            check()
            awaitClose { cm.unregisterNetworkCallback(cb) }
        }
        .distinctUntilChanged()

private const val METRICS =
    "temperature_2m,apparent_temperature,relative_humidity_2m,wind_speed_10m,wind_direction_10m,surface_pressure,weather_code"

interface OpenMeteoService {
    @GET("v1/forecast")
    suspend fun forecast(
        @Query("latitude") lat: Double,
        @Query("longitude") lon: Double,
        @Query("current") current: String = METRICS,
        @Query("hourly") hourly: String = "$METRICS,precipitation_probability",
        @Query("forecast_hours") hours: Int = 24,
        @Query("timeformat") time: String = "unixtime",
        @Query("wind_speed_unit") wind: String = "kmh",
    ): JsonObject
}

data class Conditions(
    val time: Long,
    val temp: Double,
    val feels: Double,
    val humidity: Int,
    val rain: Int,
    val wind: Double,
    val direction: Double,
    val pressure: Double,
    val code: Int,
)

data class Forecast(val now: Conditions, val hours: List<Conditions>)

fun parseWeather(json: JsonObject): Forecast {
    fun read(o: JsonObject, i: Int?, rain: Int? = null): Conditions {
        fun n(key: String): Double {
            val item = if (i == null) o[key] else o.getAsJsonArray(key)[i]
            return item.asDouble.also { require(it.isFinite()) }
        }
        return Conditions(
                (n("time") * 1000).toLong(),
                n("temperature_2m"),
                n("apparent_temperature"),
                n("relative_humidity_2m").toInt(),
                rain ?: n("precipitation_probability").toInt(),
                n("wind_speed_10m"),
                n("wind_direction_10m"),
                n("surface_pressure"),
                n("weather_code").toInt(),
            )
            .also {
                require(
                    it.rain in 0..100 &&
                        it.humidity in 0..100 &&
                        it.wind >= 0 &&
                        it.direction in 0.0..360.0
                )
            }
    }
    val hours = (0..23).map { read(json.getAsJsonObject("hourly"), it) }
    require(hours.zipWithNext().all { (a, b) -> b.time - a.time == 3600000L })
    return Forecast(read(json.getAsJsonObject("current"), null, hours.first().rain), hours)
}

fun advisories(c: Conditions) = buildList {
    if (c.wind > 35) add("Yüksek Rüzgar Uyarısı")
    if (c.temp < 4) add("Hipotermi Riski")
    if (c.rain > 60) add("Yağış Bekleniyor")
}

fun conditionLabel(code: Int) =
    when (code) {
        0 -> "Açık"
        1,
        2 -> "Parçalı bulutlu"
        3 -> "Kapalı"
        45,
        48 -> "Sisli"
        in 51..55 -> "Çisenti"
        56,
        57,
        66,
        67 -> "Donan yağış"
        in 61..65 -> "Yağmurlu"
        in 71..77,
        85,
        86 -> "Karlı"
        in 80..82 -> "Sağanak"
        95,
        96,
        99 -> "Gök gürültülü fırtına"
        else -> "Durum bilinmiyor"
    }

class WeatherRepository(private val dao: CoordinationDao) {
    private val api by lazy {
        Retrofit.Builder()
            .baseUrl("https://api.open-meteo.com/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(OpenMeteoService::class.java)
    }
    val cache = dao.weather()

    suspend fun update(p: Pos) =
        withContext(Dispatchers.IO) {
            val response = api.forecast(p.lat, p.lon)
            parseWeather(response)
            dao.cache(
                WeatherCache(1, p.lat, p.lon, System.currentTimeMillis(), response.toString())
            )
        }
}

@Composable
fun WeatherScreen(vm: FieldModel, fix: Fix?) {
    val cached by vm.weather.cache.collectAsStateWithLifecycle(initialValue = null)
    val online by vm.app.sync.online.collectAsStateWithLifecycle()
    val row = cached
    val forecast =
        remember(row) {
            row?.let {
                runCatching { parseWeather(JsonParser.parseString(it.body).asJsonObject) }
                    .getOrNull()
            }
        }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var trigger by remember { mutableIntStateOf(0) }
    val latest by rememberUpdatedState(fix)
    val distance =
        remember(row, fix) {
            if (row != null && fix != null) route(fix.p, Pos(row.latitude, row.longitude)).meters
            else null
        }
    val far = (distance ?: 0.0) > 3000
    LaunchedEffect(online, fix != null, trigger, far) {
        if (!online || fix == null) return@LaunchedEffect
        var force = trigger > 0
        while (isActive) {
            val p = latest?.p
            if (
                p != null &&
                    (force ||
                        far ||
                        row == null ||
                        System.currentTimeMillis() - row.fetched !in 0..900000)
            ) {
                busy = true
                try {
                    vm.weather.update(p)
                    failed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed = true
                } finally {
                    busy = false
                }
            }
            force = true
            delay(900000)
        }
    }
    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Title("Hava Durumu")
                    Label("Open-Meteo • Model tahmini")
                }
                Btn(if (busy) "Alınıyor" else "Yenile", online && fix != null && !busy) {
                    trigger++
                }
            }
            if (fix == null) Label("Güncel konum bekleniyor", Amber)
            if (failed) Label("Tahmin alınamadı • Son kayıt gösteriliyor", Red)
            if (row != null) {
                Label(
                    (if (!online) "Çevrimdışı Önbellek - Son güncelleme: "
                    else "Son güncelleme: ") + stamp(row.fetched),
                    if (!online || failed) Amber else Mint,
                )
                Label(dd(Pos(row.latitude, row.longitude)))
                if (far) Label("Önbellek konumunuza ${(distance!!/1000).f()} km uzaklıkta", Red)
            } else Label(if (!online) "Çevrimdışı • Kayıt bulunamadı" else "Henüz tahmin yok")
        }
        if (forecast != null) {
            item {
                val c = forecast.now
                val warnings = (listOf(c) + forecast.hours).flatMap(::advisories).distinct()
                if (warnings.isNotEmpty())
                    Block {
                        Label("SAHA UYARILARI • TAHMİN DÖNEMİ", Amber)
                        warnings.forEach { s ->
                            val first = (listOf(c) + forecast.hours).first { s in advisories(it) }
                            Text(
                                "▲  $s • ${hour(first.time)}",
                                color = Amber,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
            }
            item { Reading(forecast.now, true) }
            item {
                Title("Saatlik tahmin • 24 saat")
                Label("Cihaz saati • Ok rüzgarın estiği yönü, derece geldiği yönü gösterir.")
            }
            items(forecast.hours, key = { it.time }) { Reading(it, false) }
        }
        item {
            Label(
                "Hava sekmesi açıkken güncel koordinatlar tahmin için Open-Meteo’ya gönderilir. Tahminler anlık saha ölçümü değildir. © Open-Meteo • CC BY 4.0"
            )
        }
    }
}

private fun hour(t: Long) =
    Instant.ofEpochMilli(t)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd.MM HH:mm"))

@Composable
private fun Reading(c: Conditions, primary: Boolean) {
    Block {
        Label(
            (if (primary) "Güncel • " else "") + hour(c.time) + "   " + conditionLabel(c.code),
            Mint,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${c.temp.f()} °C",
                fontSize = if (primary) 32.sp else 21.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            Text(
                "↑",
                Modifier.rotate((c.direction + 180).toFloat()),
                color = Amber,
                fontSize = 24.sp,
            )
            Text("  ${c.wind.f()} km/sa • ${c.direction.f(0)}°")
        }
        Text("Hissedilen ${c.feels.f()} °C   •   Nem %${c.humidity}")
        Label("Yağış olasılığı %${c.rain}   •   ${c.pressure.f()} hPa")
        if (!primary) advisories(c).forEach { Label(it, Amber) }
    }
}
