package tr.akub.field

import android.content.*
import android.os.BatteryManager
import androidx.room.withTransaction
import androidx.work.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.*
import com.google.gson.Gson
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

fun Context.battery() =
    getSystemService(BatteryManager::class.java)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        .takeIf { it in 0..100 } ?: -1

private val json = Gson()

fun decode(row: Entry): DisplayEntry? =
    runCatching {
            require(row.body.length <= 20000)
            val p = json.fromJson(row.body, Packet::class.java)
            val profile = p.profile
            require(
                profile.name.isNotBlank() &&
                    profile.name.length <= 24 &&
                    profile.role in roles &&
                    profile.status in statuses &&
                    profile.battery in -1..100
            )
            when (row.kind) {
                "live" ->
                    require(
                        p.location!!.point.validPosition() &&
                            p.location.point.time == row.time &&
                            row.time > 0 &&
                            p.location.battery in -1..100 &&
                            (p.location.accuracy == null ||
                                (p.location.accuracy.isFinite() && p.location.accuracy >= 0)) &&
                            (p.location.bearing == null || p.location.bearing in 0.0..360.0)
                    )
                "chat" ->
                    require(
                        p.message!!.length in 1..500 &&
                            (p.attached == null || p.attached.validPosition())
                    )
                "site" -> require(p.site!!.valid())
                "pin" ->
                    require(
                        p.pin!!.point.validPosition() &&
                            p.pin.name.length <= 256 &&
                            p.pin.note.length <= 8192 &&
                            p.pin.kind in Kind.entries &&
                            p.pin.kind != Kind.TEAM
                    )
                "profile" -> Unit
                else -> error("Bilinmeyen kayıt")
            }
            DisplayEntry(row, p)
        }
        .getOrNull()

fun crews(rows: List<DisplayEntry>): List<Crew> =
    rows
        .filter { it.row.owner != "self" && it.row.kind in listOf("profile", "live") }
        .groupBy { it.row.owner }
        .map { (id, list) ->
            val profile =
                list.firstOrNull { it.row.kind == "profile" }?.packet?.profile
                    ?: list.first().packet.profile
            val fix = list.firstOrNull { it.row.kind == "live" }?.packet?.location
            Crew(id, profile, fix)
        }

