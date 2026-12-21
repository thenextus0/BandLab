package dev.bandlab

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

private const val REPEAT_MS = 60_000L
private const val REMEMBERED = 50

/**
 * Telefon bildirimlerini okur. Yalnızca kullanıcı Ayarlar'dan "bildirim erişimi" verirse çalışır.
 * Bildirim içeriği saklanmaz ve günlüğe yazılmaz; bağlı bileklik yoksa atılır.
 * Aynı erişim, çalan şarkının adını okumak için de gereklidir.
 */
class PhoneNotifications : NotificationListenerService() {
    private val main = Handler(Looper.getMainLooper())

    /** Aynı bildirimin güncellemeleri art arda yeniden gönderilmesin. */
    private val recent = LinkedHashMap<String, Long>()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        main.post { forward(sbn) }
    }

    private fun forward(sbn: StatusBarNotification) {
        val target = sink ?: return
        if (sbn.packageName == packageName || sbn.isOngoing) return
        val notification = sbn.notification
        val skipped = Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_FOREGROUND_SERVICE or
            Notification.FLAG_LOCAL_ONLY
        if (notification.flags and skipped != 0) return
        if (notification.visibility == Notification.VISIBILITY_SECRET) return
        // Telefonda sessiz duran bildirimler bilekliği de rahatsız etmesin.
        val ranking = Ranking()
        if (currentRanking?.getRanking(sbn.key, ranking) == true && ranking.importance < NotificationManager.IMPORTANCE_DEFAULT) return

        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString().orEmpty().trim()
        if (title.isEmpty() && body.isEmpty()) return

        val signature = "${sbn.key}|$title|$body"
        val now = System.currentTimeMillis()
        if (now - (recent[signature] ?: 0) < REPEAT_MS) return

        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))
        // Yalnızca bilekliğe gerçekten gönderilenler hatırlanır; atlananlar sonradan engellenmesin.
        if (target(BandNotification(sbn.id, app, sbn.packageName, title.ifEmpty { app }, body))) {
            recent.remove(signature)
            recent[signature] = now
            while (recent.size > REMEMBERED) recent.remove(recent.keys.first())
        }
    }

    companion object {
        /** Ana ekran bağlıyken doldurur. Ana iş parçacığında çağrılır; bildirim bilekliğe gönderildiyse true döner. */
        var sink: ((BandNotification) -> Boolean)? = null

        fun component(context: Context) = ComponentName(context, PhoneNotifications::class.java)

        fun hasAccess(context: Context) = context.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(component(context))
    }
}
