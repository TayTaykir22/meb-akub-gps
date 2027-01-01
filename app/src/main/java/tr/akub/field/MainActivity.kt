package tr.akub.field

import android.Manifest
import android.content.*
import android.hardware.GeomagneticField
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.*
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay

val Amber = Color(0xffffb34c)
val Mint = Color(0xff5ce0ba)
val Dim = Color(0xffb1becb)
val Ink = Color(0xff090e13)
val Panel = Color(0xff141e28)
val Red = Color(0xffff7884)
val scheme =
    darkColorScheme(
        primary = Amber,
        onPrimary = Ink,
        secondary = Mint,
        background = Ink,
        surface = Panel,
        surfaceVariant = Color(0xff22303d),
        onSurface = Color.White,
        onBackground = Color.White,
        onSurfaceVariant = Dim,
        secondaryContainer = Amber,
        onSecondaryContainer = Ink,
        error = Red,
    )

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent { MaterialTheme(colorScheme = scheme) { Console(viewModel()) } }
    }
}

fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

fun Context.copyText(s: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("AKUB", s))
    if (Build.VERSION.SDK_INT < 33) toast("Kopyalandı")
}

fun Context.sms(s: String) {
    runCatching {
            startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")).putExtra("sms_body", s))
        }
        .onFailure { toast("SMS uygulaması bulunamadı") }
}

@Composable
fun Label(s: String, tint: Color = Dim) =
    Text(s, color = tint, fontSize = 13.sp, fontWeight = FontWeight.Medium)

@Composable fun Title(s: String) = Text(s, fontSize = 21.sp, fontWeight = FontWeight.Bold)

