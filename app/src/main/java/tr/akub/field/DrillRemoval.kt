package tr.akub.field

import androidx.room.withTransaction

const val ROOM_REQUIRED = "Operasyon odasına giriş yapmadan işlemi gerçekleştiremezsiniz"

class InactiveRoom : IllegalStateException(ROOM_REQUIRED)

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

// Kept for callers compiled against the older operation API. No local or remote mutation.
@Suppress("UNUSED_PARAMETER")
internal suspend fun FieldDb.eraseDrill(request: DrillRemoval, uid: String?): Set<String> =
    throw IllegalArgumentException("Silme yetkisi komuta merkezinde")
