package app.phoneix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * App Bridge (BRIDGE.md): telefondaki uygulamalarla bilgisayardaki eşleri arasında mesaj taşır.
 * İzin modeli: bir uygulama yalnızca kullanıcı bildirimden "İzin ver" deyince, o anki paket adı + imza özetiyle kayda geçer.
 * Sonraki her çağrı aynı paket ve imzadan gelmek zorundadır; ayrıca her teslimat kayıt sırasında verilen gizli bir belirteç taşır
 * (başka bir uygulamanın yayını taklit etmesini önler).
 */
object Bridge {
    /** Bilinen (kendi) uygulamalar: Phoneix, kullanıcı onayı için paket ve alıcıyı buradan bilir. */
    class Known(val pkg: String, val label: String, val receiver: String)
    val KNOWN = mapOf("viola" to Known("com.viola.app", "Viola", "com.viola.app.PhoneixReceiver"))

    private const val PREFS = "bridge"
    private const val CHUNK = 40 * 1024
    const val MAX = 512 * 1024
    private val APP_ID = Regex("^[a-z0-9-]{1,24}$")
    private val rng = SecureRandom()

    /** Bilgisayardan son başarılı yoklama (ms). */
    @Volatile var lastPollOk = 0L

    class Waiter { val latch = CountDownLatch(1); @Volatile var data: String? = null; @Volatile var error: String? = null }
    private val waiters = ConcurrentHashMap<String, Waiter>()

    /** Bilgisayardan gelen parçalı mesajların birleştirilmesi. */
    private class Asm(val app: String, val kind: String, val ref: String, val t: Long) { val parts = TreeMap<Int, ByteArray>(); var last = -1; var bytes = 0 }
    private val inbox = HashMap<String, Asm>()
    /** Onaylanacak tam mesajlar: (uygulama, mesaj kimliği). Bilgisayar, onay gelene kadar mesajı her yoklamada yeniden verir. */
    private val acks = ArrayList<Pair<String, String>>()
    /** Teslim edilmiş mesaj kimlikleri: onay kaybolursa aynı mesajın uygulamaya iki kez gitmesini önler. */
    private val done = HashMap<String, Long>()

    /** Kayıt: izin verilen uygulama. */
    class Record(val app: String, val pkg: String, val cert: String, val name: String, val receiver: String, val token: String, val allowed: Boolean)

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun validApp(app: String?) = app != null && APP_ID.matches(app)

    // ---------------------------------------------------------------- kayıtlar

    private fun loadRecords(ctx: Context): JSONObject = try { JSONObject(prefs(ctx).getString("apps", "{}")!!) } catch (e: Exception) { JSONObject() }
    private fun saveRecords(ctx: Context, o: JSONObject) { prefs(ctx).edit().putString("apps", o.toString()).apply() }
    private fun loadCands(ctx: Context): JSONObject = try { JSONObject(prefs(ctx).getString("cands", "{}")!!) } catch (e: Exception) { JSONObject() }
    private fun saveCands(ctx: Context, o: JSONObject) { prefs(ctx).edit().putString("cands", o.toString()).apply() }
    private fun pcAsked(ctx: Context): MutableSet<String> = prefs(ctx).getStringSet("pcAsked", emptySet())!!.toMutableSet()

    private fun toRecord(app: String, j: JSONObject) = Record(app, j.optString("pkg"), j.optString("cert"), j.optString("name"), j.optString("receiver"), j.optString("token"), j.optBoolean("allowed", false))

    fun record(ctx: Context, app: String): Record? = loadRecords(ctx).optJSONObject(app)?.let { toRecord(app, it) }

    /** Poll mesajına eklenecek alanlar (BRIDGE.md bölüm 2). */
    fun decorate(ctx: Context, poll: JSONObject) {
        val o = loadRecords(ctx); val arr = JSONArray()
        for (k in o.keys()) if (o.optJSONObject(k)?.optBoolean("allowed") == true) arr.put(k)
        poll.put("bridge", 1).put("bv", 2).put("apps", arr) // bridge:1 eski masaüstüleri için kalır, bv = köprü sürümü
    }

