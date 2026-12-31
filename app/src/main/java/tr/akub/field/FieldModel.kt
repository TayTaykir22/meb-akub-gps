package tr.akub.field

import android.app.Application
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlin.math.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class Pack(val file: File, val center: Pos, val zoom: Int)

class FieldModel(application: Application) : AndroidViewModel(application) {
    val app = application as FieldApp
    val gps = app.gps
    private val dao = app.dao
    private val scope = viewModelScope
    private val policy = SharingStarted.WhileSubscribed(5000)
    val reports = dao.reports().stateIn(scope, policy, emptyList())
    val data =
        combine(app.mission.changes, app.sync.room) { d, h ->
                d.copy(
                    pins = d.pins.filter { it.roomId == null || it.roomId == h },
                    shapes = d.shapes.filter { it.path.roomId == null || it.path.roomId == h },
                )
            }
            .stateIn(scope, policy, Dataset())
    val compass = orientation(app).stateIn(scope, policy, Compass())
    var geoid by mutableStateOf<Geoid?>(null)
    val weather = WeatherRepository(app.ops)
    val sync = app.sync
    val sites =
        combine(app.ops.sites(), data) { rows, d ->
                val keys = d.shapes.map { it.path.uid }.toSet()
                rows.filter { it.sector in keys }
            }
            .stateIn(scope, policy, emptyList())
    var release by mutableStateOf<ReleaseUpdate?>(null)
    private var checked = false

    fun checkUpdates() {
        if (checked) return
        checked = true
        val now = System.currentTimeMillis()
        if (now - app.prefs.getLong("lastReleaseCheck", 0L) in 0L until 6 * 3600000L) return
        app.prefs.edit().putLong("lastReleaseCheck", now).apply()
        scope.launch { release = checkRelease() }
    }

    var fullMap by mutableStateOf(false)
    var detail by mutableStateOf<Destination?>(null)
    var targetSharedKey by mutableStateOf<String?>(null)
        private set

    var trip by mutableStateOf<Trip?>(null)
        private set

    private var request: Job? = null

    var remainingRoad by mutableStateOf<List<Pos>>(emptyList())
        private set
    private var firstSegment = 0
    private var retryAfter = 0L

    private fun stopRoute() {
        remainingRoad = emptyList()
        firstSegment = 0
        retryAfter = 0L
        request?.cancel()
        request = null
        trip = null
    }

    fun selectDestination(d: Destination) {
        detail = null
        pending = null
        lock(d.pin, d.owner, d.site, false)
        targetSharedKey = d.sharedKey
    }

    fun directions(d: Destination, mode: TravelMode, origin: Pos?, online: Boolean) {
        selectDestination(d)
        trip = Trip(mode, d.pin.point, RoutePhase.WAITING)
        if (!online) direct(OFFLINE_ROUTE) else if (origin != null) fetchRoad(origin, d.pin.point)
    }

    private fun direct(reason: String) {
        val current = trip ?: return
        request?.cancel()
        trip = current.copy(phase = RoutePhase.DIRECT, road = null, reason = reason)
        message(reason)
    }

    fun updateRoute(origin: Pos?, end: Pos, online: Boolean) {
        val current = trip ?: return
        if (current.phase == RoutePhase.DIRECT) return
        if (current.phase == RoutePhase.WAITING) {
            if (!online) direct(OFFLINE_ROUTE) else if (origin != null) fetchRoad(origin, end)
        } else if (route(current.end, end).meters > 30) {
            direct("Hedef yer değiştirdi • Kuş uçuşu rota gösteriliyor")
        } else if (current.phase == RoutePhase.LOADING && !online) direct(OFFLINE_ROUTE)
        else if (origin != null && current.phase == RoutePhase.ROAD && current.road != null) {
            val road = current.road
            val progress = road.progress(origin, firstSegment)
            firstSegment = (progress.next - 1).coerceIn(0, road.points.lastIndex - 1)
            remainingRoad = progress.remaining(origin, road.points)
            if (progress.deviation > 30.0) {
                if (!online) return direct(OFFLINE_ROUTE)
                val now = android.os.SystemClock.elapsedRealtime()
                // OSRM may snap an off-road start to a road over 30 m away.
                if (now >= retryAfter) {
                    retryAfter = now + 15000L
                    fetchRoad(origin, end)
                }
            }
        }
    }

