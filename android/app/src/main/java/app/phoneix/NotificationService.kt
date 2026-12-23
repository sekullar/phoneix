package app.phoneix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import java.net.Inet4Address
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject
import java.util.concurrent.Executors

/** Yalnızca Phoneix'te seçilen uygulamaların bildirimlerini bilgisayara yollar. */
class NotificationService : NotificationListenerService() {
    private val io = Executors.newSingleThreadExecutor()
    private val seen = HashMap<String, Pair<Int, Long>>()
    @Volatile private var polling = false

    // Bilgisayardan telefona dosya: bu servis sistem tarafından canlı tutulduğu için "bekleyen dosya var mı" sorusu da burada sorulur.
    override fun onListenerConnected() {
        BridgeTransfers.resumeIfPending(this)
        if (polling) return
        polling = true
        Thread { pollLoop() }.apply { isDaemon = true }.start()
    }
    override fun onListenerDisconnected() { polling = false }

    /** Bilgisayara ulaşılamıyor / yeniden bağlandı bildirimi (kesinti başına en çok bir kez). */
    private fun pcNotice(back: Boolean) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("pc", "Bilgisayar bağlantısı", NotificationManager.IMPORTANCE_DEFAULT))
            val b = Notification.Builder(this, "pc").setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setAutoCancel(true)
                .setContentTitle(if (back) "Bilgisayara yeniden bağlandı" else "Bilgisayara ulaşılamıyor")
                .setContentText(if (back) "Phoneix bağlantısı geri geldi" else "Bilgisayar kapalı, uykuda ya da başka bir ağda olabilir")
            if (back) b.setTimeoutAfter(6000)
            nm.notify(7100, b.build())
        } catch (e: Exception) { }
    }

    private fun pollLoop() {
        var fails = 0
        var failSince = 0L
        var alerted = false
        while (polling) {
            val store = Store(this)
            val key = store.key
            if (key == null) { nap(5000); continue }
            Calls.ensureWatcher(this)
            val (level, plugged) = batteryInfo()
            val poll = JSONObject().put("type", "poll").put("battery", level).put("charging", plugged).put("secure", KeepAlive.canWriteSecure(this)).put("adbwifi", KeepAlive.adbWifiEnabled(this)).put("ip", localIp()).put("ver", appVersion())
            val snap = Net.snapshot(this)
            RemoteAdb.expireIfDue(this)
            if (Link.lastVia.isNotEmpty()) poll.put("via", Link.lastVia).put("rtt", Link.lastRttMs).put("metered", HostPlan.linkMetered(Link.lastVia, snap))
            val held = DataBudget.held(); if (held.isNotEmpty()) poll.put("hold", org.json.JSONArray(held))
            poll.put("data", JSONObject().put("mode", store.dataMode).put("usedMb", DataBudget.usedToday(this) / 1048576.0).put("capMb", store.dataCapMb).put("roaming", DataBudget.roaming(this)))
            if (KeepAlive.adbWifiEnabled(this) && (snap.lanReachable || RemoteAdb.active(this))) poll.put("adbports", org.json.JSONArray(KeepAlive.adbPorts(this))) // mobil veride 29 bin portluk tarama yapılmaz
            Bridge.decorate(this, poll) // uygulama köprüsü: sürüm ve izinli uygulamalar
            val r = Link.send(key, store.hosts, store.port, poll, 40000)
            if (!r.ok) {
                fails++
                val now = System.currentTimeMillis()
                if (failSince == 0L) failSince = now
                if (fails >= 2 && Discover.run(this, store, key)) { fails = 0; failSince = 0L; continue } // IP değişmiş olabilir: ağda ara
                if (!alerted && store.pcAlert && now - failSince >= 120_000) { alerted = true; pcNotice(false) }
                // Bilgisayar yeniden başlarken komutlar geç kalmasın: ilk 2 dakika sık dene, sonra pil için seyrelt
                nap(if (now - failSince < 120_000) minOf(8000L, 2000L * fails) else 60000L); continue
            }
            fails = 0; failSince = 0L
            Bridge.lastPollOk = System.currentTimeMillis()
            BridgeTransfers.onPcOnline()
            if (alerted) { alerted = false; pcNotice(true) }
            r.host?.let { store.remember(it); store.learn(listOf(it), r.reply?.optInt("p", store.port) ?: store.port, r.reply?.optJSONArray("h"), r.reply?.optJSONArray("ts"), r.reply?.optString("dns")?.takeIf { d -> d.isNotBlank() }) }
            val cmds =r.reply?.optJSONArray("cmds")
            if (cmds != null) for (i in 0 until cmds.length()) {
                val c = cmds.getJSONObject(i)
                when (c.optString("type")) {
                    "clip" -> if (store.clipSync) Clip.apply(this, c.optString("text"))
                    "ring" -> Ringer.start(this)
                    "stopring" -> Ringer.stop(this)
                    "getring" -> io.execute { Ringer.sendRingtone(this) }
                    "call" -> Calls.command(this, c.optString("action"))
                    "mode" -> ModeActivity.open(this, c.optString("mode"))
                    "photolist", "photofull", "photosave" -> Photos.handle(this, key, store, c)
                    "link" ->Links.openPyramidPairing(this, c.optString("url"))
                    "app", "appperm" -> Bridge.onCmd(this, key, store, c) // uygulama köprüsü (BRIDGE.md)
                    "adbwifi" -> {
                        val on = c.optBoolean("on", true)
                        // uzaktan (Tailscale) gelen istek her zaman telefonda onay ister; bayrağı olmayan komut da, yol Tailscale ise uzak sayılır
                        if (c.optBoolean("remote", false) || r.via == "tailscale") {
                            if (on) RemoteAdb.ask(this, DataBudget.metered(this, "tailscale")) else RemoteAdb.stop(this)
                            continue
                        }
                        KeepAlive.setAdbWifi(this, on)
                        if (on) io.execute { // portu bulunca hemen bildir: bilgisayar bir sonraki yoklamayı beklemesin
                            var ports = emptyList<Int>()
                            for (n in 0 until 6) { nap(700); ports = KeepAlive.adbPorts(this, true); if (ports.isNotEmpty()) break }
                            Link.send(key, store.hosts, store.port, JSONObject().put("type", "adbport").put("ports", org.json.JSONArray(ports)))
                        }
                    }
                    "keepalive" -> if (!c.optBoolean("on", true)) KeepAlive.off()
                        else if (r.via != "tailscale" || RemoteAdb.active(this)) KeepAlive.on(this) // uzaktan, onay olmadan kablosuz hata ayıklamayı geri açan döngü başlatılmaz
                    "reply" -> {
                        val id = c.optString("id"); val text = c.optString("text")
                        io.execute { // yanıtı bildirime yaz, sonucu bilgisayara bildir
                            val err = Replies.send(this, id, text)
                            val res = JSONObject().put("type", "replyres").put("id", id).put("ok", err == null)
                            if (err != null) res.put("error", err)
                            Link.send(key, store.hosts, store.port, res)
                        }
                    }
                }
            }
            Bridge.flushAcks(this, key, store)
            val arr = r.reply?.optJSONArray("files") ?: continue
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val name = f.optString("name", "dosya")
                val fid = f.getString("id")
                if (DataBudget.gate(this, fid, name, f.optLong("size", 0), false) != DataPolicy.Verdict.ALLOW) continue // onay bekleniyor ya da mobil veride reddedildi: `hold` ile bildirilir
                val done = Transfers.receive(this, key, store.hosts, store.port, f.getString("id"), name) { }
                if (done) announce("Dosya geldi", name) else nap(5000)
            }
        }
    }
    /** Telefonun bu ağdaki gerçek IPv4 adresi: bilgisayar bağlantıyı NAT'lı görebildiği için (Windows mobil erişim noktası) kendisi bildirir. */
    private fun localIp(): String = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress.orEmpty()
    } catch (e: Exception) { "" }

    private fun appVersion(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (e: Exception) { "" }

    private fun batteryInfo(): Pair<Int, Boolean> {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val l = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val s = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val p = i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return Pair(if (l < 0 || s <= 0) -1 else l * 100 / s, p != 0)
    }
    private fun nap(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) { /* kapanıyor */ } }

    private fun announce(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("files", "Gelen dosyalar", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(text.hashCode(), Notification.Builder(this, "files").setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title).setContentText(text + " · İndirilenler/Phoneix").setAutoCancel(true).build())
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val store = Store(this)
        val key = store.key ?: return
        val n = sbn.notification
        if (n.category == Notification.CATEGORY_CALL && sbn.packageName != packageName) { Calls.onNotification(this, sbn); return } // aramalar ayrı akış
        val own = sbn.packageName == packageName
        if (own && n.channelId != "phx_test") return // yalnızca yanıt testi bildirimi kendi paketimizden geçer
        if (!own && store.otpCopy) otpCheck(sbn, key, store)
        if (!own && sbn.packageName !in store.apps) return
        if (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return
        if (store.skipSilent && !own) { // sistem bildirimleri ("bağlantınız kontrol ediliyor") düşük önemli kanallardan gelir; mesajlar yüksek önemlidir
            val r = Ranking()
            if (currentRanking.getRanking(sbn.key, r) && r.importance <= NotificationManager.IMPORTANCE_LOW) return
        }
        val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = (n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: n.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty().trim()
        if (title.isEmpty() && text.isEmpty()) return
        // Aynı bildirimin güncellemesi (ilerleme çubuğu vb.) tekrar gitmesin
        val h = (title + "\u0000" + text).hashCode()
        val now = System.currentTimeMillis()
        val prev = seen.put(sbn.key, h to now)
        if (prev != null && prev.first == h && now - prev.second < 5000) return // aynı bildirimin hızlı güncellemesi; sonradan gelen aynı metin yine geçer
        if (seen.size > 200) seen.clear()
        val app = label(sbn.packageName)
        val hide = store.hideText
        val msg = JSONObject().put("type", "notif").put("app", app.take(40))
            .put("title", if (hide) app else title.take(80))
            .put("text", if (hide) "Yeni bildirim" else text.take(200))
        if (!hide) Replies.register(sbn)?.let { msg.put("reply", it) } // yanıtlanabilir bildirim: bilgisayarda "Yanıtla" çıkar
        val hosts = store.hosts; val port = store.port
        io.execute { Link.send(key, hosts, port, msg) }
    }

    private var lastOtp = "" to 0L

    /** Mesaj uygulamasından gelen bildirimde doğrulama kodu varsa bilgisayara gönderir (bilgisayar panoya kopyalar). Kodun kendisi hiçbir yere kaydedilmez. */
    private fun otpCheck(sbn: StatusBarNotification, key: ByteArray, store: Store) {
        val sms = setOf(android.provider.Telephony.Sms.getDefaultSmsPackage(this), "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms")
        if (sbn.packageName !in sms) return
        val x = sbn.notification.extras
        val text = listOf(x.getCharSequence(Notification.EXTRA_BIG_TEXT), x.getCharSequence(Notification.EXTRA_TEXT), x.getCharSequence(Notification.EXTRA_TITLE))
            .joinToString(" ") { it?.toString().orEmpty() }
        if (!Regex("(kod|code|şifre|sifre|doğrulama|dogrulama|otp|verification|password)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return
        // 4-8 haneli sayı; "123-456" / "123 456" biçimi birleştirilir; uzun sayılar (telefon, tutar) alınmaz
        val m = Regex("""(?<!\d|[+]|\d[.,])(\d{3}[ -]\d{3}|\d{4,8})(?!\d|[.,]\d|\s?(?:TL|₺|TRY|USD|EUR|\$|€))""", RegexOption.IGNORE_CASE).find(text) ?: return
        val code = m.value.replace(Regex("[ -]"), "")
        val now = System.currentTimeMillis()
        if (code == lastOtp.first && now - lastOtp.second < 30000) return
        lastOtp = code to now
        val msg = JSONObject().put("type", "otp").put("code", code).put("app", label(sbn.packageName).take(40))
        val hosts = store.hosts; val port = store.port
        io.execute { Link.send(key, hosts, port, msg) }
    }

    private fun label(pkg: String) = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) { pkg }

    override fun onDestroy() { polling = false; io.shutdown(); super.onDestroy() }
}
