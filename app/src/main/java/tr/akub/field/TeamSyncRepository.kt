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
            require(row.inactive != true && row.body.length <= 20000)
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

    fun active() = operation.value?.active(current.value, userId()) == true

    suspend fun insert(data: Dataset, expectedRoom: String = current.value) {
        app.db.withTransaction {
            if (expectedRoom != current.value) throw InactiveRoom()
            app.db.storeMission(data, expectedRoom, userId())
        }
    }

    suspend fun save(site: Worksite, editing: Boolean): Worksite =
        app.db.withTransaction { app.db.saveWorksite(site, current.value, userId(), editing) }

    suspend fun changeStage(path: Path): Path =
        app.db.withTransaction {
            val id = current.value
            app.db.requireActive(id, userId())
            val old = requireNotNull(dao.sector(path.uid))
            require(old.roomId == id)
            old.copy(stage = Stage.entries[(old.stage!!.ordinal + 1) % 3]).also {
                app.dao.update(it)
            }
        }

    suspend fun erase(request: DrillRemoval): Boolean {
        val result =
            mutex.withLock {
                if (
                    current.value != request.room ||
                        request.track != null && app.gps.recording.value == request.track
                )
                    return false
                try {
                    app.db.eraseDrill(request, userId())
                } catch (e: IllegalArgumentException) {
                    app.gps.error.value =
                        "Silme yetkisi veya bağlı kayıtlar değişti • Listeyi kontrol edin"
                    return false
                }
            }
        schedule()
        removed.emit(result)
        return true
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
                                                    inactive = doc.getBoolean("active") == false,
                                                )
                                            if (entry.inactive == true || decode(entry) != null)
                                                entry
                                            else null
                                        }
                                    app.db.withTransaction {
                                        if (current.value == id) {
                                            val previous = dao.remote(id).associateBy { it.key }
                                            val keep = rows.mapTo(mutableSetOf()) { it.key }
                                            if (dao.operation(id)?.mode == OperationMode.DRILL)
                                                (previous.keys - keep).forEach {
                                                    dao.remove(id, it)
                                                }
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
        passcode: String? = null,
    ) =
        mutex.withLock {
            if (create && !validCreationCode(passcode)) {
                app.gps.error.value = "Hatalı oda oluşturma şifresi."
                return@withLock
            }
            val codeValue = raw.trim().uppercase(java.util.Locale.ROOT)
            val id = roomKey(codeValue)
            require(name.isNotBlank() && role in roles && current.value.isEmpty())
            if (dao.pending().any { it.room == id && it.kind == "leave" }) {
                app.gps.error.value = "Önce çevrimiçi olarak önceki ayrılma işlemini tamamlayın"
                return
            }
            require(create == (mode != null))
            val op =
                Operation(
                    id,
                    codeValue,
                    create,
                    System.currentTimeMillis() + ROOM_LIFE,
                    mode = mode,
                    creationApproved = create,
                )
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
        publish("pin_" + pin.id, "pin", Packet(profile.value, pin = pin), enable)

    suspend fun share(site: Worksite, enable: Boolean) =
        publish("site_" + site.id, "site", Packet(profile.value, site = site), enable)

    suspend fun share(shape: Shape, enable: Boolean) =
        publish("sector_" + shape.path.uid, "sector", Packet(profile.value, sector = shape), enable)

    private suspend fun publish(key: String, kind: String, packet: Packet, enable: Boolean) {
        val id = current.value
        val accepted =
            app.db.withTransaction {
                val uid = userId() ?: throw InactiveRoom()
                val op = app.db.requireActive(id, uid)
                if (id != current.value) throw InactiveRoom()
                val own =
                    when {
                        packet.site != null ->
                            dao.site(packet.site.id) == packet.site &&
                                packet.site.creatorUid == uid &&
                                dao.sector(packet.site.sector)?.roomId == id
                        packet.sector != null ->
                            dao.sector(packet.sector.path.uid) == packet.sector.path &&
                                packet.sector.path.creatorUid == uid &&
                                packet.sector.path.roomId == id
                        packet.pin != null ->
                            app.dao.pin(packet.pin.id) == packet.pin &&
                                packet.pin.roomId == id &&
                                packet.pin.creatorUid == uid
                        else -> false
                    }
                if (!own) return@withTransaction false
                if (enable) {
                    val row =
                        Entry(
                            id,
                            key,
                            "self",
                            kind,
                            json.toJson(packet),
                            System.currentTimeMillis(),
                        )
                    if (decode(row) == null) return@withTransaction false
                    dao.stage(row, uid)
                } else {
                    if (op.mode != OperationMode.DRILL) return@withTransaction false
                    dao.queueRemoval(id, key, uid)
                }
                true
            }
        if (accepted) schedule()
        else app.gps.error.value = "Paylaşım değişmedi • Oda, yetki ve kayıt boyutunu kontrol edin"
    }

    private suspend fun send(key: String, kind: String, packet: Packet) {
        val id = current.value
        require(id.isNotEmpty() && kind in listOf("profile", "chat"))
        if ((dao.operation(id)?.expires ?: 0) <= System.currentTimeMillis()) {
            app.gps.error.value = "Oda süresi doldu"
            return
        }
        val row = Entry(id, key, "self", kind, json.toJson(packet), System.currentTimeMillis())
        require(decode(row) != null)
        dao.stage(row, userId())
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
        if (dao.operation(id) != null) dao.enqueue(Pending(id, "live", "stop", actor = userId()))
        if (prefs.getString("broadcastRoom", null) == id)
            prefs.edit().remove("broadcastRoom").apply()
        schedule()
    }

    suspend fun leave() =
        mutex.withLock {
            val id = current.value
            if (id.isBlank()) return
            val op = dao.operation(id)
            sharing.value = false
            app.stopService(Intent(app, LocationSharingService::class.java))
            app.db.withTransaction {
                current.value = ""
                if (configured && op?.joined == true) {
                    dao.enqueue(Pending(id, "live", "stop", actor = op.memberUid))
                    dao.enqueue(Pending(id, "leave", "leave", actor = op.memberUid))
                } else dao.cancelPending(id)
            }
            code.value = ""
            prefs.edit().remove("room").remove("code").remove("broadcastRoom").apply()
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
                            require(
                                op.creator &&
                                    op.creationApproved == true &&
                                    !op.joined &&
                                    op.mode != null
                            )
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
                    tx.set(
                        ref.collection("members").document(uid),
                        mapOf("uid" to uid, "active" to true),
                    )
                    op.copy(
                        joined = true,
                        memberUid = uid,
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

    private fun fields(uid: String, kind: String, body: String, time: Long, op: Operation) =
        mapOf(
            "owner" to uid,
            "kind" to kind,
            "body" to body,
            "time" to time,
            "updated" to FieldValue.serverTimestamp(),
            "active" to true,
            "expires" to
                if (op.mode == OperationMode.DRILL)
                    com.google.firebase.Timestamp(java.util.Date(op.expires))
                else null,
        )

    // A stopped broadcast keeps its document but must no longer expose a live fix.
    private suspend fun deactivate(op: Operation, uid: String, key: String) {
        val ref = document(op.room, uid, key)
        store
            .runTransaction { tx ->
                val snap = tx.get(ref)
                if (snap.exists() && snap.getBoolean("active") != false) {
                    val data =
                        fields(
                            uid,
                            key,
                            if (key == "live") "{}" else requireNotNull(snap.getString("body")),
                            System.currentTimeMillis(),
                            op,
                        )
                    tx.set(ref, data + ("active" to false))
                }
                true
            }
            .await()
    }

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
                        val op = dao.operation(p.room)
                        if (
                            op != null &&
                                op.joined &&
                                op.expires > System.currentTimeMillis() &&
                                (p.actor == null || p.actor == uid) &&
                                (op.memberUid == null || op.memberUid == uid)
                        )
                            deactivate(op, uid, "live")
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
                        if (p.actor != null && p.actor != uid) {
                            notice.value = "Eşitleme için önceki kullanıcı oturumu gerekli"
                            return@withTimeout false
                        }
                        val ref = document(p.room, uid, p.key)
                        when (p.kind) {
                            "leave" -> {
                                deactivate(op, uid, "profile")
                                roomRef(p.room)
                                    .collection("members")
                                    .document(uid)
                                    .set(mapOf("uid" to uid, "active" to false))
                                    .await()
                                dao.operation(op.copy(joined = false))
                            }
                            "erase" ->
                                if (
                                    op.permitsDeletion(p.room, uid, p.actor) &&
                                        p.key.matches(
                                            Regex("(pin_[0-9]{1,19}|(sector|site)_[a-f0-9-]{36})")
                                        )
                                ) {
                                    store
                                        .runTransaction { tx ->
                                            val doc = tx.get(ref)
                                            if (doc.exists()) {
                                                require(doc.getString("owner") == uid)
                                                tx.delete(ref)
                                            }
                                            true
                                        }
                                        .await()
                                }
                            // v3 requests have no proven author. Never replay an owner override.
                            "eraseRemote",
                            "delete" -> Unit
                            "pin",
                            "site",
                            "sector",
                            "profile",
                            "chat" ->
                                dao.entry(p.room, p.key)?.let { row ->
                                    if (row.owner == "self")
                                        ref.set(fields(uid, p.kind, row.body, row.time, op)).await()
                                }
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
                            fields(uid, "live", body, b.point.time, op),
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
