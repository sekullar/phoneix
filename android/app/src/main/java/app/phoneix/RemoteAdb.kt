package app.phoneix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject

/**
 * Uzaktan (Tailscale) ekran yansıtma ve APK güncelleme için kablosuz hata ayıklamayı (adb) süreli açar.
 *
 * Bilgisayar `adbwifi` komutunu `remote:true` ile gönderince telefona bildirim gelir; "İzin ver" denirse kablosuz hata ayıklama 2 saat açık kalır,
 * telefon portunu bilgisayara bildirir, süre dolunca (ya da "Kapat" denince) önceden kapalıysa yeniden kapatılır. Onay verilmedikçe port hiç bildirilmez.
 * Kalıcı açma yoktur; her uzak oturum için ayrı onay gerekir.
 */
object RemoteAdb {
    const val WINDOW_MS = 2 * 60 * 60 * 1000L
    private const val P = "remoteAdb"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
    fun until(ctx: Context) = prefs(ctx).getLong("until", 0)
    fun active(ctx: Context) = until(ctx) > System.currentTimeMillis()

    /** Bilgisayar uzaktan hata ayıklama istedi: onay bildirimi göster (zaten açıksa yalnızca port yeniden bildirilir). */
    fun ask(ctx0: Context, metered: Boolean) {
        val ctx = ctx0.applicationContext
        if (active(ctx)) { announce(ctx); return }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("adb", "Uzak hata ayıklama", NotificationManager.IMPORTANCE_HIGH))
        fun act(ok: Boolean, label: String): Notification.Action {
            val pi = PendingIntent.getBroadcast(ctx, if (ok) 11 else 12, Intent(ctx, Receiver::class.java).setPackage(ctx.packageName).putExtra("ok", ok),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(android.R.drawable.ic_menu_send, label, pi).build()
        }
        val cost = if (metered) " Mobil veride yansıtma dakikada yaklaşık 20 MB kullanır." else ""
        nm.notify(7200, Notification.Builder(ctx, "adb").setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Bilgisayar uzaktan ekran yansıtmak istiyor")
            .setContentText("Kablosuz hata ayıklama 2 saat açılır, sonra kapanır.$cost")
            .setStyle(Notification.BigTextStyle().bigText("Kablosuz hata ayıklama 2 saatliğine açılır (ekran yansıtma ve uygulama güncelleme için), sonra kendiliğinden kapanır.$cost Sen istemediysen Vazgeç'e dokun."))
            .addAction(act(true, "İzin ver")).addAction(act(false, "Vazgeç")).setTimeoutAfter(2 * 60_000L).setAutoCancel(true).build())
    }

    /** Onaylandı: süreyi başlat, kablosuz hata ayıklamayı aç, portu bildir. */
    fun approve(ctx0: Context) {
        val ctx = ctx0.applicationContext
        val p = prefs(ctx)
        if (!active(ctx)) p.edit().putBoolean("wasOn", KeepAlive.adbWifiEnabled(ctx)).putLong("until", System.currentTimeMillis() + WINDOW_MS).apply()
        KeepAlive.setAdbWifi(ctx, true)
        announce(ctx)
    }

    private fun announce(ctx: Context) {
        Thread {
            val store = Store(ctx)
            val key = store.key ?: return@Thread
            var ports = emptyList<Int>()
            for (n in 0 until 8) { try { Thread.sleep(700) } catch (e: InterruptedException) { return@Thread }; ports = KeepAlive.adbPorts(ctx, true); if (ports.isNotEmpty()) break }
            Link.send(key, store.hosts, store.port, JSONObject().put("type", "adbport").put("ports", JSONArray(ports)).put("remote", true))
        }.apply { isDaemon = true }.start()
    }

    /** Süre doldu mu? Poll döngüsü her turda çağırır. Önceden kapalıysa kablosuz hata ayıklama yeniden kapatılır. */
    fun expireIfDue(ctx: Context) {
        val p = prefs(ctx)
        val until = p.getLong("until", 0)
        if (until == 0L || until > System.currentTimeMillis()) return
        if (!p.getBoolean("wasOn", false)) KeepAlive.setAdbWifi(ctx, false)
        p.edit().clear().apply()
    }

    /** Bilgisayar ya da kullanıcı erken kapattı. */
    fun stop(ctx: Context) {
        val p = prefs(ctx)
        if (p.getLong("until", 0) == 0L) return
        if (!p.getBoolean("wasOn", false)) KeepAlive.setAdbWifi(ctx, false)
        p.edit().clear().apply()
    }

    class Receiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, i: Intent) {
            ctx.getSystemService(NotificationManager::class.java).cancel(7200)
            if (i.getBooleanExtra("ok", false)) approve(ctx)
        }
    }
}