    private fun fetchRoad(start: Pos, end: Pos) {
        val loading = trip?.copy(phase = RoutePhase.LOADING, end = end, road = null) ?: return
        firstSegment = 0
        remainingRoad = emptyList()
        trip = loading
        request =
            scope.launch {
                try {
                    val road = OsrmClient.road(loading.mode, start, end)
                    ensureActive()
                    if (trip === loading) trip = loading.copy(phase = RoutePhase.ROAD, road = road)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (trip === loading)
                        direct(if (sync.online.value) FAILED_ROUTE else OFFLINE_ROUTE)
                }
            }
    }

    var tab by mutableIntStateOf(if (sync.room.value.isEmpty()) 3 else 1)
    var triageFilter by mutableStateOf<Triage?>(null)
    var statusFilter by mutableStateOf<SiteState?>(null)
    var siteEditor by mutableStateOf<Worksite?>(null)
    var targetOwner by mutableStateOf<String?>(null)
    var targetSite by mutableStateOf<String?>(null)

    fun lock(pin: Pin, owner: String? = null, site: String? = null, center: Boolean = true) {
        stopRoute()
        targetSharedKey = null
        targetOwner = owner
        targetSite = site
        target = pin
        tab = 1
        if (center) focus = pin.point
    }

    private var drawingRoom: String? = null
    private var editing = false

    fun requireRoom(): Boolean {
        if (sync.active()) return true
        message(ROOM_REQUIRED)
        return false
    }

    fun startDrawing() {
        if (!requireRoom()) return
        fullMap = false
        drawingRoom = sync.room.value
        draft = emptyList()
        drawing = true
        tab = 1
    }

    fun vertex(point: Pos) {
        if (!requireRoom() || !drawing || drawingRoom != sync.room.value) return
        if (draft.size < 1000) draft = draft + point
    }

    fun edit(site: Worksite) {
        if (!requireRoom()) return
        if (
            data.value.shapes.none {
                it.path.uid == site.sector && it.path.roomId == sync.room.value
            }
        ) {
            message("Çalışma alanı bu odaya ait değil")
            return
        }
        editing = true
        siteEditor = site
    }

    fun editNew(point: Pos) {
        if (!requireRoom()) return
        editing = false
        val shape =
            data.value.shapes.firstOrNull {
                it.path.stage != null &&
                    it.path.roomId == sync.room.value.ifBlank { null } &&
                    sectorPattern.matches(it.path.name) &&
                    containsPoint(it.points, point)
            }
        if (shape == null) {
            message("Nokta harf kodlu bir sektör içinde olmalı")
            return
        }
        val prefix = shape.path.name + "-"
        val used = sites.value.filter { it.sector == shape.path.uid }.map { it.code }.toSet()
        val remote = sync.entries.value.mapNotNull { it.packet.site?.code }.toSet()
        val number =
            (1..99999).firstOrNull { prefix + it !in used && prefix + it !in remote } ?: return
        siteEditor =
            Worksite(
                shape.path.uid,
                prefix + number,
                point,
                sync.profile.value.name,
                Triage.C,
                2,
                0,
                0,
                null,
                0,
                SiteState.PENDING,
            )
        pending = null
    }

    fun saveSite(site: Worksite) = work {
        if (!requireRoom()) return@work
        val shape = data.value.shapes.find { it.path.uid == site.sector && it.path.stage != null }
        if (
            !site.valid() ||
                shape == null ||
                !containsPoint(shape.points, site.point) ||
                !site.code.startsWith(shape.path.name + "-")
        ) {
            message("Sektör veya çalışma alanı bilgileri geçersiz")
            return@work
        }
        if (
            sites.value.any {
                it.sector == site.sector && it.id != site.id && it.code == site.code
            } ||
                sync.entries.value.any {
                    it.row.owner != "self" && it.packet.site?.code == site.code
                }
        ) {
            message("Çalışma alanı kodu kullanımda")
            return@work
        }
        sync.save(site, editing)
        siteEditor = null
        focus = site.point
        tab = 1
        triageFilter = null
        statusFilter = null
    }

    var target by mutableStateOf<Pin?>(null)
    var pending by mutableStateOf<Pos?>(null)
    var drawing by mutableStateOf(false)
    var draft by mutableStateOf(listOf<Pos>())
    var focus by mutableStateOf<Pos?>(null)
    var busy by mutableStateOf(false)
    var pack by
        mutableStateOf(
            app.prefs
                .getString("pack", null)
                ?.let {
                    Pack(
                        app.filesDir.resolve(it),
                        Pos(
                            app.prefs.getFloat("lat", 39f).toDouble(),
                            app.prefs.getFloat("lon", 35f).toDouble(),
                        ),
                        app.prefs.getInt("z", 6),
                    )
                }
                ?.takeIf { it.file.exists() }
        )
    var local by mutableStateOf(pack != null)

