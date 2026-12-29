package tr.akub.field

import android.content.Context
import android.content.Intent
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.net.URLEncoder

@Composable
fun ImmersiveMap(full: Boolean) {
    val window = LocalActivity.current?.window ?: return
    if (full)
        LifecycleResumeEffect(window) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            val previous = controller.systemBarsBehavior
            val bars = WindowInsetsCompat.Type.systemBars()
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(bars)
            onPauseOrDispose {
                controller.show(bars)
                controller.systemBarsBehavior = previous
            }
        }
}

fun geoQuery(point: Pos, label: String): String {
    val at = point.lat.f(6) + "," + point.lon.f(6)
    val safe = URLEncoder.encode(label.take(100), "UTF-8").replace("+", "%20")
    return "geo:$at?q=$at($safe)"
}

private fun Context.navigate(pin: Pin) {
    try {
        val intent = Intent(Intent.ACTION_VIEW, geoQuery(pin.point, pin.name).toUri())
        startActivity(intent)
    } catch (_: Exception) {
        toast("Harita uygulaması açılamadı")
    }
}

@Composable
fun DirectionActions(vm: FieldModel, d: Destination, fix: Fix?, online: Boolean) {
    var mode by remember { mutableStateOf(TravelMode.DRIVE) }
    val c = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (online) {
            Actions {
                TravelMode.entries.forEach { item ->
                    FilterChip(
                        selected = mode == item,
                        onClick = { mode = item },
                        label = { Text(item.label) },
                    )
                }
            }
            Label("Yol tarifi için başlangıç ve hedef koordinatları OSRM sunucusuna gönderilir.")
        } else Label("Çevrimdışı • Kuş uçuşu yönlendirme", Amber)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ vm.directions(d, mode, fix?.p, online) }, Modifier.weight(1f)) {
                Text("Yol Tarifi", fontWeight = FontWeight.Bold)
            }
            Alt("Hedef") { vm.selectDestination(d) }
        }
        OutlinedButton({ c.navigate(d.pin) }, Modifier.fillMaxWidth()) { Text("Haritalarda Aç") }
        if (fix == null) Label("Yönlendirme için güncel konum bekleniyor", Amber)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MarkerSheet(vm: FieldModel, d: Destination, fix: Fix?, online: Boolean) {
    val pin = d.pin
    ModalBottomSheet(
        onDismissRequest = { vm.detail = null },
        containerColor = Panel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PointIcon(pin.kind)
                Text(
                    pin.name,
                    Modifier.weight(1f),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                IconButton({ vm.detail = null }) { Icon(Icons.Default.Close, "Kapat") }
            }
            val category =
                if (pin.id == 0L && d.site == null && d.owner == null && d.sharedKey == null)
                    "Harita noktası"
                else pin.kind.label
            Label(category + " • " + stamp(pin.point.time), Amber)
            if (pin.kind == Kind.TEAM && stale(pin.point.time, System.currentTimeMillis()))
                Label("Çevrimdışı - Son Konum", Red)
            Text(dd(pin.point))
            if (pin.point.h != null) Label("WGS 84 • " + pin.point.h.f() + " m")
            if (pin.note.isNotBlank())
                Text(pin.note, maxLines = 4, overflow = TextOverflow.Ellipsis)
            DirectionActions(vm, d, fix, online)
        }
    }
}

@Composable
fun MapButton(description: String, action: () -> Unit, icon: @Composable () -> Unit) {
    FilledIconButton(
        action,
        modifier = Modifier.size(48.dp).semantics { contentDescription = description },
        shape = RoundedCornerShape(14.dp),
        colors =
            IconButtonDefaults.filledIconButtonColors(
                containerColor = Panel,
                contentColor = Color.White,
            ),
    ) {
        icon()
    }
}

@Composable
fun MapControls(vm: FieldModel, onCenter: () -> Unit) {
    val full = vm.fullMap
    MapButton(if (full) "Tam Ekrandan Çık" else "Tam Ekran", { vm.fullMap = !full }) {
        Canvas(Modifier.size(24.dp)) {
            val edge = size.width * .43f
            val inner = size.width * .17f
            for (x in listOf(-1, 1)) for (y in listOf(-1, 1)) {
                val corner = if (full) inner else edge
                val end = if (full) edge else inner
                val p = center + Offset(corner * x, corner * y)
                drawLine(
                    Amber,
                    p,
                    center + Offset(end * x, corner * y),
                    2.4.dp.toPx(),
                    StrokeCap.Round,
                )
                drawLine(
                    Amber,
                    p,
                    center + Offset(corner * x, end * y),
                    2.4.dp.toPx(),
                    StrokeCap.Round,
                )
            }
        }
    }
    MapButton("Konumuma git", onCenter) {
        Canvas(Modifier.size(26.dp)) {
            drawCircle(Mint, size.width * .31f, style = Stroke(2.dp.toPx()))
            drawCircle(Mint, size.width * .12f)
            for (v in
                listOf(Offset(1f, 0f), Offset(-1f, 0f), Offset(0f, 1f), Offset(0f, -1f))) drawLine(
                Mint,
                this.center + v * (size.width * .31f),
                this.center + v * (size.width * .47f),
                2.dp.toPx(),
            )
        }
    }
}

@Composable
fun RoutePill(vm: FieldModel, pin: Pin, fix: Fix?, heading: Double?, modifier: Modifier) {
    val plan = vm.trip
    val c = LocalContext.current
    val r = remember(pin.point, fix) { fix?.let { route(it.p, pin.point) } }
    Surface(
        modifier,
        shape = RoundedCornerShape(20.dp),
        color = Ink.copy(alpha = .96f),
        border = BorderStroke(1.dp, if (plan?.road != null) Mint else Amber),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (heading != null && r != null && r.meters >= 1)
                    Text(
                        "➤",
                        Modifier.rotate((r.bearing - heading - 90).toFloat()).padding(end = 4.dp),
                        fontSize = 26.sp,
                        color = Amber,
                    )
                Column(Modifier.weight(1f)) {
                    Text(
                        pin.name,
                        color = Amber,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.Bold,
                    )
                    if (r == null) Label("Güncel konum bekleniyor")
                    else
                        Text(
                            "Kuş uçuşu " +
                                roadDistance(r.meters) +
                                " • " +
                                (if (r.meters < 1) "—" else r.bearing.f() + "°") +
                                " • Δh " +
                                (r.delta?.let { it.f() + " m" } ?: "—"),
                            fontSize = 13.sp,
                        )
                }
                if (plan == null)
                    IconButton({ vm.clearSiteLock() }) { Icon(Icons.Default.Close, "Hedefi bırak") }
            }
            if (plan != null) {
                when (plan.phase) {
                    RoutePhase.WAITING -> Unit
                    RoutePhase.LOADING -> Label("Yol rotası hesaplanıyor…", Mint)
                    RoutePhase.DIRECT -> Label(plan.reason ?: FAILED_ROUTE, Amber)
                    RoutePhase.ROAD ->
                        plan.road?.let {
                            Label(
                                plan.mode.label +
                                    " • Tahmini " +
                                    roadDistance(it.meters) +
                                    " • " +
                                    roadMinutes(it.seconds),
                                Mint,
                            )
                        }
                }
                Actions {
                    TextButton({ vm.clearSiteLock() }) { Text("Rotayı Kapat", color = Amber) }
                    TextButton({ c.navigate(pin) }) { Text("Haritalarda Aç", color = Mint) }
                }
            }
        }
    }
}
