package app.phoneix

/**
 * Mobil veri politikası: neye izin verildiği, neyin sorulacağı. Android'e bağlı değil (JVM'de test edilir).
 *
 * Yalnızca "ölçülü" bağlantı (Tailscale üzerinden mobil veri, bkz. [HostPlan.linkMetered]) kısıtlanır; yerel ağ ve hotspot hiçbir zaman kısıtlanmaz.
 * Küçük işler (bildirim, arama, pano, deck, köprü iletileri) hiçbir modda durmaz; yalnızca büyük aktarımlar (dosya, fotoğraf orijinali) denetlenir.
 */
object DataPolicy {
    const val SMART = 0
    const val UNLIMITED = 1
    const val WIFI_ONLY = 2

    /** Akıllı modda bu boyutun üstündeki aktarım (ya da günlük sınırı aşan) onay ister. */
    const val ASK_ABOVE = 5L * 1024 * 1024
    const val DEFAULT_CAP_MB = 300

    enum class Verdict { ALLOW, ASK, DENY }
    class Decision(val verdict: Verdict, val reason: String)

    /**
     * Bir aktarım ([size] bayt) şimdi yapılabilir mi?
     * [used]: bugün ölçülü bağlantıdan harcanan bayt; [capMb]: günlük sınır; [approved]: kullanıcı bu aktarıma onay verdi.
     */
    fun decide(mode: Int, capMb: Int, used: Long, size: Long, metered: Boolean, roaming: Boolean, approved: Boolean): Decision {
        if (!metered) return Decision(Verdict.ALLOW, "free")
        if (mode == UNLIMITED) return Decision(Verdict.ALLOW, "unlimited")
        if (mode == WIFI_ONLY) return Decision(Verdict.DENY, "wifi-only")
        if (roaming) return Decision(Verdict.DENY, "roaming") // yurt dışında akıllı mod da büyük aktarımı reddeder
        if (approved) return Decision(Verdict.ALLOW, "approved")
        val over = used + size > capMb.toLong() * 1024 * 1024
        return when {
            size > ASK_ABOVE -> Decision(Verdict.ASK, "big")
            over -> Decision(Verdict.ASK, "cap")
            else -> Decision(Verdict.ALLOW, "small")
        }
    }

    /** İzleme modunda (monitör) istek aralığı: ölçülü bağlantıda akıllı mod seyreltir, yasaklı modlar daha da. */
    fun statsIntervalMs(mode: Int, metered: Boolean, roaming: Boolean): Long = when {
        !metered || mode == UNLIMITED -> 1000L
        mode == WIFI_ONLY || roaming -> 10_000L
        else -> 3000L
    }

    /** Fotoğraf küçük resmi: kenar (px) ve JPEG kalitesi. */
    fun thumb(mode: Int, metered: Boolean): Pair<Int, Int> =
        if (metered && mode != UNLIMITED) 160 to 55 else 240 to 70

    /** Günlük sayaç anahtarı (yerel saate göre gün). */
    fun dayKey(millis: Long, zoneOffsetMs: Long): Long = (millis + zoneOffsetMs) / 86_400_000L

    /** Sayaç: aynı gündeyse eski değere ekler, gün değiştiyse sıfırdan başlar. -> (gün, bayt) */
    fun addBytes(day: Long, bytes: Long, nowDay: Long, add: Long): Pair<Long, Long> = if (day == nowDay) nowDay to bytes + add else nowDay to add
}
