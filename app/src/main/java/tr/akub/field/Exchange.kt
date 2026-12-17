package tr.akub.field

private val field = Regex("[\\p{L}0-9_. -]{1,24}")

fun payload(id: String, state: String, p: Pos): String {
    require(id.matches(field) && id.isNotBlank() && state.matches(field) && state.isNotBlank())
    return "AKUB|ID:$id|${p.lat.f(6)},${p.lon.f(6)}|ALT:${p.h?.let { it.f()+"m" }?:"?"}|DURUM:$state|T:${p.time/1000}"
}

fun parseReport(text: String, now: Long = System.currentTimeMillis()): Report {
    val parts = text.trim().split('|')
    require(parts.size in 5..6 && parts[0] == "AKUB")
    fun read(i: Int, key: String): String {
        require(parts[i].startsWith("$key:"))
        return parts[i].substringAfter(':').trim()
    }
    val coords = parts[2].split(',')
    require(coords.size == 2)
    val stamp = if (parts.size == 6) Math.multiplyExact(read(5, "T").toLong(), 1000L) else now
    require(stamp in 0..now + 300000)
    val alt = read(3, "ALT").takeUnless { it == "?" }?.removeSuffix("m")?.toDouble()
    val p = Pos(coords.first().toDouble(), coords.last().toDouble(), alt, stamp)
    val id = read(1, "ID")
    val state = read(4, "DURUM")
    payload(id, state, p)
    return Report(id, state, p)
}
