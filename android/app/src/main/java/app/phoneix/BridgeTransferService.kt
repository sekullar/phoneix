package app.phoneix

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Köprü dosya aktarımı ön plan servisi: uygulama arka plana atılsa da aktarım sürer;
 * kalıcı bildirim ilerlemeyi gösterir ve tüm etkin aktarımlar bitince servis kendini kapatır.
 */
class BridgeTransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        val active = BridgeTransfers.currentActive(applicationContext)
        val notif = buildNotification(applicationContext, active)
        try {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, notif) } catch (_: Exception) { /* başlatılamadı */ }
        }
        if (active == null) {
            stopAndRemove()
            return START_NOT_STICKY
        }
        BridgeTransfers.ensureWorker(applicationContext)
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopAndRemove()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun stopAndRemove() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        try {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        } catch (_: Exception) {}
        stopSelf()
    }

    companion object {
        private const val CHANNEL_ID = "bridge_transfer"
        private const val NOTIF_ID = 7300
        @Volatile private var instance: BridgeTransferService? = null
        @Volatile private var lastNotifyAt = 0L

        fun start(ctx0: Context) {
            val ctx = ctx0.applicationContext
            val i = Intent(ctx, BridgeTransferService::class.java)
            try {
                ctx.startForegroundService(i)
            } catch (_: Exception) {
                // Arka plandan FGS izni yoksa (Android 12+ kısıtı) işçi yine doğrudan sürer
                BridgeTransfers.ensureWorker(ctx)
            }
        }

        fun update(ctx0: Context, batch: TransferBatch?, force: Boolean = false) {
            val ctx = ctx0.applicationContext
            if (batch == null || !batch.isActive) {
                lastNotifyAt = 0L
                val svc = instance
                if (svc != null) svc.stopAndRemove()
                else try { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) } catch (_: Exception) {}
                return
            }
            val now = System.currentTimeMillis()
            if (!force && now - lastNotifyAt < 500L) return
            lastNotifyAt = now
            try {
                ensureChannel(ctx).notify(NOTIF_ID, buildNotification(ctx, batch))
            } catch (_: Exception) {}
        }

        private fun ensureChannel(ctx: Context): NotificationManager {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Köprü dosya aktarımı", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
            return nm
        }

        private fun buildNotification(ctx: Context, batch: TransferBatch?): Notification {
            ensureChannel(ctx)
            val title = when {
                batch == null -> "Dosyalar bilgisayara gönderiliyor"
                batch.app == "viola" -> "Viola müzikleri bilgisayara gönderiliyor"
                else -> {
                    val label = Bridge.KNOWN[batch.app]?.label
                        ?: Bridge.record(ctx, batch.app)?.name?.takeIf { it.isNotBlank() }
                        ?: batch.app
                    "$label dosyaları bilgisayara gönderiliyor"
                }
            }
            val st = batch?.snapshot()
            val text = when {
                st == null -> "Hazırlanıyor…"
                st.state == "waiting" -> when (st.reason) {
                    "lan" -> "Wi-Fi / yerel ağ bekleniyor (${st.done}/${st.total})"
                    else -> "Bilgisayar bekleniyor (${st.done}/${st.total})"
                }
                st.current.isNotEmpty() -> "${st.done}/${st.total} · ${st.current}"
                else -> "${st.done}/${st.total}"
            }
            val b = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            if (Build.VERSION.SDK_INT >= 31) {
                b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            if (st != null && st.state == "running") {
                val pct = when {
                    st.bytesTotal > 0L -> ((st.bytesSent * 1000L) / st.bytesTotal).toInt().coerceIn(0, 1000)
                    st.total > 0 -> ((st.done * 1000) / st.total).coerceIn(0, 1000)
                    else -> 0
                }
                b.setProgress(1000, pct, st.bytesTotal <= 0L && st.done == 0)
            } else {
                b.setProgress(0, 0, false)
            }
            return b.build()
        }
    }
}