    fun clearSiteLock() {
        stopRoute()
        targetSharedKey = null
        target = null
        targetSite = null
        targetOwner = null
    }

    init {
        scope.launch {
            sync.room.collect {
                if (it.isEmpty()) clearSiteLock()
                if (drawingRoom != it) {
                    drawing = false
                    draft = emptyList()
                }
                siteEditor = null
            }
        }
        scope.launch {
            sync.deletedSites.collect { ids ->
                if (targetSite in ids) clearSiteLock()
                if (siteEditor?.id in ids) siteEditor = null
            }
        }
        scope.launch { geoid = withContext(Dispatchers.IO) { app.geoid } }
    }

    fun message(text: String) {
        gps.error.value = text
    }

    fun work(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: InactiveRoom) {
                message(ROOM_REQUIRED)
            } catch (e: Exception) {
                message("İşlem başarısız • Dosyayı, izinleri ve boş alanı kontrol edin")
            }
        }
    }

    fun save(pin: Pin, selectedSector:String? = null) = work {
        require(pin.kind !in pointPaths || selectedSector!=null) { POINT_SECTOR_REQUIRED }
        sync.insert(Dataset(pins = listOf(pin)),selectedSector=selectedSector)
        focus = pin.point
        pending = null
        tab = 1
    }

    fun team(r: Report) = work {
        dao.add(r)
        message("Ekip konumu kaydedildi")
        focus = r.point
        tab = 1
    }

    fun sector(name: String) {
        if (!requireRoom() || !drawing || drawingRoom != sync.room.value) return
        val room = sync.room.value
        val points = draft
        if (
            !sectorPattern.matches(name) ||
                data.value.shapes.any {
                    it.path.stage != null &&
                        it.path.roomId == sync.room.value.ifBlank { null } &&
                        it.path.name == name
                }
        ) {
            message("Benzersiz bir sektör kodu girin • A–Z, AA–ZZZ")
            return
        }
        if (!validSector(points)) {
            message("Geçersiz alan • Çakışan veya kesişen kenarları kontrol edin")
            return
        }
        work {
            sync.insert(Dataset(shapes = listOf(Shape(Path(name, Stage.PENDING), points))), room)
            drawing = false
            draft = emptyList()
        }
    }

    fun stage(p: Path) = work {
        if (!requireRoom()) return@work
        sync.changeStage(p)
    }

    fun track() {
        val intent = Intent(app, TrackService::class.java)
        runCatching {
                if (gps.recording.value == null) app.startForegroundService(intent)
                else app.stopService(intent)
            }
            .onFailure { message("İz kaydı için konum iznini kontrol edin") }
    }

    var exportPreview by mutableStateOf<RoomExport?>(null)
    private var approved: RoomExport? = null

    fun prepareExport(history: Boolean) {
        val room = sync.room.value
        if (busy || room.isBlank()) return
        work {
            busy = true
            try {
                val prepared = app.mission.snapshot(room,history)
                if (room == sync.room.value) exportPreview = prepared
            } finally { busy = false }
        }
    }

    fun approveExport() {
        approved = exportPreview
        exportPreview = null
    }

    fun finishExport(uri: Uri?, format: String) {
        val report = approved
        approved = null
        if (uri == null) return
        if (report == null || report.room != sync.room.value) {
            message("Oda değişti • Dışa aktarma iptal edildi")
            return
        }
        work {
            withContext(Dispatchers.IO) {
                check(report.room == sync.room.value && app.ops.operation(report.room)?.joined == true)
                requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).buffered().use {
                    Gis.write(report.data,format == "kml",it,app.geoid,report.audit)
                }
            }
            message("Dışa aktarma tamamlandı")
        }
    }

    fun file(uri: Uri, operation: String) {
        if (busy) return
        val importRoom = sync.room.value
        busy = true
        work {
            try {
                val result =
                    withContext(Dispatchers.IO) {
                        val cr = app.contentResolver
                        when (operation) {
                            "map" -> {
                                val temp = File.createTempFile("tiles", ".tmp", app.filesDir)
                                try {
                                    requireNotNull(cr.openInputStream(uri)).use { input ->
                                        temp.outputStream().use { input.copyTo(it) }
                                    }
                                    val next = inspectPack(temp)
                                    require(temp.renameTo(next.file))
                                    val old = pack
                                    check(
                                        app.prefs
                                            .edit()
                                            .putString("pack", next.file.name)
                                            .putFloat("lat", next.center.lat.toFloat())
                                            .putFloat("lon", next.center.lon.toFloat())
                                            .putInt("z", next.zoom)
                                            .commit()
                                    )
                                    withContext(Dispatchers.Main) {
                                        pack = next
                                        local = true
                                        focus = next.center
                                        tab = 1
                                    }
                                    old?.file?.delete()
                                    "Çevrimdışı harita hazır"
                                } finally {
                                    temp.delete()
                                }
                            }
                            "import" -> {
                                val bytes =
                                    requireNotNull(cr.openInputStream(uri)).use { input ->
                                        val buf = java.io.ByteArrayOutputStream()
                                        val b = ByteArray(16384)
                                        while (true) {
                                            val n = input.read(b)
                                            if (n < 0) break
                                            require(buf.size() + n <= 16 * 1024 * 1024)
                                            buf.write(b, 0, n)
                                        }
                                        buf.toByteArray()
                                    }
                                val d = Gis.read(bytes.inputStream(), app.geoid)
                                sync.insert(d, importRoom)
                                withContext(Dispatchers.Main) {
                                    focus =
                                        d.pins.firstOrNull()?.point
                                            ?: d.shapes.first().points.first()
                                    tab = 1
                                }
                                "${d.pins.size} nokta, ${d.sites.size} çalışma alanı, ${d.shapes.size} iz veya sektör eklendi"
                            }
                            else -> error("Geçersiz dosya işlemi")
                        }
                    }
                message(result)
            } finally {
                busy = false
            }
        }
    }
}

