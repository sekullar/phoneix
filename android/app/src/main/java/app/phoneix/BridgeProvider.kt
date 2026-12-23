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
    override fun onCreate(): Boolean {
        context?.let { BridgeTransfers.resumeIfPending(it) }
        return true
    }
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
                // sürüm 2/3: bağlantının türü + köprü dosya aktarımı (filesend)
                val online = Bridge.pcOnline()
                putInt("bridgeVersion", 3)
                putBoolean("filesend", true)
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
            "filesend", "filestatus", "filecancel" -> {
                val token = x.getString("token")
                if (token.isNullOrEmpty() || Bridge.authorized(ctx, app, pkg, token) == null) return fail("denied")
                when (method) {
                    "filesend" -> {
                        val uris = x.getStringArrayList("uris")
                        val ids = x.getStringArrayList("ids")
                        val names = x.getStringArrayList("names")
                        val lanOnly = x.getBoolean("lanOnly", true)
                        val folder = x.getString("folder") ?: ""
                        val (batch, err) = BridgeTransfers.enqueue(ctx, app, uris, ids, names, lanOnly, folder)
                        if (batch != null) Bundle().apply { putBoolean("ok", true); putString("batch", batch) }
                        else fail(err ?: "badargs")
                    }
                    "filestatus" -> {
                        val batch = x.getString("batch")
                        if (batch.isNullOrBlank()) return fail("badargs")
                        val st = BridgeTransfers.status(ctx, app, batch) ?: return fail("notfound")
                        Bundle().apply {
                            putBoolean("ok", true)
                            putString("state", st.state)
                            putString("reason", st.reason)
                            putInt("total", st.total)
                            putInt("done", st.done)
                            putInt("skipped", st.skipped)
                            putInt("failed", st.failed)
                            putLong("bytesTotal", st.bytesTotal)
                            putLong("bytesSent", st.bytesSent)
                            putString("current", st.current)
                            putString("lastError", st.lastError)
                        }
                    }
                    else -> {
                        val batch = x.getString("batch")
                        if (batch.isNullOrBlank()) return fail("badargs")
                        if (BridgeTransfers.cancel(ctx, app, batch)) Bundle().apply { putBoolean("ok", true) }
                        else fail("notfound")
                    }
                }
            }
            else -> fail("unknown")
        }
    }
}
