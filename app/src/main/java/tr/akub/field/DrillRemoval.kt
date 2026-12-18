package tr.akub.field

import androidx.room.withTransaction

// A preview is rechecked inside the transaction so a new child cannot be silently deleted.
data class DrillRemoval(
    val room: String,
    val sector: String? = null,
    val sites: Set<String> = emptySet(),
    val remoteKeys: Set<String> = emptySet(),
    val cascade: Boolean = false,
)

internal suspend fun FieldDb.eraseDrill(request: DrillRemoval, uid: String?): Set<String> =
    withTransaction {
        val ops = coordination()
        val id = request.room
        require(ops.operation(id)?.permitsDeletion(id, uid) == true)
        val removed = mutableSetOf<String>()
        suspend fun queue(key: String, remote: Boolean = false) {
            ops.remove(id, key)
            ops.enqueue(Pending(id, key, if (remote) "eraseRemote" else "erase"))
        }
        val sector = request.sector
        if (sector != null) {
            require(ops.sector(sector)?.roomId == id)
            val linked = ops.linked(sector).map { it.id }.toSet()
            require(
                if (request.cascade) linked == request.sites
                else request.sites.size == 1 && linked.containsAll(request.sites)
            )
            for (site in request.sites) {
                check(ops.removeSite(site, sector) == 1)
                queue("site_" + site)
                removed.add(site)
            }
            if (request.cascade) {
                check(ops.removeSector(sector, id) == 1)
                queue("sector_" + sector)
            }
        } else
            require(request.remoteKeys.isNotEmpty() && !request.cascade && request.sites.isEmpty())
        val remote =
            ops.remote(id).mapNotNull(::decode).filter {
                it.row.kind == "site" || it.row.kind == "sector"
            }
        if (request.cascade) {
            val children =
                remote.filter { it.packet.site?.sector == sector }.map { it.row.key }.toSet()
            require(children == request.remoteKeys)
        } else if (sector != null) require(request.remoteKeys.isEmpty())
        if (sector == null) {
            val parent =
                remote.singleOrNull { it.row.key in request.remoteKeys && it.row.kind == "sector" }
            if (parent == null) require(request.remoteKeys.size == 1)
            else {
                val children =
                    remote
                        .filter { it.packet.site?.sector == parent.packet.sector!!.path.uid }
                        .map { it.row.key }
                        .toSet()
                require(request.remoteKeys == children + parent.row.key)
            }
        }
        for (key in request.remoteKeys) {
            val item = remote.single { it.row.key == key }
            item.packet.site?.let { removed.add(it.id) }
            queue(key, true)
        }
        removed
    }
