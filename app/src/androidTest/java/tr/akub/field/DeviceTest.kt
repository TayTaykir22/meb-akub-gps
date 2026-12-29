package tr.akub.field

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.tileprovider.modules.ArchiveFileFactory
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.MapTileIndex

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val app =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FieldApp

    @Test
    fun offlineInviteRebindsOnlyAfterConfirmation() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val dao = db.coordination()
            val op = offlineRoom("AKUB-1234", null, null, true, emptyList(), 100, "local:test")
            db.bindMembership(op)
            val body = com.google.gson.Gson().toJson(Packet(Profile("Ali","Arama","Hazır",80), message="SOS"))
            val row = Entry(op.room,"chat_1","self","chat",body,103)
            dao.stage(row, op.memberUid)
            val pending = dao.ready(op.room, 104).single()
            assertEquals(1, pending.priority)
            val verified = op.copy(mode=OperationMode.REAL, memberUid="user", ownerUid="pc")
            db.bindMembership(verified)
            dao.ack(op.room, row.key, pending.revision)
            val rebound = dao.ready(op.room, 105).single()
            assertEquals("user", rebound.actor)
            assertEquals(eventKey(op.room,"user_chat_1",103), rebound.revision)
            db.applyMarks(op.room, "user", listOf(Tombstone(op.room,"room",op.room,106)))
            assertTrue(dao.pending().isEmpty())
            assertTrue(runCatching { db.bindMembership(verified) }.isFailure)
        } finally { db.close() }
    }

    @Test
    fun queueSkipsFailuresAndGuardsNewRevisions() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val dao = db.coordination()
            repeat(30) {
                val p = Pending("h","bad$it","chat")
                dao.enqueue(p)
                dao.defer("h",p.key,p.revision,if (it == 0) -1 else 5000,"denied")
            }
            dao.enqueue(Pending("h","good","chat"))
            dao.enqueue(Pending("h","urgent","chat",priority=1))
            assertEquals(listOf("urgent","good"),dao.ready("h",100).map { it.key })
            assertEquals(31,dao.ready("h",5000).size)
            val fresh = Pending("h","bad0","chat")
            dao.enqueue(fresh)
            dao.defer("h",fresh.key,"old",-1,"old")
            dao.ack("h", fresh.key, "old")
            assertTrue(dao.ready("h",100).contains(fresh))
        } finally { db.close() }
    }

    @Test
    fun sectorRoundTrip() = runBlocking<Unit> {
        val invite = InstrumentationRegistry.getArguments().getString("qaEdit")
        org.junit.Assume.assumeTrue(invite?.matches(Regex("AKUB-QA[A-F0-9]{20}")) == true)
        val code = requireNotNull(invite)
        val h = roomKey(code)
        val repo = app.sync
        check(app.ops.operation(h) == null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            android.content.Intent(app,MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        android.util.Log.i("FieldQA","Validated=" + cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) + " flow=" + repo.online.value)
        withTimeout(30000) { repo.online.first { it } }
        withTimeout(20000) { repo.room.first { it.isEmpty() } }
        repo.enter(code,"QAAndroid","Arama")
        check(repo.room.value == h) { repo.notice.value }
        val path = Path("Q",Stage.ACTIVE,roomId=h)
        val p = Pos(40.1,29.2,30.0)
        val site = Worksite(path.uid,"Q-1",p,"QAAndroid",Triage.A,2,1,0,null,0,SiteState.ACTIVE)
        repo.insert(Dataset(shapes=listOf(Shape(path,listOf(Pos(40.0,29.0),Pos(40.0,30.0),Pos(41.0,30.0)))),sites=listOf(site)))
        withTimeout(220000) {
            repo.entries.first { list -> list.any { it.packet.site?.id == site.id } }
            while (app.ops.pending().any { it.room == h }) delay(250)
            check(app.ops.site(site.id) != null)
            android.util.Log.i("FieldQA","Worksite acknowledged and visible")
            lateinit var vm: FieldModel
            instrumentation.runOnMainSync {
                vm = androidx.lifecycle.ViewModelProvider(activity as MainActivity)[FieldModel::class.java]
                vm.tab = 2
            }
            suspend fun visible(label: String) = withTimeoutOrNull(9000) {
                while (instrumentation.uiAutomation.rootInActiveWindow
                        ?.findAccessibilityNodeInfosByText(label).isNullOrEmpty()) delay(300)
                true
            } == true
            vm.data.first { data -> data.shapes.any { it.path.uid == path.uid && it.path.stage == Stage.DONE } }
            vm.sites.first { list -> list.any { it.id == site.id && it.state == SiteState.CLEARED && it.triage == Triage.B && it.hazardsMask == 5 && it.living == 2 } }
            check(app.ops.sector(path.uid)?.stage == Stage.DONE && app.ops.site(site.id)?.asr == 3)
            check(app.ops.pending().none { it.room == h })
            android.util.Log.i("FieldQA","Desktop changes verified in Room and Sektörler ViewModel, no echo")
            android.util.Log.i("FieldQA", "Compose DONE visible=" + visible(Stage.DONE.label))
            delay(6000)
            repo.changeStage(path)
            android.util.Log.i("FieldQA", "Compose PENDING visible=" + visible(Stage.PENDING.label))
            vm.data.first { data -> data.shapes.any { it.path.uid == path.uid && it.path.stage == Stage.PENDING } }
            while (app.ops.pending().any { it.room == h }) delay(250)
            android.util.Log.i("FieldQA","Android PENDING confirmed")
            repo.entries.first { list -> list.none { it.packet.site?.id == site.id } }
            while (app.ops.marks(h).none { it.type == "worksite" && it.entity == "Q-1" }) delay(200)
            check(app.ops.site(site.id) == null && app.ops.entry(h,"site_" + site.id) == null)
            check(app.ops.sector(path.uid) != null) { "Lost sector: " + app.ops.rows(h).map { it.kind } }
            android.util.Log.i("FieldQA","Worksite removed from Room and UI flow, sector intact")
            while (app.ops.sector(path.uid) != null) delay(200)
            vm.data.first { data -> data.shapes.none { it.path.uid == path.uid } }
            android.util.Log.i("FieldQA","Sector removed from Room and Sektörler")
            repo.saved.first { rooms -> rooms.none { it.room == h } }
            check(app.ops.operation(h)==null && app.ops.pending().none { it.room == h })
            android.util.Log.i("FieldQA","Saved room and queue cleared")
            activity.finish()
        }
    }

    @Test
    fun liveCloudRoundTrip() = runBlocking<Unit> {
        val invite = InstrumentationRegistry.getArguments().getString("qaRoom")
        org.junit.Assume.assumeTrue(invite?.matches(Regex("AKUB-QA[A-F0-9]{20}")) == true)
        val code = requireNotNull(invite)
        val h = roomKey(code)
        val repo = app.sync
        check(app.ops.operation(h) == null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            android.content.Intent(app,MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        android.util.Log.i("FieldQA","Validated=" + cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) + " flow=" + repo.online.value)
        withTimeout(30000) { repo.online.first { it } }
        withTimeout(20000) { repo.room.first { it.isEmpty() } }
        repo.enter(code,"QAAndroid","Arama")
        check(repo.room.value == h) { repo.notice.value }
        val path = Path("Q",Stage.ACTIVE,roomId=h)
        val p = Pos(40.1,29.2,30.0)
        val site = Worksite(path.uid,"Q-1",p,"QAAndroid",Triage.A,2,1,0,null,0,SiteState.ACTIVE)
        repo.insert(Dataset(shapes=listOf(Shape(path,listOf(Pos(40.0,29.0),Pos(40.0,30.0),Pos(41.0,30.0)))),sites=listOf(site)))
        withTimeout(90000) {
            repo.entries.first { list -> list.any { it.packet.site?.id == site.id } }
            while (app.ops.pending().any { it.room == h }) delay(250)
            check(app.ops.site(site.id) != null)
            android.util.Log.i("FieldQA","Worksite acknowledged and visible")
            repo.entries.first { list -> list.none { it.packet.site?.id == site.id } }
            while (app.ops.marks(h).none { it.type == "worksite" && it.entity == "Q-1" }) delay(200)
            check(app.ops.site(site.id) == null && app.ops.entry(h,"site_" + site.id) == null)
            check(app.ops.sector(path.uid) != null) { "Lost sector: " + app.ops.rows(h).map { it.kind } }
            android.util.Log.i("FieldQA","Worksite removed from Room and UI flow, sector intact")
            repo.saved.first { rooms -> rooms.none { it.room == h } }
            check(app.ops.operation(h)==null && app.ops.pending().none { it.room == h })
            android.util.Log.i("FieldQA","Saved room and queue cleared")
            activity.finish()
        }
    }

    @Test
    fun pointRoundTrip() = runBlocking<Unit> {
        val invite = InstrumentationRegistry.getArguments().getString("qaPoints")
        org.junit.Assume.assumeTrue(invite?.matches(Regex("AKUB-QA[A-F0-9]{20}")) == true)
        val code = requireNotNull(invite)
        val h = roomKey(code)
        val repo = app.sync
        check(app.ops.operation(h) == null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            android.content.Intent(app,MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        android.util.Log.i("FieldQA","Validated=" + cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) + " flow=" + repo.online.value)
        withTimeout(30000) { repo.online.first { it } }
        withTimeout(20000) { repo.room.first { it.isEmpty() } }
        repo.enter(code,"QAAndroid","Arama")
        check(repo.room.value == h) { repo.notice.value }
        val kinds = listOf(Kind.BASE,Kind.CLUE,Kind.HAZARD,Kind.OTHER)
        repo.insert(Dataset(shapes=listOf(Shape(Path("QA", Stage.PENDING), listOf(
            Pos(40.0,29.0), Pos(40.0,30.0), Pos(41.0,30.0))))))
        repo.insert(Dataset(pins = kinds.mapIndexed { i, kind ->
            Pin("QA-" + kind.name, kind, Pos(40.1+i*0.001,29.2,30.0))
        }))
        withTimeout(150000) {
            val rows = app.ops.rows(h).filter { it.kind=="pin" }
            check(rows.size==4)
            val uid = requireNotNull(repo.identity.value)
            while (app.ops.pending().any { it.room == h }) delay(200)
            check(app.dao.allPins().count { it.roomId==h }==4)
            android.util.Log.i("FieldQA","Four Android points acknowledged")
            for ((i,kind) in kinds.withIndex()) {
                val row = rows.single { decode(it)?.packet?.pin?.kind == kind }
                val doc = uid + "_" + row.key
                while (app.ops.marks(h).none { it.type=="entry" && it.entity==doc }) delay(150)
                check(app.ops.entry(h,row.key)==null)
                check(app.ops.pending().none { it.room==h && it.key==row.key })
                check(runCatching { app.ops.stage(row,uid) }.isFailure)
                repo.entries.first { list -> list.none { it.row.key==row.key } }
                val remaining = app.mission.changes.first { dataset ->
                    dataset.pins.none { it.roomId==h && it.kind==kind }
                }.pins.filter { it.roomId==h }.map { it.kind }.toSet()
                check(remaining == kinds.drop(i+1).toSet()) { "Unexpected sibling set: " + remaining }
                android.util.Log.i("FieldQA",kind.name+" purged, stale write rejected, remaining="+remaining.size)
            }
            repo.saved.first { rooms -> rooms.none { it.room==h } }
            check(app.ops.operation(h)==null)
            activity.finish()
        }
    }

    @Test
    fun scopedPointMarkers() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val id = db.dao().add(Pin("Üs",Kind.BASE,Pos(40.0,29.0),roomId="h",creatorUid="alpha"))
            val key = "pin_"+id
            val ops = db.coordination()
            ops.enqueue(Pending("h",key,"pin",actor="alpha"))
            ops.put(Entry("h","bravo_"+key,"bravo","pin","{}",1))
            db.applyMarks("h","alpha",listOf(Tombstone("h","entry","bravo_"+key,2)))
            assertNull(ops.entry("h","bravo_"+key))
            assertNotNull(db.dao().pin(id))
            assertEquals(1,ops.pending().size)
            db.applyMarks("h","alpha",listOf(Tombstone("h","entry","alpha_"+key,3)))
            assertNull(db.dao().pin(id))
            assertTrue(ops.pending().isEmpty())
        } finally { db.close() }
    }

    @Test
    fun revisionAndDeletionPreserveOfflineSite() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val dao = db.coordination()
            val path = Path("A",Stage.ACTIVE,roomId="room",creatorUid="author")
            val pos = Pos(41.0,26.0,30.0)
            val site = Worksite(path.uid,"A-1",pos,"Lider",Triage.A,2,1,0,null,0,SiteState.ACTIVE,creatorUid="author")
            db.dao().importData(Dataset(shapes=listOf(Shape(path,listOf(pos))), sites=listOf(site)))
            val body = com.google.gson.Gson().toJson(Packet(Profile("Ali","Arama","Hazır",80),site=site))
            val row = Entry("room","site_"+site.id,"self","site",body,99,revision=5)
            dao.put(row)
            dao.stage(row.copy(time=1),"author")
            dao.stage(row.copy(time=2),"author")
            val queued = requireNotNull(dao.entry("room",row.key))
            assertEquals(6L,queued.revision)
            assertTrue(queued.matchesBase(true,5,99999))
            assertFalse(queued.matchesBase(true,6,1))
            assertFalse(queued.matchesBase(false,0,null))
            val duplicate = site.copy(id=java.util.UUID.randomUUID().toString())
            val other = row.copy(key="site_"+duplicate.id, body=com.google.gson.Gson().toJson(
                Packet(Profile("Ali","Arama","Hazır",80),site=duplicate)))
            assertTrue(runCatching { dao.stage(other,"author") }.isFailure)
            assertEquals(queued, dao.entry("room",row.key))
            val marker = Tombstone("room","sector","A",101)
            repeat(2) { db.applyMarks("room","author",listOf(marker)) }
            assertNull(dao.site(site.id))
            assertNull(dao.sector(path.uid))
            assertTrue(dao.pending().isEmpty())
            assertTrue(dao.conflicts("room").first().single().contains("A-1"))
            db.openHelper.readableDatabase.query("SELECT payload FROM sync_conflicts").use {
                assertTrue(it.moveToFirst())
                assertEquals(body, com.google.gson.Gson().fromJson(it.getString(0), Entry::class.java).body)
            }
            assertTrue(runCatching { dao.stage(row,"author") }.isFailure)
        } finally { db.close() }
    }

    @Test
    fun deletionPolicy() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val dao = db.coordination()
            val path = Path("A", Stage.ACTIVE, roomId = "room", creatorUid = "author")
            val p = Pos(41.0, 26.0, 30.0)
            val site =
                Worksite(
                    path.uid,
                    "A-1",
                    p,
                    "Lider",
                    Triage.A,
                    2,
                    1,
                    0,
                    null,
                    0,
                    SiteState.ACTIVE,
                    creatorUid = "author",
                )
            val other = site.copy(code = "A-2", id = java.util.UUID.randomUUID().toString())
            db.dao()
                .importData(
                    Dataset(shapes = listOf(Shape(path, listOf(p))), sites = listOf(site, other))
                )
            val op =
                Operation(
                    "room",
                    "AKUB-1111",
                    true,
                    System.currentTimeMillis() + 60000,
                    true,
                    OperationMode.DRILL,
                    "owner",
                    "author",
                )
            val one = DrillRemoval("room", path.uid, setOf(site.id))
            val pin = Pin("A", Kind.BASE, p, id = 1, roomId = "room", creatorUid = "author")
            db.dao().add(pin)
            val removePin = DrillRemoval("room", pinId = 1)
            val input = Dataset(shapes = listOf(Shape(Path("B", Stage.ACTIVE), listOf(p))))
            assertTrue(
                runCatching { db.storeMission(input, "", "author") }.exceptionOrNull()
                    is InactiveRoom
            )
            assertTrue(
                runCatching { db.saveWorksite(site, "room", "author", true) }.exceptionOrNull()
                    is InactiveRoom
            )
            dao.operation(op.copy(mode = OperationMode.REAL))
            assertTrue(runCatching { db.eraseDrill(one, "author") }.isFailure)
            assertTrue(runCatching { db.eraseDrill(removePin, "author") }.isFailure)
            assertEquals(pin, db.dao().pin(1))
            dao.operation(op.copy(memberUid = "owner"))
            assertTrue(runCatching { db.eraseDrill(one, "owner") }.isFailure)
            assertTrue(runCatching { db.eraseDrill(removePin, "owner") }.isFailure)
            dao.operation(op)
            assertTrue(runCatching { db.eraseDrill(one.copy(cascade = true), "author") }.isFailure)
            val all = one.copy(cascade = true, sites = linkedSetOf(site.id, other.id))
            dao.updateSite(other.copy(creatorUid = "someone"))
            assertTrue(runCatching { db.eraseDrill(all, "author") }.isFailure)
            dao.updateSite(other)
            assertEquals(2, dao.linked(path.uid).size)
            assertTrue(dao.pending().isEmpty())
            dao.enqueue(Pending("room", "site_" + site.id, "site"))
            assertTrue(runCatching { db.eraseDrill(one, "author") }.isFailure)
            assertTrue(runCatching { db.eraseDrill(removePin, "author") }.isFailure)
            assertNotNull(dao.sector(path.uid))
            assertEquals(2, dao.linked(path.uid).size)
            assertEquals(pin, db.dao().pin(1))
            assertEquals("site", dao.pending().single().kind)
            val packet = Packet(Profile("Ekip", "Arama", "Hazır", 99), site = site)
            val row =
                Entry(
                    "room",
                    "site_" + site.id,
                    "self",
                    "site",
                    com.google.gson.Gson().toJson(packet),
                    100,
                )
            dao.stage(row, "author")
            dao.prune("room","author",setOf("author_"+row.key),emptyList())
            assertNotNull(dao.site(site.id))
            dao.discard("room",row.key)
            dao.prune("room","author",emptySet(),emptyList())
            assertNotNull(dao.site(site.id))
            dao.prune("room","author",setOf("author_"+row.key),emptyList())
            assertNull(dao.site(site.id))
            assertNull(dao.entry("room",row.key))
            db.dao().add(site)
            dao.stage(row,"author")
            db.applyMarks("room", "author", listOf(Tombstone("room", "worksite", "A-1", 200)))
            assertNull(dao.site(site.id))
            assertNotNull(dao.site(other.id))
            assertTrue(dao.pending().isEmpty())
            assertTrue(runCatching { dao.stage(row, "author") }.isFailure)
            db.applyMarks("room", "author", listOf(Tombstone("room", "sector", "A", 201)))
            assertNull(dao.site(other.id))
            assertNull(dao.sector(path.uid))
            assertTrue(
                db.applyMarks("room", "author", listOf(Tombstone("room", "room", "room", 202)))
            )
            assertNull(dao.operation("room"))
            assertNull(db.dao().pin(1))
        } finally {
            db.close()
        }
    }

    @Test
    fun desktopLoopback() = runBlocking {
        org.junit.Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("qaLan") == "1"
        )
        val h = roomKey("AKUB-QA1234")
        val original = app.prefs.getString("lanHost", null)
        try {
            app.prefs
                .edit()
                .putString("lanHost", "127.0.0.1")
                .putString("lanKey." + h, "1234567890abcdef1234567890abcdef")
                .commit()
            val packet = Packet(Profile("Ekip", "Arama", "Hazır", 99))
            val e =
                Entry(
                    h,
                    "profile",
                    "self",
                    "profile",
                    com.google.gson.Gson().toJson(packet),
                    System.currentTimeMillis(),
                )
            repeat(2) {
                val reply =
                    requireNotNull(DesktopClient(app).exchange(h, "qa12345678", listOf(e), 0))
                assertEquals("ok", reply.status)
                assertEquals(listOf("profile"), reply.ack)
                assertEquals("Komuta QA", decode(reply.rows!!.first())?.packet?.message)
            }
        } finally {
            app.prefs.edit().putString("lanHost", original).remove("lanKey." + h).commit()
        }
        Unit
    }

    @Test
    fun offlineTiles() {
        val bytes =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()
        for (mb in listOf(true, false)) {
            val tmp = File.createTempFile("test", ".sqlite", app.cacheDir)
            SQLiteDatabase.openOrCreateDatabase(tmp, null).use { db ->
                if (mb) {
                    db.execSQL(
                        "CREATE TABLE tiles (zoom_level INTEGER, tile_column INTEGER, tile_row INTEGER, tile_data BLOB)"
                    )
                    db.execSQL("INSERT INTO tiles VALUES(2,2,2,?)", arrayOf(bytes))
                } else {
                    db.execSQL(
                        "CREATE TABLE tiles (key INTEGER PRIMARY KEY, provider TEXT, tile BLOB)"
                    )
                    db.execSQL("INSERT INTO tiles VALUES(41,'local',?)", arrayOf(bytes))
                }
            }
            val pack = inspectPack(tmp)
            assertTrue(tmp.renameTo(pack.file))
            assertTrue(pack.covers(2,listOf(pack.center)))
            assertFalse(pack.covers(2,listOf(pack.center,Pos(-40.0,-90.0))))
            val archive = ArchiveFileFactory.getArchiveFile(pack.file)
            try {
                archive.setIgnoreTileSource(true)
                assertArrayEquals(
                    bytes,
                    archive
                        .getInputStream(
                            TileSourceFactory.MAPNIK,
                            MapTileIndex.getTileIndex(2, 2, 1),
                        )
                        .use { it.readBytes() },
                )
            } finally {
                archive.close()
                pack.file.delete()
            }
        }
    }

    @Test
    fun missionRoundTrip() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, FieldDb::class.java).build()
        try {
            val p = Pos(41.0, 26.0, 30.0)
            val shape =
                Shape(Path("Bölge", Stage.DONE, roomId="r"), listOf(p, p.copy(lat = 41.1), p.copy(lon = 26.1)))
            val source = Dataset(listOf(Pin("Üs", Kind.BASE, p,roomId="r"),Pin("PRIVATE",Kind.BASE,p),
                Pin("OTHER_ROOM",Kind.BASE,p,roomId="other")),listOf(shape))
            db.dao().importData(source)
            val repo = MissionRepository(db)
            val ops=db.coordination()
            ops.operation(Operation("r","AKUB-1234",false,Long.MAX_VALUE,joined=true))
            ops.mark(Tombstone("r","entry","ONLY_AUDIT",12))
            ops.mark(Tombstone("other","entry","FOREIGN_AUDIT",13))
            assertTrue(runCatching { repo.snapshot("") }.isFailure)
            val saved = repo.snapshot("r").data
            assertEquals("Üs",saved.pins.single().name)
            val history = repo.snapshot("r", true)
            assertEquals(1,history.audit!!.size)
            assertEquals(shape, saved.shapes.first())
            for (kml in listOf(false, true)) {
                val out = ByteArrayOutputStream()
                Gis.write(saved, kml, out, app.geoid)
                val archived=ByteArrayOutputStream()
                Gis.write(history.data,kml,archived,app.geoid,history.audit)
                assertFalse(out.toString("UTF-8").contains("ONLY_AUDIT"))
                assertTrue(archived.toString("UTF-8").contains("ONLY_AUDIT"))
                for (text in listOf(out,archived)) for (secret in listOf("PRIVATE","OTHER_ROOM","FOREIGN_AUDIT"))
                    assertFalse(text.toString("UTF-8").contains(secret))
                val restored = Gis.read(out.toByteArray().inputStream(), app.geoid)
                assertEquals(Stage.DONE, restored.shapes.first().path.stage)
                assertEquals(Kind.BASE, restored.pins.first().kind)
            }
            db.dao().removeTrack(shape.path.uid, "r", "a")
            assertEquals(shape.path, db.dao().allPaths().single())
            assertEquals(3, db.dao().allVertices().size)
        } finally {
            db.close()
        }
    }
}