fun inspectPack(file: File): Pack =
    SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        val mb =
            db.rawQuery("SELECT * FROM tiles LIMIT 0", null).use {
                it.getColumnIndex("tile_data") >= 0
            }
        val q =
            if (mb) "SELECT tile_data,zoom_level,tile_column,tile_row FROM tiles LIMIT 1"
            else "SELECT tile,key,provider FROM tiles LIMIT 1"
        db.rawQuery(q, null).use { c ->
            require(c.moveToFirst())
            val bytes = c.getBlob(0)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            require(opts.outWidth in 1..2048 && opts.outHeight == opts.outWidth)
            val z: Int
            val x: Int
            val y: Int
            if (mb) {
                z = c.getInt(1)
                x = c.getInt(2)
                y = (1 shl z) - 1 - c.getInt(3)
            } else {
                val key = c.getLong(1)
                z = (22 downTo 0).first { (it.toLong() shl (2 * it)) <= key }
                x = ((key shr z) - (z.toLong() shl z)).toInt()
                y = (key % (1 shl z)).toInt()
            }
            require(z in 0..22 && x in 0 until (1 shl z) && y in 0 until (1 shl z))
            val size = (1 shl z).toDouble()
            val pos =
                Pos(
                    Math.toDegrees(atan(sinh(PI * (1 - 2 * (y + 0.5) / size)))),
                    360 * (x + 0.5) / size - 180,
                )
            Pack(
                file.resolveSibling(
                    UUID.randomUUID().toString() + if (mb) ".mbtiles" else ".sqlite"
                ),
                pos,
                z,
            )
        }
    }

// Sample the visible tiles without decoding raster data or opening a writable database.
internal fun Pack.covers(z:Int, samples:List<Pos>):Boolean {
    if (z !in 0..22 || samples.isEmpty()) return false
    val n=1 shl z
    val mb=file.extension=="mbtiles"
    val sql=if(mb) "SELECT 1 FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=? AND length(tile_data)>0 LIMIT 1"
        else "SELECT 1 FROM tiles WHERE key=? AND length(tile)>0 LIMIT 1"
    val keys=samples.map { p ->
        val x=kotlin.math.floor((p.lon+180)/360*n).toInt().coerceIn(0,n-1)
        val phi=Math.toRadians(p.lat.coerceIn(-85.05112878,85.05112878))
        val y=kotlin.math.floor((1-kotlin.math.asinh(kotlin.math.tan(phi))/Math.PI)*n/2).toInt().coerceIn(0,n-1)
        x to y
    }.distinct()
    return SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
        keys.all { (x,y) ->
            val args=if(mb) arrayOf(z.toString(),x.toString(),(n-1-y).toString())
                else arrayOf((((z.toLong() shl z)+x shl z)+y).toString())
            db.rawQuery(sql,args).use { it.moveToFirst() }
        }
    }
}
