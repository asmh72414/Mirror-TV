
package com.mirrortv.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast

class MirroringService : Service() {

    companion object {
        const val ACTION_STOP = "com.mirrortv.app.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_DEVICE_LOCATION = "device_location"

        private const val CHANNEL_ID = "mirror_tv_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "MirrorTV"
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: VideoEncoder? = null
    private var streamServer: StreamServer? = null
    private var muxer: MpegTsMuxer? = null

    private var stopping = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_STOP) {
            stopMirroring()
            return START_NOT_STICKY
        }

        if (projection != null) {
            return START_NOT_STICKY
        }

        startForegroundServiceNotification()

        val resultCode = intent?.getIntExtra(
            EXTRA_RESULT_CODE,
            0
        ) ?: 0

        @Suppress("DEPRECATION")
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(
                EXTRA_RESULT_DATA,
                Intent::class.java
            )
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != -1 || resultData == null) {
            showError("بيانات مشاركة الشاشة غير صالحة")
            stopMirroring()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(
                MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

            projection = manager.getMediaProjection(
                resultCode,
                resultData
            )

            projection?.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopMirroring()
                    }
                },
                Handler(mainLooper)
            )

            startScreenCapture()

        } catch (error: Exception) {
            Log.e(TAG, "فشل تشغيل عكس الشاشة", error)
            showError("فشل التشغيل: ${error.message}")
            stopMirroring()
        }

        return START_NOT_STICKY
    }

    private fun showError(message: String) {
        Handler(mainLooper).post {
            Toast.makeText(
                applicationContext,
                message,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startForegroundServiceNotification() {
        val notification = createNotification()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(
                NOTIFICATION_ID,
                notification
            )
        }
    }

    private fun startScreenCapture() {
        val metrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        val windowManager =
            getSystemService(WINDOW_SERVICE) as WindowManager

        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)

        val width = metrics.widthPixels and -2
        val height = metrics.heightPixels and -2

        require(width > 0 && height > 0) {
            "أبعاد الشاشة غير صالحة"
        }

        muxer = MpegTsMuxer()

        streamServer = StreamServer(8080).also {
            it.start()
        }

        val activeMuxer = muxer!!
        val activeServer = streamServer!!

        encoder = VideoEncoder(
            width,
            height
        ) { data, flags, presentationTimeUs ->

            val transportData = activeMuxer.mux(
                data,
                flags,
                presentationTimeUs
            )

            if (transportData.isNotEmpty()) {
                activeServer.send(transportData)
            }
        }

        val encoderSurface = encoder!!.start()

        virtualDisplay = projection?.createVirtualDisplay(
            "MirrorTVScreen",
            width,
            height,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            encoderSurface,
            null,
            null
        )

        check(virtualDisplay != null) {
            "تعذر إنشاء شاشة الالتقاط"
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Mirror TV",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(
                NotificationManager::class.java
            ).createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Mirror TV")
                .setContentText("تشغيل محرك بث الشاشة")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Mirror TV")
                .setContentText("تشغيل محرك بث الشاشة")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        }
    }

    private fun stopMirroring() {
        if (stopping) return
        stopping = true

        releaseResources()

        stopForeground(true)
        stopSelf()
    }

    private fun releaseResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            encoder?.close()
        } catch (_: Exception) {
        }
        encoder = null

        try {
            streamServer?.close()
        } catch (_: Exception) {
        }
        streamServer = null

        muxer?.reset()
        muxer = null

        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        projection = null
    }

    override fun onDestroy() {
        releaseResources()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}
