package com.example.btchat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.example.btchat.core.Engine
import com.example.btchat.core.ScreenShare

/**
 * Holds the screen-capture permission while a screen is being shared. Android requires a visible
 * notification for this, and the notification's Stop button is the quickest way to end a share.
 */
class ShareService : Service() {
    private var projection: MediaProjection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                ScreenShare.stopSharing()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {}
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
        val control = intent.getBooleanExtra(EXTRA_CONTROL, false)
        Notifier.ensureChannels(this)
        try {
            // Android 14 wants the foreground service up (with the right type) before the capture permission is used.
            ServiceCompat.startForeground(
                this, Notifier.SHARE_ID,
                Notifier.sharing(this, Engine.peerName(), control),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } catch (e: Exception) {
            ScreenShare.captureFailed("Couldn't start screen sharing")
            stopSelf()
            return START_NOT_STICKY
        }

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java)
        if (data == null) {
            ScreenShare.captureFailed("Couldn't start screen sharing")
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data)
            // Android 14 refuses to capture without a callback registered first.
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    // The user ended it from the system's "stop sharing" chip.
                    ScreenShare.stopSharing()
                }
            }, Handler(Looper.getMainLooper()))
            projection = p
            ScreenShare.projectionReady(Capture(applicationContext, p, intent.getBooleanExtra(EXTRA_AUDIO, false)))
        } catch (e: Exception) {
            ScreenShare.captureFailed("Couldn't start screen sharing")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        ScreenShare.serviceGone()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_START = "com.example.btchat.SHARE_START"
        const val ACTION_STOP = "com.example.btchat.SHARE_STOP"
        private const val EXTRA_CODE = "code"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_AUDIO = "audio"
        private const val EXTRA_CONTROL = "control"

        fun start(ctx: Context, code: Int, data: Intent, audio: Boolean, control: Boolean) {
            val i = Intent(ctx, ShareService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_CODE, code)
                .putExtra(EXTRA_DATA, data)
                .putExtra(EXTRA_AUDIO, audio)
                .putExtra(EXTRA_CONTROL, control)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
                ScreenShare.captureFailed("Couldn't start screen sharing")
            }
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, ShareService::class.java)) } catch (_: Exception) {}
        }
    }
}
