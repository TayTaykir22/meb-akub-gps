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
                "site" ->
                    require(
                        p.sector == null &&
                            p.site!!.valid() &&
                            row.key ==
                                (if (row.owner == "self") "" else row.owner + "_") +
                                    "site_" +
                                    p.site.id
                    )
                "sector" ->
                    require(
                        p.site == null &&
                            p.sector!!.path.stage in Stage.entries &&
                            p.sector.path.name.matches(sectorPattern) &&
                            p.sector.path.roomId == row.room &&
                            validSector(p.sector.points) &&
                            row.key ==
                                (if (row.owner == "self") "" else row.owner + "_") +
                                    "sector_" +
                                    p.sector.path.uid
                    )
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
    val operation =
        current.flatMapLatest { dao.watch(it) }.stateIn(scope, SharingStarted.Eagerly, null)
    val identity = MutableStateFlow<String?>(null)
    private val removed = MutableSharedFlow<Set<String>>()
    val deletedSites = removed.asSharedFlow()

    private fun userId() = if (configured) auth.currentUser?.uid else null

    suspend fun erase(request: DrillRemoval) {
        val result =
            mutex.withLock {
                if (current.value != request.room) return
                try {
                    app.db.eraseDrill(request, userId())
                } catch (e: IllegalArgumentException) {
                    app.gps.error.value =
                        "Silme yetkisi veya bağlı kayıtlar değişti • Listeyi kontrol edin"
                    return
                }
            }
        schedule()
        removed.emit(result)
    }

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
        auth.addAuthStateListener { identity.value = it.currentUser?.uid }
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
                                            val outbox = dao.pending().filter { it.room == id }
                                            val present =
                                                snapshot.documents.mapTo(mutableSetOf()) { it.id }
                                            // A drill owner may have removed one of our published
                                            // records.
                                            // Keep private originals and any edits still in the
                                            // outbox.
                                            if (
                                                uid != null &&
                                                    dao.operation(id)?.mode == OperationMode.DRILL
                                            ) {
                                                dao.records(id)
                                                    .filter { row ->
                                                        row.owner == "self" &&
                                                            uid + "_" + row.key !in present &&
                                                            outbox.none { it.key == row.key }
                                                    }
                                                    .forEach { dao.remove(id, it.key) }
                                            }
                                            val pendingDeletes =
                                                outbox
                                                    .filter { it.kind == "eraseRemote" }
                                                    .map { it.key }
                                                    .toSet()
                                            val keep =
                                                rows.mapTo(mutableSetOf()) { it.key } -
                                                    pendingDeletes
                                            (previous.keys - keep).forEach { dao.remove(id, it) }
                                            rows
                                                .filter { it.key in keep && previous[it.key] != it }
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

    suspend fun enter(
        raw: String,
        create: Boolean,
        name: String,
        role: String,
        mode: OperationMode? = null,
    ) {
        val codeValue = raw.trim().uppercase(java.util.Locale.ROOT)
        val id = roomKey(codeValue)
        require(name.isNotBlank() && role in roles && current.value.isEmpty())
        if (dao.pending().any { it.room == id && it.kind == "leave" }) {
            app.gps.error.value = "Önce çevrimiçi olarak önceki ayrılma işlemini tamamlayın"
            return
        }
        require(create == (mode != null))
        val op =
            Operation(id, codeValue, create, System.currentTimeMillis() + ROOM_LIFE, mode = mode)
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
        publish(site.sector, "site_" + site.id, "site", Packet(profile.value, site = site), enable)

    suspend fun share(shape: Shape, enable: Boolean) =
        publish(
            shape.path.uid,
            "sector_" + shape.path.uid,
            "sector",
            Packet(profile.value, sector = shape),
            enable,
        )

    private suspend fun publish(
        sector: String,
        key: String,
        kind: String,
        packet: Packet,
        enable: Boolean,
    ) {
        val id = current.value
        val accepted =
            app.db.withTransaction {
                val op = dao.operation(id) ?: return@withTransaction false
                if (
                    id.isEmpty() ||
                        dao.sector(sector)?.roomId != id ||
                        op.expires <= System.currentTimeMillis()
                )
                    return@withTransaction false
                if (!enable && !op.permitsDeletion(id, userId())) return@withTransaction false
                if (packet.site != null && dao.site(packet.site.id) != packet.site)
                    return@withTransaction false
                val row =
                    Entry(id, key, "self", kind, json.toJson(packet), System.currentTimeMillis())
                if (enable && decode(row) == null) return@withTransaction false
                dao.stage(row, !enable)
                true
            }
        if (accepted) schedule()
        else app.gps.error.value = "Paylaşım değişmedi • Oda, yetki ve kayıt boyutunu kontrol edin"
    }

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

    suspend fun leave() =
        mutex.withLock {
            val id = current.value
            if (id.isBlank()) return
            if (
                configured &&
                    dao.operation(id)?.joined == true &&
                    (dao.operation(id)?.expires ?: 0) > System.currentTimeMillis() &&
                    dao.pending().any {
                        it.room == id &&
                            (it.kind.startsWith("erase") ||
                                it.kind in listOf("site", "sector") ||
                                (it.kind == "delete" &&
                                    (it.key.startsWith("site_") || it.key.startsWith("sector_"))))
                    }
            ) {
                app.gps.error.value = "Sektör ve çalışma alanı işlemlerinin eşitlenmesini bekleyin"
                return
            }
            sharing.value = false
            app.stopService(Intent(app, LocationSharingService::class.java))
            current.value = ""
            code.value = ""
            prefs.edit().remove("room").remove("code").remove("broadcastRoom").apply()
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
        val confirmed =
            store
                .runTransaction { tx ->
                    val snap = tx.get(ref)
                    val exp =
                        if (!snap.exists()) {
                            require(op.creator && !op.joined && op.mode != null)
                            tx.set(
                                ref,
                                mapOf(
                                    "owner" to uid,
                                    "mode" to op.mode.name,
                                    "expires" to
                                        com.google.firebase.Timestamp(java.util.Date(op.expires)),
                                ),
                            )
                            op.expires
                        } else {
                            if (op.creator)
                                require(
                                    snap.getString("owner") == uid &&
                                        snap.getString("mode") == op.mode?.name
                                )
                            requireNotNull(snap.getTimestamp("expires")).toDate().time
                        }
                    require(exp > System.currentTimeMillis())
                    tx.set(ref.collection("members").document(uid), mapOf("uid" to uid))
                    op.copy(
                        joined = true,
                        expires = exp,
                        ownerUid =
                            if (snap.exists()) requireNotNull(snap.getString("owner")) else uid,
                        mode =
                            if (snap.exists())
                                snap.getString("mode")?.let { OperationMode.valueOf(it) }
                            else op.mode,
                    )
                }
                .await()
        return confirmed.also { dao.operation(it) }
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
                        val protected =
                            p.kind == "erase" ||
                                p.kind == "eraseRemote" ||
                                (p.kind == "delete" &&
                                    (p.key.startsWith("site_") || p.key.startsWith("sector_")))
                        if (protected && !op.permitsDeletion(p.room, uid)) {
                            if (p.kind == "delete") {
                                dao.ack(p.room, p.key, p.revision)
                                continue
                            }
                            notice.value = "Silme bekliyor • Oda sahibinin oturumu gerekli"
                            return@withTimeout false
                        }
                        val row = dao.entry(p.room, p.key)
                        val ref =
                            if (p.kind == "eraseRemote")
                                roomRef(p.room).collection("entries").document(p.key)
                            else document(p.room, uid, p.key)
                        if (p.kind == "leave") {
                            roomRef(p.room).collection("members").document(uid).delete().await()
                            dao.forget(p.room)
                        } else if (protected || p.kind == "delete") {
                            ref.delete().await()
                        } else if (row != null) {
                            val data =
                                fields(uid, p.kind, row.body, row.time, op.expires)
                                    .toMutableMap<String, Any?>()
                            if (
                                p.kind in listOf("site", "sector") && op.mode != OperationMode.DRILL
                            )
                                data["expires"] = null
                            ref.set(data).await()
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
