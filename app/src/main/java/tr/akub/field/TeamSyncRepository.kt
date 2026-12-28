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

    val mesh = MeshBridge(app)
    val route = MutableStateFlow(Pathway.OFF)
    val saved = dao.saved().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val coordinator = RoomSyncCoordinator(scope) { flush() }
    private val listeners = mutableListOf<ListenerRegistration>()
    private var listening = ""

    private fun userId() = identity.value

    private fun cachedUid() = if (configured) auth.currentUser?.uid else null

    private suspend fun cloudUid(): String =
        cachedUid() ?: requireNotNull(auth.signInAnonymously().await().user).uid

    fun active() = operation.value?.active(current.value, userId()) == true

    private suspend fun stage(
        id: String,
        key: String,
        kind: String,
        packet: Packet,
        time: Long = System.currentTimeMillis(),
    ) {
        val uid = requireNotNull(userId())
        app.db.requireActive(id, uid)
        val revision = if (kind == "sector" || kind == "site")
            maxOf(time, (dao.entry(id, key)?.time ?: 0L) + 1) else time
        val row = Entry(id, key, "self", kind, json.toJson(packet), revision)
        require(decode(row) != null)
        dao.stage(row, uid)
    }

    suspend fun insert(data: Dataset, expectedRoom: String = current.value) {
        app.db.withTransaction {
            if (expectedRoom != current.value) throw InactiveRoom()
            val uid = userId()
            val active = dao.operation(expectedRoom)?.active(expectedRoom, uid) == true
            app.db.storeMission(data.copy(pins = emptyList()), expectedRoom, uid)
            val p = profile.value
            data.pins.forEach { pin ->
                val own =
                    pin.copy(
                        roomId = expectedRoom.takeIf { active },
                        creatorUid = uid.takeIf { active },
                        id = 0,
                    )
                val n = app.dao.add(own)
                if (active && pin.kind != Kind.TEAM)
                    stage(expectedRoom, "pin_$n", "pin", Packet(p, pin = own.copy(id = n)))
            }
            data.shapes
                .filter { it.path.stage != null }
                .forEach { shape ->
                    val path = requireNotNull(dao.sector(shape.path.uid))
                    stage(
                        expectedRoom,
                        "sector_" + path.uid,
                        "sector",
                        Packet(p, sector = shape.copy(path = path)),
                    )
                }
            data.sites.forEach { site ->
                stage(expectedRoom, "site_" + site.id, "site", Packet(p, site = dao.site(site.id)))
            }
        }
        schedule()
    }

    suspend fun save(site: Worksite, editing: Boolean): Worksite {
        val result =
            app.db.withTransaction {
                val id = current.value
                val saved = app.db.saveWorksite(site, id, userId(), editing)
                stage(
                    id,
                    "site_" + site.id,
                    "site",
                    Packet(profile.value, site = saved),
                    saved.modified,
                )
                saved
            }
        schedule()
        return result
    }

    suspend fun changeStage(path: Path) {
        app.db.withTransaction {
            val id = current.value
            app.db.requireActive(id, userId())
            val old = requireNotNull(dao.sector(path.uid))
            require(old.roomId == id)
            val next = old.copy(stage = Stage.entries[(old.stage!!.ordinal + 1) % 3])
            app.dao.update(next)
            val points = app.dao.allVertices().filter { it.pathId == path.uid }.map { it.point }
            stage(
                id,
                "sector_" + path.uid,
                "sector",
                Packet(profile.value, sector = Shape(next, points)),
            )
        }
        schedule()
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
    val entries =
        current
            .flatMapLatest { id ->
                if (id.isEmpty()) flowOf(emptyList())
                else
                    dao.entries(id)
                        .map { list ->
                            list.mapNotNull(::decode).distinctBy { d ->
                                val p = d.packet
                                when (d.row.kind) {
                                    "sector" -> "sector:" + p.sector?.path?.name
                                    "site" -> "site:" + p.site?.code
                                    "chat" ->
                                        "chat:" +
                                            d.row.time +
                                            ":" +
                                            p.message +
                                            ":" +
                                            p.profile.name
                                    else -> d.row.key
                                }
                            }
                        }
                        .onStart { emit(emptyList()) }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())
    val queued = current.flatMapLatest { dao.count(it) }.stateIn(scope, SharingStarted.Eagerly, 0)

    fun start() {
        identity.value = prefs.getString("fieldUid", null) ?: cachedUid()
        scope.launch {
            val old = prefs.getString("broadcastRoom", null)
            if (!old.isNullOrBlank() && !sharing.value) revoke(old)
            coordinator.start()
            launch { watchSaved() }
            online.collect { coordinator.signal() }
        }
        WorkManager.getInstance(app)
            .enqueueUniquePeriodicWork(
                "akub-room-cache",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(15, java.util.concurrent.TimeUnit.MINUTES)
                    .build(),
            )
    }

    suspend fun enter(raw: String, name: String, role: String) =
        mutex.withLock {
            val codeValue = raw.trim().uppercase(java.util.Locale.ROOT)
            val h = roomKey(codeValue)
            require(name.isNotBlank() && role in roles && current.value.isEmpty())
            notice.value = "Oda doğrulanıyor…"
            try {
                require(configured && online.value)
                val op = withTimeout(20000) {
                    val uid = cloudUid()
                    require(dao.marks(h).none { it.type == "room" || it.member(uid) })
                    val tomb = cloudRevocations(h, uid)
                    if (tomb.isNotEmpty()) {
                        apply(h,uid,tomb,emptyList())
                        error("Üyelik kaldırıldı")
                    }
                    join(Operation(h, codeValue, false, 0), uid)
                }
                val member = requireNotNull(op.memberUid)
                dao.discard(h, "leave")
                dao.operation(op)
                prefs
                    .edit()
                    .putString("room", h)
                    .putString("code", codeValue)
                    .putString("fieldUid", member)
                    .apply()
                identity.value = member
                code.value = codeValue
                current.value = h
                update(name, role, profile.value.status)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                notice.value = "Oda doğrulanamadı • Kod, bağlantı, üyelik ve süreyi kontrol edin"
                app.gps.error.value = notice.value
            }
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

    private suspend fun send(key: String, kind: String, packet: Packet) {
        app.db.withTransaction { stage(current.value, key, kind, packet) }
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
        if (id.isBlank()) return
        app.db.withTransaction {
            if (dao.operation(id) != null) {
                dao.remove(id, "live")
                dao.enqueue(Pending(id, "live", "stop", actor = userId()))
            }
        }
        prefs.edit().remove("broadcastRoom").apply()
        schedule()
    }

    private fun disconnect() {
        stopSharing()
        listeners.forEach { it.remove() }
        listeners.clear()
        listening = ""
        mesh.close()
        current.value = ""
        code.value = ""
        route.value = Pathway.OFF
        prefs.edit().remove("room").remove("code").remove("broadcastRoom").apply()
    }

    suspend fun leave() =
        mutex.withLock {
            val h = current.value
            if (h.isBlank()) return@withLock
            revoke(h)
            dao.enqueue(Pending(h, "leave", "leave", actor = userId()))
            disconnect()
            schedule()
        }

    // Keep the lobby current even when there is no active room and no queued write.
    private suspend fun watchSaved() {
        if (!configured) return
        saved.collectLatest { rooms ->
            val handles = mutableListOf<ListenerRegistration>()
            try {
                for (op in rooms) {
                    val h = op.room
                    val uid = op.memberUid ?: continue
                    if (cachedUid() != uid) continue
                    val root = store.collection("room_deletions").document(h)
                    fun watch(ref: DocumentReference, type: String) {
                        handles += ref.addSnapshotListener(MetadataChanges.INCLUDE) { doc, err ->
                            if (err != null || doc == null || doc.metadata.isFromCache || doc.metadata.hasPendingWrites()) return@addSnapshotListener
                            scope.launch {
                                mutex.withLock {
                                    if (dao.operation(h)?.memberUid != uid) return@withLock
                                    if (type == "parent") {
                                        if (!doc.exists() && op.ownerUid != null && dao.pending().none { it.room == h && it.kind !in listOf("leave","stop") })
                                            apply(h,uid,listOf(Tombstone(h,"room",h,System.currentTimeMillis())),emptyList())
                                    } else marker(h,type,doc)?.let { apply(h,uid,listOf(it),emptyList()) }
                                }
                            }
                        }
                    }
                    watch(root,"room")
                    watch(root.collection("members").document(uid),"member")
                    watch(roomRef(h),"parent")
                }
                awaitCancellation()
            } finally { handles.forEach { it.remove() } }
        }
    }

    private fun schedule() {
        coordinator.signal()
        WorkManager.getInstance(app)
            .enqueueUniqueWork(
                "akub-outbox",
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        15,
                        java.util.concurrent.TimeUnit.SECONDS,
                    )
                    .build(),
            )
    }

    private fun roomRef(id: String) = store.collection("rooms").document(id)

    private suspend fun join(op: Operation, uid: String): Operation {
        val ref = roomRef(op.room)
        return store
            .runTransaction { tx ->
                val snap = tx.get(ref)
                require(snap.exists())
                val exp = requireNotNull(snap.getTimestamp("expires")).toDate().time
                require(exp > System.currentTimeMillis())
                val mode = OperationMode.valueOf(requireNotNull(snap.getString("mode")))
                require(op.mode == null || op.mode == mode)
                tx.set(
                    ref.collection("members").document(uid),
                    mapOf("uid" to uid, "active" to true),
                )
                op.copy(
                    creator = false,
                    joined = true,
                    memberUid = uid,
                    expires = exp,
                    ownerUid = snap.getString("owner"),
                    mode = mode,
                )
            }
            .await()
    }

    private fun document(id: String, uid: String, key: String) =
        roomRef(id).collection("entries").document(uid + "_" + key)

    private fun fields(uid: String, kind: String, body: String, time: Long, op: Operation) =
        mapOf(
            "owner" to uid,
            "kind" to kind,
            "body" to body,
            "time" to time,
            "updated_at_ms" to time,
            "updatedBy" to uid,
            "updated" to FieldValue.serverTimestamp(),
            "active" to true,
            "expires" to
                if (op.mode == OperationMode.DRILL)
                    com.google.firebase.Timestamp(java.util.Date(op.expires))
                else null,
        ) +
            when (kind) {
                "site" ->
                    mapOf(
                        "entityKey" to
                            requireNotNull(json.fromJson(body, Packet::class.java).site).code
                    )
                "sector" ->
                    mapOf(
                        "entityKey" to
                            requireNotNull(json.fromJson(body, Packet::class.java).sector).path.name
                    )
                else -> emptyMap()
            }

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

    private suspend fun apply(h: String, uid: String, marks: List<Tombstone>, rows: List<Entry>, absent: Set<String>? = null) {
        val before =
            if (marks.isNotEmpty() || absent != null) dao.snapshotSites().map { it.id }.toSet() else emptySet()
        val closed =
            app.db.withTransaction {
                if (app.db.applyMarks(h, uid, marks)) return@withTransaction true
                val all = dao.marks(h)
                if (!absent.isNullOrEmpty()) dao.prune(h,uid,absent,all)
                for (incoming in rows) {
                    val author = incoming.owner
                    if (incoming.room != h || author == "self" ||
                        !incoming.key.startsWith(author + "_") || blocked(incoming, uid, all)) continue
                    // A command edit retains the original author's Firestore key.
                    val row = if (author == uid) {
                        if (incoming.kind != "sector" && incoming.kind != "site") continue
                        incoming.copy(owner = "self", key = incoming.key.removePrefix(uid + "_"))
                    } else incoming
                    if ((dao.entry(h, row.key)?.time ?: 0) >= row.time) continue
                    val decoded = decode(row)
                    if (row.inactive == true || decoded != null) {
                        val sector = decoded?.packet?.sector
                        if (sector != null && sector.path.roomId == h) {
                            val existing = dao.sector(sector.path.uid)
                            if (
                                existing == null &&
                                    app.dao.allPaths().none {
                                        it.roomId == h && it.name == sector.path.name
                                    }
                            ) {
                                app.dao.importData(
                                    Dataset(
                                        shapes =
                                            listOf(
                                                sector.copy(
                                                    path = sector.path.copy(creatorUid = author)
                                                )
                                            )
                                    )
                                )
                            } else if (existing?.roomId == h && existing.creatorUid == author) {
                                app.dao.update(existing.copy(stage = sector.path.stage))
                                app.dao.clearSectorVertices(existing.uid)
                                app.dao.append(sector.points.map { Vertex(existing.uid, it) })
                            }
                        }
                        decoded?.packet?.site?.let { site ->
                            val old = dao.site(site.id)
                            if (old != null && old.creatorUid == author && dao.sector(old.sector)?.roomId == h)
                                dao.updateSite(site.copy(creatorUid = author, sector = old.sector))
                        }
                        if (author == uid) dao.discard(h, row.key)
                        dao.put(row)
                    }
                }
                false
            }
        if (before.isNotEmpty()) removed.emit(before - dao.snapshotSites().map { it.id }.toSet())
        if (closed && h == current.value) {
            disconnect()
            notice.value = "Oda veya üyelik komuta merkezi tarafından kaldırıldı"
        }
    }

    private fun marker(h: String, kind: String, d: DocumentSnapshot): Tombstone? {
        val time = d.getLong("deleted_at_ms") ?: d.getLong("deletedAtMs") ?: return null
        return Tombstone(
            h,
            if (kind == "codes") if ('-' in d.id) "worksite" else "sector" else kind,
            d.id,
            time,
        )
    }

    private fun readDoc(h: String, d: DocumentSnapshot): Entry? {
        val e =
            Entry(
                h,
                d.id,
                d.getString("owner") ?: return null,
                d.getString("kind") ?: return null,
                d.getString("body") ?: return null,
                d.getLong("updated_at_ms") ?: d.getLong("time") ?: return null,
                d.getBoolean("active") == false,
            )
        if (e.inactive == true) return e
        val p = decode(e)?.packet ?: return null
        val code = d.getString("entityKey")
        return e.takeIf { code == null || code == (p.site?.code ?: p.sector?.path?.name) }
    }

    private fun unlisten() {
        listeners.forEach { it.remove() }
        listeners.clear()
        listening = ""
    }

    private fun listen(h: String, uid: String) {
        unlisten()
        listening = h
        fun accept(ms: List<Tombstone>, rows: List<Entry>) {
            scope.launch {
                mutex.withLock { if (current.value == h && listening == h) apply(h, uid, ms, rows) }
            }
        }
        fun failed() {
            scope.launch {
                mutex.withLock {
                    if (listening == h) {
                        unlisten()
                        route.value = Pathway.OFF
                    }
                }
            }
        }
        val root = store.collection("room_deletions").document(h)
        for ((ref, type) in
            listOf(root to "room", root.collection("members").document(uid) to "member")) {
            listeners +=
                ref.addSnapshotListener(MetadataChanges.INCLUDE) { doc, err ->
                    if (err != null) failed()
                    else if (doc != null && !doc.metadata.isFromCache)
                        marker(h, type, doc)?.let { accept(listOf(it), emptyList()) }
                }
        }
        for ((table, type) in
            listOf("codes" to "codes", "members" to "member", "entries" to "entry")) {
            listeners +=
                root.collection(table).addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
                    if (err != null) failed()
                    else if (snap != null && !snap.metadata.isFromCache)
                        accept(snap.documents.mapNotNull { marker(h, type, it) }, emptyList())
                }
        }
        listeners +=
            roomRef(h).collection("entries").addSnapshotListener(MetadataChanges.INCLUDE) {
                snap,
                err ->
                if (err != null) failed()
                else if (
                    snap != null && !snap.metadata.isFromCache && !snap.metadata.hasPendingWrites()
                )
                    scope.launch {
                        mutex.withLock {
                            if (current.value != h || listening != h) return@withLock
                            val ids = snap.documents.mapTo(hashSetOf()) { it.id }
                            val pending = dao.pending().filter { it.room == h }.map { it.key }.toSet()
                            // Callbacks can wait behind a commit. Only a direct server-confirmed
                            // absence can evict a previously uploaded record without a tombstone.
                            val suspects = dao.rows(h).mapNotNull { row ->
                                val id = if (row.owner == "self") uid + "_" + row.key else row.key
                                id.takeIf { it !in ids && row.key !in pending && !row.owner.startsWith("mesh") && row.owner != "radio" }
                            }
                            val absent = mutableSetOf<String>()
                            withTimeoutOrNull(7000) {
                                for (id in suspects) {
                                    val doc = try {
                                        roomRef(h).collection("entries").document(id).get(Source.SERVER).await()
                                    } catch (_: FirebaseFirestoreException) { continue }
                                    if (!doc.metadata.isFromCache && !doc.metadata.hasPendingWrites() && !doc.exists())
                                        absent.add(id)
                                }
                            }
                            apply(h,uid,emptyList(),snap.documents.mapNotNull { readDoc(h,it) },absent)
                        }
                    }
            }
    }

    private suspend fun cloudRevocations(h: String, uid: String): List<Tombstone> {
        val root = store.collection("room_deletions").document(h)
        return listOfNotNull(
            marker(h, "room", root.get(Source.SERVER).await()),
            marker(h, "member", root.collection("members").document(uid).get(Source.SERVER).await()),
        )
    }

    private suspend fun cloud(op: Operation): Boolean {
        if (!configured || !online.value) return false
        return withTimeoutOrNull(20000) {
            val h = op.room
            val uid = cloudUid()
            if (listening != h) {
                val marks = cloudRevocations(h, uid)
                if (marks.isNotEmpty()) {
                    apply(h, uid, marks, emptyList())
                    return@withTimeoutOrNull true
                }
                require(op.memberUid == uid || op.memberUid?.startsWith("local") == true)
                val joined = join(op, uid)
                dao.operation(joined)
                identity.value = uid
                prefs.edit().putString("fieldUid", uid).apply()
                listen(h, uid)
            }
            val confirmed = dao.operation(h) ?: return@withTimeoutOrNull false
            for (p in dao.pending().filter { it.room == h }.take(20)) {
                if (p.actor != null && p.actor != uid && !p.actor.startsWith("local")) continue
                if (p.kind == "stop") {
                    deactivate(confirmed, uid, "live")
                    prefs.edit().remove("cloudLive.$h").apply()
                } else if (p.kind == "leave") continue
                else if (p.kind in listOf("site", "sector", "pin", "chat", "profile", "live")) {
                    val row = dao.entry(h, p.key)
                    if (row != null && row.owner == "self" && !blocked(row, uid, dao.marks(h))) {
                        if (
                            p.kind != "live" ||
                                (sharing.value &&
                                    System.currentTimeMillis() - row.time in -5000..25000)
                        ) {
                            try {
                                if (p.kind == "live")
                                    prefs.edit().putBoolean("cloudLive.$h", true).apply()
                                val ref = document(h, uid, p.key)
                                store
                                    .runTransaction { tx ->
                                        if (p.kind == "live")
                                            check(sharing.value && current.value == h)
                                        val old = tx.get(ref).getLong("time") ?: 0
                                        if (old < row.time)
                                            tx.set(
                                                ref,
                                                fields(uid, p.kind, row.body, row.time, confirmed),
                                            )
                                        true
                                    }
                                    .await()
                            } catch (e: FirebaseFirestoreException) {
                                if (e.code != FirebaseFirestoreException.Code.PERMISSION_DENIED)
                                    throw e
                                notice.value = "Yazma yetkisi veya silme işareti kontrol ediliyor"
                                continue
                            }
                        }
                    }
                }
                dao.ack(h, p.key, p.revision)
            }
            true
        } ?: false
    }

    private suspend fun departed() {
        for (p in dao.pending().filter { it.kind == "leave" && it.room != current.value }) {
            val op = dao.operation(p.room) ?: continue
            val uid = op.memberUid ?: continue
            if (op.expires > System.currentTimeMillis()) {
                if (configured && online.value && uid == cachedUid()) {
                    deactivate(op, uid, "live")
                    deactivate(op, uid, "profile")
                    roomRef(p.room)
                        .collection("members")
                        .document(uid)
                        .set(mapOf("uid" to uid, "active" to false))
                        .await()
                } else continue
            }
            prefs.edit().remove("cloudLive.${p.room}").apply()
            dao.ack(p.room, p.key, p.revision)
            dao.discard(p.room, "live")
        }
    }

    suspend fun flush(): Boolean =
        mutex.withLock {
            val h = current.value
            if (dao.pending().any { it.kind == "leave" && it.room != h }) {
                withTimeoutOrNull(7000) {
                    try {
                        departed()
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                    }
                }
            }
            if (h.isBlank()) return@withLock dao.pending().none { it.kind == "leave" }
            val op = dao.operation(h) ?: return@withLock false
            if (op.expires <= System.currentTimeMillis()) {
                notice.value = "Oda süresi doldu"
                disconnect()
                return@withLock true
            }
            val via =
                routeSync(
                    { cloud(op) },
                    {
                        mesh.forward(
                            op,
                            dao.pending()
                                .filter { it.room == h }
                                .mapNotNull { dao.entry(h, it.key) },
                            sharing.value,
                        ) {
                            apply(h, op.memberUid.orEmpty(), emptyList(), it)
                        }
                    },
                )
            if (h != current.value) return@withLock true
            if (via != Pathway.CLOUD) unlisten()
            if (via != Pathway.MESH) mesh.close()
            route.value = via
            notice.value = via.title
            dao.pending().none { it.room == h || it.kind == "leave" }
        }

    suspend fun broadcast(id: String, b: Broadcast): Boolean {
        if (!sharing.value || current.value != id || !active()) return false
        app.db.withTransaction {
            if (sharing.value)
                stage(
                    id,
                    "live",
                    "live",
                    Packet(profile.value.copy(battery = b.battery), location = b),
                    b.point.time,
                )
        }
        schedule()
        return true
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        try {
            if ((applicationContext as FieldApp).sync.flush()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
}
