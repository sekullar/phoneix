package app.phoneix

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * App Bridge kapısı (BRIDGE.md bölüm 3): `content://app.phoneix.bridge` üzerinden `call()`.
 * Çağıranın paketi sistemden (callingPackage) alınır, uygulamanın beyanı güvenilmez; imza özeti kayıtla karşılaştırılır.
 */
class BridgeProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    private fun fail(error: String) = Bundle().apply { putBoolean("ok", false); putString("error", error) }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return fail("nocontext")
        val x = extras ?: Bundle()
        val app = x.getString("app")
        val pkg = callingPackage
        if (!Bridge.validApp(app) || pkg == null) return fail("badapp")
        app!!
        return when (method) {
            "status" -> Bundle().apply {
                putBoolean("ok", true); putBoolean("installed", true); putInt("bridge", 1)
                val r = Bridge.authorized(ctx, app, pkg, null)
                if (r != null) putBoolean("allowed", true)
                else putBoolean("allowed", false)
                putBoolean("pcOnline", Bridge.pcOnline())
                // sürüm 2: bağlantının türü. via: "lan" | "tailscale" | "offline"; metered: mobil veri kotasından sayılıyor; rttMs: -1 bilinmiyor
                val online = Bridge.pcOnline()
                putInt("bridgeVersion", 2)
                putString("via", if (online) Link.lastVia.ifEmpty { "lan" } else "offline")
                putBoolean("metered", online && DataBudget.metered(ctx))
                putInt("rttMs", if (online) Link.lastRttMs else -1)
            }
            "register" -> {
                val (rec, denied) = Bridge.register(ctx, app, pkg, x.getString("name") ?: app, x.getString("receiver") ?: "", x.getBoolean("interactive", false))
                Bundle().apply {
                    putBoolean("ok", !denied)
                    if (denied) putString("error", "denied")
                    if (rec != null) { putBoolean("allowed", true); putString("token", rec.token) } else putBoolean("allowed", false)
                    putBoolean("pending", rec == null && !denied)
                }
            }
            "request", "send", "reply" -> {
                Bridge.authorized(ctx, app, pkg, x.getString("token")) ?: return fail("denied")
                val data = x.getString("data") ?: return fail("nodata")
                when (method) {
                    "request" -> {
                        if (!Bridge.pcOnline()) return fail("pcoffline")
                        val (res, err) = Bridge.request(ctx, app, data, x.getLong("timeoutMs", 15000))
                        if (res != null) Bundle().apply { putBoolean("ok", true); putString("data", res) } else fail(err ?: "timeout")
                    }
                    "send" -> {
                        val id = Bridge.send(ctx, app, data)
                        if (id != null) Bundle().apply { putBoolean("ok", true); putString("id", id) } else fail("pcoffline")
                    }
                    else -> if (Bridge.reply(ctx, app, x.getString("id") ?: "", data)) Bundle().apply { putBoolean("ok", true) } else fail("pcoffline")
                }
            }
            else -> fail("unknown")
        }
    }
}
