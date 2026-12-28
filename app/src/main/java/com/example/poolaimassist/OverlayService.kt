
package com.example.poolaimassist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "pool_aim_assist_channel"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "OverlayService"
    }

    private var mediaProjection: MediaProjection? = null
    private var captureEngine: CaptureEngine? = null
    private var overlayView: OverlayView? = null
    private var controlPanel: ControlPanelView? = null
    private var calibrationOverlay: CalibrationOverlay? = null
    private var windowManager: WindowManager? = null

    private val detector = BallDetector()
    private var calibrating = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        try {
            if (!Settings.canDrawOverlays(this)) {
                Log.e(TAG, "Overlay permission is missing")
                stopSelf()
                return START_NOT_STICKY
            }

            startForegroundSafely()

            val resultCode =
                intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1

            val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(
                    EXTRA_RESULT_DATA,
                    Intent::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            }

            if (resultCode == -1 || resultData == null) {
                Log.e(TAG, "MediaProjection permission data is missing")
                stopSelf()
                return START_NOT_STICKY
            }

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                    as MediaProjectionManager

            mediaProjection = projectionManager.getMediaProjection(
                resultCode,
                resultData
            )

            val projection = mediaProjection
                ?: throw IllegalStateException("MediaProjection is null")

            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.d(TAG, "MediaProjection stopped")
                        stopSelf()
                    }
                },
                Handler(Looper.getMainLooper())
            )

            addOverlayWindow()
            addControlPanel()

            if (!CalibrationStore.hasCalibration(this)) {
                startCalibration()
            }

            captureEngine = CaptureEngine(this, projection) { bitmap ->
                processFrame(bitmap)
            }

            captureEngine?.start()

            Log.d(TAG, "Overlay service started successfully")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to start overlay service", e)
            stopSelf()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    private fun startForegroundSafely() {
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun processFrame(bitmap: Bitmap) {
        try {
            if (calibrating) return

            val balls = detector.detectBalls(bitmap)

            val cue = balls.firstOrNull { it.isCueBall }
            val objectBalls = balls.filterNot { it.isCueBall }

            val pockets = CalibrationStore.loadPockets(this)

            val guides = if (cue != null && pockets.isNotEmpty()) {
                TrajectoryCalculator.computeShotGuides(
                    cue,
                    objectBalls,
                    pockets
                )
            } else {
                emptyList()
            }

            Handler(Looper.getMainLooper()).post {
                overlayView?.setPockets(pockets)
                overlayView?.update(cue, guides)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Frame processing error", e)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private fun getOverlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun addOverlayWindow() {
        windowManager =
            getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val view = OverlayView(this)
        overlayView = view

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            getOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        params.gravity = Gravity.TOP or Gravity.START

        windowManager?.addView(view, params)

        Log.d(TAG, "Overlay window added")
    }

    private fun addControlPanel() {
        val wm = windowManager ?: return

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            getOverlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )

        params.gravity = Gravity.TOP or Gravity.START
        params.x = 24
        params.y = 120

        val panel = ControlPanelView(
            this,
            wm,
            params,
            onCalibrate = {
                startCalibration()
            },
            onStop = {
                stopSelf()
            }
        )

        controlPanel = panel
        wm.addView(panel, params)

        Log.d(TAG, "Control panel added")
    }

    private fun startCalibration() {
        if (calibrating) return

        val wm = windowManager ?: return

        try {
            calibrating = true

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                getOverlayType(),
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )

            params.gravity = Gravity.TOP or Gravity.START

            val calib = CalibrationOverlay(this) { pockets ->
                CalibrationStore.savePockets(this, pockets)
                stopCalibration()
            }

            calibrationOverlay = calib
            wm.addView(calib, params)

            Log.d(TAG, "Calibration started")

        } catch (e: Exception) {
            calibrating = false
            Log.e(TAG, "Calibration failed", e)
        }
    }

    private fun stopCalibration() {
        calibrating = false

        calibrationOverlay?.let {
            runCatching {
                windowManager?.removeView(it)
            }
        }

        calibrationOverlay = null

        overlayView?.setPockets(
            CalibrationStore.loadPockets(this)
        )

        Log.d(TAG, "Calibration completed")
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pool Aim Assist",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager =
                getSystemService(NotificationManager::class.java)

            manager.createNotificationChannel(channel)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Pool Aim Assist is running")
            .setContentText("Showing shot guides over the table")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        try {
            captureEngine?.stop()
            captureEngine = null

            calibrationOverlay?.let {
                runCatching {
                    windowManager?.removeView(it)
                }
            }

            controlPanel?.let {
                runCatching {
                    windowManager?.removeView(it)
                }
            }

            overlayView?.let {
                runCatching {
                    windowManager?.removeView(it)
                }
            }

            mediaProjection?.stop()
            mediaProjection = null

        } catch (e: Exception) {
            Log.e(TAG, "Error while stopping service", e)
        }

        super.onDestroy()
    }
}
