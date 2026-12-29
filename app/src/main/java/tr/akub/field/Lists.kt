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
    val active = op?.active(room, uid, now) == true
    val remote = entries.filter { it.row.owner != "self" && it.row.kind == "site" }
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Title("Sektörler ve izler")
            entries.filter { it.row.kind=="sec" }.forEach { entry ->
                val sec=entry.packet.sec!!
                Block {
                    Label(sec.code+" • Kısmi LoRa • "+stamp(entry.row.time))
                    Text("ASR-"+sec.asr+" • "+sec.triage+" • "+sec.state.label)
                    Label("Riskler ? • L ? • D ? • Beklenen ?")
                    Alt(dd(sec.point)) { vm.lock(sec.pin()) }
                }
            }
            Label("Kayıtları yalnızca komuta merkezi silebilir.")
            Actions {
                Btn("Arama Alanı Çiz") { vm.startDrawing() }
                Alt("GPX / KML") { vm.tab = 4 }
            }
            Label("Çalışma alanı eklemek için sektör içinde bir noktaya dokunun.")
        }
        if (d.shapes.isEmpty()) item { Label("Haritada alan çizin veya iz kaydını başlatın.") }
        d.shapes.forEach { shape ->
            val p = shape.path
            val bound = room.isNotEmpty() && p.roomId == room
            val editable = bound && p.creatorUid == uid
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
                        }
                    }
                    if (p.stage != null) {
                        if (!bound)
                            Label(
                                if (p.roomId == null) "Odaya bağlı değil • Silme kapalı"
                                else "Başka odaya ait • Korumalı"
                            )
                        else Label("Otomatik eşitleme")
                    }
                }
            }
            if (p.stage != null) {
                items(sites.filter { it.sector == p.uid }, key = { "site_" + it.id }) { site ->
                    Block {
                        Stamp(site,entries.find { it.packet.site?.id==site.id }?.row)
                        Label(dd(site.point))
                        Actions {
                            Btn("Hedef") {
                                vm.triageFilter = null
                                vm.statusFilter = null
                                vm.lock(site.pin(), site = site.id)
                            }
                            if (editable) Alt("Güncelle") { vm.edit(site) }
                        }
                        if (bound && active && site.creatorUid == uid) {
                            Label("Otomatik eşitleme")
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
                if (site != null) Stamp(site,item.row) else Title("Sektör " + sector?.path?.name)
                Label(item.packet.profile.name)
                Actions {
                    Btn("Harita") {
                        if (site != null) vm.lock(site.pin(), site = site.id)
                        else {
                            vm.focus = sector?.points?.firstOrNull()
                            vm.tab = 1
                        }
                    }
                    Label("Ekip kaydı • Silme yetkisi komuta merkezinde")
                }
            }
        }
        item { Title("İşaretleyiciler • ${d.pins.size}") }
        items(d.pins, key = { it.id }) { pin ->
            Block {
                Row(verticalAlignment=Alignment.CenterVertically) { PointIcon(pin.kind); Label(pin.kind.label, Color(pin.kind.color)) }
                Title(pin.name)
                Text(dd(pin.point))
                Label(stamp(pin.point.time) + " • " + (pin.point.h?.let { it.f() + " m" } ?: "—"))
                if (pin.note.isNotBlank()) Text(pin.note)
                Actions { Btn("Hedefe kilitlen") { vm.lock(pin) } }
                if (active && pin.roomId == room && pin.creatorUid == uid) {
                    Label("Otomatik eşitleme")
                }
            }
        }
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
    val room by vm.sync.room.collectAsStateWithLifecycle()
    var history by rememberSaveable(room) { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf("gpx") }
    LaunchedEffect(room) { if (vm.exportPreview?.room != room) vm.exportPreview = null }
    val map = rememberLauncherForActivityResult(OpenDocument()) { it?.let { vm.file(it, "map") } }
    val input =
        rememberLauncherForActivityResult(OpenDocument()) { it?.let { vm.file(it, "import") } }
    val gpx =
        rememberLauncherForActivityResult(CreateDocument("application/gpx+xml")) {
            vm.finishExport(it, "gpx")
        }
    val kml =
        rememberLauncherForActivityResult(CreateDocument("application/vnd.google-earth.kml+xml")) {
            vm.finishExport(it, "kml")
        }
    vm.exportPreview?.takeIf { it.room == room }?.let { preview ->
        AlertDialog(
            onDismissRequest = { vm.exportPreview = null },
            title = { Text(preview.code + " • " + format.uppercase()) },
            text = { Text((if (preview.audit == null) "Güncel görünüm" else "Cihazdaki tüm denetim geçmişi") + "\n" + preview.counts) },
            confirmButton = { TextButton(onClick = {
                vm.approveExport()
                val name = preview.code + "-" + System.currentTimeMillis() + "." + format
                if (format == "gpx") gpx.launch(name) else kml.launch(name)
            }) { Text("Kaydet") } },
            dismissButton = { TextButton(onClick = { vm.exportPreview = null }) { Text("İptal") } }
        )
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
            if (room.isBlank()) Label("Dışa aktarmak için bir oda seçin", Amber)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Cihazdaki tüm denetim geçmişi", Modifier.weight(1f))
                Switch(history, { history = it })
            }
            Label(if (history) "Saklanan oda kayıtları, silme işaretleri ve çakışmalar dosya açıklamasına eklenir." else "Güncel görünüm • Yalnızca seçili oda")
            Btn("GPX Dışa Aktar", !vm.busy && room.isNotBlank()) { format = "gpx"; vm.prepareExport(history) }
            Btn("KML Dışa Aktar", !vm.busy && room.isNotBlank()) { format = "kml"; vm.prepareExport(history) }
            Alt("GPX / KML içe aktar") { input.launch(arrayOf("*/*")) }
            Label(
                "İçe aktarma kayıt ekler. Aynı dosyayı tekrar seçmek kopya oluşturur. En fazla 16 MiB."
            )
        }
    }
}
