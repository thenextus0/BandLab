package dev.bandlab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

private const val CHANNEL = "baglanti"
private const val NOTIFICATION_ID = 1

/**
 * Yalnızca uygulamanın işlemini canlı tutar: bağlantı sürerken uygulama arka plana alınsa da
 * bildirim aktarımı ve müzik kumandası çalışmaya devam etsin diye ön plan hizmeti olarak durur.
 * Bluetooth bağlantısı ve bilekliğe giden her şey ana ekranın oturumunda kalır; hizmet veri işlemez.
 * Ana ekran bağlanırken başlatır, bağlantı kapanınca ya da ekran kapanınca durdurur.
 */
class BandService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "BandLab bağlantısı", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("BandLab bilekliğe bağlı")
            .setContentText("Bildirim aktarımı ve müzik kumandası çalışıyor.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        return START_NOT_STICKY
    }

    companion object {
        /** Arka plandan başlatma Android'de reddedilebilir; o durumda hizmet yok sayılır. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, BandService::class.java)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BandService::class.java))
        }
    }
}
