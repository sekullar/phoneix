package app.phoneix

/**
 * Hangi adresin hangi sırayla deneneceği. Android'e bağlı değil (JVM'de test edilir).
 *
 * Bilgisayarın adresleri iki gruba ayrılır: yerel ağ (Wi‑Fi, telefonun kendi hotspot'u) ve Tailscale (100.64.0.0/10 ile MagicDNS adı).
 * Telefon yerel ağa ulaşabiliyorsa (Wi‑Fi'ye bağlı ya da hotspot açık) önce yerel adresler, değilse (mobil veri) doğrudan Tailscale denenir;
 * böylece dışarıdayken eski yerel adreslerde saniyeler kaybedilmez.
 */
object HostPlan {
    /** Ağ durumu: [wifi] Wi‑Fi'ye bağlı, [hotspot] telefon hotspot açmış (bilgisayar ona bağlı olabilir), [mobile] mobil veri, [vpn] bir VPN (Tailscale) açık. */
    data class Snap(val wifi: Boolean, val hotspot: Boolean, val mobile: Boolean, val vpn: Boolean, val metered: Boolean) {
        val lanReachable get() = wifi || hotspot
    }

    /** Kullanıcı tercihi: otomatik, yalnızca yerel ağ ya da yalnızca Tailscale. */
    const val AUTO = 0
    const val LAN_ONLY = 1
    const val REMOTE_ONLY = 2

    fun isTailscaleIp(h: String): Boolean {
        val p = h.split('.')
        if (p.size != 4) return false
        val a = p[0].toIntOrNull() ?: return false
        val b = p[1].toIntOrNull() ?: return false
        return a == 100 && b in 64..127
    }

    fun isRemote(h: String) = isTailscaleIp(h) || h.endsWith(".ts.net")

    /** Bu adresle gelen bağlantının türü: "tailscale" ya da "lan". */
    fun via(h: String) = if (isRemote(h)) "tailscale" else "lan"

    fun order(raw: List<String>, dns: String, snap: Snap, pref: Int = AUTO): List<String> {
        val ts = (raw.filter(::isTailscaleIp) + listOf(dns).filter { it.isNotBlank() }).distinct()
        val lan = raw.filterNot(::isRemote).distinct()
        return when (pref) {
            LAN_ONLY -> lan.ifEmpty { ts }
            REMOTE_ONLY -> ts.ifEmpty { lan }
            else -> if (snap.lanReachable) lan + ts else ts + lan
        }
    }

    /** Bağlantı kotadan sayılır mı: yalnızca Tailscale üzerinden ve telefonun ağı "ölçülü" (mobil veri) ise. Yerel ağ (hotspot dahil) ölçülü değildir. */
    fun linkMetered(via: String, snap: Snap) = via == "tailscale" && snap.metered
}
