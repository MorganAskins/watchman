package watchman.ping

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

// New id: a channel's sound and vibration are fixed at creation, and "alerts" had no vibration pattern,
// which Wear treated as shouldVibrate=false. "messages" was the silent first cut.
private const val CHANNEL = "buzz"
private val OLD_CHANNELS = listOf("messages", "alerts")
private val PATTERN = longArrayOf(0, 300, 200, 300)

class PushService : FirebaseMessagingService() {
    // FCM calls this on its own worker thread; blocking here keeps the service alive until registered.
    override fun onNewToken(token: String) = registerDevice(applicationContext, token)

    // Data-only push {type, id}: a tap-to-open notification. Its channel sounds and vibrates,
    // so the system applies ringer mode, Do Not Disturb and Bedtime.
    override fun onMessageReceived(message: RemoteMessage) {
        val id = message.data["id"]?.takeIf { message.data["type"] == "message" && it.matches(MESSAGE_ID) } ?: return
        val nm = getSystemService(NotificationManager::class.java)
        OLD_CHANNELS.forEach(nm::deleteNotificationChannel)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = PATTERN
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        })
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "push: no notification permission, message not shown")
            notePushMissed(this)
            return
        }
        val open = PendingIntent.getActivity(this, id.hashCode(),
            Intent(this, MainActivity::class.java).putExtra("id", id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(id.hashCode(), Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground).setContentTitle("Watchman")
            .setContentText("New message, tap to play").setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(open).setAutoCancel(true)
            .setGroup(id) // its own group: auto-grouped notifications after the first are posted SILENT
            .build())
        buzz()
    }

    // Fallback in case Wear still drops the channel's vibration. Notification usage, so ringer mode and DND apply.
    @Suppress("DEPRECATION")
    private fun buzz() {
        val v = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
                else getSystemService(Vibrator::class.java)
        v.vibrate(VibrationEffect.createWaveform(PATTERN, -1),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build())
        Log.i(TAG, "push: notified and vibrated")
    }
}
