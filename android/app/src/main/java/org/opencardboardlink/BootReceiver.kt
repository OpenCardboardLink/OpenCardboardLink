package org.opencardboardlink

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

const val BOOTED = "booted" // in the intent that opens VR when the phone starts
const val BOOT_NOTICE = 1 // the notification that offers to start VR

/** Opens VR when the phone starts, if the user turned that on in Settings. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val enabled = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("boot", false)
        val open = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(BOOTED, true)
        when (bootStart(enabled, Build.VERSION.SDK_INT, Settings.canDrawOverlays(context))) {
            BootStart.NOTHING -> {}
            BootStart.OPEN -> context.startActivity(open)
            BootStart.NOTIFY -> {
                @Suppress("DEPRECATION") // channels are only for apps that target Android 8
                val notice = Notification.Builder(context).setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("OpenCardboardLink").setContentText("Tap to start VR").setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE)).build()
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(BOOT_NOTICE, notice)
            }
        }
    }
}