@Composable
fun Block(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(16.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
fun Actions(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
fun Btn(s: String, active: Boolean = true, click: () -> Unit) {
    Button(onClick = click, enabled = active, shape = RoundedCornerShape(12.dp)) {
        Text(s, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun Alt(s: String, click: () -> Unit) {
    OutlinedButton(onClick = click, shape = RoundedCornerShape(12.dp)) { Text(s) }
}

@Composable
fun Field(label: String, v: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        v,
        { onChange(it.take(512)) },
        Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
    )
}

@Composable
fun Console(vm: FieldModel) {
    val c = LocalContext.current
    val gps = vm.gps
    var allowed by remember { mutableStateOf(c.precise()) }
    val permissions =
        rememberLauncherForActivityResult(RequestMultiplePermissions()) {
            allowed = c.precise()
            gps.refresh.value++
        }
    LifecycleResumeEffect(Unit) {
        if (allowed != c.precise()) {
            allowed = c.precise()
            gps.refresh.value++
        }
        onPauseOrDispose {}
    }
    val notice = rememberLauncherForActivityResult(RequestPermission()) { if (allowed) vm.track() }
    val tracking by gps.recording.collectAsStateWithLifecycle()
    val toggle: () -> Unit = {
        if (
            tracking == null &&
                Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        )
            notice.launch(Manifest.permission.POST_NOTIFICATIONS)
        else vm.track()
    }
    val last by gps.fix.collectAsStateWithLifecycle()
    val enabled by gps.enabled.collectAsStateWithLifecycle()
    val online by gps.online.collectAsStateWithLifecycle()
    val error by gps.error.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val reports by vm.reports.collectAsStateWithLifecycle()
    val members = remember(reports) { reports.distinctBy { it.member }.map { it.pin() } }
    val sensors by vm.compass.collectAsStateWithLifecycle()
    val live by
        produceState<Fix?>(null, last, allowed, online) {
            while (true) {
                value = last?.takeIf { allowed && it.fresh() && (it.raw || online) }
                delay(1000)
            }
        }
    val f = live
    val declination =
        remember(f) {
            f?.p?.let {
                GeomagneticField(it.lat.toFloat(), it.lon.toFloat(), it.h?.toFloat() ?: 0f, it.time)
                    .declination
            }
        }
    val heading =
        if (declination != null && sensors.magnetic != null && !sensors.unreliable)
            wrap(sensors.magnetic!! + declination)
        else null
    LaunchedEffect(error) {
        if (error.isNotBlank()) {
            c.toast(error)
            gps.error.value = ""
        }
    }
    val sites by vm.sites.collectAsStateWithLifecycle()
    val room by vm.sync.room.collectAsStateWithLifecycle()
    val networkAvailable by vm.sync.online.collectAsStateWithLifecycle()
    val full = vm.fullMap && vm.tab == 1
    ImmersiveMap(full)
    UpdatePrompt(
        vm,
        networkAvailable,
        room.isEmpty() &&
            !full &&
            vm.detail == null &&
            tracking == null &&
            vm.tab == 1 &&
            !vm.drawing &&
            vm.siteEditor == null &&
            vm.pending == null &&
            vm.target == null &&
            !vm.busy,
    )
    val path by vm.sync.route.collectAsStateWithLifecycle()
    val confirmed by vm.sync.confirmed.collectAsStateWithLifecycle()
    val queueSize by vm.sync.queued.collectAsStateWithLifecycle()
    val rawEntries by vm.sync.entries.collectAsStateWithLifecycle()
    val entries = remember(rawEntries, room) { rawEntries.filter { it.row.room == room } }
    val crew = remember(entries) { crews(entries) }
    val sharing by vm.sync.sharing.collectAsStateWithLifecycle()
    val now by
        produceState(System.currentTimeMillis()) {
            while (true) {
                value = System.currentTimeMillis()
                delay(5000)
            }
        }
    val shared =
        remember(entries, data) {
            entries.filter {
                it.row.owner != "self" &&
                    (it.packet.sector == null ||
                        data.shapes.none { shape -> shape.path.name == it.packet.sector.path.name })
            }
        }
    val allSites =
        remember(sites, shared) {
            val patches = shared.mapNotNull { it.packet.sec }.associateBy { it.code }
            (sites + shared.filter { it.row.kind == "site" }.mapNotNull { it.packet.site }).map { site ->
                val patch = patches[site.code]
                if (patch == null || patch.point.time <= site.modified) site
                else site.copy(asr=patch.asr, triage=patch.triage, state=patch.state,
                    point=patch.point, modified=patch.point.time)
            }
        }
    LaunchedEffect(vm.targetSite, allSites) {
        val selected = vm.targetSite
        if (selected != null && allSites.none { it.id == selected }) vm.clearSiteLock()
    }
    val names = listOf("Harita", "Sektörler", "Ekip", "Hava Durumu")
    val tabs = listOf(1, 2, 3, 5)
    BackHandler(full || vm.tab != 1 || vm.target != null) {
        if (full) vm.fullMap = false else if (vm.tab != 1) vm.tab = 1 else vm.clearSiteLock()
    }
    val icons =
        listOf(
            Icons.Default.Place,
            Icons.AutoMirrored.Filled.List,
            Icons.Default.Person,
            Icons.Default.Star,
        )
    val selected =
        vm.target?.let { lock ->
            when {
                vm.targetOwner != null -> crew.find { it.owner == vm.targetOwner }?.marker(now)
                vm.targetSite != null -> allSites.find { it.id == vm.targetSite }?.pin()
                vm.targetSharedKey != null ->
                    shared.find { it.row.key == vm.targetSharedKey }?.packet?.let { it.sec?.pin() ?: it.pin }
                lock.id > 0 -> data.pins.find { it.id == lock.id && it.roomId == lock.roomId }
                lock.id < 0 -> members.find { it.name == lock.name }
                else -> lock
            }
        }
    LaunchedEffect(selected, f, networkAvailable, vm.trip?.phase) {
        if (selected != null) vm.updateRoute(f?.p, selected.point, networkAvailable)
        else if (vm.target != null && (vm.trip != null || vm.targetSharedKey != null || (vm.target?.id ?: 0L) > 0L)) {
            vm.clearSiteLock()
            vm.message("Hedef artık paylaşılmıyor • Rota kapatıldı")
        }
    }
    Scaffold(
        contentWindowInsets =
            if (full) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        containerColor = Ink,
        bottomBar = {
            AnimatedVisibility(visible = !full) {
                NavigationBar(containerColor = Panel, tonalElevation = 0.dp) {
                    names.forEachIndexed { i, s ->
                        NavigationBarItem(
                            tabs[i] == vm.tab || (vm.tab in listOf(0, 4) && i == 0),
                            { vm.tab = tabs[i] },
                            icon = { if (i == 3) WeatherIcon() else Icon(icons[i], null) },
                            label = { Text(s, maxLines = 2, fontSize = 11.sp) },
                        )
                    }
                }
            }
        },
    ) { inset ->
        Column(Modifier.padding(inset).fillMaxSize()) {
            androidx.compose.animation.AnimatedVisibility(visible = !full) {
                Column {
                    if (room.isNotBlank()) ModeBadge(vm.sync, room)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            androidx.compose.ui.res.painterResource(R.drawable.emblem),
                            null,
                            Modifier.size(48.dp).clip(CircleShape),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                "MEB AKUB",
                                letterSpacing = 2.sp,
                                fontWeight = FontWeight.Black,
                                fontSize = 18.sp,
                            )
                            if (room.isNotEmpty())
                                Label(
                                    path.title +
                                        if (queueSize > 0 || path == Pathway.OFF) " ($queueSize)"
                                        else "",
                                    if (path == Pathway.OFF) Amber else Mint,
                                )
                            Label("Kilitli • "+vm.sync.transport.label)
                            if (!vm.sync.meshOnly && room.isNotBlank()) Label("Son Firebase onayı • " +
                                (confirmed?.takeIf { it.first==room }?.second?.let { stamp(it) } ?: "—"))
                            Label(
                                when {
                                    f == null -> "Konum bekleniyor"
                                    f.raw -> "GNSS • Uydu"
                                    else -> "Konum • Birleşik"
                                },
                                if (f != null) Mint else Amber,
                            )
                        }
                        if (allowed)
                            OutlinedButton(onClick = toggle) {
                                Text(
                                    if (tracking != null) "■  İzi durdur" else "●  İz kaydı",
                                    color = if (tracking != null) Red else Amber,
                                )
                            }
                    }
                    if (!allowed)
                        Actions {
                            Btn("Hassas konuma izin ver") {
                                permissions.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    )
                                )
                            }
                            Alt("Ayarlar") {
                                c.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${c.packageName}"),
                                    )
                                )
                            }
                        }
                    else if (!enabled)
                        TextButton({
                            c.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }) {
                            Text("GPS kapalı • Konum ayarlarını aç")
                        }
                    if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (sharing)
                        TextButton({ vm.sync.stopSharing() }) {
                            Text("● Konum paylaşımı açık • Durdur", color = Red)
                        }
                    if (vm.target != null && (vm.tab == 0 || vm.tab == 1 && vm.trip == null)) {
                        if (selected != null) Hud(selected, f, heading) { vm.clearSiteLock() }
                        else
                            TextButton({ vm.clearSiteLock() }) {
                                Text("Hedef artık paylaşılmıyor • Kapat")
                            }
                    }
                }
            }
            Box(Modifier.weight(1f)) {
                when (vm.tab) {
                    0 -> Dashboard(vm, f, sensors, heading)
                    1 ->
                        FieldMap(
                            vm,
                            data,
                            members,
                            f,
                            allSites,
                            crew,
                            shared,
                            now,
                            selected,
                            heading,
                            networkAvailable,
                        )
                    2 -> Records(vm, data, tracking, sites, room, entries, now)
                    3 -> TeamRoom(vm, reports, f, entries, crew, now)
                    5 -> WeatherScreen(vm, f)
                    else -> Files(vm)
                }
            }
        }
    }
    vm.pending?.let { PinDialog(vm, it, f, networkAvailable) }
    vm.detail?.let { d ->
        val latest =
            when {
                d.owner != null -> crew.find { it.owner == d.owner }?.marker(now)
                d.site != null -> allSites.find { it.id == d.site }?.pin()
                d.sharedKey != null -> shared.find { it.row.key == d.sharedKey }?.packet?.let { it.sec?.pin() ?: it.pin }
                d.pin.id > 0 -> data.pins.find { it.id == d.pin.id && it.roomId == d.pin.roomId }
                d.pin.id < 0 -> members.find { it.name == d.pin.name }
                else -> d.pin
            }
        if (latest != null) MarkerSheet(vm, d.copy(pin = latest), f, networkAvailable)
        else
            LaunchedEffect(d) {
                vm.detail = null
                vm.message("Hedef artık paylaşılmıyor")
            }
    }
    vm.siteEditor?.let { site -> key(site.id) { SiteEditor(vm, site, data, room) } }
}