@OptIn(ExperimentalCoroutinesApi::class)
class TeamSyncRepository(private val app: FieldApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao
        get() = app.ops

    private val prefs = app.prefs
    private val mutex = Mutex()
    private val account by lazy {
        FirebaseApp.getApps(app).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
    }
    val configured
        get() = account != null

    private val auth by lazy { FirebaseAuth.getInstance(requireNotNull(account)) }
    private val store by lazy {
        FirebaseFirestore.getInstance(requireNotNull(account)).apply {
            firestoreSettings =
                FirebaseFirestoreSettings.Builder()
                    .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
                    .build()
        }
    }
    private val current = MutableStateFlow(prefs.getString("room", "").orEmpty())
    val room = current.asStateFlow()
    val code = MutableStateFlow(prefs.getString("code", "").orEmpty())
    val profile =
        MutableStateFlow(
            Profile(
                prefs.getString("callsign", "").orEmpty(),
                prefs.getString("role", roles[1])!!,
                prefs.getString("status", statuses.first())!!,
                app.battery(),
            )
        )
    val online = connectivity(app).stateIn(scope, SharingStarted.Eagerly, false)
    val sharing = MutableStateFlow(false)
    val notice = MutableStateFlow("")
    val liveStatus = MutableStateFlow("")
    private val connected = MutableStateFlow("")
    private val reconnect = MutableStateFlow(0)
    val entries =
        current
            .flatMapLatest { id ->
                if (id.isEmpty()) flowOf(emptyList())
                else
                    dao.entries(id)
                        .map { list -> list.mapNotNull(::decode) }
                        .onStart { emit(emptyList()) }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val queued = current.flatMapLatest { dao.count(it) }.stateIn(scope, SharingStarted.Eagerly, 0)

    fun start() {
        scope.launch {
            current.collectLatest { id ->
                if (id.isEmpty()) return@collectLatest
                while (isActive) {
                    val remaining = (dao.operation(id)?.expires ?: 0) - System.currentTimeMillis()
                    if (remaining <= 0) {
                        if (sharing.value) stopSharing()
                        notice.value = "Oda süresi doldu • Yeni oda açın"
                        break
                    }
                    delay(minOf(remaining, 60000))
                }
            }
        }
        if (!configured) return
        scope.launch {
            val old = prefs.getString("broadcastRoom", null)
            if (!old.isNullOrBlank() && !sharing.value) revoke(old)
            combine(online, current, reconnect) { on, id, _ -> on to id }
                .collectLatest { (on, id) ->
                    connected.value = ""
                    if (!on) {
                        notice.value = "Çevrimdışı • Değişiklikler cihazda"
                        return@collectLatest
                    }
                    if (id.isEmpty()) {
                        flush()
                        return@collectLatest
                    }
                    while (isActive && id == current.value) {
                        notice.value = "Odaya bağlanılıyor"
                        val ok = flush()
                        if (connected.value == id) {
                            val failure = CompletableDeferred<Unit>()
                            val snapshots =
                                kotlinx.coroutines.channels.Channel<QuerySnapshot>(
                                    kotlinx.coroutines.channels.Channel.CONFLATED
                                )
                            val reg =
                                roomRef(id).collection("entries").addSnapshotListener(
                                    MetadataChanges.INCLUDE
                                ) { snapshot, error ->
                                    if (error != null) {
                                        failure.complete(Unit)
                                        return@addSnapshotListener
                                    }
                                    if (
                                        snapshot == null ||
                                            snapshot.metadata.isFromCache ||
                                            snapshot.metadata.hasPendingWrites()
                                    )
                                        return@addSnapshotListener
                                    snapshots.trySend(snapshot)
                                }
                            val consumer = launch {
                                val uid = auth.currentUser?.uid
                                for (snapshot in snapshots) {
                                    val rows =
                                        snapshot.documents.mapNotNull { doc ->
                                            val owner =
                                                doc.getString("owner") ?: return@mapNotNull null
                                            if (owner == uid) return@mapNotNull null
                                            val entry =
                                                Entry(
                                                    id,
                                                    doc.id,
                                                    owner,
                                                    doc.getString("kind") ?: return@mapNotNull null,
                                                    doc.getString("body") ?: return@mapNotNull null,
                                                    doc.getLong("time") ?: return@mapNotNull null,
                                                )
                                            if (decode(entry) != null) entry else null
                                        }
                                    app.db.withTransaction {
                                        if (current.value == id) {
                                            val previous = dao.remote(id).associateBy { it.key }
                                            val keep = rows.mapTo(mutableSetOf()) { it.key }
                                            (previous.keys - keep).forEach { dao.remove(id, it) }
                                            rows
                                                .filter { previous[it.key] != it }
                                                .forEach { dao.put(it) }
                                        }
                                    }
                                }
                            }
                            try {
                                if (ok) notice.value = "Oda bağlı"
                                val remaining =
                                    (dao.operation(id)?.expires ?: 0) - System.currentTimeMillis()
                                if (remaining > 0) withTimeoutOrNull(remaining) { failure.await() }
                            } finally {
                                reg.remove()
                                snapshots.close()
                                consumer.cancel()
                                connected.value = ""
                            }
                        }
                        if ((dao.operation(id)?.expires ?: 0) <= System.currentTimeMillis()) {
                            notice.value = "Oda süresi doldu"
                            stopSharing()
                            break
                        }
                        notice.value = "Bağlantı kurulamadı • Kodu ve yetkileri kontrol edin"
                        delay(30000)
                    }
                }
        }
    }

    suspend fun enter(raw: String, create: Boolean, name: String, role: String) {
        val codeValue = raw.trim().uppercase(java.util.Locale.ROOT)
        val id = roomKey(codeValue)
        require(name.isNotBlank() && role in roles && current.value.isEmpty())
        if (dao.pending().any { it.room == id && it.kind == "leave" }) {
            app.gps.error.value = "Önce çevrimiçi olarak önceki ayrılma işlemini tamamlayın"
            return
        }
        val op = Operation(id, codeValue, create, System.currentTimeMillis() + ROOM_LIFE)
        dao.operation(op)
        prefs.edit().putString("room", id).putString("code", codeValue).apply()
        code.value = codeValue
        current.value = id
        update(name, role, profile.value.status)
    }

    suspend fun update(name: String, role: String, status: String) {
        require(
            name.isNotBlank() && name.trim().length <= 24 && role in roles && status in statuses
        )
        val p = Profile(name.trim(), role, status, app.battery())
        profile.value = p
        prefs
            .edit()
            .putString("callsign", p.name)
            .putString("role", role)
            .putString("status", status)
            .apply()
        if (current.value.isNotBlank()) send("profile", "profile", Packet(p))
    }

    suspend fun chat(text: String, point: Pos?) {
        require(text.isNotBlank() && text.length <= 500)
        send(
            "chat_" + UUID.randomUUID(),
            "chat",
            Packet(profile.value, message = text.trim(), attached = point),
        )
    }

    suspend fun share(pin: Pin, enable: Boolean) =
        send("pin_${pin.id}", "pin", Packet(profile.value, pin = pin), !enable)

    suspend fun share(site: Worksite, enable: Boolean) =
        send("site_${site.id}", "site", Packet(profile.value, site = site), !enable)

    private suspend fun send(key: String, kind: String, packet: Packet, delete: Boolean = false) {
        val id = current.value
        require(id.isNotEmpty())
        if ((dao.operation(id)?.expires ?: 0) <= System.currentTimeMillis()) {
            app.gps.error.value = "Oda süresi doldu"
            return
        }
        val row = Entry(id, key, "self", kind, json.toJson(packet), System.currentTimeMillis())
        require(delete || decode(row) != null)
        dao.stage(row, delete)
        schedule()
    }

    fun stopSharing() {
        sharing.value = false
        app.stopService(Intent(app, LocationSharingService::class.java))
    }

    fun requestRevoke(id: String) {
        scope.launch { revoke(id) }
    }

    suspend fun revoke(id: String) {
        if (id.isBlank() || !configured) return
        if (dao.operation(id) != null) dao.enqueue(Pending(id, "live", "stop"))
        if (prefs.getString("broadcastRoom", null) == id)
            prefs.edit().remove("broadcastRoom").apply()
        schedule()
    }

    suspend fun leave() {
        val id = current.value
        if (id.isBlank()) return
        sharing.value = false
        app.stopService(Intent(app, LocationSharingService::class.java))
        current.value = ""
        code.value = ""
        prefs.edit().remove("room").remove("code").remove("broadcastRoom").apply()
        mutex.withLock {
            app.db.withTransaction {
                val op = dao.operation(id)
                dao.cancelPending(id)
                dao.clearEntries(id)
                if (configured && op?.joined == true) {
                    dao.enqueue(Pending(id, "live", "stop"))
                    dao.enqueue(Pending(id, "profile", "delete"))
                    dao.enqueue(Pending(id, "leave", "leave"))
                } else dao.forget(id)
            }
        }
        schedule()
    }

    private fun schedule() {
        if (!configured) return
        val request =
            OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
        WorkManager.getInstance(app)
            .enqueueUniqueWork("akub-outbox", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        if (online.value) scope.launch { flush() }
    }

    fun retry() {
        reconnect.value++
        schedule()
    }

    private fun roomRef(id: String) = store.collection("rooms").document(id)

    private suspend fun join(op: Operation, uid: String): Operation {
        val ref = roomRef(op.room)
        val expiry =
            store
                .runTransaction { tx ->
                    val snap = tx.get(ref)
                    val exp =
                        if (!snap.exists()) {
                            require(op.creator)
                            tx.set(
                                ref,
                                mapOf(
                                    "owner" to uid,
                                    "expires" to
                                        com.google.firebase.Timestamp(java.util.Date(op.expires)),
                                ),
                            )
                            op.expires
                        } else {
                            if (op.creator) require(snap.getString("owner") == uid)
                            requireNotNull(snap.getTimestamp("expires")).toDate().time
                        }
                    require(exp > System.currentTimeMillis())
                    tx.set(ref.collection("members").document(uid), mapOf("uid" to uid))
                    exp
                }
                .await()
        return op.copy(joined = true, expires = expiry).also { dao.operation(it) }
    }

    private fun document(id: String, uid: String, key: String) =
        roomRef(id).collection("entries").document(uid + "_" + key)

    private fun fields(uid: String, kind: String, body: String, time: Long, expiry: Long) =
        mapOf(
            "owner" to uid,
            "kind" to kind,
            "body" to body,
            "time" to time,
            "updated" to FieldValue.serverTimestamp(),
            "expires" to com.google.firebase.Timestamp(java.util.Date(expiry)),
        )

    suspend fun flush(): Boolean {
        if (!configured) return true
        if (!online.value) return false
        return mutex.withLock {
            try {
                withTimeout(40000) {
                    val id = current.value
                    val pending = dao.pending()
                    if (id.isEmpty() && pending.isEmpty()) return@withTimeout true
                    val uid =
                        auth.currentUser?.uid
                            ?: requireNotNull(auth.signInAnonymously().await().user).uid
                    // Revocation must not wait for a different room to accept a new invitation.
                    for (p in pending.filter { it.kind == "stop" }) {
                        document(p.room, uid, "live").delete().await()
                        dao.ack(p.room, p.key, p.revision)
                    }
                    if (
                        id.isNotBlank() &&
                            connected.value != id &&
                            (dao.operation(id)?.expires ?: 0) > System.currentTimeMillis()
                    ) {
                        val op = dao.operation(id) ?: return@withTimeout false
                        join(op, uid)
                        if (current.value == id) connected.value = id
                    }
                    for (p in pending) {
                        if (p.kind == "stop") continue
                        val op = dao.operation(p.room)
                        if (op == null || op.expires <= System.currentTimeMillis()) {
                            dao.ack(p.room, p.key, p.revision)
                            continue
                        }
                        if (!op.joined) continue
                        val row = dao.entry(p.room, p.key)
                        val ref = document(p.room, uid, p.key)
                        if (p.kind == "leave") {
                            roomRef(p.room).collection("members").document(uid).delete().await()
                            dao.forget(p.room)
                        } else if (p.kind == "delete") {
                            ref.delete().await()
                        } else if (row != null) {
                            ref.set(fields(uid, p.kind, row.body, row.time, op.expires)).await()
                        }
                        dao.ack(p.room, p.key, p.revision)
                    }
                    true
                }
            } catch (e: TimeoutCancellationException) {
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice.value = "Eşitleme bekliyor • Oda kodu, erişim veya ağ hatası"
                false
            }
        }
    }

    suspend fun broadcast(id: String, b: Broadcast): Boolean {
        if (
            !configured ||
                !online.value ||
                !sharing.value ||
                id != connected.value ||
                id != room.value
        )
            return false
        val op = dao.operation(id) ?: return false
        val uid = auth.currentUser?.uid ?: return false
        val body = json.toJson(Packet(profile.value.copy(battery = b.battery), location = b))
        // Transactions require a connection. No coordinate is appended to the durable outbox.
        return try {
            withTimeout(12000) {
                store
                    .runTransaction { tx ->
                        check(
                            sharing.value &&
                                current.value == id &&
                                online.value &&
                                System.currentTimeMillis() - b.point.time in -5000..20000
                        )
                        tx.set(
                            document(id, uid, "live"),
                            fields(uid, "live", body, b.point.time, op.expires),
                        )
                        true
                    }
                    .await()
            }
        } catch (e: TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = (applicationContext as FieldApp).sync
        if (!repo.configured) return Result.success()
        withTimeoutOrNull(5000) { repo.online.first { it } }
        return if (repo.flush()) Result.success() else Result.retry()
    }
}
