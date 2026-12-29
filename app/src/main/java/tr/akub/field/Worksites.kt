package tr.akub.field

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        colors =
            FilterChipDefaults.filterChipColors(
                selectedContainerColor = Amber,
                selectedLabelColor = Ink,
                labelColor = Color.White,
            ),
    )
}

@Composable
fun Stamp(site: Worksite, row:Entry?=null) {
    val tint = Color(site.triage.color)
    val date =
        Instant.ofEpochMilli(site.modified)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("dd/MM HH:mm"))
    Column(
        Modifier.fillMaxWidth().background(Ink).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            site.hazardText().ifEmpty { "Tehlike kaydı yok" },
            color = Amber,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))
        Column(
            Modifier.fillMaxWidth()
                .border(2.dp, tint)
                .drawWithContent {
                    drawContent()
                    if (site.state == SiteState.CLEARED)
                        drawLine(
                            tint,
                            Offset(0f, size.height / 2),
                            Offset(size.width, size.height / 2),
                            4.dp.toPx(),
                        )
                }
                .padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(site.code, fontSize = 29.sp, fontWeight = FontWeight.Black)
            HorizontalDivider(color = tint)
            Text("${site.team}  •  ASR-${site.asr}  •  $date", fontWeight = FontWeight.Bold)
        }
        Text(site.triage.name, color = tint, fontWeight = FontWeight.Black, fontSize = 28.sp)
        Label(site.state.label, tint)
        row?.let {
            val source=when { it.owner=="self"->"Bu cihaz"; it.owner.startsWith("mesh")->"LoRa"; else->"Firebase" }
            val status=when {
                it.conflictState=="PENDING"->"Onay bekliyor"
                it.conflictState=="CONFLICT"->"Çakışma"
                it.updatedAtServer!=null || it.revision>0 ->"Eşitlendi"
                else->"Onay bilinmiyor"
            }
            Label("$source • $status • r"+it.revision)
        }
        Text("L ${site.living}    D ${site.deceased}    Beklenen ${site.trapped?:"?"}")
    }
}

