package dev.tern.app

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

/**
 * "Stay connected" (Settings › Notifications): a foreground service whose only job
 * is to keep Tern's process alive while it isn't on screen. Tern's own code (Rust)
 * keeps its live connection to the server and announces new mail as on the
 * desktop. Android requires the ongoing notification; it is on a quiet channel the
 * user can hide in Android's settings.
 */
class ConnectionService : Service() {
  companion object {
    private const val CHANNEL = "connection"
    private const val ID = 7301

    fun setEnabled(context: Context, on: Boolean) {
      val intent = Intent(context, ConnectionService::class.java)
      if (on) context.startForegroundService(intent) else context.stopService(intent)
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(CHANNEL, getString(R.string.connection_channel), NotificationManager.IMPORTANCE_MIN)
        .apply { setShowBadge(false) }
    )
    val open = PendingIntent.getActivity(
      this, 0,
      Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_IMMUTABLE
    )
    val notification = Notification.Builder(this, CHANNEL)
      .setSmallIcon(R.drawable.ic_stat_tern)
      .setContentTitle(getString(R.string.connection_title))
      .setContentText(getString(R.string.connection_text))
      .setContentIntent(open)
      .setOngoing(true)
      .setShowWhen(false)
      // Not part of the app icon's badge: the channel says so too, but several
      // launchers (Samsung, Xiaomi, OnePlus…) count every notification unless the
      // notification itself asks not to.
      .setNumber(0)
      .setBadgeIconType(Notification.BADGE_ICON_NONE)
      .build()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    } else {
      startForeground(ID, notification)
    }
    // Not restarted on its own after Android ends the process: without the app
    // around there would be nothing connected behind the notification.
    return START_NOT_STICKY
  }
}
