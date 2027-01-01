package tr.akub.field

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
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
import org.osmdroid.util.BoundingBox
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
    selected: Pin?,
    heading: Double?,
    online: Boolean,
) {
    val c = LocalContext.current
    val pack = vm.pack?.takeIf { (vm.local || !online) && it.file.isFile }
    val previous=remember { arrayOfNulls<MapView>(1) }
    var legend by remember { mutableStateOf(false) }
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
                    setUseDataConnection(online)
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
                val old=previous[0]
                if (old!=null && vm.focus==null) {
                    autoCenter=false
                    controller.setZoom(old.zoomLevelDouble)
                    controller.setCenter(old.mapCenter)
                    mapOrientation=old.mapOrientation
                } else {
                    controller.setZoom(pack?.zoom?.toDouble() ?: if (fix != null || vm.focus != null) 16.0 else 6.0)
                    controller.setCenter((vm.focus ?: pack?.center ?: fix?.p ?: Pos(39.0, 35.0)).geo())
                }
                previous[0]=this
                overlays.add(
                    MapEventsOverlay(
                        object : MapEventsReceiver {
                            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                                if (vm.drawing && vm.draft.size < 1000)
                                    vm.vertex(Pos(p.latitude, p.longitude))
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
    LaunchedEffect(map,online) { map.setUseDataConnection(online && pack==null) }
    var coverage by remember(map) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(map) {
        if (pack==null) return@LaunchedEffect
        var last:Pair<Int,List<Pos>>?=null
        while (true) {
            kotlinx.coroutines.delay(800)
            if (map.width<=0 || map.height<=0) continue
            val z=map.zoomLevelDouble.toInt()
            val samples=listOf(0,map.width/2,map.width-1).flatMap { x ->
                listOf(0,map.height/2,map.height-1).map { y ->
                    val pt=map.projection.fromPixels(x,y)
                    Pos(pt.latitude,pt.longitude,time=0)
                }
            }
            if (last==(z to samples)) continue
            last=z to samples
            coverage=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { pack.covers(z,samples) }.getOrDefault(false)
            }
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
    val full = vm.fullMap
    val plan = vm.trip
    val direct = plan?.phase == RoutePhase.DIRECT
    val routePoints = if (plan?.road != null) vm.remainingRoad else
        remember(direct, fix?.p, selected?.point) {
            if (direct && fix != null && selected != null) directLine(fix.p, selected.point)
            else emptyList()
        }
    // Update the route independently of the expensive marker and polygon rebuilds.
    val strokes =
        remember(map) {
            listOf(9f to Ink, 5f to Mint).map { (width, color) ->
                Polyline(map).apply {
                    outlinePaint.color = color.toArgb()
                    outlinePaint.strokeWidth = width * c.resources.displayMetrics.density
                    outlinePaint.strokeJoin = android.graphics.Paint.Join.ROUND
                    outlinePaint.strokeCap = android.graphics.Paint.Cap.ROUND
                    setOnClickListener { _, _, _ -> false }
                    isEnabled = false
                }
            }
        }
    LaunchedEffect(map, routePoints, direct) {
        strokes.forEachIndexed { index, stroke ->
            stroke.isEnabled = routePoints.size >= 2
            if (stroke.isEnabled) {
                stroke.setPoints(routePoints.map { it.geo() })
                if (index == 1) stroke.outlinePaint.color = (if (direct) Amber else Mint).toArgb()
                val unit = c.resources.displayMetrics.density
                stroke.outlinePaint.pathEffect =
                    if (direct)
                        android.graphics.DashPathEffect(floatArrayOf(12 * unit, 9 * unit), 0f)
                    else null
            }
        }
        map.invalidate()
    }
    // Fit once per route. Live fixes should never undo a manual pan.
    LaunchedEffect(plan, routePoints.isNotEmpty()) {
        if (routePoints.size < 2) return@LaunchedEffect
        autoCenter = false
        withFrameNanos {}
        val pts = (routePoints + listOfNotNull(fix?.p, selected?.point)).map { it.geo() }
        val bounds = BoundingBox.fromGeoPoints(pts)
        val padding =
            minOf(
                (100 * c.resources.displayMetrics.density).toInt(),
                minOf(map.height, map.width) / 3,
            )
        if (bounds.latitudeSpan < 0.00001 && bounds.longitudeSpanWithDateLine < 0.00001) {
            map.controller.setCenter(pts.first())
            map.controller.setZoom(18.0)
        } else if (padding > 0) map.zoomToBoundingBox(bounds, true, padding, 18.0, 450L)
    }
    val visible = sites.filter(vm::visible)
    val markers = crew.mapNotNull { person -> person.marker(now)?.let { person.owner to it } }
    val staleSms = members.filter { stale(it.point.time, now) }.map { it.id }.toSet()
    LaunchedEffect(
        map,
        data,
        members,
        vm.draft,
        vm.drawing,
        visible,
        markers,
        shared,
        staleSms,
        plan,
    ) {
        val overlays = map.overlays
        if (overlays.size > 2) overlays.subList(2, overlays.size).clear()
        val icons=mutableMapOf<Kind,android.graphics.Bitmap>()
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
        overlays.addAll(strokes)
        fun mark(
            pos: Pos,
            text: String,
            color: Int,
            pin: Pin?,
            owner: String? = null,
            site: Worksite? = null,
            dim: Boolean = false,
            sharedKey: String? = null,
        ) {
            overlays.add(
                Marker(map).apply {
                    position = pos.geo()
                    setTextLabelFontSize((15 * c.resources.displayMetrics.density).toInt())
                    setTextLabelBackgroundColor(color)
                    setTextLabelForegroundColor(Ink.toArgb())
                    if (pin!=null && pin.kind in pointPaths) {
                        val bitmap=icons.getOrPut(pin.kind) { pin.kind.pointBitmap((34*c.resources.displayMetrics.density).toInt()) }
                        icon=android.graphics.drawable.BitmapDrawable(c.resources,bitmap)
                        setAnchor(0.5f,0.5f)
                        title=pin.name
                    } else setTextIcon(" $text ")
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
                            vm.detail = Destination(pin, owner, site?.id, sharedKey)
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
            .filter { e -> e.row.kind=="pin" || (e.row.kind=="sec" && sites.none { it.code==e.packet.sec?.code }) }
            .forEach { entry ->
                val p = entry.packet.sec?.pin() ?: entry.packet.pin ?: return@forEach
                mark(
                    p.point,
                    (if (entry.packet.sec!=null) "LoRa " else "◆ ") + p.name.take(18),
                    (entry.packet.sec?.triage?.color ?: p.kind.color).toInt(),
                    p.copy(id = 0),
                    sharedKey = entry.row.key,
                )
            }
        if (
            plan != null &&
                vm.targetSite == null &&
                vm.targetOwner == null &&
                vm.targetSharedKey == null
        ) {
            vm.target?.takeIf { it.id == 0L }?.let { mark(it.point, "⚑", Amber.toArgb(), it) }
        }
        visible.forEach { s ->
            mark(s.point, "${s.code}  •  ${s.triage}", s.triage.color.toInt(), s.pin(), site = s)
        }
        markers.forEach { (id, pin) ->
            val faded = stale(pin.point.time, now)
            mark(
                pin.point,
                "● " + pin.name + if (faded) " • Çevrimdışı - Son Konum" else "",
                (if (faded) Dim else Mint).toArgb(),
                pin,
                owner = id,
                dim = faded,
            )
        }
        vm.draft.forEachIndexed { i, p -> mark(p, (i + 1).toString(), Amber.toArgb(), null) }
        overlays.add(here)
        map.invalidate()
    }
    val cursor = remember(map) {
        val size = (36 * c.resources.displayMetrics.density).toInt()
        val image = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(image)
        canvas.scale(size / 36f, size / 36f)
        val path = android.graphics.Path().apply {
            moveTo(18f, 3f); lineTo(31f, 31f); lineTo(18f, 25f); lineTo(5f, 31f); close()
        }
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.color = -1
        paint.strokeWidth = 3f
        paint.strokeJoin = android.graphics.Paint.Join.ROUND
        paint.style = android.graphics.Paint.Style.FILL_AND_STROKE
        canvas.drawPath(path, paint)
        paint.color = 0xff0063bc.toInt()
        paint.style = android.graphics.Paint.Style.FILL
        canvas.drawPath(path, paint)
        android.graphics.drawable.BitmapDrawable(c.resources, image)
    }
    val dot = remember(here) { here.icon }
    val navigating = plan != null
    val direction = if (navigating) fix?.bearing?.takeIf { (fix.speed ?: 0.0) > 2.0 }
        ?: heading ?: fix?.bearing ?: 0.0 else 0.0
    LaunchedEffect(map, navigating, direction) {
        here.icon = if (navigating) cursor else dot
        here.setFlat(navigating)
        here.rotation = -direction.toFloat()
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
        AnimatedVisibility(visible = !full) {
            Column {
                Actions {
                    if (!vm.drawing) {
                        Btn("Koordinatlar") { vm.tab = 0 }
                        Alt("Sektör çiz") { vm.startDrawing() }
                        Alt("Veri") { vm.tab = 4 }
                        Alt("Koordinat gir") { manual = true }
                    } else {
                        Btn("Kaydet", vm.draft.size >= 3) { if (vm.requireRoom()) saving = true }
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
                        androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp >=
                            600
                ) {
                    val g = remember(fix.p) { grid(fix.p) }
                    Column(
                        Modifier.fillMaxWidth()
                            .background(Panel)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        listOf(
                                "DD" to dd(fix.p),
                                "DMS" to dms(fix.p),
                                "UTM" to g?.utm,
                                "MGRS" to g?.mgrs,
                            )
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
                                            fontFamily =
                                                androidx.compose.ui.text.font.FontFamily.Monospace,
                                        )
                                        Text(
                                            "SMS",
                                            Modifier.clickable { c.sms("$type • $value") }
                                                .padding(4.dp),
                                            color = Mint,
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                            }
                    }
                } else Label(dd(fix.p) + "  ±" + (fix.accuracy?.toDouble()?.f() ?: "—") + " m")
            }
        }
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) {
            key(map) {
                AndroidView(factory = { map }, modifier = Modifier.fillMaxSize().clipToBounds())
            }
            val safe =
                if (full) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier
            Column(
                Modifier.align(Alignment.TopEnd)
                    .then(safe)
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MapControls(vm) {
                    if (fix == null) c.toast("Güncel konum bekleniyor")
                    else {
                        map.controller.animateTo(fix.p.geo())
                        if (map.zoomLevelDouble < 12) map.controller.setZoom(16.0)
                    }
                }
                if (!full) {
                    MapButton("Nokta simgeleri", {legend=true}) {Text("ⓘ")}
                    MapButton("Yakınlaştır", { map.controller.zoomIn() }) { Text("+") }
                    MapButton("Uzaklaştır", { map.controller.zoomOut() }) { Text("−") }
                    MapButton("Kuzeyi yukarı al", { map.mapOrientation = 0f }) { Text("K") }
                }
            }
            if ((full || plan != null) && selected != null) {
                RoutePill(
                    vm,
                    selected,
                    fix,
                    Modifier.align(Alignment.BottomCenter)
                        .then(safe)
                        .padding(start = 10.dp, end = 68.dp, bottom = 32.dp)
                        .fillMaxWidth(),
                )
            } else if (full && vm.target != null) {
                TextButton(
                    { vm.clearSiteLock() },
                    Modifier.align(Alignment.BottomCenter)
                        .then(safe)
                        .padding(bottom = 32.dp)
                        .background(Ink),
                ) {
                    Text("Hedef artık paylaşılmıyor • Kapat")
                }
            }
            val warning=when {
                pack==null && !online -> "Çevrimdışı • Yerel arşiv yok, önbellek sınırlı"
                coverage==false -> "Yerel karo kapsamı eksik • Yakınlaştırmayı kontrol edin"
                pack!=null && !vm.local -> "Ağ yok • Yerel arşive geçildi"
                else -> ""
            }
            LabelOnMap((if(warning.isBlank()) "" else warning+"\n") +
                if (plan?.road != null) "© OpenStreetMap katkıcıları • OSRM / FOSSGIS"
                else if (pack == null) "© OpenStreetMap katkıcıları • Önbellek / ağ"
                else "Yerel arşiv • Çevrimdışı"
            )
        }
    }
    if (legend) AlertDialog({legend=false},title={Title("Nokta simgeleri")},
        text={ Column { pointPaths.keys.forEach { kind ->
            Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                PointIcon(kind)
                Text(kind.label)
            }
        } } },confirmButton={Btn("Kapat"){legend=false}})
    if (manual)
        CoordinateDialog({ manual = false }) { p ->
            if (vm.drawing) vm.vertex(p) else vm.pending = p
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
        Modifier.align(Alignment.BottomStart)
            .windowInsetsPadding(WindowInsets.displayCutout)
            .background(Ink.copy(alpha = 0.88f))
            .padding(6.dp),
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
fun PinDialog(vm: FieldModel, p: Pos, fix: Fix?, online: Boolean) {
    val dataset by vm.data.collectAsState()
    val room by vm.sync.room.collectAsState()
    val choices=remember(dataset.shapes,room,p) { pointSectors(dataset.shapes,room,p) }
    var sector by remember(choices) { mutableStateOf(choices.singleOrNull()?.path?.uid) }
    var kind by remember { mutableStateOf(Kind.INCIDENT) }
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val close = { vm.pending = null }
    AlertDialog(
        close,
        title = { Title("Seçilen konum") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Label(dd(p))
                Label("WGS 84 • ${p.h?.let { it.f()+" m" }?:"Yükseklik bilinmiyor"}")
                DirectionActions(
                    vm,
                    Destination(Pin(name.trim().ifEmpty { "Seçilen konum" }, kind, p, note)),
                    fix,
                    online,
                )
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Btn("Çalışma alanı ekle") { vm.editNew(p) }
                Kind.entries
                    .filter { it != Kind.TEAM }
                    .forEach { k ->
                        Row(
                            Modifier.fillMaxWidth().clickable { kind = k },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(kind == k, { kind = k })
                            PointIcon(k)
                            Text(k.label, color = androidx.compose.ui.graphics.Color(k.color))
                        }
                    }
                if (kind in pointPaths) {
                    if (sector==null) Label(POINT_SECTOR_REQUIRED,Amber)
                    Actions { choices.forEach { shape ->
                        Choice("Sektör "+shape.path.name,sector==shape.path.uid) {sector=shape.path.uid}
                    } }
                }
                Field("Ad (isteğe bağlı)", name) { name = it }
                Field("Not", note) { note = it }
            }
        },
        confirmButton = {
            Btn("Kaydet",kind !in pointPaths || sector!=null) {
                vm.save(Pin(name.trim().take(100).ifBlank { kind.label }, kind, p, note),sector)
            }
        },
        dismissButton = { Alt("İptal", close) },
    )
}
