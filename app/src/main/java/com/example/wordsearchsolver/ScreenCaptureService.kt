package com.example.wordsearchsolver

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        private const val CHANNEL_ID = "word_search_solver_channel"
        private const val NOTIF_ID = 1001

        @Volatile
        var instance: ScreenCaptureService? = null
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var latestImage: Image? = null

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isSolving = AtomicBoolean(false)

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensity = DisplayMetrics.DENSITY_DEFAULT

    fun hasProjection(): Boolean = mediaProjection != null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.maximumWindowMetrics.bounds
            screenWidth = b.width()
            screenHeight = b.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
        }
        screenDensity = resources.displayMetrics.densityDpi
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Android 14: the mediaProjection foreground type must be declared before
        // MediaProjection is obtained.
        startForegroundCompat("Ready to solve Word Search")

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            if (mediaProjection == null) setupMediaProjection(resultCode, data)
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, data) ?: return

        // Required on Android 14 before createVirtualDisplay.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                cleanupProjection()
                stopSelf()
            }
        }, mainHandler)
        mediaProjection = projection

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        // Keep the newest frame so a static screen can still be read later.
        reader.setOnImageAvailableListener({ r ->
            val img = try {
                r.acquireLatestImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            latestImage?.close()
            latestImage = img
        }, mainHandler)
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "WordSearchCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
        toast("Screen capture ready")
    }

    // ---------------------------------------------------------------- solving

    fun solve() {
        val service = SolverAccessibilityService.instance
        if (service == null) {
            toast("Enable the Accessibility Service first")
            return
        }
        if (mediaProjection == null) {
            toast("Start Screen Capture first")
            return
        }
        if (!isSolving.compareAndSet(false, true)) return

        updateNotification("Capturing screen...")
        FloatingBubbleService.instance?.setBubbleVisible(false)

        // Give the system time to redraw the screen without the bubble.
        mainHandler.postDelayed({
            val frame = captureFrame()
            if (frame == null) {
                finish("No screen frame yet, try again")
            } else {
                processFrame(service, frame)
            }
        }, 350L)
    }

    private fun finish(message: String) {
        isSolving.set(false)
        FloatingBubbleService.instance?.setBubbleVisible(true)
        updateNotification(message)
        toast(message)
    }

    private fun captureFrame(): Bitmap? {
        return try {
            val image = latestImage ?: return null
            val plane = image.planes[0]
            val buffer = plane.buffer
            buffer.rewind()
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * image.width

            val padded = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(buffer)
            val out = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            if (out !== padded) padded.recycle()
            out
        } catch (e: Exception) {
            null
        }
    }

    private fun region(prefix: String, frame: Bitmap): Rect {
        val l = (Config.get(this, "${prefix}_left") / 100f * frame.width).toInt()
        val t = (Config.get(this, "${prefix}_top") / 100f * frame.height).toInt()
        val w = (Config.get(this, "${prefix}_width") / 100f * frame.width).toInt()
        val h = (Config.get(this, "${prefix}_height") / 100f * frame.height).toInt()
        val left = l.coerceIn(0, frame.width - 2)
        val top = t.coerceIn(0, frame.height - 2)
        val right = (left + w).coerceIn(left + 1, frame.width)
        val bottom = (top + h).coerceIn(top + 1, frame.height)
        return Rect(left, top, right, bottom)
    }

    private fun processFrame(service: SolverAccessibilityService, frame: Bitmap) {
        updateNotification("Reading puzzle...")
        val rows = Config.get(this, "rows").toInt().coerceAtLeast(2)
        val cols = Config.get(this, "cols").toInt().coerceAtLeast(2)

        val wr = region("words", frame)
        val wordsBitmap = prepare(
            Bitmap.createBitmap(frame, wr.left, wr.top, wr.width(), wr.height()), 0
        )

        recognizer.process(InputImage.fromBitmap(wordsBitmap, 0))
            .addOnSuccessListener { visionText ->
                val words = visionText.text
                    .split(Regex("[^A-Za-z]+"))
                    .map { it.uppercase() }
                    .filter { it.length >= 2 }
                    .distinct()

                if (words.isEmpty()) {
                    frame.recycle()
                    finish("No words detected, check the words area")
                    return@addOnSuccessListener
                }

                readGridCells(frame, region("grid", frame), rows, cols) { grid, centers ->
                    executeSwipesSequentially(service, grid, centers, words, 0, 0)
                }
            }
            .addOnFailureListener {
                frame.recycle()
                finish("OCR failed on word list")
            }
    }

    private fun readGridCells(
        frame: Bitmap,
        area: Rect,
        rows: Int,
        cols: Int,
        onDone: (List<List<Char>>, Array<Array<Pair<Float, Float>>>) -> Unit
    ) {
        val cellW = area.width().toFloat() / cols
        val cellH = area.height().toFloat() / rows

        val grid = MutableList(rows) { MutableList(cols) { '?' } }
        val centers = Array(rows) { r ->
            Array(cols) { c ->
                (area.left + (c + 0.5f) * cellW) to (area.top + (r + 0.5f) * cellH)
            }
        }

        val total = rows * cols
        var processed = 0

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val padX = cellW * 0.12f
                val padY = cellH * 0.12f
                val x1 = (area.left + c * cellW + padX).toInt().coerceIn(0, frame.width - 2)
                val y1 = (area.top + r * cellH + padY).toInt().coerceIn(0, frame.height - 2)
                val w = (cellW - 2 * padX).toInt().coerceIn(2, frame.width - x1)
                val h = (cellH - 2 * padY).toInt().coerceIn(2, frame.height - y1)

                val cell = prepare(Bitmap.createBitmap(frame, x1, y1, w, h), 160)

                recognizer.process(InputImage.fromBitmap(cell, 0))
                    .addOnSuccessListener { res -> grid[r][c] = pickLetter(res.text) }
                    .addOnCompleteListener {
                        processed++
                        if (processed == total) {
                            frame.recycle()
                            onDone(grid, centers)
                        }
                    }
            }
        }
    }

    /** Maps common OCR confusions (0->O, 1->I ...) and returns '?' when nothing usable. */
    private fun pickLetter(text: String): Char {
        for (ch in text.uppercase()) {
            when (ch) {
                in 'A'..'Z' -> return ch
                '0' -> return 'O'
                '1', '|', '!' -> return 'I'
                '5' -> return 'S'
                '8' -> return 'B'
                '2' -> return 'Z'
                '6' -> return 'G'
            }
        }
        return '?'
    }

    /** Upscales small crops, inverts light-on-dark images and adds a white margin for OCR. */
    private fun prepare(src: Bitmap, minHeight: Int): Bitmap {
        val scale = if (minHeight > 0) (minHeight.toFloat() / src.height).coerceIn(1f, 4f) else 1f
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale == 1f) src else Bitmap.createScaledBitmap(src, w, h, true)

        var sum = 0L
        var n = 0
        val stepX = maxOf(1, w / 12)
        val stepY = maxOf(1, h / 12)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p = scaled.getPixel(x, y)
                sum += (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
                n++
                x += stepX
            }
            y += stepY
        }
        val dark = n > 0 && (sum / n) < 110

        val margin = maxOf(8, h / 8)
        val out = Bitmap.createBitmap(w + 2 * margin, h + 2 * margin, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val paint = Paint()
        if (dark) {
            paint.colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        canvas.drawBitmap(scaled, margin.toFloat(), margin.toFloat(), paint)
        return out
    }

    private fun executeSwipesSequentially(
        service: SolverAccessibilityService,
        grid: List<List<Char>>,
        centers: Array<Array<Pair<Float, Float>>>,
        words: List<String>,
        index: Int,
        found: Int
    ) {
        if (index >= words.size) {
            finish("Done: $found of ${words.size} words found")
            return
        }

        val word = words[index]
        val match = WordSearchSolver.findWord(grid, word)
        if (match == null) {
            executeSwipesSequentially(service, grid, centers, words, index + 1, found)
            return
        }

        val (sx, sy) = centers[match.start.row][match.start.col]
        val (ex, ey) = centers[match.end.row][match.end.col]
        updateNotification("Swiping: $word")
        service.swipeBetween(sx, sy, ex, ey, durationMs = 250L) {
            mainHandler.postDelayed({
                executeSwipesSequentially(service, grid, centers, words, index + 1, found + 1)
            }, 160L)
        }
    }

    // ---------------------------------------------------------------- plumbing

    private fun cleanupProjection() {
        imageReader?.setOnImageAvailableListener(null, null)
        latestImage?.close()
        latestImage = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Word Search Solver", NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Word Search Solver")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun toast(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        instance = null
        mediaProjection?.stop()
        cleanupProjection()
        recognizer.close()
        FloatingBubbleService.instance?.setBubbleVisible(true)
        super.onDestroy()
    }
}
