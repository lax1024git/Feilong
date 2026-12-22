package com.feilong.app.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.feilong.app.R
import java.io.ByteArrayOutputStream

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    @Volatile private var running = false
    @Volatile private var frameId = 0
    @Volatile private var lastEmit = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        enterForeground()
        onReady?.invoke()
        onReady = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        onReady?.invoke()
        onReady = null
        if (!running && projectionHolder != null) {
            projection = projectionHolder
            startLoop()
        }
        return START_STICKY
    }

    private fun enterForeground() {
        val n = notification()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground typed", e)
            try {
                startForeground(1, n)
            } catch (e2: Exception) {
                Log.e(TAG, "startForeground", e2)
            }
        }
    }

    private fun startLoop() {
        if (running) return
        val p = projection ?: return
        try {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
            var w = dm.widthPixels and 1.inv()
            var h = dm.heightPixels and 1.inv()
            if (w < 2) w = 2
            if (h < 2) h = 2
            var outW = w
            var outH = h
            if (outW > 1600) {
                outH = (outH * 1600) / outW
                outW = 1600
            }
            outW = outW and 1.inv()
            outH = outH and 1.inv()
            if (outW < 2) outW = 2
            if (outH < 2) outH = 2
            val capW = outW
            val capH = outH
            reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            running = true
            val ht = HandlerThread("feilong-cap").also { it.start(); captureThread = it }
            reader?.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastEmit < 100) {
                    img.close()
                    return@setOnImageAvailableListener
                }
                lastEmit = now
                try {
                    val plane = img.planes[0]
                    val buf = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * capW
                    val bmp = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(buf)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, capW, capH)
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 72, out)
                    frameId++
                    onJpeg?.invoke(out.toByteArray(), frameId)
                    cropped.recycle()
                    bmp.recycle()
                } catch (t: Throwable) {
                    Log.w(TAG, "frame", t)
                } finally {
                    img.close()
                }
            }, Handler(ht.looper))
            vdisplay = p.createVirtualDisplay(
                "feilong", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader?.surface, null, Handler(Looper.getMainLooper())
            )
            Log.i(TAG, "virtual display ${capW}x${capH}")
        } catch (t: Throwable) {
            running = false
            Log.e(TAG, "startLoop", t)
        }
    }

    private fun notification(): Notification {
        val ch = "feilong_host"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(ch, "Feilong", NotificationManager.IMPORTANCE_DEFAULT))
            Notification.Builder(this, ch)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setContentTitle("Feilong 远程控制中")
            .setContentText("本机屏幕正在被共享，可在应用内断开")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        running = false
        try { reader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { vdisplay?.release() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        captureThread?.quitSafely()
        captureThread = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FeilongCap"
        var onJpeg: ((ByteArray, Int) -> Unit)? = null
        var projectionHolder: MediaProjection? = null
        var onReady: (() -> Unit)? = null
    }
}