@Composable
fun Hud(pin: Pin, f: Fix?, heading: Double?, close: () -> Unit) {
    val r = remember(pin, f) { f?.let { route(it.p, pin.point) } }
    Row(
        Modifier.fillMaxWidth().background(Color(0xff222b34)).padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (heading != null && r != null && r.meters >= 1)
            Text(
                "➤",
                fontSize = 38.sp,
                color = Amber,
                modifier = Modifier.rotate((r.bearing - heading - 90).toFloat()),
            )
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Label(pin.name + " • " + stamp(pin.point.time), Amber)
            if (r != null) {
                Text(
                    (if (r.meters >= 1000) "${(r.meters/1000).f(2)} km" else "${r.meters.f()} m") +
                        "  •  ${if(r.meters<1) "—" else r.bearing.f()+"°"}  •  Δh ${r.delta?.let { it.f()+" m" }?:"—"}",
                    fontWeight = FontWeight.Bold,
                )
                if (heading == null) Label("Pusula hazır değil • Telefonu düz tutun")
            } else Label("Güncel konum bekleniyor")
            if (pin.note.isNotBlank()) Text(pin.note, maxLines = 2, fontSize = 13.sp)
        }
        IconButton(close) { Icon(Icons.Default.Close, "Hedefi bırak") }
    }
}

