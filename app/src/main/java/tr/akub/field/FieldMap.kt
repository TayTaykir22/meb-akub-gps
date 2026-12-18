package tr.akub.field

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.math.abs
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.modules.OfflineTileProvider
import org.osmdroid.tileprovider.tilesource.*
import org.osmdroid.tileprovider.util.SimpleRegisterReceiver
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.*
import org.osmdroid.views.overlay.gestures.RotationGestureOverlay

fun Pos.geo() = GeoPoint(lat, lon)

fun measure(points: List<Pos>): String {
    val a = area(points)
    return "${abs(a.area).f()} m²  •  ${(abs(a.area)/1e6).f(6)} km²\nÇevre  ${a.perimeter.f()} m"
}

@Composable
fun FieldMap(
    vm: FieldModel,
    data: Dataset,
    members: List<Pin>,
    fix: Fix?,
    sites: List<Worksite>,
    crew: List<Crew>,
    shared: List<DisplayEntry>,
    now: Long,
) {
    val c = LocalContext.current
    val pack = vm.pack.takeIf { vm.local }
    var manual by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var autoCenter by
        remember(pack) {
            mutableStateOf(pack == null && vm.focus == null && fix == null && !vm.drawing)
        }
    val map =
        remember(pack) {
            MapView(c).apply {
                if (pack != null) {
                    val source = OfflineTileProvider(SimpleRegisterReceiver(c), arrayOf(pack.file))
                    source.archives.forEach { it.setIgnoreTileSource(true) }
                    tileProvider = source
                    setTileSource(
                        FileBasedTileSource(
                            pack.file.nameWithoutExtension,
                            0,
                            22,
                            256,
                            ".png",
                            arrayOf("http://localhost"),
                        )
                    )
                    setUseDataConnection(false)
                } else {
                    setTileSource(TileSourceFactory.MAPNIK)
                    overlayManager.tilesOverlay.setColorFilter(TilesOverlay.INVERT_COLORS)
                }
                setMultiTouchControls(true)
                setOnTouchListener { _, _ ->
                    autoCenter = false
                    false
                }
                zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                // OSMDroid applies the online night filter to missing tiles too.
                fun gridColor(argb: Long) = argb.toInt() xor if (pack == null) 0x00ffffff else 0
                overlayManager.tilesOverlay.loadingBackgroundColor = gridColor(0xff101c28)
                overlayManager.tilesOverlay.loadingLineColor = gridColor(0xff1c3040)
                controller.setZoom(
                    pack?.zoom?.toDouble() ?: if (fix != null || vm.focus != null) 16.0 else 6.0
                )
                controller.setCenter((vm.focus ?: pack?.center ?: fix?.p ?: Pos(39.0, 35.0)).geo())
                overlays.add(
                    MapEventsOverlay(
                        object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                                if (vm.drawing && vm.draft.size < 1000)
                                    vm.draft = vm.draft + Pos(p.latitude, p.longitude)
                                else if (!vm.drawing) vm.pending = Pos(p.latitude, p.longitude)
                                return true
                            }

                            override fun longPressHelper(p: GeoPoint) = singleTapConfirmedHelper(p)
                        }
                    )
                )
                overlays.add(RotationGestureOverlay(this))
            }
        }
    LifecycleResumeEffect(map) {
        map.onResume()
        onPauseOrDispose { map.onPause() }
    }
    DisposableEffect(map) { onDispose { map.onDetach() } }
    val here =
        remember(map) {
            Marker(map).apply {
                setTextLabelBackgroundColor(0xff0063bc.toInt())
                setTextLabelForegroundColor(-1)
                setTextLabelFontSize((15 * c.resources.displayMetrics.density).toInt())
                setTextIcon(" ◎ ")
                setAnchor(0.5f, 0.5f)
                setOnMarkerClickListener { _, _ -> false }
            }
        }
    LaunchedEffect(map, vm.focus) {
        vm.focus?.let {
            autoCenter = false
            map.controller.setCenter(it.geo())
            if (pack == null) map.controller.setZoom(16.0)
            vm.focus = null
        }
    }
    val visible = sites.filter(vm::visible)
    val markers = crew.mapNotNull { person -> person.marker(now)?.let { person.owner to it } }
    val staleSms = members.filter { stale(it.point.time, now) }.map { it.id }.toSet()
    LaunchedEffect(map, data, members, vm.draft, vm.drawing, visible, markers, shared, staleSms) {
        val overlays = map.overlays
        if (overlays.size > 2) overlays.subList(2, overlays.size).clear()
        fun line(pts: List<Pos>, color: Int, fill: Boolean) {
            if (pts.size < 2) return
            val geo = pts.map { it.geo() }
            if (fill && pts.size >= 3) {
                overlays.add(
                    Polygon(map).apply {
                        points = geo
                        outlinePaint.color = color
                        outlinePaint.strokeWidth = 6f
                        fillPaint.color = (color and 0xffffff) or 0x44000000
                        setOnClickListener { _, _, _ -> false }
                    }
                )
            } else
                overlays.add(
                    Polyline(map).apply {
                        setPoints(geo)
                        outlinePaint.color = color
                        outlinePaint.strokeWidth = 8f
                        setOnClickListener { _, _, _ -> false }
                    }
                )
        }
        val shapes =
            data.shapes + shared.filter { it.row.kind == "sector" }.mapNotNull { it.packet.sector }
        shapes.forEach {
            line(
                it.points,
                it.path.stage?.color?.toInt() ?: 0xff00b6f5.toInt(),
                it.path.stage != null,
            )
        }
        line(vm.draft, Amber.toArgb(), true)
        fun mark(
            pos: Pos,
            text: String,
            color: Int,
            pin: Pin?,
            owner: String? = null,
            site: Worksite? = null,
            dim: Boolean = false,
        ) {
            overlays.add(
                Marker(map).apply {
                    position = pos.geo()
                    setTextLabelFontSize((15 * c.resources.displayMetrics.density).toInt())
                    setTextLabelBackgroundColor(color)
                    setTextLabelForegroundColor(Ink.toArgb())
                    setTextIcon(" $text ")
                    if (site?.state == SiteState.CLEARED) {
                        val original = (icon as android.graphics.drawable.BitmapDrawable).bitmap
                        val crossed = original.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
                        val paint =
                            android.graphics.Paint().apply {
                                this.color = Ink.toArgb()
                                strokeWidth = 2.4f * c.resources.displayMetrics.density
                            }
                        android.graphics
                            .Canvas(crossed)
                            .drawLine(
                                0f,
                                crossed.height / 2f,
                                crossed.width.toFloat(),
                                crossed.height / 2f,
                                paint,
                            )
                        icon = android.graphics.drawable.BitmapDrawable(c.resources, crossed)
                    }
                    if (dim) alpha = 0.58f
                    setAnchor(0.5f, 0.5f)
                    setOnMarkerClickListener { _, _ ->
                        if (pin != null && !vm.drawing) {
                            vm.lock(pin, owner, site?.id, false)
                            true
                        } else false
                    }
                }
            )
        }
        (data.pins + members).forEach {
            mark(
                it.point,
                if (it.kind == Kind.TEAM)
                    "● " +
                        it.name.take(24) +
                        if (it.id in staleSms) " • Çevrimdışı - Son Konum" else ""
                else it.kind.symbol,
                it.kind.color.toInt(),
                it,
                dim = it.id in staleSms,
            )
        }
        shapes
            .filter { it.path.stage != null && it.points.isNotEmpty() }
            .forEach { s ->
                mark(s.points.first(), s.path.name.take(12), s.path.stage!!.color.toInt(), null)
            }
        shared
            .filter { it.row.kind == "pin" }
            .mapNotNull { it.packet.pin }
            .forEach { p ->
                mark(p.point, "◆ " + p.name.take(18), p.kind.color.toInt(), p.copy(id = 0))
            }
        visible.forEach { s ->
            mark(s.point, "${s.code}  •  ${s.triage}", s.triage.color.toInt(), s.pin(), site = s)
        }
        markers.forEach { (id, pin) ->
            val faded = pin.note.contains("Çevrimdışı - Son Konum")
            mark(
                pin.point,
                "● " + pin.name + if (faded) " • Çevrimdışı - Son Konum" else "",
                Mint.toArgb(),
                pin,
                owner = id,
                dim = faded,
            )
        }
        vm.draft.forEachIndexed { i, p -> mark(p, (i + 1).toString(), Amber.toArgb(), null) }
        overlays.add(here)
        map.invalidate()
    }
    LaunchedEffect(map, fix) {
        if (autoCenter && fix != null && !vm.drawing) {
            autoCenter = false
            map.controller.setZoom(16.0)
            map.controller.setCenter(fix.p.geo())
        }
        here.isEnabled = fix != null
        if (fix != null) here.position = fix.p.geo()
        map.invalidate()
    }
    Column {
        Actions {
            if (!vm.drawing) {
                Btn("Koordinatlar") { vm.tab = 0 }
                Alt("Sektör çiz") { vm.drawing = true }
                Alt("Veri") { vm.tab = 4 }
                Alt("Koordinat gir") { manual = true }
            } else {
                Btn("Kaydet", vm.draft.size >= 3) { saving = true }
                Alt("Koordinat gir") { manual = true }
                Alt("Geri al") { vm.draft = vm.draft.dropLast(1) }
                Alt("İptal") {
                    vm.drawing = false
                    vm.draft = emptyList()
                }
            }
        }
        if (sites.isNotEmpty() && !vm.drawing) SiteFilters(vm)
        if (vm.drawing)
            Label(
                if (vm.draft.size >= 3) measure(vm.draft)
                else "En az üç köşe seçin • ${vm.draft.size} nokta",
                Amber,
            )
        else if (fix == null) Label("İşaret veya çalışma alanı için haritaya dokunun")
        else if (
            vm.target == null &&
                androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp >= 600
        ) {
            val g = remember(fix.p) { grid(fix.p) }
            Column(
                Modifier.fillMaxWidth()
                    .background(Panel)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                listOf("DD" to dd(fix.p), "DMS" to dms(fix.p), "UTM" to g?.utm, "MGRS" to g?.mgrs)
                    .forEach { (type, value) ->
                        if (value != null)
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    type,
                                    Modifier.width(46.dp),
                                    color = Dim,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                Text(
                                    value,
                                    Modifier.weight(1f).clickable { c.copyText(value) },
                                    color =
                                        if (type == "DD") Amber
                                        else androidx.compose.ui.graphics.Color.White,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                )
                                Text(
                                    "SMS",
                                    Modifier.clickable { c.sms("$type • $value") }.padding(4.dp),
                                    color = Mint,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                    }
            }
        } else Label(dd(fix.p) + "  ±" + (fix.accuracy?.toDouble()?.f() ?: "—") + " m")
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
            key(map) {
                AndroidView(factory = { map }, modifier = Modifier.fillMaxSize().clipToBounds())
            }
            Column(
                Modifier.align(Alignment.TopEnd).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Btn("+") { map.controller.zoomIn() }
                Btn("−") { map.controller.zoomOut() }
                Btn("K") { map.mapOrientation = 0f }
                Btn("◎", fix != null) {
                    map.controller.animateTo(fix!!.p.geo())
                    if (map.zoomLevelDouble < 12) map.controller.setZoom(16.0)
                }
            }
            LabelOnMap(
                if (pack == null) "© OpenStreetMap katkıcıları • Önbellek / ağ"
                else "Yerel arşiv • Çevrimdışı"
            )
        }
    }
    if (manual)
        CoordinateDialog({ manual = false }) { p ->
            if (vm.drawing) vm.draft = vm.draft + p else vm.pending = p
            map.controller.setCenter(p.geo())
            manual = false
        }
    if (saving) {
        var name by remember {
            mutableStateOf(
                ('A'..'Z')
                    .firstOrNull { ch -> data.shapes.none { it.path.name == ch.toString() } }
                    ?.toString() ?: ""
            )
        }
        AlertDialog(
            { saving = false },
            title = { Title("Arama alanı") },
            text = {
                Field("Sektör kodu • A, B, C…", name) {
                    name = it.uppercase(java.util.Locale.ROOT).take(3)
                }
            },
            confirmButton = {
                Btn("Kaydet", name.isNotBlank()) {
                    vm.sector(name.trim().take(100))
                    saving = false
                }
            },
            dismissButton = { Alt("Vazgeç") { saving = false } },
        )
    }
}

