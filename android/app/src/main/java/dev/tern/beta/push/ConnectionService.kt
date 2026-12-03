package dev.tern.beta.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.tern.beta.MainActivity
import dev.tern.beta.R
import dev.tern.beta.ui.tr

/**
 * "Stay connected" (port of the Tauri app's ConnectionService): keeps Tern's process alive
 * while it isn't on screen, so the live connection announces new mail at once. Android
 * requires the ongoing notification; it is on a quiet channel the user can hide.
 */
class ConnectionService : Service() {
    companion object {
        private const val CHANNEL = "connection"
        private const val ID = 7302

        fun setEnabled(context: Context, on: Boolean) {
            val intent = Intent(context, ConnectionService::class.java)
            runCatching { if (on) context.startForegroundService(intent) else context.stopService(intent) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Connection"), NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) },
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle(tr("Tern is connected"))
            .setContentText(tr("New mail is announced as it arrives."))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setNumber(0)
            .setBadgeIconType(Notification.BADGE_ICON_NONE)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, notification)
        return START_NOT_STICKY
    }
}