    fun allowedList(ctx: Context): List<Pair<String, String>> {
        val o = loadRecords(ctx)
        return o.keys().asSequence().filter { o.optJSONObject(it)?.optBoolean("allowed") == true }.map { it to o.getJSONObject(it).optString("name", it) }.toList()
    }

    fun deniedList(ctx: Context): List<Pair<String, String>> {
        val o = loadRecords(ctx)
        return o.keys().asSequence().filter { o.optJSONObject(it)?.optBoolean("allowed", false) == false }.map { it to o.getJSONObject(it).optString("name", it) }.toList()
    }

    fun revoke(ctx: Context, app: String) { val o = loadRecords(ctx); o.remove(app); saveRecords(ctx, o) }

    fun forget(ctx: Context, app: String) = revoke(ctx, app)

    // ---------------------------------------------------------------- paket doğrulama

    fun certOf(ctx: Context, pkg: String): String? = try {
        val info = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners ?: return null
        signers.map { sha256(it.toByteArray()) }.sorted().joinToString(",")
    } catch (e: Exception) { null }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun labelOf(ctx: Context, pkg: String): String = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) { pkg }

    /** Çağıranın paketi bu uygulama kimliği için izinli ve imzası kayıtla aynı mı? */
    fun authorized(ctx: Context, app: String, callerPkg: String?, token: String?): Record? {
        val r = record(ctx, app) ?: return null
        if (!r.allowed || callerPkg == null || r.pkg != callerPkg) return null
        if (token != null && token != r.token) return null
        return if (certOf(ctx, callerPkg) == r.cert) r else null
    }

    // ---------------------------------------------------------------- uygulama kaydı ve izin akışı

    /** Uygulamanın `register` çağrısı. Dönen: izinliyse kayıt, değilse null (izin bekleniyor ya da reddedildi → `denied`). */
    fun register(ctx: Context, app: String, callerPkg: String, name: String, receiver: String, interactive: Boolean): Pair<Record?, Boolean> {
        val known = KNOWN[app]
        if (known != null && known.pkg != callerPkg) return null to true // bilinen kimlik başka pakete ait
        val rec = authorized(ctx, app, callerPkg, null)
        if (rec != null) return rec to false
        val old = record(ctx, app)
        if (old != null && !old.allowed && old.pkg == callerPkg && old.cert == certOf(ctx, callerPkg)) return null to true // kullanıcı reddetmişti
        val c = loadCands(ctx)
        c.put(app, JSONObject().put("pkg", callerPkg).put("name", name.take(40)).put("receiver", known?.receiver ?: receiver))
        saveCands(ctx, c)
        if (interactive || app in pcAsked(ctx)) ask(ctx, app)
        return null to false
    }

    /** Bilgisayar bir uygulama için izin istedi (`appperm`). */
    private fun onPcAsked(ctx: Context, key: ByteArray, store: Store, app: String) {
        if (!validApp(app)) return
        val s = pcAsked(ctx); s.add(app); prefs(ctx).edit().putStringSet("pcAsked", s).apply()
        val r = record(ctx, app)
        if (r != null && r.allowed && certOf(ctx, r.pkg) == r.cert) { Thread { reportPerm(ctx, key, store, app, true) }.start(); return }
        ask(ctx, app)
    }

    /** İzin bildirimini gösterir (aday paket belliyse). Aday yoksa uygulama kayıt olunca gösterilir. */
    private fun ask(ctx: Context, app: String) {
        val known = KNOWN[app]
        val cand = loadCands(ctx).optJSONObject(app)
        val pkg = known?.pkg ?: cand?.optString("pkg") ?: return
        if (certOf(ctx, pkg) == null) return // paket kurulu değil
        val label = known?.label ?: cand?.optString("name").takeUnless { it.isNullOrBlank() } ?: labelOf(ctx, pkg)
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("bridge", "Uygulama izinleri", NotificationManager.IMPORTANCE_HIGH))
            fun act(allow: Boolean) = PendingIntent.getBroadcast(
                ctx, (app + allow).hashCode(),
                Intent(ctx, BridgePermReceiver::class.java).putExtra("app", app).putExtra("allow", allow),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val b = Notification.Builder(ctx, "bridge").setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setAutoCancel(true)
                .setContentTitle("$label bilgisayarla konuşmak istiyor")
                .setContentText("Phoneix üzerinden bilgisayardaki $label ile veri eşitler · $pkg")
                .addAction(Notification.Action.Builder(null, "İzin ver", act(true)).build())
                .addAction(Notification.Action.Builder(null, "Reddet", act(false)).build())
            nm.notify(7200 + (app.hashCode() and 0xff), b.build())
        } catch (e: Exception) { /* bildirim izni yok */ }
    }

    /** Kullanıcı bildirimden karar verdi. */
    fun decide(ctx: Context, app: String, allow: Boolean) {
        val known = KNOWN[app]
        val cand = loadCands(ctx).optJSONObject(app)
        val pkg = known?.pkg ?: cand?.optString("pkg") ?: return
        val cert = certOf(ctx, pkg) ?: return
        val name = known?.label ?: cand?.optString("name").takeUnless { it.isNullOrBlank() } ?: labelOf(ctx, pkg)
        val o = loadRecords(ctx)
        val tok = ByteArray(24).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        o.put(app, JSONObject().put("pkg", pkg).put("cert", cert).put("name", name).put("receiver", known?.receiver ?: cand?.optString("receiver").orEmpty())
            .put("token", tok).put("allowed", allow))
        saveRecords(ctx, o)
        val store = Store(ctx); val key = store.key ?: return
        Thread { reportPerm(ctx, key, store, app, allow) }.start()
    }

    private fun reportPerm(ctx: Context, key: ByteArray, store: Store, app: String, allow: Boolean) {
        Link.send(key, store.hosts, store.port, JSONObject().put("type", "appperm").put("app", app).put("allowed", allow))
    }

    // ---------------------------------------------------------------- bilgisayardan gelen komutlar

    /** Yoklama yanıtındaki `app` / `appperm` komutu. Hızlı döner; ağır iş yok. */
    fun onCmd(ctx: Context, key: ByteArray, store: Store, c: JSONObject) {
        when (c.optString("type")) {
            "appperm" -> onPcAsked(ctx, key, store, c.optString("app"))
            "app" -> onChunk(ctx, c)
        }
    }

    private fun onChunk(ctx: Context, c: JSONObject) {
        val app = c.optString("app"); val id = c.optString("id"); val kind = c.optString("kind")
        if (!validApp(app) || id.isEmpty() || id.length > 64) return
        val seq = c.optInt("seq", -1); if (seq < 0) return
        val a = synchronized(inbox) {
            val now = System.currentTimeMillis()
            inbox.entries.removeIf { now - it.value.t > 150_000 }
            done.entries.removeIf { now - it.value > 150_000 }
            if (done.containsKey(id)) { synchronized(acks) { acks.add(app to id) }; return } // zaten teslim edildi, onay kaybolmuş: yeniden onayla
            val x = inbox.getOrPut(id) { Asm(app, kind, c.optString("ref"), now) }
            if (x.parts.containsKey(seq)) return // parçalı mesajın tekrar teslimi: zaten var
            val raw = try { Base64.decode(c.optString("data"), Base64.DEFAULT) } catch (e: Exception) { return }
            x.bytes += raw.size
            if (x.bytes > MAX) { inbox.remove(id); done[id] = now; synchronized(acks) { acks.add(app to id) }; return } // çok büyük: bırak ve onayla
            x.parts[seq] = raw
            if (c.optBoolean("last", false)) x.last = seq
            if (x.last >= 0 && x.parts.size == x.last + 1) { inbox.remove(id); done[id] = now; x } else null
        } ?: return
        synchronized(acks) { acks.add(app to id) } // mesaj tamamlandı: bilgisayar yeniden vermesin
        val bytes = java.io.ByteArrayOutputStream().also { o -> a.parts.values.forEach { o.write(it) } }.toByteArray()
        deliver(ctx, a.app, id, a.kind, a.ref, String(bytes, Charsets.UTF_8))
    }

    /** Birleşmiş mesajı uygulamaya (req/send) ya da bekleyen isteğe (rep) ver. */
    private fun deliver(ctx: Context, app: String, id: String, kind: String, ref: String, data: String) {
        if (kind == "rep") { waiters[ref]?.let { it.data = data; it.latch.countDown() }; return }
        val r = record(ctx, app)
        if (r == null || !r.allowed || certOf(ctx, r.pkg) != r.cert) {
            if (kind == "req") replyRaw(ctx, app, id, JSONObject().put("ok", false).put("error", "denied").toString())
            return
        }
        try {
            val i = Intent("app.phoneix.BRIDGE").setComponent(ComponentName(r.pkg, r.receiver))
                .putExtra("app", app).putExtra("id", id).putExtra("kind", kind).putExtra("data", data).putExtra("token", r.token)
            ctx.sendBroadcast(i)
        } catch (e: Exception) { if (kind == "req") replyRaw(ctx, app, id, JSONObject().put("ok", false).put("error", "unavailable").toString()) }
    }

    /** Poll döngüsü komutları işledikten sonra çağırır: biriken onayları bilgisayara yollar. */
    fun flushAcks(ctx: Context, key: ByteArray, store: Store) {
        val items = synchronized(acks) { val l = ArrayList(acks); acks.clear(); l }
        if (items.isEmpty()) return
        Thread {
            // BRIDGE.md: ack mesajı da `app` ve `id` taşır; `ids` onaylanan tam mesajların kimlikleridir
            for ((app, ids) in items.groupBy({ it.first }, { it.second })) {
                Link.send(key, store.hosts, store.port, JSONObject().put("type", "app").put("app", app).put("id", newId()).put("kind", "ack").put("ids", JSONArray(ids.distinct())))
            }
        }.start()
    }

    // ---------------------------------------------------------------- uygulamadan bilgisayara

    private fun newId(): String = ByteArray(8).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun sendChunks(ctx: Context, app: String, id: String, kind: String, ref: String?, data: String): Boolean {
        val store = Store(ctx); val key = store.key ?: return false
        val bytes = data.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX) return false
        val n = maxOf(1, (bytes.size + CHUNK - 1) / CHUNK)
        for (seq in 0 until n) {
            val part = bytes.copyOfRange(seq * CHUNK, minOf(bytes.size, (seq + 1) * CHUNK))
            val m = JSONObject().put("type", "app").put("app", app).put("id", id).put("kind", kind).put("seq", seq).put("last", seq == n - 1)
                .put("data", Base64.encodeToString(part, Base64.NO_WRAP))
            if (ref != null) m.put("ref", ref)
            val r = Link.send(key, store.hosts, store.port, m, 10000)
            if (!r.ok || r.reply?.optBoolean("ok", true) == false) return false
        }
        return true
    }

    /** Bilgisayardaki uygulamaya istek yollar ve yanıtını bekler. Dönen: Pair(yanıt, hata). */
    fun request(ctx: Context, app: String, data: String, timeoutMs: Long): Pair<String?, String?> {
        if (data.toByteArray(Charsets.UTF_8).size > MAX) return null to "toolarge"
        val id = newId(); val w = Waiter(); waiters[id] = w
        try {
            if (!sendChunks(ctx, app, id, "req", null, data)) return null to "pcoffline"
            if (!w.latch.await(timeoutMs.coerceIn(1000, 30000), TimeUnit.MILLISECONDS)) return null to "timeout"
            return w.data to null
        } finally { waiters.remove(id) }
    }

    fun send(ctx: Context, app: String, data: String): String? {
        val id = newId()
        return if (sendChunks(ctx, app, id, "send", null, data)) id else null
    }

    /** Bilgisayardan gelen bir isteğe yanıt (uygulamanın `reply` çağrısı). */
    fun reply(ctx: Context, app: String, id: String, data: String): Boolean = sendChunks(ctx, app, newId(), "rep", id, data)

    private fun replyRaw(ctx: Context, app: String, id: String, data: String) { Thread { sendChunks(ctx, app, newId(), "rep", id, data) }.start() }

    fun pcOnline() = System.currentTimeMillis() - lastPollOk < 60_000
}
