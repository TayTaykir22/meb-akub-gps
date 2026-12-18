package tr.akub.field

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.*
import com.google.zxing.qrcode.QRCodeWriter

@Composable
fun Records(
    vm: FieldModel,
    d: Dataset,
    tracking: String?,
    sites: List<Worksite>,
    room: String,
    entries: List<DisplayEntry>,
    now: Long,
) {
    val op by vm.sync.operation.collectAsStateWithLifecycle()
    val uid by vm.sync.identity.collectAsStateWithLifecycle()
    val allowed = op?.permitsDeletion(room, uid, now) == true
    val remote =
        entries.filter { it.row.owner != "self" && it.row.kind in listOf("site", "sector") }
    var removal by remember(room) { mutableStateOf<Pair<String, DrillRemoval>?>(null) }
    fun confirm(label: String, req: DrillRemoval) {
        removal = label to req
    }

    var delete by remember { mutableStateOf<(() -> Unit)?>(null) }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Title("Sektörler ve izler")
            Actions {
                Btn("Arama Alanı Çiz") {
                    vm.drawing = true
                    vm.tab = 1
                }
                Alt("GPX / KML") { vm.tab = 4 }
            }
            Label("Çalışma alanı eklemek için sektör içinde bir noktaya dokunun.")
            if (!allowed)
                Label(
                    "Sektör ve çalışma alanlarını yalnızca doğrulanmış tatbikat odasının sahibi silebilir."
                )
        }
        if (d.shapes.isEmpty()) item { Label("Haritada alan çizin veya iz kaydını başlatın.") }
        d.shapes.forEach { shape ->
            val p = shape.path
            val bound = room.isNotEmpty() && p.roomId == room
            val editable = p.roomId == room.ifBlank { null }
            item(key = p.uid) {
                Block {
                    Title(p.name)
                    if (p.stage != null) {
                        Label(p.stage.label, Color(p.stage.color))
                        Text(remember(shape) { measure(shape.points) })
                        Label("Çalışma alanı • " + sites.count { it.sector == p.uid })
                    } else
                        Label(
                            "${shape.points.size} nokta" +
                                if (p.uid == tracking) " • Kayıt açık" else ""
                        )
                    Actions {
                        Btn("Harita") {
                            vm.focus = shape.points.firstOrNull()
                            vm.tab = 1
                        }
                        if (p.stage != null) {
                            if (editable) Alt("Durum değiştir") { vm.stage(p) }
                            Btn("Sil", bound && allowed) {
                                val ids = sites.filter { it.sector == p.uid }.map { it.id }.toSet()
                                val keys =
                                    remote
                                        .filter { it.packet.site?.sector == p.uid }
                                        .map { it.row.key }
                                        .toSet()
                                confirm(
                                    p.name +
                                        " sektörü ve bağlı " +
                                        (ids.size + keys.size) +
                                        " çalışma alanı",
                                    DrillRemoval(room, p.uid, ids, keys, true),
                                )
                            }
                        } else if (p.uid != tracking) Alt("Sil") { delete = { vm.delete(p) } }
                    }
                    if (p.stage != null) {
                        if (!bound)
                            Label(
                                if (p.roomId == null) "Odaya bağlı değil • Silme kapalı"
                                else "Başka odaya ait • Korumalı"
                            )
                        else if (entries.any { it.row.key == "sector_" + p.uid })
                            Label("Sektör ekiple paylaşılıyor")
                        else ShareControl(false) { vm.work { vm.sync.share(shape, true) } }
                    }
                }
            }
            if (p.stage != null) {
                items(sites.filter { it.sector == p.uid }, key = { "site_" + it.id }) { site ->
                    Block {
                        Stamp(site)
                        Label(dd(site.point))
                        Actions {
                            Btn("Hedef") {
                                vm.triageFilter = null
                                vm.statusFilter = null
                                vm.lock(site.pin(), site = site.id)
                            }
                            if (editable) Alt("Güncelle") { vm.siteEditor = site }
                            Btn("Sil", allowed && bound) {
                                confirm(
                                    site.code + " çalışma alanı",
                                    DrillRemoval(room, p.uid, setOf(site.id)),
                                )
                            }
                        }
                        if (bound) {
                            val shared = entries.any { it.row.key == "site_" + site.id }
                            if (shared && !allowed) Label("Ekiple paylaşılıyor • Korumalı")
                            else ShareControl(shared) { on -> vm.work { vm.sync.share(site, on) } }
                        }
                    }
                }
            }
        }
        if (remote.isNotEmpty()) item { Title("Ekipten gelen kayıtlar") }
        items(remote, key = { it.row.key }) { item ->
            val site = item.packet.site
            val sector = item.packet.sector
            Block {
                if (site != null) Stamp(site) else Title("Sektör " + sector?.path?.name)
                Label(item.packet.profile.name)
                Actions {
                    Btn("Harita") {
                        if (site != null) vm.lock(site.pin(), site = site.id)
                        else {
                            vm.focus = sector?.points?.firstOrNull()
                            vm.tab = 1
                        }
                    }
                    Btn("Sil", allowed) {
                        val keys =
                            if (sector == null) emptySet()
                            else
                                remote
                                    .filter { it.packet.site?.sector == sector.path.uid }
                                    .map { it.row.key }
                                    .toSet()
                        val label =
                            if (sector == null) site?.code + " paylaşımı"
                            else
                                sector.path.name +
                                    " sektör paylaşımı ve bağlı " +
                                    keys.size +
                                    " çalışma alanı"
                        confirm(label, DrillRemoval(room, remoteKeys = keys + item.row.key))
                    }
                }
            }
        }
        item { Title("İşaretleyiciler • ${d.pins.size}") }
        items(d.pins, key = { it.id }) { pin ->
            Block {
                Label(pin.kind.label, Color(pin.kind.color))
                Title(pin.name)
                Text(dd(pin.point))
                Label(stamp(pin.point.time) + " • " + (pin.point.h?.let { it.f() + " m" } ?: "—"))
                if (pin.note.isNotBlank()) Text(pin.note)
                Actions {
                    Btn("Hedefe kilitlen") { vm.lock(pin) }
                    Alt("Sil") { delete = { vm.delete(pin) } }
                }
                if (room.isNotEmpty())
                    ShareControl(entries.any { it.row.key == "pin_" + pin.id }) { on ->
                        vm.work { vm.sync.share(pin, on) }
                    }
            }
        }
    }
    removal?.let { (label, request) ->
        AlertDialog(
            { removal = null },
            title = { Title("Tatbikat kaydı silinsin mi?") },
            text = { Text(label + " kalıcı olarak silinecek. Bu işlem geri alınamaz.") },
            confirmButton = {
                Btn("Sil", allowed) {
                    vm.work { vm.sync.erase(request) }
                    removal = null
                }
            },
            dismissButton = { Alt("İptal") { removal = null } },
        )
    }
    delete?.let { action ->
        AlertDialog(
            { delete = null },
            title = { Title("Kayıt silinsin mi?") },
            text = { Text("Bu işlem geri alınamaz.") },
            confirmButton = {
                Btn("Sil") {
                    action()
                    delete = null
                }
            },
            dismissButton = { Alt("İptal") { delete = null } },
        )
    }
}

