package com.s2vision

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import kotlin.math.*

class MainActivity : Activity() {
    companion object { const val REQ = 1001 }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val btn = Button(this).apply {
            text = "START (grant screen capture)"
            setOnClickListener {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ)
            }
        }
        setContentView(btn)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ && resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, OverlayService::class.java).apply {
                putExtra("rc", resultCode)
                putExtra("data", data)
            }
            startForegroundService(intent)
        }
    }
}

class S2Accessibility : AccessibilityService() {
    companion object {
        @Volatile var instance: S2Accessibility? = null
    }
    override fun onServiceConnected() { instance = this }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        dispatchGesture(gesture, null, null)
    }
}

class OverlayService : Service() {
    companion object {
        private const val TAG = "S2Vision"
        private const val CHANNEL_ID = "s2v"
        private const val NOTIF_ID = 1
    }

    private val PROCESS_W = 320
    private val PROCESS_H = 180
    private val MIN_CLUSTER = 25
    private val AIM_ENABLED = true
    private val AIM_HEAD = true
    private val AIM_INTERVAL_MS = 80L
    private val AIM_SWIPE_MS = 60L
    private val AIM_SENSITIVITY = 0.35f
    private val AIM_FOV = 0.4f
    private val HEAD_RATIO = 0.20f

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var screenW = 0
    private var screenH = 0
    private var densityDpi = 0
    private val handler = Handler(Looper.getMainLooper())
    private var lastAim = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val rc = intent?.getIntExtra("rc", -1) ?: -1
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (rc != -1 && data != null) {
            startFgs()
            initProjection(rc, data)
        }
        return START_STICKY
    }

    private fun startFgs() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "S2Vision", NotificationManager.IMPORTANCE_LOW)
            )
            val n = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("S2Vision").setContentText("running")
                .setSmallIcon(android.R.drawable.ic_menu_view).build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else startForeground(NOTIF_ID, n)
        }
    }

    private fun initProjection(rc: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(rc, data)

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                virtualDisplay?.release()
                imageReader?.close()
                stopSelf()
            }
        }, handler)

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        densityDpi = dm.densityDpi

        imageReader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try { handleFrame(img) } catch (e: Exception) { Log.e(TAG, "err", e) }
            img.close()
        }, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "S2Vision", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, handler
        )
    }

    private fun handleFrame(image: Image) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAim < AIM_INTERVAL_MS) return

        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val rowPadding = rowStride - pixelStride * image.width

        val raw = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height, Bitmap.Config.ARGB_8888
        )
        raw.copyPixelsFromBuffer(buf)
        val bmp = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
        if (raw != bmp) raw.recycle()

        val small = Bitmap.createScaledBitmap(bmp, PROCESS_W, PROCESS_H, false)
        bmp.recycle()
        val pixels = IntArray(PROCESS_W * PROCESS_H)
        small.getPixels(pixels, 0, PROCESS_W, 0, 0, PROCESS_W, PROCESS_H)
        small.recycle()

        val boxes = findRedBoxes(pixels, PROCESS_W, PROCESS_H)
        if (!AIM_ENABLED || boxes.isEmpty()) return

        val cx = PROCESS_W / 2f
        val cy = PROCESS_H / 2f
        val fovR = PROCESS_W * AIM_FOV / 2f

        val target = boxes
            .filter { b -> hypot((b.cx - cx).toDouble(), (b.cy - cy).toDouble()) <= fovR }
            .minByOrNull { b -> (b.cx - cx) * (b.cx - cx) + (b.cy - cy) * (b.cy - cy) }
            ?: return

        val tx = target.cx
        val ty = if (AIM_HEAD) target.t + (target.b - target.t) * HEAD_RATIO else target.cy

        val sx = tx / PROCESS_W * screenW
        val sy = ty / PROCESS_H * screenH
        val scx = screenW / 2f
        val scy = screenH / 2f

        val dx = sx - scx
        val dy = sy - scy
        val angle = atan2(dy.toDouble(), dx.toDouble())
        val swipeDist = hypot(dx.toDouble(), dy.toDouble()).toFloat() * AIM_SENSITIVITY
        val endX = scx + (cos(angle) * swipeDist).toFloat()
        val endY = scy + (sin(angle) * swipeDist).toFloat()

        S2Accessibility.instance?.swipe(scx, scy, endX, endY, AIM_SWIPE_MS)
        lastAim = now
    }

    private data class Box(val l: Int, val t: Int, val r: Int, val b: Int) {
        val cx: Float get() = (l + r) / 2f
        val cy: Float get() = (t + b) / 2f
    }

    private fun isRed(px: Int): Boolean {
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        return r > 150 && r > g * 1.5 && r > b * 1.5
    }

    private fun findRedBoxes(pixels: IntArray, w: Int, h: Int): List<Box> {
        val visited = BooleanArray(w * h)
        val boxes = mutableListOf<Box>()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if (visited[idx] || !isRed(pixels[idx])) continue
                var minX = x; var minY = y; var maxX = x; var maxY = y
                var count = 0
                val stack = ArrayDeque<Int>()
                stack.addLast(idx)
                while (stack.isNotEmpty()) {
                    val i = stack.removeLast()
                    if (visited[i] || !isRed(pixels[i])) continue
                    visited[i] = true
                    val px = i % w; val py = i / w
                    if (px < minX) minX = px; if (px > maxX) maxX = px
                    if (py < minY) minY = py; if (py > maxY) maxY = py
                    count++
                    if (px > 0 && !visited[i - 1]) stack.addLast(i - 1)
                    if (px < w - 1 && !visited[i + 1]) stack.addLast(i + 1)
                    if (py > 0 && !visited[i - w]) stack.addLast(i - w)
                    if (py < h - 1 && !visited[i + w]) stack.addLast(i + w)
                }
                if (count >= MIN_CLUSTER) boxes.add(Box(minX, minY, maxX, maxY))
            }
        }
        return boxes
    }

    override fun onDestroy() {
        virtualDisplay?.release(); imageReader?.close(); projection?.stop()
        super.onDestroy()
    }
}
