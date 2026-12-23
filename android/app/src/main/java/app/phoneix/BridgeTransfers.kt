package app.phoneix

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.security.SecureRandom

/**
 * Köprü v3 dosya aktarım motoru (BRIDGE.md):
 * - `filesend`, `filestatus`, `filecancel` çağrılarını yönetir; `ShareActivity` açılmaz.
 * - `lanOnly=true` iken yalnızca ölçüsüz Wi-Fi/hotspot (`via=lan`, `metered=false`) üzerinde ilerler;
 *   aksi halde `waiting` (`lan` veya `pc`) durumunda bekler. `DataBudget.gate` hiç çağrılmaz.
 * - `putstat` ile kaldığı parça sınırından devam eder; bilgisayarda aynı ad+boyut varsa `skipped`.
 * - Kuyruk diskte kalıcıdır (`bridge_batches.json`); Phoneix yeniden başlasa da sürdürülür.
 */
object BridgeTransfers {
    private val lock = Object()
    private val wakeLockMonitor = Object()
    private val rng = SecureRandom()
    private val batches = LinkedHashMap<String, TransferBatch>()
    private var store: BatchStore? = null
    private var loaded = false
    @Volatile private var workerRunning = false

    private fun newBatchId(): String = ByteArray(8).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun ensureLoadedLocked(ctx: Context) {
        if (loaded) return
        val bs = BatchStore(File(ctx.applicationContext.filesDir, "bridge_batches.json"))
        store = bs
        for (b in bs.load()) {
            // Yeniden başlatma sonrası yarım kalan etkin batch kaldığı yerden sürdürülür
            batches[b.batchId] = b
        }
        loaded = true
    }

    private fun persistLocked() {
        store?.save(batches.values)
    }

    /** Yeni aktarım batch'i kuyruğa alır. Dönen: `(batchId, null)` ya da `(null, error)`. */
    fun enqueue(
        ctx0: Context,
        app: String,
        uris: List<String>?,
        ids: List<String>?,
        names: List<String>?,
        lanOnly: Boolean,
        folder: String?
    ): Pair<String?, String?> {
        val ctx = ctx0.applicationContext
        val argErr = FileTransferPolicy.validateArgs(uris, ids, names)
        if (argErr != null) return null to argErr

        val cleanFolder = FileTransferPolicy.safeFolder(folder)
        val uriList = uris!!
        val idList = ids!!
        val nameList = names!!

        // Persistable URI izni varsa almayı dene (MediaStore genelde desteklemez; SecurityException sessizce geçilir)
        for (u in uriList) {
            try {
                ctx.contentResolver.takePersistableUriPermission(Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
        }

        val batchId = newBatchId()
        val now = System.currentTimeMillis()
        val items = ArrayList<TransferItem>(uriList.size)
        for (i in uriList.indices) {
            val rawName = nameList[i].trim()
            val safeDisplay = rawName.ifEmpty { Uri.parse(uriList[i]).lastPathSegment?.takeIf { it.isNotBlank() } ?: "dosya" }
            items.add(TransferItem(id = idList[i].lowercase(), uri = uriList[i], name = safeDisplay))
        }

        val initialDecision = FileTransferPolicy.decidePath(
            lanOnly = lanOnly,
            snap = Net.snapshot(ctx),
            paired = Store(ctx).paired,
            via = "",
            pcReachable = true
        )
        val initialState = if (initialDecision.action == FileTransferPolicy.Action.WAIT) "waiting" else "running"
        val batch = TransferBatch(
            batchId = batchId,
            app = app,
            folder = cleanFolder,
            lanOnly = lanOnly,
            state = initialState,
            reason = initialDecision.reason,
            current = items.firstOrNull()?.name.orEmpty(),
            createdAt = now,
            updatedAt = now,
            items = items
        )

        synchronized(lock) {
            ensureLoadedLocked(ctx)
            if (batches.values.any { it.app == app && it.isActive }) return null to "busy"
            batches[batchId] = batch
            persistLocked()
        }

        BridgeTransferService.start(ctx)
        wake()
        return batchId to null
    }

    fun status(ctx0: Context, app: String, batchId: String): BatchStatus? {
        val ctx = ctx0.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(ctx)
            val b = batches[batchId] ?: return null
            if (b.app != app) return null
            return b.snapshot()
        }
    }

    fun cancel(ctx0: Context, app: String, batchId: String): Boolean {
        val ctx = ctx0.applicationContext
        var activeLeft: TransferBatch? = null
        synchronized(lock) {
            ensureLoadedLocked(ctx)
            val b = batches[batchId] ?: return false
            if (b.app != app) return false
            if (b.isActive) {
                b.state = "cancelled"
                b.reason = ""
                b.current = ""
                b.updatedAt = System.currentTimeMillis()
                persistLocked()
            }
            activeLeft = batches.values.firstOrNull { it.isActive }
        }
        BridgeTransferService.update(ctx, activeLeft, force = true)
        wake()
        return true
    }

    fun currentActive(ctx0: Context): TransferBatch? {
        val ctx = ctx0.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(ctx)
            return batches.values.firstOrNull { it.isActive }
        }
    }

