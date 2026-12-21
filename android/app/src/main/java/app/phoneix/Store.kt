package app.phoneix

import android.content.Context
import android.util.Base64
import org.json.JSONArray

/** Eşleştirme bilgisi uygulamanın özel alanında durur (yedeklenmez: allowBackup=false). */
class Store(private val ctx: Context) {
    private val p = ctx.getSharedPreferences("phoneix", Context.MODE_PRIVATE)
    init { DataBudget.init(ctx) }

    val paired get() = p.getString("key", null) != null
    val key: ByteArray? get() = p.getString("key", null)?.let { Base64.decode(it, Base64.DEFAULT) }
    val pcName get() = p.getString("pc", "") ?: ""
    val port get() = p.getInt("port", 47810)
    /** Kayıtlı adresler (yerel + Tailscale), son çalışan önde. */
    val rawHosts: List<String> get() {
        val a = JSONArray(p.getString("hosts", "[]"))
        val list = (0 until a.length()).map { a.getString(it) }
        val last = p.getString("last", null)
        return if (last != null && last in list) listOf(last) + list.filter { it != last } else list
    }
    /** MagicDNS adı (uzak erişim açıkken bilgisayar bildirir). */
    val dns get() = p.getString("dns", "") ?: ""
    /** Bağlantı tercihi: [HostPlan.AUTO] (varsayılan), [HostPlan.LAN_ONLY], [HostPlan.REMOTE_ONLY]. */
    var route: Int
        get() = p.getInt("route", HostPlan.AUTO)
        set(v) = p.edit().putInt("route", v).apply()
    /** Mobil veri politikası ([DataPolicy.SMART] varsayılan) ve günlük sınır (MB). */
    var dataMode: Int
        get() = p.getInt("dataMode", DataPolicy.SMART)
        set(v) = p.edit().putInt("dataMode", v).apply()
    var dataCapMb: Int
        get() = p.getInt("dataCap", DataPolicy.DEFAULT_CAP_MB)
        set(v) = p.edit().putInt("dataCap", v).apply()
    /** Denenecek adresler, bu andaki ağa göre sıralı: Wi‑Fi/hotspot'ta yerel önce, mobil veride Tailscale önce. */
    val hosts: List<String> get() = HostPlan.order(rawHosts, dns, Net.snapshot(ctx), route)

    fun save(key: String, pc: String, hosts: List<String>, port: Int, dns: String = "") {
        p.edit().putString("key", key).putString("pc", pc).putString("hosts", JSONArray(hosts).toString()).putInt("port", port).putString("dns", dns).remove("last").apply()
    }
    fun remember(host: String) = p.edit().putString("last", host).apply()

    /** Bilgisayarın bildirdiği güncel adresleri (ve portu) kaydeder; yeniler öne geçer, en çok 8 adres tutulur. */
    fun learn(first: List<String>, port: Int, reported: JSONArray?, ts: JSONArray? = null, dns: String? = null) {
        fun ips(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a?.optString(it)?.takeIf { s -> Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(s) } }
        val fresh = first + ips(reported) + ips(ts)
        val merged = (fresh + rawHosts).distinct().sortedBy { if (HostPlan.isRemote(it)) 1 else 0 }.take(8) // yerel adresler tutulur, Tailscale sona ama atılmaz
        if (dns != null && dns != this.dns) p.edit().putString("dns", dns).apply()
        if (merged == rawHosts.toList() && port == this.port) return
        p.edit().putString("hosts", JSONArray(merged).toString()).putInt("port", port.takeIf { it in 1024..65535 } ?: this.port)
            .putString("last", first.firstOrNull() ?: p.getString("last", null)).apply()
    }
    /** Eşleştirmeyi siler; uygulama seçimi ve gizlilik ayarı kalır. */
    fun clear() = p.edit().remove("key").remove("pc").remove("hosts").remove("port").remove("last").remove("dns").apply()

    var clipSync: Boolean
        get() = p.getBoolean("clip", true)
        set(v) = p.edit().putBoolean("clip", v).apply()

    /** Telefon panosunda en son görülen metnin özeti: yalnızca gerçekten değişen pano bilgisayara gider. */
    var clipSeen: Int
        get() = p.getInt("clipSeen", Int.MIN_VALUE)
        set(v) = p.edit().putInt("clipSeen", v).apply()

    val apps: Set<String> get() = p.getStringSet("apps", emptySet())!!.toSet()
    fun setApps(s: Set<String>) = p.edit().putStringSet("apps", HashSet(s)).apply()
    /** Arayüz teması: "dark" (varsayılan) | "light" | "system" */
    var theme: String
        get() = p.getString("theme", "dark") ?: "dark"
        set(v) = p.edit().putString("theme", v).apply()
    /** Düşük önemli (sessiz) bildirimleri gönderme: WhatsApp "bağlantınız kontrol ediliyor" gibi sistem bildirimleri */
    var otpCopy: Boolean // SMS doğrulama kodlarını bilgisayarın panosuna kopyala (varsayılan kapalı)
        get() = p.getBoolean("otpCopy", false)
        set(v) = p.edit().putBoolean("otpCopy", v).apply()
    var photos: Boolean // fotoğraflar bilgisayarda görülebilsin (varsayılan kapalı)
        get() = p.getBoolean("photos", false)
        set(v) = p.edit().putBoolean("photos", v).apply()
    var pcAlert: Boolean // bilgisayara uzun süre ulaşılamayınca telefonda haber ver
        get() = p.getBoolean("pcAlert", true)
        set(v) = p.edit().putBoolean("pcAlert", v).apply()
    var skipSilent: Boolean
        get() = p.getBoolean("skipSilent", true)
        set(v) = p.edit().putBoolean("skipSilent", v).apply()
    var hideText: Boolean
        get() = p.getBoolean("hide", false)
        set(v) = p.edit().putBoolean("hide", v).apply()
}