@Composable
fun Dashboard(vm: FieldModel, f: Fix?, s: Compass, b: Double?) {
    val sat by vm.gps.sats.collectAsStateWithLifecycle()
    val c = LocalContext.current
    val p = f?.p
    val g = remember(p) { p?.let(::grid) }
    Page {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Title("Koordinatlar")
            Spacer(Modifier.weight(1f))
            Label("WGS 84", Mint)
        }
        Block {
            if (p == null) {
                Text("Güncel konum yok", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Label(
                    "Açık gökyüzü altında hassas konum bekleyin. 15 saniyeden eski ölçümler kullanılmaz."
                )
            } else {
                listOf(
                        "Ondalık derece" to dd(p),
                        "Derece • Dakika • Saniye" to dms(p),
                        "UTM" to g?.utm,
                        "MGRS" to g?.mgrs,
                    )
                    .forEachIndexed { i, (name, v) ->
                        if (i > 0) HorizontalDivider(color = Color(0xff2c3b48))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(
                                Modifier.weight(1f).clickable(enabled = v != null) {
                                    c.copyText(v!!)
                                }
                            ) {
                                Label(name)
                                Text(
                                    if (i == 0) v!!.replace(", ", ",\n")
                                    else v ?: "UTM kapsamı dışında",
                                    color = if (i == 0) Amber else Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = if (i == 0) 23.sp else 16.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            if (v != null) TextButton({ c.sms("$name • $v") }) { Text("SMS") }
                        }
                    }
                Label("Kopyalamak için koordinata dokunun")
                Label(stamp(p.time), Mint)
            }
        }
        Actions {
            Btn("İşaret ekle", p != null) { vm.pending = p }
            Alt("Haritada gör") {
                vm.focus = p
                vm.tab = 1
            }
        }
        Block {
            Title("Uydu ve hareket")
            Metrics(
                "Yatay doğruluk",
                f?.accuracy?.let { "±${it.toDouble().f()} m" },
                "Kullanılan / Görülen",
                sat?.let { "${it.first} / ${it.second}" },
            )
            Metrics(
                "Hız",
                f?.speed?.let { "${it.f()} km/sa" },
                "Basınç",
                s.pressure?.let { "${it.toDouble().f()} hPa" },
            )
            Metrics(
                "Manyetik kuzey",
                s.magnetic?.let { it.f() + "°" },
                "Gerçek kuzey",
                b?.let { it.f() + "°" },
            )
            if (s.unreliable) Label("Pusulayı kalibre edin • Metalden uzaklaşın", Amber)
        }
        Block {
            Title("Yükseklik (Rakım)")
            val offset = p?.let { vm.geoid?.offset(it) }
            Metrics(
                "Elipsoit • WGS 84",
                p?.h?.let { it.f() + " m" },
                "Deniz seviyesi",
                if (p?.h != null && offset != null) (p.h - offset).f() + " m" else null,
            )
            Metrics(
                "Düşey doğruluk",
                f?.vertical?.let { "±${it.toDouble().f()} m" },
                "Jeoit • EGM96",
                offset?.let { it.f() + " m" },
            )
        }
    }
}

@Composable
fun Metrics(a: String, x: String?, b: String, y: String?) {
    Row {
        listOf(a to x, b to y).forEach { (k, v) ->
            Column(Modifier.weight(1f)) {
                Label(k)
                Text(v ?: "—", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun ModeBadge(repo: TeamSyncRepository, room: String) {
    val current by repo.operation.collectAsStateWithLifecycle()
    val op = current?.takeIf { it.room == room }
    val (text, color) =
        when (op?.mode) {
            OperationMode.DRILL -> "TATBİKAT MODU" to Color(0xffffbf32)
            OperationMode.REAL -> "GERÇEK OPERASYON" to Color(0xffff5264)
            null -> "MOD DOĞRULANMADI • SİLME KAPALI" to Dim
        }
    Text(
        text + if (op?.writable() == false) " • ARŞİV (SALT OKUNUR)" else if (op?.joined == false && op.mode != null) " • Onay bekliyor" else "",
        modifier =
            Modifier.fillMaxWidth().background(color).padding(horizontal = 12.dp, vertical = 3.dp),
        color = Color.Black,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp,
    )
}