fun qr(text: String): ImageBitmap {
    val bits =
        QRCodeWriter()
            .encode(
                text,
                BarcodeFormat.QR_CODE,
                600,
                600,
                mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"),
            )
    val pixels =
        IntArray(600 * 600) {
            if (bits[it % 600, it / 600]) android.graphics.Color.BLACK
            else android.graphics.Color.WHITE
        }
    return Bitmap.createBitmap(pixels, 600, 600, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
fun Team(vm: FieldModel, reports: List<Report>, fix: Fix?) {
    val c = LocalContext.current
    var id by rememberSaveable { mutableStateOf(vm.app.prefs.getString("member", "").orEmpty()) }
    var state by rememberSaveable { mutableStateOf("AKTIF") }
    var input by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    val msg =
        remember(id, state, fix) {
            fix?.let { runCatching { payload(id.trim(), state.trim(), it.p) }.getOrNull() }
        }
    val parsed = remember(input) { runCatching { parseReport(input) }.getOrNull() }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Title("Ekip konumu") }
        item {
            Block {
                Field("Çağrı kodu", id) {
                    id = it.take(24)
                    vm.app.prefs.edit().putString("member", id).apply()
                }
                Field("Durum", state) { state = it.take(24) }
                Label(
                    msg
                        ?: if (fix == null) "Güncel konum gerekli"
                        else "Kod ve durum için harf, rakam, boşluk, nokta veya tire kullanın."
                )
                if (msg != null)
                    Actions {
                        Btn("SMS gönder") { c.sms(msg) }
                        Alt("QR kod") { code = msg }
                        Alt("Kopyala") { c.copyText(msg) }
                    }
            }
        }
        item {
            Block {
                Title("Ekip Konumu Ekle")
                Field("SMS veya QR metnini yapıştırın", input) { input = it }
                if (parsed != null) {
                    Text("${parsed.member} • ${parsed.status}\n${dd(parsed.point)}")
                    Label(
                        if (input.contains("|T:")) stamp(parsed.point.time)
                        else "Zaman yok • Kayıt saati kullanılacak",
                        Amber,
                    )
                    Label("Göndereni doğrulayın. Konum otomatik güncellenmez.")
                    Btn("Haritaya ekle") {
                        vm.team(parseReport(input))
                        input = ""
                    }
                } else if (input.isNotEmpty()) Label("Geçersiz AKUB iletisi", Red)
            }
        }
        item { Title("Personel günlüğü") }
        items(reports, key = { it.id }) { r ->
            Block {
                Text("${r.member} • ${r.status}", color = Mint)
                Text(dd(r.point))
                Label(stamp(r.point.time) + " • " + (r.point.h?.let { it.f() + " m" } ?: "—"))
                Alt("Bu konumu göster") { vm.lock(r.pin().copy(id = 0)) }
            }
        }
    }
    if (code.isNotEmpty())
        AlertDialog(
            { code = "" },
            title = { Title("Konum anlık görüntüsü") },
            text = {
                Column {
                    Image(
                        remember(code) { qr(code) },
                        "Konum QR kodu",
                        Modifier.fillMaxWidth().aspectRatio(1f),
                    )
                    Text(code)
                }
            },
            confirmButton = { Btn("Kapat") { code = "" } },
        )
}

