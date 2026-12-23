package app.phoneix

import java.io.File
import java.io.IOException

/**
 * Köprü v3 dosya aktarımı için saf (Android bağımlılığı olmayan) kurallar, model ve kalıcılık.
 * JVM birim testleriyle doğrudan doğrulanır.
 */
object FileTransferPolicy {
    const val CHUNK = 1024 * 1024
    const val MAX_BATCH_FILES = 500
    private val HEX16 = Regex("^[0-9a-fA-F]{16}$")
    private val RESERVED = Regex("^(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?$", RegexOption.IGNORE_CASE)

    enum class Action { SEND, WAIT }
    data class PathDecision(val action: Action, val reason: String = "")

    /** Masaüstü `safeFolder` ile aynı kurallar: yalnızca [A-Za-z0-9 _.-], en çok 40 karakter, `..`/ayırıcı yok sayılır. */
    fun safeFolder(folder: String?): String {
        if (folder == null) return ""
        if ('/' in folder || '\\' in folder || ".." in folder) return ""
        val cleaned = buildString(folder.length) {
            for (c in folder) if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == ' ' || c == '_' || c == '.' || c == '-') append(c)
        }.trim(' ', '.').take(40).trimEnd(' ', '.')
        if (cleaned.isEmpty() || RESERVED.matches(cleaned)) return ""
        return cleaned
    }

    fun validFileId(id: String?): Boolean = id != null && HEX16.matches(id)

    fun validContentUri(uri: String?): Boolean =
        uri != null && uri.startsWith("content://") && uri.length > "content://".length && uri.none { it == '\n' || it == '\r' }

    /**
     * `filesend` giriş doğrulaması. Geçerliyse null, değilse hata kodu ("toomany" | "badargs").
     */
    fun validateArgs(uris: List<String>?, ids: List<String>?, names: List<String>?): String? {
        if (uris == null || ids == null || names == null) return "badargs"
        if (uris.isEmpty()) return "badargs"
        if (uris.size > MAX_BATCH_FILES) return "toomany"
        if (uris.size != ids.size || uris.size != names.size) return "badargs"
        val seenIds = HashSet<String>(ids.size)
        for (i in uris.indices) {
            if (!validContentUri(uris[i])) return "badargs"
            val id = ids[i]
            if (!validFileId(id)) return "badargs"
            if (!seenIds.add(id.lowercase())) return "badargs"
        }
        return null
    }

    /**
     * Aktarımın şu an ilerleyip ilerleyemeyeceği (saf fonksiyon).
     * `lanOnly=true` iken yalnızca ölçüsüz Wi-Fi veya telefonun kendi hotspot'unda (yerel ağ, `metered=false`) ilerler;
     * aksi halde `WAIT("lan")` döner. Bilgisayar erişilemiyorsa `WAIT("pc")`.
     * `DataBudget.gate` bu akışta hiç kullanılmaz.
     */
    fun decidePath(
        lanOnly: Boolean,
        snap: HostPlan.Snap,
        paired: Boolean,
        via: String = "",
        pcReachable: Boolean = true
    ): PathDecision {
        if (!paired) return PathDecision(Action.WAIT, "pc")
        if (lanOnly) {
            val localUnmetered = (snap.wifi && !snap.metered) || snap.hotspot
            if (!localUnmetered) return PathDecision(Action.WAIT, "lan")
            if (via.isNotEmpty() && via != "lan") return PathDecision(Action.WAIT, "lan")
            if (!pcReachable) return PathDecision(Action.WAIT, "pc")
            return PathDecision(Action.SEND)
        }
        if (!snap.wifi && !snap.hotspot && !snap.mobile && !snap.vpn) return PathDecision(Action.WAIT, "pc")
        if (!pcReachable) return PathDecision(Action.WAIT, "pc")
        return PathDecision(Action.SEND)
    }

    /** `lanOnly=true` iken yalnızca yerel IP adresleri döner; Tailscale / MagicDNS asla denenmez. */
    fun hostsFor(rawHosts: List<String>, dns: String, snap: HostPlan.Snap, routePref: Int, lanOnly: Boolean): List<String> =
        if (lanOnly) rawHosts.filterNot(HostPlan::isRemote).distinct()
        else HostPlan.order(rawHosts, dns, snap, routePref)

    /** `putstat` yanıtındaki `have` değerini 1 MiB parça sınırına hizalar. */
    fun alignedHave(have: Long, size: Long): Long {
        if (have <= 0L || size == 0L) return 0L
        var h = (have / CHUNK) * CHUNK
        if (size > 0L && h >= size) h = ((size - 1L) / CHUNK) * CHUNK
        return maxOf(0L, h)
    }
}

