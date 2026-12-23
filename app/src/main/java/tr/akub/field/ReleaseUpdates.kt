package tr.akub.field

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*

const val RELEASE_REPO = "TayTaykir22/meb-akub-gps"
private const val RELEASE_PAGE = "https://github.com/$RELEASE_REPO/releases"

data class ReleaseUpdate(val tag: String, val notes: String, val apk: String?)

private fun version(value: String): List<Int>? {
    val match =
        Regex("""[vV]?(\d+)\.(\d+)(?:\.(\d+))?(?:\+[a-zA-Z0-9.-]+)?""").matchEntire(value.trim())
            ?: return null
    return (1..3).map { match.groupValues[it].ifEmpty { "0" }.toIntOrNull() ?: return null }
}

fun newerRelease(tag: String, current: String): Boolean {
    val latest = version(tag) ?: return false
    val installed = version(current) ?: return false
    for (i in latest.indices) if (latest[i] != installed[i]) return latest[i] > installed[i]
    return false
}

fun releaseInfo(body: String, current: String): ReleaseUpdate? =
    runCatching {
            val root = JsonParser.parseString(body).asJsonObject
            val tag = root["tag_name"].asString
            if (
                root["draft"]?.asBoolean == true ||
                    root["prerelease"]?.asBoolean == true ||
                    !newerRelease(tag, current)
            )
                return null
            val notes =
                root["body"]?.takeUnless { it.isJsonNull }?.asString.orEmpty().trim().take(5000)
            val assets =
                root
                    .getAsJsonArray("assets")
                    ?.mapNotNull {
                        it.asJsonObject["browser_download_url"]?.asString?.takeIf { url ->
                            url.startsWith("$RELEASE_PAGE/download/$tag/") &&
                                url.endsWith(".apk", true) &&
                                URI(url).path.substringAfter("/download/$tag/").let { path ->
                                    '/' !in path && '\\' !in path
                                }
                        }
                    }
                    .orEmpty()
            // Let the user choose on GitHub when there are multiple architectures or variants.
            ReleaseUpdate(tag, notes, assets.singleOrNull())
        }
        .getOrNull()

suspend fun checkRelease(): ReleaseUpdate? =
    withContext(Dispatchers.IO) {
        try {
            val connection =
                URL("https://api.github.com/repos/$RELEASE_REPO/releases/latest").openConnection()
                    as HttpsURLConnection
            try {
                connection.connectTimeout = 4000
                connection.readTimeout = 5000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "MEB-AKUB/" + BuildConfig.VERSION_NAME)
                if (connection.responseCode != 200) return@withContext null
                val body =
                    connection.inputStream.bufferedReader().use { reader ->
                        val buf = CharArray(8192)
                        val text = StringBuilder()
                        while (true) {
                            ensureActive()
                            val n = reader.read(buf)
                            if (n < 0) break
                            if (text.length + n > 524288) return@withContext null
                            text.append(buf, 0, n)
                        }
                        text.toString()
                    }
                releaseInfo(body, BuildConfig.VERSION_NAME)
            } finally {
                connection.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

@Composable
fun UpdatePrompt(vm: FieldModel, online: Boolean, idle: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(online, idle) { if (online && idle) vm.checkUpdates() }
    if (!idle || !online) return
    val release = vm.release ?: return
    fun close() {
        vm.release = null
    }
    fun open(url: String) =
        runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        .addCategory(Intent.CATEGORY_BROWSABLE)
                )
            }
            .isSuccess
    AlertDialog(
        onDismissRequest = { close() },
        title = { Title("Yeni Güncelleme Mevcut") },
        text = {
            Column(Modifier.heightIn(max = 330.dp).verticalScroll(rememberScrollState())) {
                Text("Sürüm " + BuildConfig.VERSION_NAME + " → " + release.tag)
                Spacer(Modifier.height(12.dp))
                Text(release.notes.ifBlank { "Sürüm notları GitHub sayfasında yer alır." })
            }
        },
        dismissButton = { Alt("Daha sonra") { close() } },
        confirmButton = {
            Btn(if (release.apk != null) "APK indir" else "Sürümü aç") {
                if ((release.apk == null || !open(release.apk)) && !open("$RELEASE_PAGE/latest"))
                    context.toast("Bağlantı açılamadı. Tarayıcınızı kontrol edin.")
                close()
            }
        },
    )
}