@Composable
fun SiteEditor(vm: FieldModel, site: Worksite, data: Dataset, room: String) {
    val choices =
        remember(site, data.shapes, room) {
            data.shapes.filter {
                it.path.stage != null &&
                    it.path.roomId == room.ifBlank { null } &&
                    (vm.sites.value.none { existing -> existing.id == site.id } ||
                        it.path.uid == site.sector) &&
                    sectorPattern.matches(it.path.name) &&
                    containsPoint(it.points, site.point)
            }
        }
    var sector by rememberSaveable { mutableStateOf(site.sector) }
    val prefix = choices.find { it.path.uid == sector }?.path?.name.orEmpty() + "-"
    var suffix by rememberSaveable { mutableStateOf(site.code.substringAfter('-')) }
    var team by rememberSaveable { mutableStateOf(site.team) }
    var triage by rememberSaveable {
        mutableStateOf(site.triage.takeIf { vm.sites.value.any { saved -> saved.id == site.id } })
    }
    var level by rememberSaveable { mutableIntStateOf(site.asr) }
    var mask by rememberSaveable { mutableIntStateOf(site.hazardsMask) }
    var status by rememberSaveable { mutableStateOf(site.state) }
    var living by rememberSaveable { mutableStateOf(site.living.toString()) }
    var dead by rememberSaveable { mutableStateOf(site.deceased.toString()) }
    var expected by rememberSaveable { mutableStateOf(site.trapped?.toString().orEmpty()) }
    var height by rememberSaveable { mutableStateOf(site.point.h?.toString().orEmpty()) }
    val h = height.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
    val draft =
        site.copy(
            sector = sector,
            code = prefix + suffix,
            point = site.point.copy(h = h),
            team = team.trim(),
            triage = triage ?: site.triage,
            asr = level,
            living = living.toIntOrNull() ?: site.living,
            deceased = dead.toIntOrNull() ?: site.deceased,
            trapped = expected.toIntOrNull() ?: site.trapped,
            hazardsMask = mask,
            state = status,
            modified = System.currentTimeMillis(),
        )
    val close = { vm.siteEditor = null }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().systemBarsPadding().imePadding(), color = Ink) {
            Page {
                Actions {
                    Title("Çalışma alanı")
                    Alt("Vazgeç", close)
                }
                Label(dd(site.point))
                Block {
                    Label("SEKTÖR")
                    Actions {
                        choices.forEach { s ->
                            Choice(s.path.name, sector == s.path.uid) { sector = s.path.uid }
                        }
                    }
                    Field("Alan numarası • ör. 4 veya 4a", suffix) {
                        suffix = it.trim().lowercase(java.util.Locale.ROOT).take(6)
                    }
                    Field("Ekip kodu", team) { team = it.take(24) }
                    Field("Elipsoit yüksekliği (m, isteğe bağlı)", height) { height = it }
                }
                Block {
                    Title("Triyaj")
                    Triage.entries.forEach { t ->
                        Row(
                            Modifier.fillMaxWidth().clickable { triage = t },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(triage == t, { triage = t })
                            Text(t.name + "  " + t.label, color = Color(t.color))
                        }
                    }
                    Label("Değerlendirme seviyesi")
                    Actions { (1..4).forEach { i -> Choice("ASR-$i", level == i) { level = i } } }
                    Text(levels[level - 1])
                }
                Block {
                    Title("Kazazede sayıları")
                    Counter("Canlı çıkarılan (L)", living) { living = it }
                    Counter("Vefat eden, çıkarılan (D)", dead) { dead = it }
                    Counter(if (site.trapped == null) "Beklenen / mahsur (boşsa bilinmiyor)" else "Beklenen / mahsur (sayı gerekli)", expected) { expected = it }
                    Title("Tehlikeler")
                    hazards.forEachIndexed { i, label ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier =
                                Modifier.fillMaxWidth().clickable { mask = mask xor (1 shl i) },
                        ) {
                            Checkbox(mask and (1 shl i) != 0, { mask = mask xor (1 shl i) })
                            Text(label)
                        }
                    }
                    Actions {
                        SiteState.entries.forEach { s ->
                            Choice(s.label, status == s) { status = s }
                        }
                    }
                }
                Title("INSARAG işaret önizlemesi")
                if (triage == null) Label("Önizleme ve kayıt için triyaj seçin", Amber)
                else Stamp(draft)
                Label("Ekiple otomatik eşitlenir")
                if (!sitePattern.matches(suffix)) Label("Alan numarası geçersiz", Red)
                if (team.isBlank()) Label("Ekip kodu gerekli", Amber)
                Actions {
                    Btn(
                        "Kaydet",
                        triage != null &&
                            draft.valid() &&
                            living.toIntOrNull() != null && dead.toIntOrNull() != null &&
                            (expected.toIntOrNull() != null || (expected.isBlank() && site.trapped == null)) &&
                            (height.isBlank() || h != null),
                    ) {
                        vm.saveSite(draft)
                    }
                    Alt("İptal", close)
                }
            }
        }
    }
}

@Composable
private fun Counter(label: String, value: String, change: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value,
            { if (it.length <= 4 && it.all { c -> c in '0'..'9' }) change(it) },
            Modifier.weight(1f),
            label = { Text(label) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        IconButton({ change(((value.toIntOrNull() ?: 0) - 1).coerceAtLeast(0).toString()) }) {
            Text("−", fontSize = 26.sp)
        }
        IconButton({ change(((value.toIntOrNull() ?: 0) + 1).coerceAtMost(9999).toString()) }) {
            Text("+", fontSize = 26.sp)
        }
    }
}

@Composable
fun SiteFilters(vm: FieldModel) {
    Actions {
        Choice("Tümü", vm.triageFilter == null && vm.statusFilter == null) {
            vm.triageFilter = null
            vm.statusFilter = null
        }
        Triage.entries.forEach { t ->
            Choice(t.name, vm.triageFilter == t) {
                vm.triageFilter = if (vm.triageFilter == t) null else t
            }
        }
        SiteState.entries.forEach { s ->
            Choice(s.label, vm.statusFilter == s) {
                vm.statusFilter = if (vm.statusFilter == s) null else s
            }
        }
    }
}

fun FieldModel.visible(site: Worksite) =
    (triageFilter == null || site.triage == triageFilter) &&
        (statusFilter == null || site.state == statusFilter)
