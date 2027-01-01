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
private class RevisionConflict(reason: String) : IllegalArgumentException(reason)

fun decode(row: Entry): DisplayEntry? =
    runCatching {
            require(row.inactive != true && row.body.length <= 20000)
            // Gson supplies zero for absent primitive fields. SEC patches never materialize a full assessment.
            if (row.kind == "site") {
                val site = com.google.gson.JsonParser.parseString(row.body).asJsonObject.getAsJsonObject("site")
                require(completeAssessment(site))
            }
            val p = json.fromJson(row.body, Packet::class.java)
            val profile = p.profile
            require(
                profile.name.isNotBlank() &&
                    profile.name.length <= 24 &&
                    profile.role in roles &&
                    profile.status in statuses &&
                    profile.battery in -1..100
            )
            require(p.sec == null || row.kind=="sec")
            if (row.kind in listOf("sos","sos_state","receipt")) {
                require(p.sosId?.matches(Regex("[0-9a-f]{16}")) == true)
                require(p.site==null && p.sector==null && p.pin==null && p.location==null)
            }
            when (row.kind) {
                "sos" -> require(p.message!!.length in 1..500 && p.validFix() && p.phase==null)
                "sos_state" -> require(p.phase != null && p.phase >= SosPhase.DELIVERED_TO_CMD)
                "receipt" -> require(row.owner=="radio" && p.message in listOf("CREATED","QUEUED","SENT_TO_RADIO","RADIO_SENT","FIREBASE_SENT"))
                "sec" -> require(p.sec!!.point.validPosition() && p.sec.asr in 1..4 &&
                    p.sec.code.matches(Regex("[A-Z]{1,3}-[1-9][0-9]{0,4}[a-z]?")))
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

internal suspend fun FieldDb.bindMembership(op: Operation) = withTransaction {
    val dao = coordination()
    val h = op.room
    val uid = requireNotNull(op.memberUid)
    val old = dao.operation(h)?.memberUid
    require(dao.marks(h).none { it.type == "room" || it.member(uid) })
    if (old != null && old != uid) {
        require(old.startsWith("local:"))
        dao.bindPins(h, old, uid)
        dao.bindPaths(h, old, uid)
        dao.bindSites(h, old, uid)
        for (p in dao.pending().filter { it.room == h && it.actor == old }) {
            val row = dao.entry(h, p.key)
            val packet = row?.takeIf { it.owner == "self" }?.let { decode(it)?.packet }
            if (packet != null) {
                val updated = packet.copy(
                    pin = packet.pin?.copy(creatorUid = uid),
                    site = packet.site?.copy(creatorUid = uid),
                    sector = packet.sector?.let { it.copy(path = it.path.copy(creatorUid = uid)) },
                )
                dao.put(row.copy(body = json.toJson(updated)))
            }
            dao.enqueue(p.copy(actor = uid, revision = eventKey(h, uid + "_" + p.key, row?.time ?: 0)))
        }
    }
    dao.discard(h, "leave")
    dao.operation(op)
}

@OptIn(ExperimentalCoroutinesApi::class)
class TeamSyncRepository(private val app: FieldApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dao
        get() = app.ops

    private val prefs = app.prefs
    val transport = if(prefs.getString("transport",null)==Transport.LORA_MESH_ONLY.name)
        Transport.LORA_MESH_ONLY else Transport.FIREBASE_ONLY
    val meshOnly = transport==Transport.LORA_MESH_ONLY
    fun channel(h:String)=prefs.getInt("channel."+h,0).coerceIn(0,7)
    @Volatile private var latestFix: Pos?=null
    private var checkpoint=0L
    fun rememberFix(point:Pos) {
        if(!point.validPosition() || point.time<=0) return
        latestFix=point
        // Keep the latest in memory and throttle flash writes during continuous GNSS.
        if(point.time-checkpoint !in 0..14999) {
            checkpoint=point.time
            prefs.edit().putString("lastSosFix",json.toJson(point)).apply()
        }
    }
    private fun lastFix()=latestFix ?: runCatching {
        json.fromJson(prefs.getString("lastSosFix",null),Pos::class.java)
    }.getOrNull()

    private fun retryKey(row:Entry)="sos."+transport.name+"."+row.room+"."+row.key
    private fun postpone(row:Entry) {
        val key=retryKey(row)
        val count=prefs.getInt(key,0)
        prefs.edit().putInt(key,(count+1).coerceAtMost(4))
            .putLong(key+".due",System.currentTimeMillis()+retrySosMs(count)).commit()
    }
    private suspend fun outstanding(h:String):List<Entry> {
        val rows=dao.incidents(h)
        val acked=rows.filter { it.kind=="sos_state" }.mapNotNull { decode(it)?.packet }
            .filter { (it.phase ?: SosPhase.CREATED)>=SosPhase.ACKED_BY_CMD }.map { it.sosId }.toSet()
        return rows.filter { it.owner=="self" && it.kind=="sos" && decode(it)?.packet?.sosId !in acked }
    }
    suspend fun sosDue(row:Entry):Boolean {
        val wait=prefs.getLong(retryKey(row)+".due",0)-System.currentTimeMillis()
        return wait !in 1..300000 && outstanding(row.room).any { it.key==row.key }
    }
    private val mutex = Mutex()
    private val account by lazy {
        FirebaseApp.getApps(app).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
    }
    val configured
        get() = !meshOnly && account != null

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
    val confirmed = MutableStateFlow<Pair<String,Long>?>(null)
    private fun confirm(h:String) {
        if (h==current.value) confirmed.value = h to System.currentTimeMillis()
    }
    val operation =
        current.flatMapLatest { dao.watch(it) }.stateIn(scope, SharingStarted.Eagerly, null)
    val identity = MutableStateFlow<String?>(null)
    private val removed = MutableSharedFlow<Set<String>>()
    val deletedSites = removed.asSharedFlow()

    val mesh = MeshBridge(app)
    val route = MutableStateFlow(Pathway.OFF)
    val saved = dao.saved().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private val entering = Mutex()
    private val flushing = Mutex()
    private var snapshotJob: Job? = null
    val diagnostic = MutableStateFlow("")
    internal fun report(message: String) { diagnostic.value = message }
    val conflicts = current.flatMapLatest { dao.conflicts(it) }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    val quarantined = current.flatMapLatest { dao.quarantined(it) }.stateIn(scope, SharingStarted.Eagerly, 0)
    suspend fun retryFailed() {
        dao.retryFailed(current.value)
        diagnostic.value = ""
        schedule()
    }
    private val coordinator = RoomSyncCoordinator(scope, ::report) { flush() }
    private val listeners = mutableListOf<ListenerRegistration>()
    @Volatile private var listening = ""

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
        val row = Entry(id, key, "self", kind, json.toJson(packet), time)
        require(decode(row) != null)
        if (kind=="sos") receipt(row,"CREATED")
        dao.stage(row, uid)
        if (kind=="sos") receipt(row,"QUEUED")
    }

    private suspend fun receipt(row:Entry, action:String) {
        val packet = decode(row)?.packet ?: return
        val id = packet.sosId ?: return
        val key = "radio_" + id + "_" + action
        if (dao.entry(row.room,key)==null)
            dao.put(Entry(row.room,key,"radio","receipt",
                json.toJson(Packet(packet.profile,message=action,sosId=id)),System.currentTimeMillis()))
    }

    suspend fun sos(point:Pos?, expectedRoom:String) {
        val now=System.currentTimeMillis()
        val uuid = UUID.randomUUID().toString()
        app.db.withTransaction {
            require(expectedRoom==current.value)
            stage(expectedRoom,"sos_"+uuid,"sos",
                emergency(profile.value,sha(uuid).take(16),point ?: lastFix(),now),now)
        }
        schedule()
    }

    suspend fun insert(data: Dataset, expectedRoom: String = current.value, selectedSector: String? = null) {
        app.db.withTransaction {
            if (expectedRoom != current.value) throw InactiveRoom()
            val uid = userId()
            val active = dao.operation(expectedRoom)?.active(expectedRoom, uid) == true
            require(expectedRoom.isBlank() || active) { "Arşiv salt okunur" }
            app.db.storeMission(data.copy(pins = emptyList()), expectedRoom, uid)
            val p = profile.value
            val sectors = if (data.pins.any { it.kind in pointPaths }) {
                require(active) { POINT_SECTOR_REQUIRED }
                val vertices=app.dao.exportVertices(expectedRoom).groupBy({it.pathId},{it.point})
                app.dao.exportPaths(expectedRoom).filter { it.stage!=null }.map { Shape(it,vertices[it.uid].orEmpty()) }
            } else emptyList()
            data.pins.forEach { pin ->
                if (pin.kind in pointPaths) {
                    val matches=pointSectors(sectors,expectedRoom,pin.point)
                    require(matches.any { selectedSector==null || it.path.uid==selectedSector }) { POINT_SECTOR_REQUIRED }
                }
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
    val online = (if(meshOnly) flowOf(false) else connectivity(app)).stateIn(scope, SharingStarted.Eagerly, false)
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
                                    "sos" -> "sos:" + p.sosId
                                    "sec" -> "sec:" + p.sec!!.code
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
            if (!meshOnly) launch { watchSaved() }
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

    private suspend fun bind(op: Operation) {
        val uid = requireNotNull(op.memberUid)
        app.db.bindMembership(op)
        identity.value = uid
        prefs.edit().putString("fieldUid", uid).apply()
    }

    suspend fun enter(raw: String, name: String, role: String, scanned: Boolean = false) {
        entering.lock()
        try {
            val codeValue = raw.trim().uppercase(java.util.Locale.ROOT)
            val h = roomKey(codeValue)
            require(name.isNotBlank() && role in roles && current.value.isEmpty())
            notice.value = "Oda doğrulanıyor…"
            val saved = dao.operation(h)
            val uidHint = saved?.memberUid?.takeIf { it.startsWith("local:") && saved.mode == null }
                ?: cachedUid() ?: userId()?.takeUnless { it.startsWith("local:") }
            val verified = if (!configured || !online.value) null else try {
                withTimeoutOrNull(20000) {
                    val uid = cloudUid()
                    require(saved?.memberUid.let { it == null || it == uid || it.startsWith("local:") })
                    require(dao.marks(h).none { it.type == "room" || it.member(uid) })
                    val tomb = cloudRevocations(h, uid)
                    if (tomb.isNotEmpty()) {
                        mutex.withLock { apply(h,uid,tomb,emptyList()) }
                        error("Üyelik kaldırıldı")
                    }
                    join(saved ?: Operation(h, codeValue, false, 0), uid)
                }
            } catch (e: FirebaseFirestoreException) {
                if (e.code !in setOf(FirebaseFirestoreException.Code.UNAVAILABLE,
                        FirebaseFirestoreException.Code.DEADLINE_EXCEEDED)) throw e
                null
            } catch (_: com.google.firebase.FirebaseNetworkException) { null }
            val op = verified ?: offlineRoom(codeValue, saved, uidHint, scanned, dao.marks(h),
                System.currentTimeMillis(), "local:" + UUID.randomUUID())
            mutex.withLock {
                require(current.value.isEmpty())
                if (verified == null) require(dao.operation(h) == saved)
                bind(op)
                prefs.edit().putString("room", h).putString("code", codeValue).apply()
                code.value = codeValue
                current.value = h
            }
            if (op.writable()) update(name, role, profile.value.status)
            else notice.value = "Arşiv • Salt okunur"
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            notice.value = "Oda doğrulanamadı • Çevrimdışı giriş için kayıtlı oda veya QR daveti gerekli"
            app.gps.error.value = notice.value
        } finally { entering.unlock() }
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
            if (dao.operation(id)?.writable() == true) {
                dao.remove(id, "live")
                dao.enqueue(Pending(id, "live", "stop", actor = userId()))
            }
        }
        prefs.edit().remove("broadcastRoom").apply()
        schedule()
    }

    private fun disconnect() {
        stopSharing()
        unlisten()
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
            if (dao.operation(h)?.writable() == true) {
                revoke(h)
                dao.enqueue(Pending(h, "leave", "leave", actor = userId()))
            }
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
                            if (err != null) { report(syncError(err)); return@addSnapshotListener }
                            if (doc == null || doc.metadata.isFromCache || doc.metadata.hasPendingWrites()) return@addSnapshotListener
                            scope.launch {
                                mutex.withLock {
                                    if (dao.operation(h)?.memberUid != uid) return@withLock
                                    if (type == "parent") {
                                        if (doc.exists()) {
                                            val latest = dao.operation(h) ?: return@withLock
                                            val exp = deadline(doc, latest.mode ?: return@withLock)
                                            if (latest.expires != exp && latest.expires != 0L) {
                                                dao.operation(latest.copy(expires = exp))
                                                coordinator.signal()
                                            }
                                        } else if (op.ownerUid != null && dao.pending().none { it.room == h && it.kind !in listOf("leave","stop") })
                                            apply(h,uid,listOf(Tombstone(h,"room",h,System.currentTimeMillis())),emptyList())
                                    } else marker(h,type,doc)?.let { apply(h,uid,listOf(it),emptyList()) }
                                }
                            }
                        }
                    }
                    watch(root,"room")
                    watch(root.collection("members").document(uid),"member")
                    if (op.mode != null) watch(roomRef(h),"parent")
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

    private fun deadline(doc: DocumentSnapshot, mode: OperationMode?): Long =
        when {
            doc.getBoolean("closed") == true -> 0L
            mode == OperationMode.REAL -> Long.MAX_VALUE
            else -> requireNotNull(doc.getTimestamp("expires")).toDate().time
        }

    private suspend fun join(op: Operation, uid: String): Operation {
        val ref = roomRef(op.room)
        return store
            .runTransaction { tx ->
                val snap = tx.get(ref)
                require(snap.exists())
                val mode = OperationMode.valueOf(requireNotNull(snap.getString("mode")))
                require(op.mode == null || op.mode == mode)
                val exp = deadline(snap, mode)
                val member = ref.collection("members").document(uid)
                if (exp > System.currentTimeMillis()) {
                    tx.set(member, mapOf("uid" to uid, "active" to true))
                } else {
                    val existing = tx.get(member)
                    require(existing.exists() && existing.getBoolean("active") != false)
                }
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
                    val old = dao.entry(h, row.key)
                    if (row.editable()) {
                        val code = row.entityCode() ?: continue
                        if (dao.rows(h).any { it.key != row.key && it.entityCode() == code }) {
                            dao.preserve(row,"Aynı kod, farklı kayıt")
                            continue
                        }
                        if (old != null) {
                            val pending = dao.job(h,row.key)
                            if (pending != null) {
                                if (row.revision < old.baseRevision ||
                                    (row.revision == old.baseRevision && (row.revision > 0 || old.legacyBaseTime == row.time))) continue
                                if (old.body != row.body || row.updatedBy != uid)
                                    dao.preserve(old,"Eşzamanlı düzenleme")
                            } else {
                                if (row.revision < old.revision) continue
                                if (row.revision == old.revision) {
                                    if (row.body == old.body && row.updatedAtServer == old.updatedAtServer) continue
                                    if (row.revision > 0 && row.body != old.body) {
                                        dao.preserve(row,"Aynı sürüm, farklı içerik")
                                        continue
                                    }
                                    if (row.revision == 0L && old.updatedAtServer != null &&
                                        (row.updatedAtServer ?: 0) < old.updatedAtServer) continue
                                }
                            }
                        }
                    } else if ((old?.time ?: 0) >= row.time) continue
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
                        if(row.kind=="sos") receipt(row,if(author.startsWith("mesh")) "SENT_TO_RADIO" else "FIREBASE_SENT")
                        if(row.kind=="sos_state" && (decoded?.packet?.phase ?: SosPhase.CREATED)>=SosPhase.ACKED_BY_CMD) {
                            dao.incidents(h).filter { it.owner=="self" && it.kind=="sos" &&
                                decode(it)?.packet?.sosId==decoded?.packet?.sosId }.forEach {
                                    dao.discard(h,it.key)
                                    val key=retryKey(it)
                                    prefs.edit().remove(key).remove(key+".due").apply()
                                }
                        }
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
                revision = d.getLong("revision") ?: 0,
                baseRevision = d.getLong("baseRevision") ?: 0,
                updatedAtServer = (d.getTimestamp("updatedAtServer") ?: d.getTimestamp("updated"))?.toDate()?.time,
                updatedBy = d.getString("updatedBy"),
                deviceTime = d.getLong("deviceTime") ?: d.getLong("time"),
                conflictState = d.getString("conflictState") ?: "SYNCED",
            )
        if (e.inactive == true) return e
        // Existing desktop bridges wrap partial SEC in an AKUB chat envelope.
        if (e.kind=="chat") {
            val body=com.google.gson.JsonParser.parseString(e.body).asJsonObject
            val envelope=body.getAsJsonObject("akub")
            if (envelope?.get("kind")?.asString=="SEC") {
                val data=envelope.getAsJsonObject("data")
                val patch=SecPatch(data["code"].asString,data["asr"].asInt,
                    Triage.valueOf(data["triage"].asString),SiteState.valueOf(data["status"].asString),
                    Pos(data["lat"].asDouble,data["lon"].asDouble,time=e.time))
                val packet=Packet(json.fromJson(body["profile"],Profile::class.java),sec=patch)
                return e.copy(kind="sec",body=json.toJson(packet)).takeIf { decode(it)!=null }
            }
        }
        val p = decode(e)?.packet ?: return null
        val code = d.getString("entityKey")
        return e.takeIf { code == null || code == (p.site?.code ?: p.sector?.path?.name) }
    }

    private fun unlisten() {
        snapshotJob?.cancel()
        snapshotJob = null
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
                    if (err != null) { report(syncError(err)); failed() }
                    else if (doc != null && !doc.metadata.isFromCache)
                        marker(h, type, doc)?.let { accept(listOf(it), emptyList()) }
                }
        }
        for ((table, type) in
            listOf("codes" to "codes", "members" to "member", "entries" to "entry")) {
            listeners +=
                root.collection(table).addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
                    if (err != null) { report(syncError(err)); failed() }
                    else if (snap != null && !snap.metadata.isFromCache)
                        accept(snap.documents.mapNotNull { marker(h, type, it) }, emptyList())
                }
        }
        // Serialize snapshot deltas. A dropped/cache/pending snapshot forces full reconciliation.
        val stream = kotlinx.coroutines.channels.Channel<Pair<Long, QuerySnapshot>>(
            kotlinx.coroutines.channels.Channel.CONFLATED)
        val serial = java.util.concurrent.atomic.AtomicLong()
        snapshotJob = scope.launch {
            var previous = -1L
            for ((version, snap) in stream) {
                try {
                    val full = previous + 1 != version
                    val changes = if (full) emptyList() else snap.documentChanges
                    val docs = if (full) snap.documents else changes
                        .filter { it.type != DocumentChange.Type.REMOVED }.map { it.document }
                    val rows = docs.mapNotNull { doc ->
                        try { readDoc(h, doc) } catch (e: RuntimeException) {
                            report(syncError(e))
                            null
                        }
                    }
                    if (rows.size != docs.size) report("Firebase • Geçersiz kayıt: ${docs.size - rows.size}")
                    val removed = if (full) {
                        val ids = docs.mapTo(hashSetOf()) { it.id }
                        dao.rows(h).mapNotNull { row ->
                            val id = if (row.owner == "self") uid + "_" + row.key else row.key
                            id.takeIf { it !in ids && !row.owner.startsWith("mesh") && row.owner != "radio" }
                        }
                    } else changes.filter { it.type == DocumentChange.Type.REMOVED }.map { it.document.id }
                    val absent = mutableSetOf<String>()
                    if (removed.isNotEmpty()) {
                        val pending = dao.pending().filter { it.room == h }.mapTo(hashSetOf()) { it.key }
                        withTimeoutOrNull(7000) {
                            for (id in removed) {
                                if (id.removePrefix(uid + "_") in pending) continue
                                val doc = roomRef(h).collection("entries").document(id).get(Source.SERVER).await()
                                if (!doc.metadata.isFromCache && !doc.metadata.hasPendingWrites() && !doc.exists())
                                    absent.add(id)
                            }
                        } ?: throw java.net.SocketTimeoutException()
                    }
                    mutex.withLock {
                        if (current.value == h && listening == h) {
                            if (rows.isNotEmpty() || absent.isNotEmpty())
                                apply(h, uid, emptyList(), rows, absent.takeIf { it.isNotEmpty() })
                            if (docs.size==rows.size && current.value==h) confirm(h)
                            previous = version
                        }
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    report(syncError(e))
                    failed()
                    break
                }
            }
        }
        listeners += roomRef(h).collection("entries").addSnapshotListener(MetadataChanges.INCLUDE) { snap, err ->
            val version = serial.incrementAndGet()
            if (err != null) { report(syncError(err)); failed() }
            else if (snap != null && !snap.metadata.isFromCache && !snap.metadata.hasPendingWrites())
                stream.trySend(version to snap)
        }
    }

    private suspend fun cloudRevocations(h: String, uid: String): List<Tombstone> {
        val root = store.collection("room_deletions").document(h)
        return listOfNotNull(
            marker(h, "room", root.get(Source.SERVER).await()),
            marker(h, "member", root.collection("members").document(uid).get(Source.SERVER).await()),
        )
    }

    private suspend fun publish(row: Entry, uid: String, op: Operation) {
        val h = row.room
        val ref = document(h, uid, row.key)
        val code = row.entityCode()
        val claim = code?.let { roomRef(h).collection("claims").document(it) }
        if (row.editable()) {
            requireNotNull(code)
            // Existing rooms can contain records created before code reservations.
            val legacy = roomRef(h).collection("entries").whereEqualTo("entityKey", code)
                .limit(2).get(Source.SERVER).await()
            if (legacy.documents.any { it.id != ref.id }) throw RevisionConflict("Kod başka kayda ait")
            if (row.kind == "site") {
                val parent = requireNotNull(decode(row)?.packet?.site).sector
                val parents = roomRef(h).collection("entries").whereEqualTo("entityKey", code.substringBefore("-"))
                    .limit(2).get(Source.SERVER).await().documents
                if (parents.isEmpty() && dao.job(h,"sector_" + parent) != null)
                    throw java.io.IOException("Üst sektör bekleniyor")
                if (parents.singleOrNull()?.id?.endsWith("_sector_" + parent) != true)
                    throw RevisionConflict("Üst sektör kimliği farklı")
            }
        }
        store.runTransaction { tx ->
            check(current.value == h && (row.kind != "live" || sharing.value))
            val old = tx.get(ref)
            val data = fields(uid, row.kind, row.body, row.time, op)
            if (claim == null) {
                if ((old.getLong("time") ?: 0) < row.time) tx.set(ref, data)
                else if (old.getString("body") != row.body) throw RevisionConflict("Daha yeni kayıt var")
            } else {
                val reservation = tx.get(claim)
                if (reservation.exists() && reservation.getString("docId") != ref.id)
                    throw RevisionConflict("Kod başka kayda ait")
                val rev = old.getLong("revision") ?: 0L
                if (old.exists() && (old.getString("owner") != uid || old.getString("entityKey") != code))
                    throw RevisionConflict("Kayıt kimliği farklı")
                val replay = old.exists() && rev == row.revision && old.getString("body") == row.body &&
                    old.getString("updatedBy") == uid && old.getLong("deviceTime") == row.time
                if (!replay) {
                    if (!row.matchesBase(old.exists(), rev, old.getLong("time")))
                        throw RevisionConflict("Sunucu sürümü değişti")
                    if (!reservation.exists()) tx.set(claim, mapOf("docId" to ref.id))
                    tx.set(ref, data + mapOf("baseRevision" to rev, "revision" to rev + 1,
                        "updatedAtServer" to FieldValue.serverTimestamp(), "deviceTime" to row.time,
                        "conflictState" to "SYNCED"))
                }
            }
            true
        }.await()
    }

    private suspend fun cloud(op: Operation): Boolean {
        if (!configured || !online.value) return false
        return withTimeoutOrNull(20000) {
            val h = op.room
            val uid = cloudUid()
            if (listening != h) {
                val marks = cloudRevocations(h, uid)
                if (marks.isNotEmpty()) {
                    mutex.withLock { apply(h, uid, marks, emptyList()) }
                    return@withTimeoutOrNull true
                }
                require(op.memberUid == uid || op.memberUid?.startsWith("local:") == true)
                val joined = join(op, uid)
                mutex.withLock {
                    if (current.value != h || dao.operation(h) != op) return@withTimeoutOrNull false
                    bind(joined)
                    listen(h, uid)
                }
            }
            val confirmed = dao.operation(h) ?: return@withTimeoutOrNull false
            if (!confirmed.writable()) return@withTimeoutOrNull true
            var successful=true
            // A committed immutable SOS is retried by checking the same document, never a new ID.
            val retries=outstanding(h)
            for(row in retries) {
                if(dao.job(h,row.key)!=null || !sosDue(row) || blocked(row,uid,dao.marks(h))) continue
                postpone(row)
                try {
                    publish(row,uid,confirmed)
                } catch(e:Exception) {
                    currentCoroutineContext().ensureActive()
                    report(syncError(e))
                    successful=false
                }
            }
            val ready = dao.ready(h, System.currentTimeMillis())
            for (p in ready) {
                if (current.value != h || listening != h) return@withTimeoutOrNull false
                if (!dao.queued(h, p.key, p.revision)) continue
                try {
                    val done = withTimeoutOrNull(6000) item@{
                        require(p.actor == null || p.actor == uid)
                        if (p.kind == "stop") {
                            deactivate(confirmed, uid, "live")
                            prefs.edit().remove("cloudLive.$h").apply()
                        } else {
                            val row = dao.entry(h, p.key)
                            if (p.kind in listOf("sector","site","sos") && (row == null || row.owner != "self" || blocked(row,uid,dao.marks(h))))
                                throw RevisionConflict("Kayıt yok veya silme işareti var")
                            if (row != null && row.owner == "self" && !blocked(row, uid, dao.marks(h)) &&
                                (p.kind != "live" || (sharing.value && System.currentTimeMillis() - row.time in -5000..25000))) {
                                require(decode(row) != null)
                                if (p.kind == "live") prefs.edit().putBoolean("cloudLive.$h", true).apply()
                                if (!dao.queued(h,p.key,p.revision)) return@item true
                                val attempt = if (row.editable() && row.revision == 0L)
                                    row.copy(revision=1, conflictState="PENDING",updatedBy=uid) else row
                                publish(attempt, uid, confirmed)
                                confirm(h)
                                if(row.kind=="sos") postpone(row)
                                if (row.kind=="sos") app.db.withTransaction {
                                    if (dao.queued(h,p.key,p.revision)) {
                                        receipt(row,"FIREBASE_SENT")
                                        dao.ack(h,p.key,p.revision)
                                    }
                                }
                                if (row.editable()) app.db.withTransaction {
                                    if (dao.queued(h,p.key,p.revision)) {
                                        dao.put(attempt.copy(conflictState="SYNCED"))
                                        dao.ack(h,p.key,p.revision)
                                    }
                                }
                            }
                        }
                        dao.ack(h, p.key, p.revision)
                        true
                    }
                    if (done == null) throw java.net.SocketTimeoutException()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    successful=false
                    defer(p, e)
                }
            }
            if (ready.size == 64) coordinator.signal()
            successful && dao.pending().none { it.room==h && it.failures>0 }
        } ?: false.also { report("Firebase • Zaman aşımı") }
    }

    private suspend fun defer(p: Pending, e: Exception) {
        val conflict = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<RevisionConflict>().firstOrNull()
        if (conflict != null) {
            val reason = conflict.message ?: "Sürüm çakışması"
            app.db.withTransaction {
                if (dao.queued(p.room,p.key,p.revision)) {
                    dao.entry(p.room,p.key)?.let { dao.preserve(it,reason) }
                    dao.defer(p.room,p.key,p.revision,-1,reason)
                }
            }
            report("Çakışma • " + reason)
            return
        }
        val permanent = e is IllegalArgumentException ||
            (e as? FirebaseFirestoreException)?.code in setOf(
                FirebaseFirestoreException.Code.INVALID_ARGUMENT,
                FirebaseFirestoreException.Code.PERMISSION_DENIED)
        val next = retryAt(p.failures + 1, permanent, System.currentTimeMillis())
        dao.defer(p.room, p.key, p.revision, next, syncError(e))
        report(syncError(e))
    }

    private suspend fun departed() {
        if (!configured || !online.value) return
        for (p in dao.pending().filter { it.kind == "leave" && it.nextAttemptMs in 0..System.currentTimeMillis() }) {
            if (!entering.tryLock()) return
            try {
                if (p.room == current.value || !dao.queued(p.room, p.key, p.revision)) continue
                val op = dao.operation(p.room)
                if (op?.writable() == true && op.ownerUid != null) {
                    val uid = requireNotNull(op.memberUid)
                    if (uid != cachedUid()) continue
                    withTimeoutOrNull(5000) {
                        deactivate(op, uid, "live")
                        deactivate(op, uid, "profile")
                        roomRef(p.room).collection("members").document(uid)
                            .set(mapOf("uid" to uid, "active" to false)).await()
                        true
                    } ?: throw java.net.SocketTimeoutException()
                }
                prefs.edit().remove("cloudLive.${p.room}").apply()
                dao.ack(p.room, p.key, p.revision)
                dao.discard(p.room, "live")
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                defer(p, e)
            } finally { entering.unlock() }
        }
    }

    suspend fun flush(): Boolean =
        flushing.withLock {
            val h = current.value
            if (!meshOnly && dao.pending().any { it.kind == "leave" && it.room != h }) {
                withTimeoutOrNull(7000) {
                    try {
                        departed()
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        report(syncError(e))
                    }
                }
            }
            if (h.isBlank()) return@withLock dao.pending().none { it.kind == "leave" && it.nextAttemptMs >= 0 }
            val op = dao.operation(h) ?: return@withLock false
            if (!op.writable()) {
                if (sharing.value) stopSharing()
                mesh.close()
                // Existing members can refresh archived data without renewing membership.
                if (listening != h && configured && online.value && cachedUid() == op.memberUid) {
                    mutex.withLock { if (current.value == h) op.memberUid?.let { listen(h, it) } }
                }
                route.value = Pathway.OFF
                notice.value = "Arşiv • Salt okunur"
                return@withLock true
            }
            val via=routeSync(transport,{cloud(op)},{sendMesh(op)},::report)
            if(current.value!=h) return@withLock false
            route.value=if(meshOnly && mesh.connected) Pathway.MESH else via
            notice.value=when {
                via==Pathway.CLOUD -> "Firebase"
                via==Pathway.MESH -> "Telsize aktarıldı"
                !meshOnly -> "Firebase • Kuyruk bekliyor"
                mesh.connected -> "LoRa • Dinlemede"
                else -> "LoRa • Bağlantı bekleniyor"
            }
            if(outstanding(h).isNotEmpty()) return@withLock false
            if(meshOnly) mesh.connected else via==Pathway.CLOUD &&
                dao.pending().none { it.nextAttemptMs>=0 && (it.room==h || it.kind=="leave") }
        }

    private suspend fun sendMesh(op:Operation):Boolean {
        val h=op.room
        if(!meshOnly || current.value!=h || !op.active(h,userId())) return false
        val marks=dao.marks(h)
        val alarms=outstanding(h).filterNot { blocked(it,userId().orEmpty(),marks) }
        val other=dao.ready(h,System.currentTimeMillis()).filter { it.kind!="sos" }
            .mapNotNull { dao.entry(h,it.key) }.filter { it.owner=="self" && !blocked(it,userId().orEmpty(),marks) }
        val sent=mesh.forward(op,alarms+other,sharing.value,onSent={ row ->
            if(row.kind=="sos") {
                postpone(row)
                app.db.withTransaction {
                    if(dao.entry(h,row.key)!=null) receipt(row,"SENT_TO_RADIO")
                }
            }
        }) { received ->
            mutex.withLock { if(current.value==h) apply(h,op.memberUid.orEmpty(),emptyList(),received) }
        }
        return current.value==h && sent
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
        } catch (e: Exception) {
            (applicationContext as FieldApp).sync.report(syncError(e))
            Result.retry()
        }
}