    /** Uygulama/servis yeniden başlayınca kalıcı kuyrukta etkin batch varsa sürdürür. */
    fun resumeIfPending(ctx0: Context) {
        val ctx = ctx0.applicationContext
        val hasActive = currentActive(ctx) != null
        if (hasActive) {
            BridgeTransferService.start(ctx)
            wake()
        }
    }

    /** Bilgisayar yoklaması başarılı olunca `waiting(pc)` durumundaki aktarımı hemen uyandırır. */
    fun onPcOnline() = wake()

    fun wake() {
        synchronized(wakeLockMonitor) { wakeLockMonitor.notifyAll() }
    }

    fun ensureWorker(ctx0: Context) {
        val ctx = ctx0.applicationContext
        synchronized(lock) {
            ensureLoadedLocked(ctx)
            if (workerRunning) return
            if (batches.values.none { it.isActive }) return
            workerRunning = true
        }
        Thread({ runWorker(ctx) }, "phoneix-bridge-transfer").apply { isDaemon = true }.start()
    }

    private fun runWorker(ctx: Context) {
        val cm = try { ctx.getSystemService(ConnectivityManager::class.java) } catch (_: Exception) { null }
        val netCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = wake()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = wake()
            override fun onLost(network: Network) = wake()
        }
        try { cm?.registerDefaultNetworkCallback(netCb) } catch (_: Exception) {}

        var cpuLock: PowerManager.WakeLock? = null
        var wifiLock: WifiManager.WifiLock? = null

        fun holdLocks(hold: Boolean) {
            if (hold) {
                try {
                    if (cpuLock == null) {
                        val pm = ctx.getSystemService(PowerManager::class.java)
                        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneix:bridgetransfer").apply { setReferenceCounted(false) }
                    }
                    cpuLock?.acquire(10 * 60_000L)
                    if (wifiLock == null) {
                        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        @Suppress("DEPRECATION")
                        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phoneix:bridgetransfer").apply { setReferenceCounted(false) }
                    }
                    wifiLock?.let { if (!it.isHeld) it.acquire() }
                } catch (_: Exception) {}
            } else {
                try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
                try { cpuLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
            }
        }

        try {
            while (true) {
                val batch = currentActive(ctx)
                if (batch == null) {
                    holdLocks(false)
                    BridgeTransferService.update(ctx, null, force = true)
                    break
                }
                processBatch(ctx, batch, ::holdLocks)
            }
        } finally {
            holdLocks(false)
            try { cm?.unregisterNetworkCallback(netCb) } catch (_: Exception) {}
            synchronized(lock) { workerRunning = false }
            // Çıkış yarışında yeni batch eklendiyse tekrar başlat
            if (currentActive(ctx) != null) ensureWorker(ctx)
            else BridgeTransferService.update(ctx, null, force = true)
        }
    }

