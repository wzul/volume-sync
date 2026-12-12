package dev.wzul.volumesync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service supaya penyegerakan volume terus hidup walaupun app
 * di latar belakang. Jenis `dataSync` (Android 14+).
 */
class SyncService : Service() {

    private val stateListener = SyncEngine.StateListener { state ->
        notificationManager().notify(NOTIFICATION_ID, buildNotification(state))
    }

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Volume Sync",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Status sambungan penyegerakan volume"
            setShowBadge(false)
        }
        notificationManager().createNotificationChannel(channel)
        SyncEngine.addStateListener(stateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            SyncEngine.disconnect()
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, buildNotification(SyncEngine.currentState()))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        SyncEngine.removeStateListener(stateListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Android 15 mengehadkan foreground service jenis dataSync kepada ~6 jam.
     * Bila had dicapai sistem panggil method ini; berhenti dengan kemas.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        SyncEngine.disconnect()
        stopSelf(startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Biarkan service berjalan; pengguna boleh hentikan melalui notifikasi.
        super.onTaskRemoved(rootIntent)
    }

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    private fun buildNotification(state: SyncEngine.State): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val title = if (state.connected) "Volum disegerakkan" else "Volume Sync"
        val text = when {
            state.connected -> "Bilik ${state.room} • ${state.peers} peranti"
            else -> state.status
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_volume)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp)
            .addAction(0, "Putuskan", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "volume_sync"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "dev.wzul.volumesync.STOP"
    }
}
