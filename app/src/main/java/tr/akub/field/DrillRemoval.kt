package tr.akub.field

import androidx.room.withTransaction

const val ROOM_REQUIRED = "Operasyon odasına giriş yapmadan işlemi gerçekleştiremezsiniz"

class InactiveRoom : IllegalStateException(ROOM_REQUIRED)

fun validCreationCode(value: String?) = value == "2494"

data class DrillRemoval(
    val room: String,
    val sector: String? = null,
    val sites: Set<String> = emptySet(),
    val cascade: Boolean = false,
    val pinId: Long? = null,
    val track: String? = null,
)

internal suspend fun FieldDb.requireActive(id: String, uid: String?): Operation =
    coordination().operation(id)?.takeIf { it.active(id, uid) } ?: throw InactiveRoom()

// Stamp the authenticated importer, never an author or room supplied by an exchange file.
internal suspend fun FieldDb.storeMission(data: Dataset, id: String, uid: String?) =
    withTransaction {
        val active = coordination().operation(id)?.active(id, uid) == true
        if (!active && (data.sites.isNotEmpty() || data.shapes.any { it.path.stage != null }))
            throw InactiveRoom()
        val room = id.takeIf { active }
        val author = uid.takeIf { active }
        val sectors = data.shapes.filter { it.path.stage != null }.map { it.path.uid }.toSet()
        require(data.sites.all { it.sector in sectors })
        dao()
            .importData(
                Dataset(
                    data.pins.map { it.copy(roomId = room, creatorUid = author) },
                    data.shapes.map {
                        it.copy(path = it.path.copy(roomId = room, creatorUid = author))
                    },
                    data.sites.map { it.copy(creatorUid = author) },
                )
            )
    }

internal suspend fun FieldDb.saveWorksite(
    site: Worksite,
    id: String,
    uid: String?,
    editing: Boolean,
): Worksite = withTransaction {
    requireActive(id, uid)
    val ops = coordination()
    require(ops.sector(site.sector)?.roomId == id && site.valid())
    val existing = ops.site(site.id)
    if (editing) {
        require(existing != null && existing.sector == site.sector)
        site.copy(creatorUid = existing.creatorUid).also { check(ops.updateSite(it) == 1) }
    } else {
        require(existing == null)
        site.copy(creatorUid = uid).also { dao().add(it) }
    }
}

internal suspend fun CoordinationDao.queueRemoval(room: String, key: String, uid: String) {
    remove(room, key)
    enqueue(Pending(room, key, "erase", actor = uid))
}

// Re-read the rows and author inside the same transaction as the outbox writes.
internal suspend fun FieldDb.eraseDrill(request: DrillRemoval, uid: String?): Set<String> =
    withTransaction {
        val ops = coordination()
        val room = request.room
        val op = requireActive(room, uid)
        require(uid != null && op.mode == OperationMode.DRILL)
        require(listOfNotNull(request.sector, request.track, request.pinId).size == 1)
        if (request.sector == null) require(!request.cascade && request.sites.isEmpty())
        request.pinId?.let {
            require(dao().removePin(it, room, uid) == 1)
            ops.queueRemoval(room, "pin_" + it, uid)
        }
        request.track?.let { require(dao().removeTrack(it, room, uid) == 1) }
        request.sector?.let { sector ->
            val path = ops.sector(sector)
            require(path != null && path.roomId == room)
            if (request.cascade) {
                require(
                    path.creatorUid == uid &&
                        ops.linked(sector).map { it.id }.toSet() == request.sites
                )
                require(
                    ops.remote(room).none {
                        it.kind == "site" && decode(it)?.packet?.site?.sector == sector
                    }
                )
            } else require(request.sites.size == 1)
            request.sites.forEach {
                require(ops.removeSite(it, sector, uid) == 1)
                ops.queueRemoval(room, "site_" + it, uid)
            }
            if (request.cascade) {
                require(ops.removeSector(sector, room, uid) == 1)
                ops.queueRemoval(room, "sector_" + sector, uid)
            }
        }
        request.sites
    }
