package com.smartmirror.sender

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.smartmirror.sender.protocol.ByeReasons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the MediaProjection token and the persistent
 * notification, so capture survives the activity being backgrounded.
 *
 * Android 14 (API 34) note — the re-consent rules this service implements:
 * 1. a MediaProjection token is single-use: every start goes through a fresh
 *    `createScreenCaptureIntent()` consent in the activity;
 * 2. `startForeground` with type `mediaProjection` is allowed only *after* consent
 *    (earlier it throws SecurityException) and must precede `getMediaProjection()`,
 *    so it happens at the top of ACTION_START;
 * 3. `registerCallback()` must happen before `createVirtualDisplay()`, and the app must
 *    stop capture when the callback fires (user revoked from the system UI).
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "smartmirror_capture"
        private const val NOTIFICATION_ID = 0x5C12

        private const val ACTION_START = "com.smartmirror.sender.action.START_CAPTURE"
        private const val ACTION_STOP = "com.smartmirror.sender.action.STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"

        /** Hand the consent result to the service. The session is already paired. */
        fun startCapture(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var projection: MediaProjection? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by the system/user")
            // §10.8: capture revocation ends the room with `bye`.
            SenderController.stop(ByeReasons.CAPTURE_REVOKED)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        SenderController.onStopped = ::finish
        scope.launch {
            SenderController.state.collectLatest { state ->
                if (projection != null) updateNotification(state)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        SenderController.onScreenChanged(newConfig.orientation)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                // Must be foreground before getMediaProjection() on API 34+.
                try {
                    startForegroundCompat(getString(R.string.notification_preparing))
                } catch (exception: SecurityException) {
                    // Android redelivers the intent if the process died: its consent is spent.
                    Log.w(TAG, "stale capture request", exception)
                    stopSelf()
                    return START_NOT_STICKY
                }
                beginCapture(intent)
            }

            ACTION_STOP -> SenderController.stop()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        SenderController.onStopped = null
        SenderController.onServiceDestroyed()
        releaseProjection()
        super.onDestroy()
    }

    private fun beginCapture(intent: Intent) {
        if (projection != null) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        val active = try {
            resultData?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, it) }
        } catch (exception: Exception) {
            Log.e(TAG, "getMediaProjection failed", exception)
            null
        }
        // Before createVirtualDisplay on every API level (mandatory on 34+).
        active?.registerCallback(projectionCallback, mainHandler)
        projection = active

        if (active == null || !SenderController.startCapture(this, active)) {
            // An error that ended the session meanwhile already has its own message.
            if (SenderController.state.value.phase == Phase.IDLE) {
                finish()
            } else {
                SenderController.stop(ByeReasons.ERROR, R.string.error_capture_denied)
            }
            return
        }
        updateNotification(SenderController.state.value)
    }

    /** The session is over: give the projection back and disappear. */
    private fun finish() {
        releaseProjection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseProjection() {
        val active = projection ?: return
        projection = null
        try {
            active.unregisterCallback(projectionCallback)
            active.stop()
        } catch (exception: Exception) {
            Log.w(TAG, "projection release failed", exception)
        }
    }

    private fun startForegroundCompat(text: String) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    private fun updateNotification(state: SenderUiState) {
        val text = when (state.phase) {
            Phase.LIVE -> getString(R.string.live_on, state.screenName ?: getString(R.string.screen_generic))
            Phase.RECONNECTING -> getString(R.string.phase_reconnecting)
            else -> getString(R.string.notification_preparing)
        }
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_smartmirror)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_title)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}
