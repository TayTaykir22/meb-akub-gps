package tr.akub.field

enum class Transport(val label:String) {
    FIREBASE_ONLY("Yalnız Firebase"), LORA_MESH_ONLY("Yalnız LoRa Mesh")
}

internal const val TRUST_MS = 12 * 60 * 60 * 1000L
internal fun trustedSince(start:Long, now:Long) = start > 0 && now-start in 0 until TRUST_MS
internal fun retrySosMs(attempt:Int) = minOf(300_000L, 60_000L shl attempt.coerceIn(0,3))

internal fun emergency(profile:Profile, id:String, point:Pos?, now:Long): Packet {
    val fix = point?.takeIf { it.validPosition() && it.time in 1..now }
    val age = fix?.let { (now-it.time)/1000 }
    return Packet(profile,message="Acil",attached=fix,sosId=id,ageSec=age,
        quality=when { age==null -> "NO_FIX"; age<=15 -> "FRESH"; else -> "STALE" })
}

internal fun Packet.validFix() = when(quality) {
    "NO_FIX" -> attached==null && ageSec==null
    "FRESH" -> attached?.validPosition()==true && ageSec!=null && ageSec in 0..15
    "STALE" -> attached?.validPosition()==true && ageSec!=null && ageSec>15
    null -> attached?.validPosition()==true // legacy
    else -> false
}