    private fun processBatch(ctx: Context, batch: TransferBatch, holdLocks: (Boolean) -> Unit) {
        // Başta bilinmeyen dosya boyutlarını hızlıca doldur (bytesTotal doğru görünsün)
        prescanSizes(ctx, batch)

        var pcWaitAttempts = 0
        var lastDiscoverAt = 0L
        var lastSeqItemId = ""
        var seqRetries = 0

        while (true) {
            val item: TransferItem? = synchronized(lock) {
                if (!batch.isActive) return
                batch.items.firstOrNull { it.state == TransferItemState.PENDING }
            }
            if (item == null) {
                synchronized(lock) {
                    if (batch.isActive) {
                        val st = batch.snapshot()
                        batch.state = if (st.done == 0 && st.failed > 0) "error" else "done"
                        batch.reason = ""
                        batch.current = ""
                        batch.updatedAt = System.currentTimeMillis()
                        persistLocked()
                    }
                }
                holdLocks(false)
                BridgeTransferService.update(ctx, currentActive(ctx), force = true)
                return
            }

            val pStore = Store(ctx)
            val key = pStore.key
            val snap = Net.snapshot(ctx)
            val pathCheck = FileTransferPolicy.decidePath(
                lanOnly = batch.lanOnly,
                snap = snap,
                paired = key != null,
                via = "",
                pcReachable = true
            )
            if (pathCheck.action == FileTransferPolicy.Action.WAIT) {
                holdLocks(false)
                setWaiting(ctx, batch, pathCheck.reason, item.name)
                sleepUntilWoken(if (pathCheck.reason == "lan") 15_000L else 10_000L)
                continue
            }

            var hosts = FileTransferPolicy.hostsFor(pStore.rawHosts, pStore.dns, snap, pStore.route, batch.lanOnly)
            if (hosts.isEmpty() && batch.lanOnly && key != null) {
                val now = System.currentTimeMillis()
                if (now - lastDiscoverAt >= 15_000L) {
                    lastDiscoverAt = now
                    Discover.run(ctx, pStore, key)
                    hosts = FileTransferPolicy.hostsFor(pStore.rawHosts, pStore.dns, Net.snapshot(ctx), pStore.route, true)
                }
            }
            if (hosts.isEmpty() || key == null) {
                holdLocks(false)
                pcWaitAttempts++
                setWaiting(ctx, batch, "pc", item.name)
                sleepUntilWoken(minOf(15_000L, 2_000L * pcWaitAttempts))
                continue
            }

            // Dosya boyutu ve URI erişimi
            val uri = Uri.parse(item.uri)
            val fileSize = try {
                if (item.size >= 0L) item.size else querySize(ctx, uri).also { sz ->
                    if (sz >= 0L) synchronized(lock) { item.size = sz; batch.updatedAt = System.currentTimeMillis(); persistLocked() }
                }
            } catch (_: SecurityException) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            } catch (_: FileNotFoundException) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            }

            synchronized(lock) {
                if (!batch.isActive) return
                batch.state = "running"
                batch.reason = ""
                batch.current = item.name
                batch.updatedAt = System.currentTimeMillis()
            }
            BridgeTransferService.update(ctx, batch, force = true)
            holdLocks(true)

            // 1) putstat ile bilgisayarda ne kadar var / zaten tam mı sor
            val statMsg = JSONObject()
                .put("type", "putstat")
                .put("id", item.id)
                .put("name", item.name)
                .put("size", maxOf(0L, fileSize))
            if (batch.folder.isNotEmpty()) statMsg.put("folder", batch.folder)

            val statRes = Link.send(key, hosts, pStore.port, statMsg, 15_000)
            if (!statRes.ok) {
                holdLocks(false)
                val postSnap = Net.snapshot(ctx)
                val postCheck = FileTransferPolicy.decidePath(batch.lanOnly, postSnap, true, via = "", pcReachable = true)
                if (postCheck.action == FileTransferPolicy.Action.WAIT) {
                    setWaiting(ctx, batch, postCheck.reason, item.name)
                    sleepUntilWoken(15_000L)
                    continue
                }
                if (batch.lanOnly) {
                    val now = System.currentTimeMillis()
                    if (now - lastDiscoverAt >= 15_000L) {
                        lastDiscoverAt = now
                        if (Discover.run(ctx, pStore, key)) continue
                    }
                }
                pcWaitAttempts++
                setWaiting(ctx, batch, "pc", item.name)
                sleepUntilWoken(minOf(15_000L, 2_000L * pcWaitAttempts))
                continue
            }

