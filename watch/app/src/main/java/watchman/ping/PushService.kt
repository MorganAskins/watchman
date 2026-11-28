package watchman.ping

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

private const val CHANNEL = "messages"

class PushService : FirebaseMessagingService() {
    // FCM calls this on its own worker thread; blocking here keeps the service alive until registered.
    override fun onNewToken(token: String) = registerDevice(applicationContext, token)

    // Data-only push {type, id}: buzz, ding if the ringer is on, and post a tap-to-open notification.
    override fun onMessageReceived(message: RemoteMessage) {
        val id = message.data["id"]?.takeIf { message.data["type"] == "message" && it.matches(MESSAGE_ID) } ?: return
        getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
        if (getSystemService(AudioManager::class.java)?.ringerMode == AudioManager.RINGER_MODE_NORMAL)
            RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
        val nm = getSystemService(NotificationManager::class.java)
        // High so it shows; silent, since the buzz and ding above already happened.
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Messages", NotificationManager.IMPORTANCE_HIGH)
            .apply { setSound(null, null); enableVibration(false) })
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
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
