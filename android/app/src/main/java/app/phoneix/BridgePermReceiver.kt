package app.phoneix

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Köprü izin bildirimindeki "İzin ver" / "Reddet" düğmeleri. */
class BridgePermReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = intent.getStringExtra("app") ?: return
        if (!Bridge.validApp(app)) return
        Bridge.decide(ctx, app, intent.getBooleanExtra("allow", false))
        try { ctx.getSystemService(NotificationManager::class.java).cancel(7200 + (app.hashCode() and 0xff)) } catch (e: Exception) { /* yok say */ }
    }
}
