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
import com.smartmirror.sender.protocol.Protocol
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

        const val ACTION_START = "com.smartmirror.sender.action.START_CAPTURE"
        const val ACTION_STOP = "com.smartmirror.sender.action.STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_ROOM = "room"
        private const val EXTRA_PIN = "pin"
        private const val EXTRA_CODE = "code"

        /** Hand the consent result to the service; capture + session start here. */
        fun startCapture(context: Context, resultCode: Int, data: Intent, request: StreamRequest) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            request.writeTo(intent)
            ContextCompat.startForegroundService(context, intent)
        }

        /** User pressed Stop: send `bye`, release capture, remove the notification. */
        fun stop(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        private fun StreamRequest.writeTo(intent: Intent) {
            intent.putExtra(EXTRA_HOST, host)
            intent.putExtra(EXTRA_PORT, port)
            roomId?.let { intent.putExtra(EXTRA_ROOM, it) }
            pin?.let { intent.putExtra(EXTRA_PIN, it) }
            qrCode?.let { intent.putExtra(EXTRA_CODE, it) }
        }

        private fun readRequest(intent: Intent): StreamRequest? {
            val host = intent.getStringExtra(EXTRA_HOST) ?: return null
            return StreamRequest(
                host = host,
                port = intent.getIntExtra(EXTRA_PORT, Protocol.PORT),
                roomId = intent.getStringExtra(EXTRA_ROOM),
                pin = intent.getStringExtra(EXTRA_PIN),
                qrCode = intent.getStringExtra(EXTRA_CODE),
            )
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var projection: MediaProjection? = null
    private var request: StreamRequest? = null
    private var tearingDown = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (tearingDown) return
            Log.i(TAG, "MediaProjection stopped by the system/user")
            // §10.8: capture revocation ends the room with `bye`.
            stopStreaming(ByeReasons.CAPTURE_REVOKED)
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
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
                readRequest(intent)?.let { request = it }
                // Must be foreground before getMediaProjection() on API 34+.
                startForegroundCompat(getString(R.string.notification_preparing))
                beginCapture(intent)
            }

            ACTION_STOP -> {
                stopStreaming(ByeReasons.USER_STOPPED)
                SenderController.releaseCapture()
                stopForegroundCompat()
                stopSelf()
            }

            null -> Unit
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        tearingDown = true
        SenderController.onServiceDestroyed()
        projection?.let { active ->
            try {
                active.unregisterCallback(projectionCallback)
            } catch (exception: Exception) {
                Log.w(TAG, "unregisterCallback failed", exception)
            }
            try {
                active.stop()
            } catch (exception: Exception) {
                Log.w(TAG, "projection.stop failed", exception)
            }
        }
        projection = null
        super.onDestroy()
    }

    private fun beginCapture(intent: Intent) {
        if (projection != null) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            Log.w(TAG, "no projection consent result")
            SenderController.stop(ByeReasons.ERROR)
            stopSelf()
            return
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        val active = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (exception: Exception) {
            Log.e(TAG, "getMediaProjection failed", exception)
            null
        }
        if (active == null) {
            SenderController.stop(ByeReasons.ERROR)
            stopSelf()
            return
        }

        projection = active
        // Before createVirtualDisplay on every API level (mandatory on 34+).
        active.registerCallback(projectionCallback, mainHandler)

        // Connect/pair first: capture tracks are created from the *final* client's
        // factory, so startSession must not replace that client afterwards.
        request?.let { SenderController.startSession(this, it) }
            ?: Log.w(TAG, "capture started without a stream request")

        if (!SenderController.startCapture(this, active)) {
            Log.e(TAG, "capture failed to start")
            stopStreaming(ByeReasons.ERROR)
            stopSelf()
            return
        }

        updateNotification(SenderController.state.value)
    }

    private fun stopStreaming(reason: String) {
        if (tearingDown) return
        tearingDown = true
        Log.i(TAG, "stopStreaming($reason)")
        SenderController.stop(reason)
        projection?.let { active ->
            try {
                active.unregisterCallback(projectionCallback)
            } catch (exception: Exception) {
                Log.w(TAG, "unregisterCallback failed", exception)
            }
            try {
                active.stop()
            } catch (exception: Exception) {
                Log.w(TAG, "projection.stop failed", exception)
            }
        }
        projection = null
        stopForegroundCompat()
    }

    private fun startForegroundCompat(text: String) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun updateNotification(state: SenderUiState) {
        val host = request?.host ?: return
        val text = when (state.connection) {
            com.smartmirror.sender.state.ConnectionState.STREAMING ->
                getString(R.string.notification_text, host)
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_smartmirror)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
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
