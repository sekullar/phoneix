package app.phoneix

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/** Telefonun şu anki ağ durumu ([HostPlan.Snap]) ve yerel alt ağların listesi. */
object Net {
    /** Telefonun hotspot (AP) arayüzleri: bilgisayar telefona bağlıysa onun adresi buradan gelir. */
    private val AP = Regex("^(swlan|ap|softap|wlan1|rndis|bt-pan)\\d*$")

    private var cached: HostPlan.Snap? = null
    private var cachedAt = 0L

    /** Ağ durumu; sık çağrılar için 1 sn önbellekli. */
    fun snapshot(ctx: Context): HostPlan.Snap {
        val now = System.currentTimeMillis()
        cached?.let { if (now - cachedAt < 1000) return it }
        return compute(ctx).also { cached = it; cachedAt = now }
    }

    private fun compute(ctx: Context): HostPlan.Snap = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val vpn = cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        HostPlan.Snap(
            wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
            hotspot = privateAp().isNotEmpty(),
            mobile = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
            vpn = vpn,
            metered = cm.isActiveNetworkMetered
        )
    } catch (e: Exception) { HostPlan.Snap(wifi = false, hotspot = false, mobile = false, vpn = false, metered = true) }

    /** Özel ağda (10/172.16-31/192.168) adresi olan hotspot arayüzleri: (adres, önek uzunluğu). */
    fun privateAp(): List<Pair<Inet4Address, Int>> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && AP.matches(it.name) }.flatMap { ni ->
            ni.interfaceAddresses.mapNotNull { ia -> (ia.address as? Inet4Address)?.takeIf { isPrivate(it) }?.let { it to ia.networkPrefixLength.toInt() } }
        }
    } catch (e: Exception) { emptyList() }

    fun isPrivate(a: Inet4Address): Boolean {
        val b = a.address
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }
}
