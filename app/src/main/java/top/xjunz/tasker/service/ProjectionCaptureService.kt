/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.Display
import android.view.WindowManager
import androidx.core.content.ContextCompat
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.ensureNotificationChannel
import top.xjunz.tasker.ktx.notificationBuilder

/**
 * A foreground service (FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) that
 * keeps a MediaProjection virtual display running and caches the latest
 * frame. Image finding rules read the latest frame through
 * [getLatestFrame] instead of re-capturing every time.
 *
 * @author xjunz 2024/02/01
 */
class ProjectionCaptureService : Service() {

    companion object {
        private const val TAG = "ProjectionCaptureService"

        private const val CHANNEL_ID = "projection_capture"

        const val ACTION_START = "start"

        const val ACTION_STOP = "stop"

        const val EXTRA_RESULT_DATA = "result_data"

        private var instance: ProjectionCaptureService? = null

        /**
         * Binds the projection token and starts the capture pipeline.
         */
        fun startCapture(context: Context, data: Intent) {
            val intent = Intent(context, ProjectionCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopCapture(context: Context) {
            val intent = Intent(context, ProjectionCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        /**
         * Latest captured frame, or null if not yet available. Returns a
         * copy so the caller owns a snapshot that is never recycled by the
         * service's frame thread.
         */
        fun getLatestFrame(): Bitmap? {
            val svc = instance ?: return null
            synchronized(svc.frameLock) {
                return svc.latestFrame?.copy(Bitmap.Config.ARGB_8888, false)
            }
        }

        fun isCapturing(): Boolean {
            return instance != null
        }
    }

    private val frameLock = Any()

    private var mediaProjection: MediaProjection? = null

    private var imageReader: ImageReader? = null

    private var virtualDisplay: VirtualDisplay? = null

    private var frameThread: HandlerThread? = null

    private var frameHandler: Handler? = null

    private var latestFrame: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel(CHANNEL_ID, getString(R.string.screenshot_service_channel))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                release()
                stopSelf()
            }

            else -> {
                val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data == null) {
                    TraceFileLog.log("$TAG: no result data")
                    stopSelf()
                } else {
                    startForegroundWithNotification()
                    setupProjection(data)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                1, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupProjection(data: Intent) {
        if (mediaProjection != null) return
        try {
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // The PROJECT_MEDIA appop is already allowed (granted via
            // Shizuku), so a fake result code is accepted here.
            mediaProjection = pm.getMediaProjection(-1, data)
            if (mediaProjection == null) {
                TraceFileLog.log("$TAG: getMediaProjection null")
                stopSelf()
                return
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = android.util.DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val dpi = metrics.densityDpi
            imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            frameThread = HandlerThread("ProjectionFrame").also { it.start() }
            frameHandler = Handler(frameThread!!.looper)
            imageReader!!.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val planes = image.planes
                    val buffer = planes[0].buffer
                    val pixelStride = planes[0].pixelStride
                    val rowStride = planes[0].rowStride
                    // ImageReader RGBA_8888 planes are packed R,G,B,A per
                    // pixel; build an ARGB_8888 bitmap explicitly so the
                    // channel order is guaranteed instead of relying on
                    // copyPixelsFromBuffer's platform byte order (which
                    // produced shifted channels / swapped colors).
                    val px = IntArray(w * h)
                    for (y in 0 until h) {
                        var idx = y * w
                        val rowBase = y * rowStride
                        for (x in 0 until w) {
                            val p = rowBase + x * pixelStride
                            val r = buffer.get(p).toInt() and 0xFF
                            val g = buffer.get(p + 1).toInt() and 0xFF
                            val b = buffer.get(p + 2).toInt() and 0xFF
                            val a = buffer.get(p + 3).toInt() and 0xFF
                            px[idx++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                    image.close()
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bmp.setPixels(px, 0, w, 0, 0, w, h)
                    synchronized(frameLock) {
                        latestFrame?.recycle()
                        latestFrame = bmp
                    }
                } catch (t: Throwable) {
                    TraceFileLog.log("$TAG: frame decode failed - ${t.message}")
                }
            }, frameHandler)
            virtualDisplay = mediaProjection!!.createVirtualDisplay(
                "TaskerProjection",
                w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface, null, null
            )
            TraceFileLog.log("$TAG: projection ready ${w}x${h} dpi=$dpi")
        } catch (t: Throwable) {
            TraceFileLog.log("$TAG: setup failed - ${t.message}")
            release()
            stopSelf()
        }
    }

    private fun release() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        frameThread?.quitSafely()
        frameThread = null
        frameHandler = null
        latestFrame?.recycle()
        latestFrame = null
        instance = null
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, top.xjunz.tasker.ui.main.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return notificationBuilder(CHANNEL_ID)
            .setContentTitle(getString(R.string.capturing_screenshot))
            .setSmallIcon(R.drawable.baseline_info_24)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        // Kept for source compatibility; see ensureNotificationChannel().
        ensureNotificationChannel(CHANNEL_ID, getString(R.string.screenshot_service_channel))
    }
}