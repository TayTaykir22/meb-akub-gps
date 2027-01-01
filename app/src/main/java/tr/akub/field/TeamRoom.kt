package tr.akub.field

import android.Manifest
import android.content.*
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import java.util.Locale
import kotlinx.coroutines.*

private fun readInvite(context: Context, uri: Uri): String {
    val resolver = context.contentResolver
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0)
    options.inJustDecodeBounds = false
    while (
        maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 1600
    ) options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    val bmp =
        resolver.openInputStream(uri).use {
            requireNotNull(BitmapFactory.decodeStream(it, null, options))
        }
    val pixels = IntArray(bmp.width * bmp.height)
    bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
    val binary = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bmp.width, bmp.height, pixels)))
    return MultiFormatReader()
        .decode(binary, mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
        .text
        .trim()
        .uppercase(Locale.ROOT)
        .also { roomKey(it) }
}

@Composable
fun TeamRoom(
    vm: FieldModel,
    reports: List<Report>,
    fix: Fix?,
    entries: List<DisplayEntry>,
    crew: List<Crew>,
    now: Long,
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val repo = vm.sync
    val c = LocalContext.current
    val room by repo.room.collectAsStateWithLifecycle()
    val operation by repo.operation.collectAsStateWithLifecycle()
    val writable = operation?.takeIf { it.room == room }?.writable(now) == true
    val saved by repo.saved.collectAsStateWithLifecycle()
    val settings = c.getSharedPreferences("field", Context.MODE_PRIVATE)
    var devices by remember { mutableStateOf(emptyList<Pair<String, String>>()) }
    var selected by remember { mutableStateOf(settings.getString("meshDevice", "").orEmpty()) }
    val openAlarms=remember(entries) {
        val closed=entries.filter { it.row.kind=="sos_state" && it.packet.phase==SosPhase.CLOSED }.map { it.packet.sosId }.toSet()
        entries.filter { it.row.kind=="sos" && it.packet.sosId !in closed }.map { it.row.owner }.toSet()
    }
    val requestBle =
        rememberLauncherForActivityResult(RequestPermission()) { ok ->
            if (ok) devices = repo.mesh.paired() else vm.message("Bluetooth izni gerekli")
        }
    val code by repo.code.collectAsStateWithLifecycle()
    val profile by repo.profile.collectAsStateWithLifecycle()
    val sharing by repo.sharing.collectAsStateWithLifecycle()
    val online by repo.online.collectAsStateWithLifecycle()
    val queued by repo.queued.collectAsStateWithLifecycle()
    val notice by repo.notice.collectAsStateWithLifecycle()
    val live by repo.liveStatus.collectAsStateWithLifecycle()
    var view by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable { mutableStateOf(profile.name) }
    var role by rememberSaveable { mutableStateOf(profile.role) }
    var invite by rememberSaveable { mutableStateOf("") }
    var scannedCode by rememberSaveable { mutableStateOf("") }
    val diagnostic by repo.diagnostic.collectAsStateWithLifecycle()
    val conflicts by repo.conflicts.collectAsStateWithLifecycle()
    val quarantined by repo.quarantined.collectAsStateWithLifecycle()
    var showQr by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }
    val file =
        rememberLauncherForActivityResult(OpenDocument()) { uri ->
            if (uri != null)
                vm.work {
                    try {
                        invite = withContext(Dispatchers.IO) { readInvite(c, uri) }
                        scannedCode = invite
                    } catch (e: Exception) {
                        vm.message("Geçerli bir oda QR kodu okunamadı")
                    }
                }
        }
    fun start() {
        if (!c.precise()) {
            vm.message("Hassas konum izni gerekli")
            return
        }
        if (repo.room.value.isEmpty()) return
        runCatching { c.startForegroundService(Intent(c, LocationSharingService::class.java)) }
            .onFailure { vm.message("Paylaşım başlatılamadı") }
    }
    val notify = rememberLauncherForActivityResult(RequestPermission()) { start() }
    var switch by remember { mutableStateOf<Transport?>(null) }
    switch?.let { next ->
        AlertDialog(onDismissRequest={switch=null},title={Text(next.label+" kilitlensin mi?")},
            text={Text("Uygulama kapanacak. Yeniden açtığınızda yalnız seçili bağlantı çalışacak. Bekleyen yerel kayıtlar seçilen kanala uygun olduğunda gönderilebilir. Açık SOS çağrılarının iletimi kesilebilir.")},
            confirmButton={Btn("Onayla ve kapat"){
                switch=null
                if(sharing || (c.applicationContext as FieldApp).gps.recording.value!=null)
                    vm.message("Önce konum paylaşımını ve iz kaydını durdurun.")
                else if(settings.edit().putString("transport",next.name).commit()) {
                    (c as? android.app.Activity)?.finishAndRemoveTask()
                    kotlin.system.exitProcess(0)
                } else vm.message("Bağlantı tercihi kaydedilemedi")
            }},dismissButton={Alt("Vazgeç"){switch=null}})
    }
    Column {
        Actions {
            Choice("Operasyon", view == 0) { view = 0 }
            Choice("SOS / Sohbet", view == 1) { view = 1 }
            Choice("SMS / QR", view == 2) { view = 2 }
        }
        when (view) {
            2 -> Team(vm, reports, fix)
            1 ->
                if (room.isBlank()) Page { Label("Önce operasyon odasına katılın.") }
                else Chat(vm, fix, entries, queued, writable)
            else ->
                LazyColumn(
                    contentPadding = PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        Label("Bağlantı kilidi • "+repo.transport.label)
                        Actions {
                            Transport.entries.forEach { t ->
                                Choice(t.label,repo.transport==t) { if(t!=repo.transport) switch=t }
                            }
                        }
                        conflicts.forEach { Label("Çakışma • " + it, Amber) }
                        if (diagnostic.isNotEmpty()) Label("Son hata • " + diagnostic, Amber)
                        if (quarantined > 0) Alt("Karantina ($quarantined) • Tekrar dene") {
                            vm.work { repo.retryFailed() }
                        }
                        Title(if (room.isEmpty()) "Odaya Katıl" else "Operasyon odası")
                        if (room.isEmpty()) {
                            Label("Saha hazırlık kontrolü")
                            Label("GNSS • "+(if (fix?.raw==true) "Hazır" else "Kontrol edin")+
                                "   Pil • "+c.battery().let { if (it<0) "—" else "%$it" })
                            Label("Yerel harita • "+(if(vm.pack?.file?.isFile==true) "Yüklü" else "Yok")+
                                "   LoRa • "+(if(selected.isEmpty()) "Seçilmedi" else "Cihaz seçili"))
                        }
                        Label(
                            notice.ifEmpty { "Oda kodu veya QR ile katılın" } +
                                " • Bekleyen $queued",
                            if (if(repo.meshOnly) repo.mesh.connected else online) Mint else Amber,
                        )
                    }
                    item {
                        Block {
                            Field("Ad / çağrı kodu", name) { name = it.take(24) }
                            Actions { roles.forEach { r -> Choice(r, role == r) { role = r } } }
                            Actions {
                                if (writable)
                                    Btn("Profili kaydet", name.isNotBlank()) {
                                        vm.work { repo.update(name.trim(), role, profile.status) }
                                    }
                                Label("Pil %${c.battery()}")
                            }
                            if (writable) {
                                Label("DURUM")
                                statuses.chunked(2).forEach { pair ->
                                    Actions {
                                        pair.forEach { s ->
                                            Choice(s, profile.status == s) {
                                                vm.work {
                                                    repo.update(profile.name, profile.role, s)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (room.isBlank())
                        item {
                            Block {
                                Label("Davet kodunu yalnızca yetkili kişilerle paylaşın.")
                                saved
                                    .forEach { op ->
                                        Alt(op.code + if (op.writable(now)) " • Kayıtlı oda" else " • Arşiv") {
                                            invite = op.code
                                        }
                                    }
                                Field("Operasyon kodu", invite) {
                                    scannedCode = ""
                                    invite = it.uppercase(Locale.ROOT).trim().take(29)
                                }
                                Actions {
                                    Btn(
                                        "Odaya Katıl",
                                        name.isNotBlank() &&
                                            runCatching { roomKey(invite) }.isSuccess,
                                    ) {
                                        vm.work {
                                            repo.enter(invite, name.trim(), role, invite == scannedCode)
                                            if (repo.room.value.isNotBlank()) vm.tab = 1
                                        }
                                    }
                                    Alt("QR görseli aç") { file.launch(arrayOf("image/*")) }
                                }
                            }
                        }
                    if(repo.meshOnly) item {
                        Block {
                            Alt(
                                if (advanced) "Bağlantı ayarlarını kapat"
                                else "LoRa ayarları"
                            ) {
                                advanced = !advanced
                            }
                            if (advanced) {
                                Label("LoRa Mesh • " + selected.ifBlank { "Kapalı" })
                                Actions {
                                    Alt("Eşleşmiş cihazlar") {
                                        if (Build.VERSION.SDK_INT >= 31)
                                            requestBle.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                        else devices = repo.mesh.paired()
                                    }
                                    if (selected.isNotEmpty())
                                        Alt("Bağlantıyı kes") {
                                            selected = ""
                                            repo.mesh.select("")
                                        }
                                }
                                devices.forEach { (address, name) ->
                                    Alt(name + " • " + address) {
                                        repo.mesh.select(address)
                                        selected = address
                                        devices = emptyList()
                                    }
                                }
                                if (room.isNotBlank()) {
                                    var channel by remember(room) { mutableIntStateOf(repo.channel(room)) }
                                    Label("LoRa kanalı $channel • Komuta ve telsizle aynı kanalı seçin",Amber)
                                    (0..7).chunked(4).forEach { group -> Actions { group.forEach { n -> Choice(n.toString(),channel==n) {
                                        channel=n
                                        settings.edit().putInt("channel."+room,n).remove("cmd."+room).apply()
                                        repo.mesh.close()
                                    } } } }
                                    var until by remember(room,channel) { mutableLongStateOf(settings.getLong("cmd."+room,0)) }
                                    Label(if(trustedSince(until,now)) "Komuta güveni • "+stamp(until+TRUST_MS)+" tarihine kadar"
                                        else "Komuta onayı kapalı • :cmd kimliğini merkezle doğrulayın",Amber)
                                    var peers by remember(room) { mutableStateOf(settings.getString("peers."+room,"").orEmpty()) }
                                    Label("Gönderen • " + sha(operation?.memberUid.orEmpty()).take(8))
                                    Field("İzinli cihazlar • !1234abcd:89abcdef[:cmd]", peers) { peers=it }
                                    Alt("Kimlikleri doğruladım • 12 saat yetkilendir") {
                                        if (runCatching { meshPeers(peers) }.isSuccess) {
                                            until=System.currentTimeMillis()
                                            settings.edit().putString("peers."+room,peers).putLong("cmd."+room,until).apply()
                                            vm.message("Oda cihaz izinleri kaydedildi")
                                        } else vm.message("Virgülle ayırın • Komuta için :cmd ekleyin")
                                    }
                                    Alt("Komuta yetkisini iptal et") {
                                        until=0
                                        settings.edit().remove("cmd."+room).apply()
                                        repo.mesh.close()
                                    }
                                }
                                Label(
                                    "Özel Meshtastic kanalı 0 • Tam kayıtlar merkez bağlantısını bekler."
                                )
                            }
                        }
                    }

                    if (room.isNotBlank()) {
                        item {
                            Block {
                                ModeBadge(repo, room)
                                Title(code)
                                Actions {
                                    if (operation?.mode != null && writable) Alt("QR kod") { showQr = true }
                                    Alt("Kopyala") { c.copyText(code) }

                                    Alt("Ayrıl") { leave = true }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Konumumu Ekiple Paylaş", Modifier.weight(1f))
                                    Switch(
                                        sharing,
                                        { on ->
                                            if (!on) repo.stopSharing()
                                            else if (
                                                Build.VERSION.SDK_INT >= 33 &&
                                                    c.checkSelfPermission(
                                                        Manifest.permission.POST_NOTIFICATIONS
                                                    ) !=
                                                        android.content.pm.PackageManager
                                                            .PERMISSION_GRANTED
                                            )
                                                notify.launch(
                                                    Manifest.permission.POST_NOTIFICATIONS
                                                )
                                            else start()
                                        },
                                        enabled = writable,
                                    )
                                }
                                Label(
                                    if (sharing) live.ifBlank { "Gönderim hazırlanıyor" }
                                    else "Gizli • Canlı konum gönderilmiyor",
                                    if (sharing) Amber else Mint,
                                )
                                Label(
                                    "Paylaşım durduğunda son konum, bağlantı kurulunca kaldırılır. Elle paylaşılan kayıtlar ayrı tutulur."
                                )
                            }
                        }
                        item { Title("Ekip üyeleri • ${crew.size}") }
                        items(crew.sortedByDescending { m ->
                            val flags=m.alerts(openAlarms,now)
                            flags.size + (if ("SOS" in flags) 8 else 0)
                        }, key = { it.owner }) { m ->
                            var expanded by rememberSaveable(room,m.owner) { mutableStateOf(false) }
                            Block {
                                val flags=m.alerts(openAlarms,now)
                                Alt(m.profile.name+" "+flags.joinToString(" • ")+(if(expanded)" ▴" else " ▾")) { expanded=!expanded }
                                if (expanded) {
                                Text(m.profile.role)
                                Label(
                                    m.profile.status +
                                        " • Pil %" +
                                        (m.fix?.battery ?: m.profile.battery),
                                    Mint,
                                )
                                val p = m.fix?.point
                                if (p != null) {
                                    if (stale(p.time, now)) Label("Çevrimdışı - Son Konum", Amber)
                                    Label(stamp(p.time) + " • " + dd(p))
                                    Label(
                                        "Yükseklik ${p.h?.f()?:"—"} m • Yön ${m.fix.bearing?.f()?:"—"}° • ±${m.fix.accuracy?.toDouble()?.f()?:"—"} m"
                                    )
                                    Alt("Haritada göster") { vm.lock(m.marker(now)!!, m.owner) }
                                } else Label("Konum paylaşılmıyor")
                                }
                            }
                        }
                        item { Title("Ekip işaretleri") }
                        items(
                            entries.filter {
                                it.row.owner != "self" && it.row.kind in listOf("site", "pin")
                            },
                            key = { it.row.key },
                        ) { e ->
                            Block {
                                Label(e.packet.profile.name + " • " + stamp(e.row.time))
                                val s = e.packet.site.takeIf { e.row.kind == "site" }
                                if (s != null) Stamp(s)
                                val p = s?.pin() ?: e.packet.pin!!
                                Text(p.name + " • " + dd(p.point))
                                Alt("Hedefe kilitlen") {
                                    vm.triageFilter = null
                                    vm.statusFilter = null
                                    vm.lock(p.copy(id = 0), site = s?.id)
                                }
                            }
                        }
                    }
                }
        }
    }
    if (showQr)
        AlertDialog(
            { showQr = false },
            title = { Title("Oda daveti") },
            text = {
                Column {
                    Image(
                        remember(code) { qr(code) },
                        "Operasyon kodu",
                        Modifier.fillMaxWidth().aspectRatio(1f),
                    )
                    Text(code)
                }
            },
            confirmButton = { Btn("Kapat") { showQr = false } },
        )
    if (leave)
        AlertDialog(
            { leave = false },
            title = { Title("Odadan ayrılsın mı?") },
            text = {
                Text(
                    "Oda kayıtları korunur. Bağlantı sağlandığında canlı konum paylaşımı durur ve üyelik pasif olur."
                )
            },
            confirmButton = {
                Btn("Ayrıl") {
                    leave = false
                    vm.work { repo.leave() }
                }
            },
            dismissButton = { Alt("İptal") { leave = false } },
        )
}

@Composable
private fun Chat(vm: FieldModel, fix: Fix?, entries: List<DisplayEntry>, pending: Int, writable: Boolean) {
    var text by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf<String?>(null) }
    confirm?.let { room ->
        AlertDialog(onDismissRequest={confirm=null}, title={Text("SOS gönderilsin mi?")},
            text={Text(if(fix==null) "GPS yok. Varsa son bilinen konum ve yaşı paylaşılacak, yoksa konumsuz gönderilecek." else "Güncel konumunuz acil çağrıyla paylaşılacak.")},
            confirmButton={Btn("SOS Gönder") {
                confirm=null
                vm.work { vm.sync.sos(fix?.p,room) }
            }}, dismissButton={Alt("Vazgeç") {confirm=null}})
    }
    var attach by rememberSaveable { mutableStateOf(false) }
    fun send(body: String) {
        if (attach && fix == null) {
            vm.message("Güncel konum bekleniyor")
            return
        }
        val point = if (attach) fix?.p else null
        vm.work {
            vm.sync.chat(body, point)
            text = ""
            attach = false
        }
    }
    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (writable) item {
            Block {
                Label("Taktik sohbet • Bekleyen işlem $pending")
                if(vm.sync.meshOnly && !vm.sync.mesh.connected) Label("LoRa bağlantısı yok • SOS yerel kuyruğa alınır",Amber)
                Btn("SOS • Acil çağrı") { confirm=vm.sync.room.value }
                Field("Mesaj", text) { text = it.take(500) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(attach, { attach = it })
                    Text("Konum ekle", Modifier.weight(1f))
                    Btn("Gönder", text.isNotBlank()) { send(text) }
                }
                if (attach) Label("Bu mesajda konumunuz odayla paylaşılır", Amber)
                Actions {
                    listOf(
                            "Destek gerekli",
                            "Sağlık ekibi gerekli",
                            "Bölgeye ulaştım",
                            "Üsse dönüyorum",
                        )
                        .forEach { quick -> Alt(quick) { send(quick) } }
                }
            }
        }
        items(entries.filter { it.row.kind=="sos" }, key={it.row.key}) { e ->
            val id=e.packet.sosId
            val related=entries.filter { it.packet.sosId==id }
            val receipts=related.filter { it.row.kind=="receipt" }.map { it.packet.message }
            val mesh="SENT_TO_RADIO" in receipts || "RADIO_SENT" in receipts || e.row.owner.startsWith("mesh")
            val cloud="FIREBASE_SENT" in receipts || (e.row.owner!="self" && !e.row.owner.startsWith("mesh"))
            val phase=sosPhase(related,mesh)
            val label=if (phase==SosPhase.QUEUED && cloud) "Komuta onayı bekleniyor" else phase.label
            Block {
                Label("SOS • "+e.packet.profile.name+" • "+label,Amber)
                Text(e.packet.message.orEmpty()+" • #"+id)
                Label("Telsize aktarım "+(if(mesh)"✓" else "—")+" • Firebase "+(if(cloud)"✓" else "—")+" • "+stamp(e.row.time))
                Label(when(e.packet.quality) {
                    "NO_FIX" -> "GPS yok"
                    "STALE" -> "Son konum • çağrı anında "+e.packet.ageSec+" sn eski"
                    else -> "Konum • "+(e.packet.ageSec?.let { "$it sn" } ?: "yaş bilinmiyor")
                })
                e.packet.attached?.let { p -> Alt(dd(p)) { vm.lock(Pin("SOS",Kind.TEAM,p)) } }
            }
        }
        items(entries.filter { it.row.kind == "chat" }, key = { it.row.key }) { e ->
            Block {
                Label(
                    e.packet.profile.name + " • " + stamp(e.row.time),
                    if (e.row.owner == "self") Amber else Mint,
                )
                Text(e.packet.message!!)
                e.packet.attached?.let { p ->
                    Alt("⌖ " + dd(p)) {
                        vm.lock(Pin(e.packet.profile.name, Kind.TEAM, p, e.packet.message))
                    }
                }
            }
        }
    }
}
