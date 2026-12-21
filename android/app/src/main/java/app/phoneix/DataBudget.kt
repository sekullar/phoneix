package app.phoneix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** [DataPolicy]'nin çalışma zamanı: günlük sayaç, onay bildirimi ve karar bekleme. Bağlantı ölçülü değilse hiçbir şeye karışmaz. */
object DataBudget {
    @Volatile private var app: Context? = null
    fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    private enum class St { WAITING, APPROVED, DENIED }
    private class Ask(val latch: CountDownLatch = CountDownLatch(1), @Volatile var state: St = St.WAITING, val at: Long = System.currentTimeMillis())
    private val asks = ConcurrentHashMap<String, Ask>()

    fun roaming(ctx: Context) = try { ctx.getSystemService(TelephonyManager::class.java).isNetworkRoaming } catch (e: Exception) { false }

    /** Şu anki bağlantı kotadan sayılır mı (mobil veri üzerinden Tailscale). */
    fun metered(ctx: Context, via: String = Link.lastVia) = HostPlan.linkMetered(via, Net.snapshot(ctx))

    /** Link her başarılı istekte bildirir; yalnızca ölçülü bağlantıdaysa sayılır. */
    fun onTraffic(via: String, bytes: Long) {
        val c = app ?: return
        if (HostPlan.linkMetered(via, Net.snapshot(c))) count(bytes)
    }

    /** Şu anda onay bekleyen ya da reddedilmiş dosya kimlikleri: bilgisayar bunları yoklamada yeniden önermesin. */
    fun held(): List<String> {
        val now = System.currentTimeMillis()
        return asks.filter { (_, a) -> a.state != St.APPROVED && now - a.at < 10 * 60_000L }.keys.toList()
    }

    // ---- günlük sayaç
    private fun day() = DataPolicy.dayKey(System.currentTimeMillis(), TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong())

    @Synchronized fun count(bytes: Long) {
        val ctx = app ?: return
        val p = ctx.getSharedPreferences("phoneix", Context.MODE_PRIVATE)
        val (d, b) = DataPolicy.addBytes(p.getLong("dataDay", 0), p.getLong("dataBytes", 0), day(), bytes)
        p.edit().putLong("dataDay", d).putLong("dataBytes", b).apply()
    }

    fun usedToday(ctx: Context): Long {
        val p = ctx.getSharedPreferences("phoneix", Context.MODE_PRIVATE)
        return if (p.getLong("dataDay", 0) == day()) p.getLong("dataBytes", 0) else 0L
    }

    // ---- aktarım kararı
    /**
     * Bir aktarım yapılabilir mi? ALLOW: devam; DENY: reddet; ASK: kullanıcıya soruldu.
     * [wait]: onay gelene kadar bekle (kullanıcı o an telefonu kullanıyor, örn. Paylaş); false ise onay bekleniyor diye hemen döner (poll döngüsü bloklanmasın).
     */
    fun gate(ctx0: Context, id: String, name: String, size: Long, wait: Boolean): DataPolicy.Verdict {
        val ctx = ctx0.applicationContext
        val store = Store(ctx)
        val metered = metered(ctx, HostPlan.via(store.hosts.firstOrNull() ?: ""))
        val a = asks[id]
        if (a != null && System.currentTimeMillis() - a.at > 10 * 60_000L) asks.remove(id)
        val approved = asks[id]?.state == St.APPROVED
        val d = DataPolicy.decide(store.dataMode, store.dataCapMb, usedToday(ctx), size, metered, roaming(ctx), approved)
        if (d.verdict != DataPolicy.Verdict.ASK) {
            if (d.verdict == DataPolicy.Verdict.DENY) notifyDenied(ctx, name, d.reason)
            return d.verdict
        }
        val ask = asks.getOrPut(id) { Ask().also { post(ctx, id, name, size, d.reason) } }
        if (ask.state == St.DENIED) return DataPolicy.Verdict.DENY
        if (wait) {
            ask.latch.await(90, TimeUnit.SECONDS)
            return if (ask.state == St.APPROVED) DataPolicy.Verdict.ALLOW else DataPolicy.Verdict.DENY
        }
        return DataPolicy.Verdict.ASK
    }

    fun resolve(id: String, ok: Boolean) {
        val a = asks[id] ?: return
        a.state = if (ok) St.APPROVED else St.DENIED
        a.latch.countDown()
    }

    private fun mb(b: Long) = String.format("%.1f MB", b / 1048576.0)

    private fun channel(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("data", "Mobil veri", NotificationManager.IMPORTANCE_HIGH))
        return nm
    }

    private fun post(ctx: Context, id: String, name: String, size: Long, reason: String) {
        val nm = channel(ctx)
        fun act(ok: Boolean, label: String): Notification.Action {
            val i = Intent(ctx, Receiver::class.java).setPackage(ctx.packageName).putExtra("id", id).putExtra("ok", ok)
            val pi = PendingIntent.getBroadcast(ctx, (id + ok).hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(android.R.drawable.ic_menu_send, label, pi).build()
        }
        val why = if (reason == "cap") "Günlük mobil veri sınırı aşılacak" else "Büyük dosya mobil veriyle gidecek"
        nm.notify(id.hashCode(), Notification.Builder(ctx, "data").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("$why: ${mb(size)}").setContentText(name + " · bugün " + mb(usedToday(ctx)) + " kullanıldı")
            .addAction(act(true, "İzin ver")).addAction(act(false, "Vazgeç")).setTimeoutAfter(10 * 60_000L).setAutoCancel(true).build())
    }

    private var lastDenied = ""
    private fun notifyDenied(ctx: Context, name: String, reason: String) {
        if (lastDenied == name + reason) return
        lastDenied = name + reason
        channel(ctx).notify(("denied" + name).hashCode(), Notification.Builder(ctx, "data").setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(if (reason == "roaming") "Yurt dışında büyük aktarım yapılmadı" else "Mobil veride aktarım yapılmadı")
            .setContentText("$name · Wi‑Fi'ye ya da yerel ağa geçince gider").setTimeoutAfter(5 * 60_000L).setAutoCancel(true).build())
    }

    /** Bildirimdeki "İzin ver" / "Vazgeç" düğmeleri. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            val id = i.getStringExtra("id") ?: return
            resolve(id, i.getBooleanExtra("ok", false))
            ctx.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
        }
    }
}