@Composable
fun BoxScope.LabelOnMap(s: String) {
    Text(
        s,
        Modifier.align(Alignment.BottomStart).background(Ink.copy(alpha = 0.88f)).padding(6.dp),
        color = Dim,
        style = MaterialTheme.typography.labelSmall,
    )
}

@Composable
fun CoordinateDialog(close: () -> Unit, save: (Pos) -> Unit) {
    var lat by remember { mutableStateOf("") }
    var lon by remember { mutableStateOf("") }
    var height by remember { mutableStateOf("") }
    val p =
        runCatching {
                Pos(
                    lat.replace(',', '.').toDouble(),
                    lon.replace(',', '.').toDouble(),
                    height.takeIf { it.isNotBlank() }?.replace(',', '.')?.toDouble(),
                )
            }
            .getOrNull()
    AlertDialog(
        close,
        title = { Title("Ondalık derece • WGS 84") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Field("Enlem (−90 … 90)", lat) { lat = it }
                Field("Boylam (−180 … 180)", lon) { lon = it }
                Field("Elipsoit yüksekliği (m, isteğe bağlı)", height) { height = it }
            }
        },
        confirmButton = { Btn("Ekle", p != null) { save(p!!) } },
        dismissButton = { Alt("İptal", close) },
    )
}

@Composable
fun PinDialog(vm: FieldModel, p: Pos) {
    var kind by remember { mutableStateOf(Kind.INCIDENT) }
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val close = { vm.pending = null }
    AlertDialog(
        close,
        title = { Title("İşaret ekle") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Label(dd(p))
                Label("WGS 84 • ${p.h?.let { it.f()+" m" }?:"Yükseklik bilinmiyor"}")
                Btn("Çalışma alanı ekle") { vm.editNew(p) }
                Kind.entries
                    .filter { it != Kind.TEAM }
                    .forEach { k ->
                        Row(
                            Modifier.fillMaxWidth().clickable { kind = k },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(kind == k, { kind = k })
                            Text(k.label, color = androidx.compose.ui.graphics.Color(k.color))
                        }
                    }
                Field("Ad (isteğe bağlı)", name) { name = it }
                Field("Not", note) { note = it }
            }
        },
        confirmButton = {
            Btn("Kaydet") {
                vm.save(Pin(name.trim().take(100).ifBlank { kind.label }, kind, p, note))
            }
        },
        dismissButton = { Alt("İptal", close) },
    )
}