enum class TransferItemState { PENDING, DONE, SKIPPED, FAILED }

data class TransferItem(
    val id: String,
    val uri: String,
    val name: String,
    var size: Long = -1L,
    var sent: Long = 0L,
    var state: TransferItemState = TransferItemState.PENDING,
    var error: String = ""
)

data class BatchStatus(
    val batch: String,
    val state: String,
    val reason: String,
    val total: Int,
    val done: Int,
    val skipped: Int,
    val failed: Int,
    val bytesTotal: Long,
    val bytesSent: Long,
    val current: String,
    val lastError: String
)

class TransferBatch(
    val batchId: String,
    val app: String,
    val folder: String,
    val lanOnly: Boolean,
    var state: String = "running",
    var reason: String = "",
    var current: String = "",
    var lastError: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = createdAt,
    val items: MutableList<TransferItem> = mutableListOf()
) {
    val isActive: Boolean get() = state == "running" || state == "waiting"

    fun snapshot(): BatchStatus {
        var doneCount = 0
        var skippedCount = 0
        var failedCount = 0
        var totalBytes = 0L
        var sentBytes = 0L
        for (it in items) {
            val sz = maxOf(0L, it.size)
            totalBytes += sz
            when (it.state) {
                TransferItemState.DONE -> {
                    doneCount++
                    sentBytes += maxOf(sz, it.sent)
                }
                TransferItemState.SKIPPED -> {
                    doneCount++
                    skippedCount++
                    sentBytes += maxOf(sz, it.sent)
                }
                TransferItemState.FAILED -> {
                    failedCount++
                }
                TransferItemState.PENDING -> {
                    val s = maxOf(0L, it.sent)
                    sentBytes += if (sz > 0L) minOf(s, sz) else s
                }
            }
        }
        return BatchStatus(
            batch = batchId,
            state = state,
            reason = if (state == "waiting") reason else "",
            total = items.size,
            done = doneCount,
            skipped = skippedCount,
            failed = failedCount,
            bytesTotal = totalBytes,
            bytesSent = if (totalBytes > 0L) minOf(sentBytes, totalBytes) else sentBytes,
            current = if (isActive) current else "",
            lastError = lastError
        )
    }
}

/**
 * Saf Kotlin JSON serileştirici/çözümleyici: `org.json` veya Android SDK bağımlılığı olmadan
 * batch kuyruğunu diske yazar ve okur (JVM birim testlerinde birebir çalışır).
 */
