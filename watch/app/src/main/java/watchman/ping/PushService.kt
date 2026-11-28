package watchman.ping

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

private const val CHANNEL = "alerts" // new id: channel settings stick, and the old "messages" channel was silent

class PushService : FirebaseMessagingService() {
    // FCM calls this on its own worker thread; blocking here keeps the service alive until registered.
    override fun onNewToken(token: String) = registerDevice(applicationContext, token)

    // Data-only push {type, id}: a tap-to-open notification. Its channel sounds and vibrates,
    // so the system applies ringer mode, Do Not Disturb and Bedtime.
    override fun onMessageReceived(message: RemoteMessage) {
        val id = message.data["id"]?.takeIf { message.data["type"] == "message" && it.matches(MESSAGE_ID) } ?: return
        val nm = getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel("messages") // the silent one from the first cut
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH)
            .apply { enableVibration(true) }) // default sound comes with the importance
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "push: no notification permission, message not shown")
            return
        }
        val open = PendingIntent.getActivity(this, id.hashCode(),
            Intent(this, MainActivity::class.java).putExtra("id", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(id.hashCode(), Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle("Watchman")
            .setContentText("New message, tap to play").setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open).setAutoCancel(true).build())
    }
}
