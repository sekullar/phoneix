package app.phoneix

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bilgisayardaki Phoneix'e şifreli mesaj yollar. Adresleri sırayla dener; yanıt doğru anahtarla çözülemezse reddeder. */
object Link {
    /** [via]: bağlantının geçtiği yol ("lan" | "tailscale"); [rttMs]: o adresle TCP bağlantısının kurulma süresi (ağ gecikmesinin iyi bir ölçüsü). */
    class Result(val ok: Boolean, val host: String?, val reply: JSONObject?, val error: String?, val via: String? = null, val rttMs: Int = -1)

    /** Son başarılı isteğin yolu ve gecikmesi (arayüz, yoklama ve köprü bunu bildirir). */
    @Volatile var lastVia: String = ""
    @Volatile var lastRttMs: Int = -1
    @Volatile var lastOkAt: Long = 0

    fun send(key: ByteArray, hosts: List<String>, port: Int, msg: JSONObject, readMs: Int = 4000): Result {
        msg.put("t", System.currentTimeMillis())
        val body = Crypto.seal(key, msg.toString())
        var err = "Bilgisayara ulaşılamadı"
        var list = hosts
        var i = 0
        while (i < list.size) {
            val h = list[i]
            try {
                val c = URL("http://$h:$port/phoneix/v1").openConnection() as HttpURLConnection
                // Tailscale'de ilk paket (WireGuard el sıkışması) yerel ağdan yavaş olabilir
                c.connectTimeout = if (HostPlan.isRemote(h)) 3500 else 1500; c.readTimeout = readMs; c.requestMethod = "POST"; c.doOutput = true
                val t0 = System.nanoTime()
                c.connect()
                val rtt = ((System.nanoTime() - t0) / 1_000_000L).toInt()
                c.outputStream.use { it.write(body.toByteArray()) }
                if (c.responseCode != 200) { err = "Bilgisayar isteği kabul etmedi (${c.responseCode}). Eşleştirmeyi yenile."; c.disconnect(); i++; list = afterFirstFailure(list, i, port); continue }
                val text = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                val plain = Crypto.open(key, text)
                if (plain == null) { err = "Yanıt doğrulanamadı"; i++; list = afterFirstFailure(list, i, port); continue }
                val via = HostPlan.via(h)
                lastVia = via; lastRttMs = rtt; lastOkAt = System.currentTimeMillis()
                DataBudget.onTraffic(via, (body.length + text.length).toLong())
                return Result(true, h, JSONObject(plain), null, via, rtt)
            } catch (e: Exception) { err = "Ulaşılamadı: ${e.javaClass.simpleName}"; i++; list = afterFirstFailure(list, i, port) }
        }
        return Result(false, null, null, err)
    }

    /** İlk adres başarısız olunca kalanlar aynı anda yoklanır ve ulaşılabilenler öne alınır: eski bir yerel adres her seferinde saniyeler yemesin. */
    private fun afterFirstFailure(list: List<String>, next: Int, port: Int): List<String> {
        if (next != 1 || list.size - next < 2) return list
        return list.subList(0, next) + reachableFirst(list.subList(next, list.size), port)
    }

    /** [hosts]'u TCP ile aynı anda dener (en çok 1,2 sn); açık olanlar kendi sıralarıyla öne, kapalılar sona gelir. */
    fun reachableFirst(hosts: List<String>, port: Int, timeoutMs: Int = 1200): List<String> {
        val open = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val done = CountDownLatch(hosts.size)
        for (h in hosts) Thread {
            try { Socket().use { it.connect(InetSocketAddress(h, port), timeoutMs); open.add(h) } } catch (e: Exception) { /* ulaşılamıyor */ }
            done.countDown()
        }.apply { isDaemon = true }.start()
        done.await((timeoutMs + 400).toLong(), TimeUnit.MILLISECONDS)
        return hosts.filter { it in open } + hosts.filter { it !in open }
    }
}