object BatchCodec {
    fun encode(batches: List<TransferBatch>): String {
        val sb = StringBuilder(256)
        sb.append('[')
        batches.forEachIndexed { bi, b ->
            if (bi > 0) sb.append(',')
            sb.append('{')
            kv(sb, "batchId", b.batchId); sb.append(',')
            kv(sb, "app", b.app); sb.append(',')
            kv(sb, "folder", b.folder); sb.append(',')
            kvn(sb, "lanOnly", b.lanOnly.toString()); sb.append(',')
            kv(sb, "state", b.state); sb.append(',')
            kv(sb, "reason", b.reason); sb.append(',')
            kv(sb, "current", b.current); sb.append(',')
            kv(sb, "lastError", b.lastError); sb.append(',')
            kvn(sb, "createdAt", b.createdAt.toString()); sb.append(',')
            kvn(sb, "updatedAt", b.updatedAt.toString()); sb.append(',')
            sb.append("\"items\":[")
            b.items.forEachIndexed { ii, it ->
                if (ii > 0) sb.append(',')
                sb.append('{')
                kv(sb, "id", it.id); sb.append(',')
                kv(sb, "uri", it.uri); sb.append(',')
                kv(sb, "name", it.name); sb.append(',')
                kvn(sb, "size", it.size.toString()); sb.append(',')
                kvn(sb, "sent", it.sent.toString()); sb.append(',')
                kv(sb, "state", it.state.name); sb.append(',')
                kv(sb, "error", it.error)
                sb.append('}')
            }
            sb.append("]}")
        }
        sb.append(']')
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun decode(json: String): List<TransferBatch> {
        if (json.isBlank()) return emptyList()
        val parsed = try { MiniJson(json).parseValue() } catch (_: Exception) { return emptyList() }
        val arr = parsed as? List<*> ?: return emptyList()
        val out = ArrayList<TransferBatch>(arr.size)
        for (raw in arr) {
            val m = raw as? Map<*, *> ?: continue
            val batchId = m["batchId"] as? String ?: continue
            val app = m["app"] as? String ?: continue
            val folder = (m["folder"] as? String).orEmpty()
            val lanOnly = (m["lanOnly"] as? Boolean) ?: true
            val state = (m["state"] as? String) ?: "waiting"
            val reason = (m["reason"] as? String).orEmpty()
            val current = (m["current"] as? String).orEmpty()
            val lastError = (m["lastError"] as? String).orEmpty()
            val createdAt = (m["createdAt"] as? Number)?.toLong() ?: 0L
            val updatedAt = (m["updatedAt"] as? Number)?.toLong() ?: createdAt
            val rawItems = m["items"] as? List<*> ?: emptyList<Any>()
            val items = ArrayList<TransferItem>(rawItems.size)
            for (ri in rawItems) {
                val im = ri as? Map<*, *> ?: continue
                val id = im["id"] as? String ?: continue
                val uri = im["uri"] as? String ?: continue
                val name = (im["name"] as? String).orEmpty()
                val size = (im["size"] as? Number)?.toLong() ?: -1L
                val sent = (im["sent"] as? Number)?.toLong() ?: 0L
                val stName = (im["state"] as? String) ?: "PENDING"
                val st = try { TransferItemState.valueOf(stName) } catch (_: Exception) { TransferItemState.PENDING }
                val err = (im["error"] as? String).orEmpty()
                items.add(TransferItem(id, uri, name, size, sent, st, err))
            }
            out.add(TransferBatch(batchId, app, folder, lanOnly, state, reason, current, lastError, createdAt, updatedAt, items))
        }
        return out
    }

    private fun kv(sb: StringBuilder, key: String, value: String) {
        quote(sb, key); sb.append(':'); quote(sb, value)
    }

    private fun kvn(sb: StringBuilder, key: String, rawValue: String) {
        quote(sb, key); sb.append(':'); sb.append(rawValue)
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    private class MiniJson(private val s: String) {
        private var i = 0
        private fun skipWs() { while (i < s.length && s[i] <= ' ') i++ }

        fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("eof")
            return when (s[i]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> expect("true", true)
                'f' -> expect("false", false)
                'n' -> expect("null", null)
                else -> parseNum()
            }
        }

        private fun expect(lit: String, value: Any?): Any? {
            if (!s.startsWith(lit, i)) throw IllegalArgumentException("bad literal")
            i += lit.length
            return value
        }

        private fun parseObj(): Map<String, Any?> {
            i++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (true) {
                skipWs()
                val k = parseStr()
                skipWs()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("expected :")
                i++
                map[k] = parseValue()
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unclosed obj")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> throw IllegalArgumentException("bad obj sep")
                }
            }
        }

        private fun parseArr(): List<Any?> {
            i++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (i >= s.length) throw IllegalArgumentException("unclosed arr")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> throw IllegalArgumentException("bad arr sep")
                }
            }
        }

        private fun parseStr(): String {
            if (i >= s.length || s[i] != '"') throw IllegalArgumentException("expected quote")
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= s.length) throw IllegalArgumentException("bad escape")
                    when (val e = s[i++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) throw IllegalArgumentException("bad unicode")
                            sb.append(s.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> throw IllegalArgumentException("bad escape char")
                    }
                } else sb.append(c)
            }
            throw IllegalArgumentException("unclosed string")
        }

        private fun parseNum(): Number {
            val start = i
            if (i < s.length && s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            var isFloat = false
            if (i < s.length && s[i] == '.') { isFloat = true; i++; while (i < s.length && s[i] in '0'..'9') i++ }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true; i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val token = s.substring(start, i)
            return if (isFloat) token.toDouble() else token.toLong()
        }
    }
}

/** Batch kuyruğunu diske atomik olarak yazar ve okur. */
class BatchStore(private val file: File, private val keepFinishedMs: Long = 24 * 3600_000L) {
    @Synchronized
    fun load(): List<TransferBatch> {
        if (!file.exists()) return emptyList()
        return try {
            BatchCodec.decode(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun save(batches: Collection<TransferBatch>, now: Long = System.currentTimeMillis()) {
        // Etkin batch'ler her zaman kalır; bitmiş olanlar 24 saat (ve en çok 10 adet) tutulur.
        val active = batches.filter { it.isActive }
        val finished = batches.filterNot { it.isActive }
            .filter { now - it.updatedAt <= keepFinishedMs }
            .sortedByDescending { it.updatedAt }
            .take(10)
        val json = BatchCodec.encode(active + finished)
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: IOException) { /* disk dolu / yazılamadı */ }
    }
}