@Composable
fun Files(vm: FieldModel) {
    val map = rememberLauncherForActivityResult(OpenDocument()) { it?.let { vm.file(it, "map") } }
    val input =
        rememberLauncherForActivityResult(OpenDocument()) { it?.let { vm.file(it, "import") } }
    val gpx =
        rememberLauncherForActivityResult(CreateDocument("application/gpx+xml")) {
            it?.let { vm.file(it, "gpx") }
        }
    val kml =
        rememberLauncherForActivityResult(CreateDocument("application/vnd.google-earth.kml+xml")) {
            it?.let { vm.file(it, "kml") }
        }
    Page {
        Title("Harita ve veri")
        Block {
            Title("Çevrimdışı harita")
            Label(
                "Görevden önce bölgenin raster MBTiles veya OSMDroid SQLite arşivini yükleyin. Yeni arşiv öncekinin yerini alır."
            )
            Btn("Harita arşivi yükle", !vm.busy) { map.launch(arrayOf("*/*")) }
            if (vm.pack != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Yerel arşivi kullan", Modifier.weight(1f))
                    Switch(vm.local, { vm.local = it })
                }
                Label("Arşiv yüklendi • ${dd(vm.pack!!.center)}", Mint)
                Alt("Arşive git") {
                    vm.local = true
                    vm.focus = vm.pack!!.center
                    vm.tab = 1
                }
            }
            Label(
                "Arşiv kapalıyken OpenStreetMap ve önbellek kullanılır. Ağ istekleri görüntülenen bölgeyi açığa çıkarabilir.",
                Amber,
            )
        }
        Block {
            Title("Görev verileri")
            Label(
                "İşaretler, izler ve alanlar aktarılır. Personel günlüğü ayrı tutulur. Dosyaları yalnızca yetkili kişilerle paylaşın."
            )
            Btn("GPX Dışa Aktar", !vm.busy) { gpx.launch("AKUB-${System.currentTimeMillis()}.gpx") }
            Btn("KML Dışa Aktar", !vm.busy) { kml.launch("AKUB-${System.currentTimeMillis()}.kml") }
            Alt("GPX / KML içe aktar") { input.launch(arrayOf("*/*")) }
            Label(
                "İçe aktarma kayıt ekler. Aynı dosyayı tekrar seçmek kopya oluşturur. En fazla 16 MiB."
            )
        }
    }
}
