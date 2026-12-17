package com.phoneagent.companion

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.HapticFeedbackConstants
import android.view.animation.OvershootInterpolator
import android.view.animation.DecelerateInterpolator
import android.animation.ValueAnimator
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ScreenCaptureService : Service() {

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private var fileName = "screenshot"

    private val captureRequested = AtomicBoolean(false)
    private val captureInProgress = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureTimeoutRunnable: Runnable? = null

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var bubbleAdded = false
    private var trashView: View? = null
    private var trashAdded = false
    private var hoveringRemoveTarget = false
    private var resultPopupView: View? = null
    private var resultPopupAdded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CAPTURE -> {
                requestBubbleCapture()
                return START_NOT_STICKY
            }
            ACTION_SHOW_BUBBLE -> {
                if (projection != null) showBubble() else stopSelf()
                return START_NOT_STICKY
            }
        }

        fileName = intent.getStringExtra("fileName") ?: "screenshot"
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Screen sharing is active — tap the floating P bubble to capture"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val resultCode = intent.getIntExtra("resultCode", 0)
        val permissionData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra("data")
        }

        if (permissionData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, permissionData)

            val metrics = resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi
            Log.i(TAG, "Creating capture reader: ${width}x${height}")

            val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            reader = imageReader

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped")
                    releaseResources()
                    stopSelf()
                }
            }, mainHandler)

            val thread = HandlerThread("PhoneAgentImageThread")
            thread.start()
            imageThread = thread
            imageHandler = Handler(thread.looper)

            imageReader.setOnImageAvailableListener({ source ->
                val image = try {
                    source.acquireLatestImage()
                } catch (error: Exception) {
                    Log.e(TAG, "Failed to acquire image", error)
                    null
                } ?: return@setOnImageAvailableListener

                if (!captureRequested.compareAndSet(true, false)) {
                    image.close()
                    return@setOnImageAvailableListener
                }

                cancelCaptureTimeout()
                Log.i(TAG, "Fresh frame acquired: ${image.width}x${image.height}")
                saveScreenshot(image)
            }, imageHandler)

            display = projection?.createVirtualDisplay(
                "PhoneAgentCapture", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface, null, null
            ) ?: throw IllegalStateException("VirtualDisplay creation failed")

            if (android.provider.Settings.canDrawOverlays(this)) {
                showBubble()
            } else {
                Log.e(TAG, "Overlay permission missing; stopping capture service")
                stopSelf()
                return START_NOT_STICKY
            }

            Log.i(TAG, "Screen capture initialized successfully")
        } catch (error: Exception) {
            Log.e(TAG, "Capture setup failed", error)
            projection?.stop()
            releaseResources()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun requestBubbleCapture() {
        // Read the latest name saved from the Capture screen before every capture.
        fileName = getSharedPreferences("phoneagent", MODE_PRIVATE)
            .getString("screenshot_name", fileName) ?: fileName
        fileName = sanitizeFileName(fileName)
        if (projection == null || reader == null) {
            updateNotification("Capture unavailable — restart screen sharing")
            return
        }
        if (!captureInProgress.compareAndSet(false, true)) {
            updateNotification("A capture is already in progress")
            return
        }

        // Hide the overlay first. Only request a frame after the hide has had time to render.
        hideBubble()
        updateNotification("Preparing a clean screenshot…")

        mainHandler.postDelayed({
            if (projection == null || reader == null) {
                captureInProgress.set(false)
                showBubble()
                return@postDelayed
            }

            captureRequested.set(true)
            val timeout = Runnable {
                if (captureRequested.compareAndSet(true, false)) {
                    captureInProgress.set(false)
                    Log.w(TAG, "Capture timed out: no image frame received")
                    updateNotification("Capture timed out — tap the bubble to retry")
                    restoreBubbleAfterCapture()
                }
            }
            captureTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, 10000)
        }, HIDE_BEFORE_CAPTURE_MS)
    }

    private fun showBubble() {
        if (bubbleAdded || !android.provider.Settings.canDrawOverlays(this)) return
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val size = (54 * density).toInt()
            val bubble = TextView(this).apply {
                text = "P"
                textSize = 21f
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.CENTER
                elevation = 12 * density
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xFF397FEA.toInt())
                    setStroke((2 * density).toInt(), 0xFFFFFFFF.toInt())
                }
                contentDescription = "PhoneAgent capture bubble. Tap to capture; drag to move or drag to the bottom remove target to hide."
            }
            val params = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (16 * density).toInt()
                y = (190 * density).toInt()
            }

            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            bubble.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        bubble.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        bubble.animate().cancel()
                        bubble.animate().scaleX(0.91f).scaleY(0.91f)
                            .setDuration(110).setInterpolator(DecelerateInterpolator()).start()
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                            moved = true
                            bubble.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            showTrashTarget()
                            bubble.animate().scaleX(1.08f).scaleY(1.08f)
                                .setDuration(130).setInterpolator(OvershootInterpolator(1.2f)).start()
                        }
                        if (moved) {
                            params.x = (startX - dx).coerceAtLeast(0)
                            params.y = (startY + dy).coerceAtLeast(dp(8))
                            try { windowManager?.updateViewLayout(bubble, params) }
                            catch (error: Exception) { Log.w(TAG, "Bubble move failed", error) }

                            val screenWidth = resources.displayMetrics.widthPixels
                            val screenHeight = resources.displayMetrics.heightPixels
                            val overRemove = event.rawY >= screenHeight - dp(150) &&
                                abs(event.rawX - screenWidth / 2f) <= dp(112)
                            updateRemoveTargetHover(overRemove)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val screenWidth = resources.displayMetrics.widthPixels
                        val screenHeight = resources.displayMetrics.heightPixels
                        val droppedOnRemove = moved &&
                            event.rawY >= screenHeight - dp(150) &&
                            abs(event.rawX - screenWidth / 2f) <= dp(112)
                        hideTrashTarget()
                        if (droppedOnRemove) {
                            bubble.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                            removeBubble()
                            updateNotification("Floating bubble hidden — reopen PhoneAgent and choose Show floating bubble to restore it")
                        } else if (moved) {
                            snapBubbleToNearestEdge(bubble, params)
                        } else if (event.action == MotionEvent.ACTION_UP) {
                            bubble.animate().scaleX(1f).scaleY(1f)
                                .setDuration(160).setInterpolator(OvershootInterpolator(1.25f)).start()
                            requestBubbleCapture()
                        }
                        true
                    }
                    else -> true
                }
            }
            bubble.alpha = 0f
            bubble.scaleX = 0.72f
            bubble.scaleY = 0.72f
            windowManager?.addView(bubble, params)
            bubble.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(230).setInterpolator(OvershootInterpolator(1.25f)).start()
            bubbleView = bubble
            bubbleParams = params
            bubbleAdded = true
        } catch (error: Exception) {
            Log.e(TAG, "Could not display floating capture bubble", error)
        }
    }

    private fun showTrashTarget() {
        if (trashAdded) return
        try {
            val density = resources.displayMetrics.density
            val target = TextView(this).apply {
                text = "×\nRelease to remove"
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(android.graphics.Color.WHITE)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xCCB8323A.toInt())
                    setStroke((2 * density).toInt(), 0xFFFFFFFF.toInt())
                }
                elevation = 18 * density
                alpha = 0f
                scaleX = 0.62f
                scaleY = 0.62f
            }
            val params = WindowManager.LayoutParams(
                (104 * density).toInt(), (104 * density).toInt(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(22)
            }
            windowManager?.addView(target, params)
            trashView = target
            trashAdded = true
            target.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(240).setInterpolator(OvershootInterpolator(1.25f)).start()
        } catch (error: Exception) {
            Log.w(TAG, "Could not show bubble remove target", error)
        }
    }

    private fun updateRemoveTargetHover(hovering: Boolean) {
        if (hovering == hoveringRemoveTarget) return
        hoveringRemoveTarget = hovering
        val target = trashView ?: return
        if (hovering) {
            target.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            target.animate().cancel()
            target.animate().scaleX(1.18f).scaleY(1.18f)
                .setDuration(150).setInterpolator(OvershootInterpolator(1.35f)).start()
            (target.background as? GradientDrawable)?.setColor(0xFFE0444E.toInt())
        } else {
            target.animate().cancel()
            target.animate().scaleX(1f).scaleY(1f)
                .setDuration(140).setInterpolator(DecelerateInterpolator()).start()
            (target.background as? GradientDrawable)?.setColor(0xCCB8323A.toInt())
        }
    }

    private fun hideTrashTarget() {
        val view = trashView ?: return
        trashAdded = false
        hoveringRemoveTarget = false
        view.animate().cancel()
        view.animate().alpha(0f).scaleX(0.72f).scaleY(0.72f)
            .setDuration(150)
            .withEndAction {
                try {
                    windowManager?.removeView(view)
                } catch (error: Exception) {
                    Log.w(TAG, "Remove target cleanup failed", error)
                }
                if (trashView === view) trashView = null
            }.start()
    }

    private fun snapBubbleToNearestEdge(view: View, params: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val size = view.width.takeIf { it > 0 } ?: dp(54)
        val currentLeft = screenWidth - params.x - size
        val targetX = if (currentLeft + size / 2 < screenWidth / 2) {
            (screenWidth - size - dp(12)).coerceAtLeast(0)
        } else {
            dp(12)
        }
        val targetY = params.y.coerceIn(dp(12), (screenHeight - size - dp(90)).coerceAtLeast(dp(12)))
        val startX = params.x
        val startY = params.y
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 230
            interpolator = OvershootInterpolator(0.85f)
            addUpdateListener { animation ->
                val fraction = animation.animatedValue as Float
                params.x = (startX + (targetX - startX) * fraction).toInt()
                params.y = (startY + (targetY - startY) * fraction).toInt()
                try { windowManager?.updateViewLayout(view, params) }
                catch (error: Exception) { Log.w(TAG, "Bubble snap failed", error) }
            }
            start()
        }
        view.animate().cancel()
        view.animate().scaleX(1f).scaleY(1f)
            .setDuration(210).setInterpolator(OvershootInterpolator(1.15f)).start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun sanitizeFileName(value: String): String {
        val cleaned = value.trim().replace(Regex("[^A-Za-z0-9_-]+"), "-")
            .trim('-', '_').take(64)
        return cleaned.ifBlank { "screenshot" }
    }

    private fun hideBubble() {
        val view = bubbleView ?: return
        if (!bubbleAdded) return
        try {
            view.animate().cancel()
            view.animate().alpha(0f).scaleX(0.58f).scaleY(0.58f)
                .translationY(dp(10).toFloat())
                .setDuration(210).setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (bubbleView === view) {
                        view.visibility = View.INVISIBLE
                        view.alpha = 1f
                        view.scaleX = 1f
                        view.scaleY = 1f
                        view.translationY = 0f
                    }
                }.start()
        } catch (error: Exception) {
            Log.w(TAG, "Could not hide capture bubble", error)
            view.visibility = View.INVISIBLE
            view.translationY = 0f
        }
    }

    private fun restoreBubbleAfterCapture() {
        captureInProgress.set(false)
        if (projection != null) {
            bubbleView?.let { view ->
                view.animate().cancel()
                view.visibility = View.VISIBLE
                view.alpha = 0f
                view.scaleX = 0.58f
                view.scaleY = 0.58f
                view.translationY = dp(10).toFloat()
                view.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setDuration(300)
                    .setInterpolator(OvershootInterpolator(1.25f))
                    .start()
            }
            updateNotification("Screenshot saved — tap the floating P bubble to capture again")
        }
    }

    private fun saveScreenshot(image: Image) {
        var bitmap: Bitmap? = null
        var cropped: Bitmap? = null
        var savedFile: File? = null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0) throw IllegalStateException("Invalid pixel stride")

            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride
            bitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            cropped = Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)

            val baseDirectory = getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: filesDir
            val directory = File(baseDirectory, "PhoneAgent")
            if (!directory.exists() && !directory.mkdirs()) {
                throw IllegalStateException("Could not create screenshot directory")
            }

            var file = File(directory, "$fileName.png")
            var number = 2
            while (file.exists()) {
                file = File(directory, "$fileName-$number.png")
                number++
            }

            FileOutputStream(file).use { output ->
                if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw IllegalStateException("PNG compression failed")
                }
                output.flush()
            }

            getSharedPreferences("phoneagent", MODE_PRIVATE).edit()
                .putString("latest_screenshot_path", file.absolutePath)
                .putString("latest_screenshot_name", file.name)
                .apply()

            savedFile = file
            Log.i(TAG, "Screenshot saved: ${file.absolutePath} (${file.length()} bytes)")
            updateNotification("Screenshot saved: ${file.name}")
        } catch (error: Exception) {
            Log.e(TAG, "Screenshot saving failed", error)
            updateNotification("Screenshot failed — tap the bubble to retry")
        } finally {
            image.close()
            if (cropped !== bitmap && cropped?.isRecycled == false) cropped?.recycle()
            if (bitmap?.isRecycled == false) bitmap?.recycle()
            mainHandler.postDelayed({
                restoreBubbleAfterCapture()
                savedFile?.let { showCaptureResultPopup(it) }
            }, BUBBLE_RESTORE_DELAY_MS)
        }
    }

    private fun showCaptureResultPopup(file: File) {
        if (!file.exists() || resultPopupAdded || !android.provider.Settings.canDrawOverlays(this)) return
        try {
            val density = resources.displayMetrics.density
            val panel = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(16))
                background = GradientDrawable().apply {
                    setColor(0xFF152238.toInt())
                    cornerRadius = 22f * density
                    setStroke(dp(1), 0xFF397FEA.toInt())
                }
                elevation = 24f * density
            }
            panel.addView(TextView(this).apply {
                text = "Screenshot captured"
                textSize = 18f
                setTextColor(android.graphics.Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            panel.addView(TextView(this).apply {
                text = file.name
                textSize = 12f
                setTextColor(0xFFA5B3C7.toInt())
                setPadding(0, dp(5), 0, dp(14))
            })
            fun addAction(title: String, action: String, filled: Boolean) {
                val button = android.widget.Button(this).apply {
                    text = title
                    isAllCaps = false
                    setTextColor(if (filled) android.graphics.Color.WHITE else 0xFFF3F6FC.toInt())
                    if (filled) setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF397FEA.toInt()))
                    else setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF263750.toInt()))
                    setOnClickListener {
                        removeResultPopup()
                        if (action != ACTION_DISMISS) {
                            val intent = Intent(this@ScreenCaptureService, MainActivity::class.java).apply {
                                this.action = action
                                putExtra(EXTRA_SCREENSHOT_PATH, file.absolutePath)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            }
                            try { startActivity(intent) } catch (error: Exception) {
                                Log.e(TAG, "Could not open PhoneAgent from capture popup", error)
                                updateNotification("Screenshot saved — open PhoneAgent to use it")
                            }
                        }
                    }
                }
                panel.addView(button, android.widget.LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(6) })
            }
            addAction("Send to Chat", ACTION_ATTACH_SCREENSHOT, true)
            addAction("Review First", ACTION_REVIEW_SCREENSHOT, false)
            addAction("Cancel", ACTION_DISMISS, false)
            val params = WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels - dp(36)).coerceAtLeast(dp(260)),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER }
            windowManager?.addView(panel, params)
            resultPopupView = panel
            resultPopupAdded = true
            panel.alpha = 0f
            panel.scaleX = 0.94f
            panel.scaleY = 0.94f
            panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start()
        } catch (error: Exception) {
            Log.e(TAG, "Could not show capture result popup", error)
        }
    }

    private fun removeResultPopup() {
        val view = resultPopupView ?: return
        resultPopupView = null
        resultPopupAdded = false
        try { windowManager?.removeView(view) } catch (error: Exception) { Log.w(TAG, "Popup cleanup failed", error) }
    }

    private fun cancelCaptureTimeout() {
        captureTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        captureTimeoutRunnable = null
    }

    private fun buildNotification(message: String): Notification {
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 1003, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("PhoneAgent")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "PhoneAgent Screen Sharing", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun removeBubble() {
        hideTrashTarget()
        val view = bubbleView ?: return
        bubbleAdded = false
        bubbleView = null
        bubbleParams = null
        view.animate().cancel()
        view.animate().alpha(0f).scaleX(0.12f).scaleY(0.12f)
            .translationY(dp(26).toFloat())
            .setDuration(240).setInterpolator(DecelerateInterpolator())
            .withEndAction {
                try {
                    windowManager?.removeView(view)
                } catch (error: Exception) {
                    Log.w(TAG, "Bubble removal failed", error)
                }
            }.start()
    }

    private fun releaseResources() {
        captureRequested.set(false)
        captureInProgress.set(false)
        cancelCaptureTimeout()
        removeResultPopup()
        removeBubble()
        display?.release()
        display = null
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        imageThread?.quitSafely()
        imageThread = null
        imageHandler = null
        projection = null
    }

    override fun onDestroy() {
        projection?.stop()
        releaseResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhoneAgent"
        private const val CHANNEL_ID = "phone_agent_capture"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_CAPTURE = "com.phoneagent.companion.CAPTURE"
        private const val ACTION_STOP = "com.phoneagent.companion.STOP"
        private const val ACTION_SHOW_BUBBLE = "com.phoneagent.companion.SHOW_BUBBLE"
        private const val ACTION_ATTACH_SCREENSHOT = "com.phoneagent.companion.ATTACH_SCREENSHOT"
        private const val ACTION_REVIEW_SCREENSHOT = "com.phoneagent.companion.REVIEW_SCREENSHOT"
        private const val ACTION_DISMISS = "com.phoneagent.companion.DISMISS_CAPTURE_POPUP"
        private const val EXTRA_SCREENSHOT_PATH = "com.phoneagent.companion.extra.SCREENSHOT_PATH"
        private const val HIDE_BEFORE_CAPTURE_MS = 650L
        private const val BUBBLE_RESTORE_DELAY_MS = 350L
    }
}