            if (batch.lanOnly && statRes.via != "lan") {
                holdLocks(false)
                setWaiting(ctx, batch, "lan", item.name)
                sleepUntilWoken(15_000L)
                continue
            }

            pcWaitAttempts = 0
            statRes.host?.let { pStore.remember(it) }
            val rep = statRes.reply
            if (rep == null || !rep.optBoolean("ok", false)) {
                markItemFailed(ctx, batch, item, rep?.optString("error")?.takeIf { it.isNotBlank() } ?: "pc")
                continue
            }

            if (rep.optBoolean("exists", false)) {
                synchronized(lock) {
                    item.state = TransferItemState.SKIPPED
                    if (fileSize >= 0L) item.sent = fileSize
                    batch.updatedAt = System.currentTimeMillis()
                    persistLocked()
                }
                BridgeTransferService.update(ctx, batch, force = true)
                continue
            }

            val have = FileTransferPolicy.alignedHave(rep.optLong("have", 0L), fileSize)
            synchronized(lock) {
                item.sent = have
                batch.updatedAt = System.currentTimeMillis()
            }

            // 2) Dosyayı aç, `have` kadar atla ve 1 MiB parça parça gönder
            val stream: InputStream? = try {
                ctx.contentResolver.openInputStream(uri)
            } catch (_: SecurityException) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            } catch (_: FileNotFoundException) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            } catch (_: Exception) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            }
            if (stream == null) {
                markItemFailed(ctx, batch, item, "uri")
                continue
            }

            if (item.id != lastSeqItemId) {
                lastSeqItemId = item.id
                seqRetries = 0
            }
            var needRetryItem = false
            var waitReason = ""
            var sentLastChunk = false

            stream.use { s ->
                if (have > 0L && !skipFully(s, have)) {
                    markItemFailed(ctx, batch, item, "uri")
                    return@use
                }
                val buf = ByteArray(FileTransferPolicy.CHUNK)
                var seq = (have / FileTransferPolicy.CHUNK).toInt()
                var offset = have
                val activeHosts = statRes.host?.let { listOf(it) + hosts.filter { h -> h != it } } ?: hosts

                while (true) {
                    val stillActive = synchronized(lock) { batch.isActive }
                    if (!stillActive) return@use

                    val midCheck = FileTransferPolicy.decidePath(batch.lanOnly, Net.snapshot(ctx), Store(ctx).paired, via = "", pcReachable = true)
                    if (midCheck.action == FileTransferPolicy.Action.WAIT) {
                        waitReason = midCheck.reason
                        needRetryItem = true
                        return@use
                    }

                    val n = try {
                        readFully(s, buf)
                    } catch (_: Exception) {
                        markItemFailed(ctx, batch, item, "uri")
                        return@use
                    }
                    val last = n < FileTransferPolicy.CHUNK || (fileSize >= 0L && offset + n >= fileSize)
                    val putMsg = JSONObject()
                        .put("type", "put")
                        .put("id", item.id)
                        .put("name", item.name)
                        .put("size", maxOf(0L, fileSize))
                        .put("seq", seq)
                        .put("last", last)
                        .put("data", Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                    if (batch.folder.isNotEmpty()) putMsg.put("folder", batch.folder)

                    val r = Link.send(key, activeHosts, pStore.port, putMsg, 30_000)
                    if (!r.ok) {
                        // Ağ koptu: aynı parçayı körlemesine tekrarlamak yerine putstat ile yeniden hizalanacak
                        val afterSnap = Net.snapshot(ctx)
                        val afterCheck = FileTransferPolicy.decidePath(batch.lanOnly, afterSnap, true, via = "", pcReachable = true)
                        waitReason = if (afterCheck.action == FileTransferPolicy.Action.WAIT) afterCheck.reason else "pc"
                        needRetryItem = true
                        sentLastChunk = last
                        return@use
                    }
                    if (batch.lanOnly && r.via != "lan") {
                        waitReason = "lan"
                        needRetryItem = true
                        return@use
                    }

                    val putRep = r.reply
                    if (putRep != null && putRep.optBoolean("ok", false)) {
                        r.host?.let { pStore.remember(it) }
                        seqRetries = 0
                        offset += n
                        seq++
                        synchronized(lock) {
                            item.sent = offset
                            batch.updatedAt = System.currentTimeMillis()
                            if (last) {
                                if (item.size < 0L) item.size = offset
                                item.sent = item.size
                                item.state = TransferItemState.DONE
                                persistLocked()
                            }
                        }
                        BridgeTransferService.update(ctx, batch, force = last)
                        if (last) return@use
                    } else if (putRep?.optString("error") == "seq") {
                        // PC beklediği seq'i bildirdi -> dış döngüde putstat ile yeniden hizala
                        seqRetries++
                        needRetryItem = true
                        if (seqRetries > 5) waitReason = "pc"
                        return@use
                    } else {
                        markItemFailed(ctx, batch, item, putRep?.optString("error")?.takeIf { it.isNotBlank() } ?: "pc")
                        return@use
                    }
                }
            }

            if (needRetryItem) {
                synchronized(lock) { persistLocked() }
                if (waitReason.isNotEmpty()) {
                    holdLocks(false)
                    if (waitReason == "pc") pcWaitAttempts++
                    setWaiting(ctx, batch, waitReason, item.name)
                    sleepUntilWoken(if (waitReason == "lan") 15_000L else minOf(15_000L, 2_000L * maxOf(1, pcWaitAttempts)))
                } else if (sentLastChunk) {
                    // Son parçanın yanıtı kaybolduysa hemen putstat ile doğrula
                    continue
                }
            }
        }
    }

    private fun prescanSizes(ctx: Context, batch: TransferBatch) {
        val pending = synchronized(lock) { batch.items.filter { it.state == TransferItemState.PENDING && it.size < 0L } }
        if (pending.isEmpty()) return
        var changed = false
        for (it in pending) {
            val active = synchronized(lock) { batch.isActive }
            if (!active) return
            val sz = try { querySize(ctx, Uri.parse(it.uri)) } catch (_: Exception) { -1L }
            if (sz >= 0L) {
                synchronized(lock) { it.size = sz }
                changed = true
            }
        }
        if (changed) synchronized(lock) { batch.updatedAt = System.currentTimeMillis(); persistLocked() }
    }

    private fun querySize(ctx: Context, uri: Uri): Long {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    val s = c.getLong(0)
                    if (s >= 0L) return s
                }
            }
        } catch (e: SecurityException) {
            throw e
        } catch (_: Exception) {}
        try {
            ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0L) return afd.length
            }
        } catch (e: SecurityException) {
            throw e
        } catch (e: FileNotFoundException) {
            throw e
        } catch (_: Exception) {}
        return -1L
    }

    private fun setWaiting(ctx: Context, batch: TransferBatch, reason: String, currentName: String) {
        synchronized(lock) {
            if (!batch.isActive) return
            batch.state = "waiting"
            batch.reason = reason
            batch.current = currentName
            batch.updatedAt = System.currentTimeMillis()
            persistLocked()
        }
        BridgeTransferService.update(ctx, batch, force = true)
    }

    private fun markItemFailed(ctx: Context, batch: TransferBatch, item: TransferItem, err: String) {
        synchronized(lock) {
            item.state = TransferItemState.FAILED
            item.error = err
            batch.lastError = err
            batch.updatedAt = System.currentTimeMillis()
            persistLocked()
        }
        BridgeTransferService.update(ctx, batch, force = true)
    }

    private fun sleepUntilWoken(ms: Long) {
        synchronized(wakeLockMonitor) {
            try { wakeLockMonitor.wait(ms) } catch (_: InterruptedException) {}
        }
    }

    private fun skipFully(s: InputStream, bytes: Long): Boolean {
        var remaining = bytes
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = s.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val r = s.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (r < 0) return false
                remaining -= r
            }
        }
        return true
    }

    private fun readFully(s: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = s.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }
}
