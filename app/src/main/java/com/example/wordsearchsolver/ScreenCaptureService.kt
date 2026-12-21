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
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ScreenCaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        private const val CHANNEL_ID = "word_search_solver_channel"
        private const val NOTIF_ID = 1001

        // Swipe timing (ms). Raise SWIPE_BASE_MS / SWIPE_GAP_MS if the game misses swipes.
        private const val SWIPE_BASE_MS = 60L
        private const val SWIPE_PER_CELL_MS = 20L
        private const val SWIPE_MAX_MS = 200L
        private const val SWIPE_GAP_MS = 40L

        // Auto play
        private const val TARGET_LEVEL = 2000
        private const val NEXT_STEP_MS = 1200L
        private const val MAX_MISSES = 45          // about a minute of unknown screens
        private const val MAX_ATTEMPTS = 4         // same level tried this often = stuck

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

    private var autoRunning = false
    private var misses = 0
    private var lastKey = ""
    private var attempts = 0
    private val nextStep = Runnable { if (autoRunning) solve() }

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
        warmUpRecognizer()
        toast("Screen capture ready")
    }

    // ---------------------------------------------------------------- solving

    /** Bubble tap: solve once, or start / stop auto play when it is enabled. */
    fun onBubbleTap() {
        if (autoRunning) {
            stopAuto("Auto play stopped")
            return
        }
        lastKey = ""
        attempts = 0
        misses = 0
        if (Config.get(this, "autoplay") >= 0.5f) {
            autoRunning = true
            FloatingBubbleService.instance?.setBubbleLabel("STOP")
        }
        solve()
    }

    private fun stopAuto(message: String) {
        autoRunning = false
        mainHandler.removeCallbacks(nextStep)
        FloatingBubbleService.instance?.setBubbleLabel("SOLVE")
        updateNotification(message)
        toast(message)
    }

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
        }, 120L)
    }

    private fun finish(message: String) {
        isSolving.set(false)
        FloatingBubbleService.instance?.setBubbleVisible(true)
        updateNotification(message)
        if (autoRunning) {
            mainHandler.removeCallbacks(nextStep)
            mainHandler.postDelayed(nextStep, NEXT_STEP_MS)
        } else {
            toast(message)
        }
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
            if (rowPadding == 0) {
                padded
            } else {
                val out = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
                padded.recycle()
                out
            }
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

    private class Prep(val bmp: Bitmap, val margin: Int)

    /** Loads the OCR model once, so the first real solve is not slow. */
    private fun warmUpRecognizer() {
        val tiny = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        tiny.eraseColor(Color.WHITE)
        recognizer.process(InputImage.fromBitmap(tiny, 0))
            .addOnCompleteListener { tiny.recycle() }
    }

    private class OcrElement(val text: String, val box: Rect)

    private fun processFrame(service: SolverAccessibilityService, frame: Bitmap) {
        if (!autoRunning && Config.get(this, "auto") < 0.5f) {
            processFrameManual(service, frame)
            return
        }
        updateNotification("Reading puzzle...")
        // One OCR call on the whole screen: grid, size and word list come from it.
        recognizer.process(InputImage.fromBitmap(frame, 0))
            .addOnSuccessListener { text -> solveAuto(service, frame, text) }
            .addOnFailureListener {
                frame.recycle()
                finish("OCR failed")
            }
    }

    private fun solveAuto(service: SolverAccessibilityService, frame: Bitmap, text: Text) {
        val elements = ArrayList<OcrElement>()
        for (block in text.textBlocks) for (line in block.lines) for (el in line.elements) {
            val box = el.boundingBox ?: continue
            elements.add(OcrElement(el.text, box))
        }

        var level: Int? = null
        for (block in text.textBlocks) for (line in block.lines) {
            val t = line.text.uppercase().trim()
            Regex("^LEVEL\\s*(\\d+)$").find(t)?.let { level = it.groupValues[1].toIntOrNull() }
            if (!autoRunning) continue
            val box = line.boundingBox ?: continue
            if (t.contains("PICTURE PUZZLE")) {
                // Help popup: its close button sits at the upper right of this line.
                val x = frame.width * 0.935f
                val y = box.top - frame.width * 0.035f
                frame.recycle()
                tapThenContinue(service, x, y, "Closing popup")
                return
            }
            if (t == "NEXT LEVEL" || t == "TAP TO CONTINUE") {
                val x = box.exactCenterX()
                val y = box.exactCenterY()
                frame.recycle()
                misses = 0
                tapThenContinue(service, x, y, "Next level")
                return
            }
        }
        val levelNow = level
        if (autoRunning && levelNow != null && levelNow >= TARGET_LEVEL) {
            frame.recycle()
            stopAuto("Reached level $levelNow")
            isSolving.set(false)
            FloatingBubbleService.instance?.setBubbleVisible(true)
            return
        }

        val singles = ArrayList<OcrChar>()
        for (e in elements) {
            if (e.text.length != 1) continue
            val ch = normalizeChar(e.text[0]) ?: continue
            singles.add(
                OcrChar(
                    ch, e.box.exactCenterX(), e.box.exactCenterY(),
                    e.box.width().toFloat(), e.box.height().toFloat()
                )
            )
        }

        val layout = GridDetector.detect(singles)
        if (layout == null) {
            frame.recycle()
            noteMiss("Could not detect the grid")
            return
        }
        val rows = layout.rows
        val cols = layout.cols

        val grid = MutableList(rows) { MutableList(cols) { '?' } }
        for (s in singles) {
            val (r, c) = layout.place(s.cx, s.cy) ?: continue
            if (grid[r][c] == '?') grid[r][c] = s.ch
        }
        // Letters the OCR glued together inside the grid: split them evenly.
        for (e in elements) {
            if (e.text.length < 2 || !layout.contains(e.box.exactCenterX(), e.box.exactCenterY())) continue
            val step = e.box.width().toFloat() / e.text.length
            for (i in e.text.indices) {
                val ch = normalizeChar(e.text[i]) ?: continue
                val (r, c) = layout.place(e.box.left + (i + 0.5f) * step, e.box.exactCenterY()) ?: continue
                if (grid[r][c] == '?') grid[r][c] = ch
            }
        }

        val words = pickWords(frame, elements, singles, layout)
        // Text above the grid holds the level title (used by picture levels).
        val title = elements.filter { it.box.exactCenterY() < layout.top }
            .joinToString(" ") { it.text }

        val area = Rect(
            layout.left.toInt().coerceIn(0, frame.width - 3),
            layout.top.toInt().coerceIn(0, frame.height - 3),
            layout.right.toInt().coerceIn(2, frame.width),
            layout.bottom.toInt().coerceIn(2, frame.height)
        )
        fillMissingCells(frame, area, grid, rows, cols) {
            frame.recycle()

            val key = level?.let { "L$it" } ?: grid.joinToString("") { it.joinToString("") }
            if (key == lastKey) attempts++ else {
                lastKey = key
                attempts = 1
            }
            if (autoRunning && attempts > MAX_ATTEMPTS) {
                stopAuto("Stuck on this level, please check it")
                isSolving.set(false)
                FloatingBubbleService.instance?.setBubbleVisible(true)
                return@fillMissingCells
            }

            val matches = HashMap<String, WordMatch>(WordSearchSolver.findWords(grid, words))
            var targets = words
            // Picture level (no word list), or the level is still open: use the dictionary.
            if (words.size < 3 || attempts >= 2) {
                for (word in PictureWords.candidates(title, attempts >= 2)) {
                    val hit = WordSearchSolver.findWord(grid, word, 0) ?: continue
                    matches[word] = hit
                    targets = targets + word
                }
            }
            targets = targets.distinct().sortedByDescending { it.length }
            if (targets.none { it in matches }) {
                noteMiss("No words found")
                return@fillMissingCells
            }
            misses = 0
            val centers = Array(rows) { r -> Array(cols) { c -> layout.center(r, c) } }
            executeSwipesSequentially(service, centers, targets, matches, 0, 0)
        }
    }

    private fun tapThenContinue(service: SolverAccessibilityService, x: Float, y: Float, message: String) {
        service.swipeBetween(x, y, x + 1f, y, durationMs = 60L) { finish(message) }
    }

    /** An unknown screen (animation, advert...). We never tap it, we just wait. */
    private fun noteMiss(message: String) {
        misses++
        if (autoRunning && misses > MAX_MISSES) {
            stopAuto("Auto play stopped: $message")
            isSolving.set(false)
            FloatingBubbleService.instance?.setBubbleVisible(true)
        } else {
            finish(message)
        }
    }

    /**
     * Word-list candidates: multi-letter words near the grid but outside it, written the
     * same way as the grid letters (dark on light or light on dark).
     */
    private fun pickWords(
        frame: Bitmap,
        elements: List<OcrElement>,
        singles: List<OcrChar>,
        layout: GridLayout
    ): List<String> {
        var dark = 0
        var light = 0
        for (s in singles.filter { layout.place(it.cx, it.cy) != null }.take(8)) {
            val box = Rect(
                (s.cx - s.w / 2f).toInt(), (s.cy - s.h / 2f).toInt(),
                (s.cx + s.w / 2f).toInt(), (s.cy + s.h / 2f).toInt()
            )
            when (inkIsDark(frame, box)) {
                true -> dark++
                false -> light++
                null -> {}
            }
        }
        val gridInk: Boolean? = if (dark + light == 0) null else dark >= light

        val maxLen = maxOf(layout.rows, layout.cols)
        val result = LinkedHashSet<String>()
        for (e in elements) {
            val letters = e.text.uppercase().filter { it in 'A'..'Z' }
            if (letters.length < 2 || letters.length > maxLen) continue
            if (letters.length < e.text.length - 1) continue
            val cx = e.box.exactCenterX()
            val cy = e.box.exactCenterY()
            if (layout.contains(cx, cy, 0.5f)) continue
            if (cx < layout.left - layout.pitchX || cx > layout.right + layout.pitchX) continue
            val dist = if (cy < layout.top) layout.top - cy else cy - layout.bottom
            if (dist > 3.2f * layout.pitchY) continue
            if (gridInk != null) {
                val ink = inkIsDark(frame, e.box)
                if (ink != null && ink != gridInk) continue
            }
            result.add(letters)
        }
        return result.toList()
    }

    /** true = dark text on a light background, false = light on dark, null = unclear. */
    private fun inkIsDark(frame: Bitmap, box: Rect): Boolean? {
        fun luma(x: Int, y: Int): Int {
            val p = frame.getPixel(x.coerceIn(0, frame.width - 1), y.coerceIn(0, frame.height - 1))
            return (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
        }
        val inside = ArrayList<Int>()
        for (iy in 0 until 5) for (ix in 0 until 12) {
            val x = (box.left + box.width() * (ix + 0.5f) / 12f).toInt()
            val y = (box.top + box.height() * (iy + 0.5f) / 5f).toInt()
            inside.add(luma(x, y))
        }
        inside.sort()
        val lo = inside[inside.size / 10]
        val hi = inside[inside.size * 9 / 10]

        val pad = maxOf(4, box.height() / 4)
        var sum = 0
        var n = 0
        for (ix in 0 until 8) {
            val x = (box.left + box.width() * (ix + 0.5f) / 8f).toInt()
            sum += luma(x, box.top - pad)
            sum += luma(x, box.bottom + pad)
            n += 2
        }
        val bg = sum / n

        val dLo = abs(lo - bg)
        val dHi = abs(hi - bg)
        if (maxOf(dLo, dHi) < 40) return null
        return dLo > dHi
    }

    private fun processFrameManual(service: SolverAccessibilityService, frame: Bitmap) {
        updateNotification("Reading puzzle...")
        val rows = Config.get(this, "rows").toInt().coerceAtLeast(2)
        val cols = Config.get(this, "cols").toInt().coerceAtLeast(2)

        var words: List<String>? = null
        var gridData: Pair<List<List<Char>>, Array<Array<Pair<Float, Float>>>>? = null

        fun tryRun() {
            val w = words ?: return
            val g = gridData ?: return
            if (w.isEmpty()) {
                finish("No words detected, check the words area")
                return
            }
            val matches = WordSearchSolver.findWords(g.first, w)
            executeSwipesSequentially(service, g.second, w, matches, 0, 0)
        }

        // The word list and the grid are read at the same time.
        val wr = region("words", frame)
        val wordsBitmap = prepare(
            Bitmap.createBitmap(frame, wr.left, wr.top, wr.width(), wr.height()), 0
        )
        recognizer.process(InputImage.fromBitmap(wordsBitmap, 0))
            .addOnSuccessListener { visionText ->
                words = visionText.text
                    .split(Regex("[^A-Za-z]+"))
                    .map { it.uppercase() }
                    .filter { it.length >= 2 }
                    .distinct()
            }
            .addOnFailureListener { words = emptyList() }
            .addOnCompleteListener { tryRun() }

        readGrid(frame, region("grid", frame), rows, cols) { grid, centers ->
            gridData = grid to centers
            tryRun()
        }
    }

    /**
     * Reads the whole grid with ONE OCR call and places every letter by its position.
     * Only cells that call missed are re-read one by one.
     */
    private fun readGrid(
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

        val prep = prepareFull(
            Bitmap.createBitmap(frame, area.left, area.top, area.width(), area.height()), 0
        )
        recognizer.process(InputImage.fromBitmap(prep.bmp, 0))
            .addOnSuccessListener { text ->
                fillFromText(text, grid, prep.margin, cellW, cellH, rows, cols)
            }
            .addOnCompleteListener {
                fillMissingCells(frame, area, grid, rows, cols) {
                    frame.recycle()
                    onDone(grid, centers)
                }
            }
    }

    private fun fillFromText(
        text: Text,
        grid: MutableList<MutableList<Char>>,
        margin: Int,
        cellW: Float,
        cellH: Float,
        rows: Int,
        cols: Int
    ) {
        for (block in text.textBlocks) for (line in block.lines) for (el in line.elements) {
            val box = el.boundingBox ?: continue
            val chars = el.text
            if (chars.isEmpty()) continue
            // If OCR glued several letters together, split the box evenly between them.
            val step = box.width().toFloat() / chars.length
            for (i in chars.indices) {
                val letter = normalizeChar(chars[i]) ?: continue
                val cx = box.left + (i + 0.5f) * step - margin
                val cy = box.centerY() - margin
                if (cx < 0f || cy < 0f) continue
                val c = (cx / cellW).toInt()
                val r = (cy / cellH).toInt()
                if (r !in 0 until rows || c !in 0 until cols) continue
                if (grid[r][c] == '?') grid[r][c] = letter
            }
        }
    }

    private fun fillMissingCells(
        frame: Bitmap,
        area: Rect,
        grid: MutableList<MutableList<Char>>,
        rows: Int,
        cols: Int,
        onDone: () -> Unit
    ) {
        val missing = ArrayList<Pair<Int, Int>>()
        for (r in 0 until rows) for (c in 0 until cols) if (grid[r][c] == '?') missing.add(r to c)
        if (missing.isEmpty()) {
            onDone()
            return
        }

        val cellW = area.width().toFloat() / cols
        val cellH = area.height().toFloat() / rows
        var processed = 0
        for ((r, c) in missing) {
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
                    if (processed == missing.size) onDone()
                }
        }
    }

    /** Maps common OCR confusions (0->O, 1->I ...) to a letter, or null. */
    private fun normalizeChar(ch: Char): Char? {
        val u = ch.uppercaseChar()
        return when (u) {
            in 'A'..'Z' -> u
            '0' -> 'O'
            '1', '|', '!' -> 'I'
            '5' -> 'S'
            '8' -> 'B'
            '2' -> 'Z'
            '6' -> 'G'
            else -> null
        }
    }

    /** First usable letter in [text], or '?' when nothing usable. */
    private fun pickLetter(text: String): Char {
        for (ch in text) normalizeChar(ch)?.let { return it }
        return '?'
    }

    /** Upscales small crops, inverts light-on-dark images and adds a white margin for OCR. */
    private fun prepare(src: Bitmap, minHeight: Int): Bitmap = prepareFull(src, minHeight).bmp

    private fun prepareFull(src: Bitmap, minHeight: Int): Prep {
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
        return Prep(out, margin)
    }

    private fun executeSwipesSequentially(
        service: SolverAccessibilityService,
        centers: Array<Array<Pair<Float, Float>>>,
        words: List<String>,
        matches: Map<String, WordMatch>,
        index: Int,
        found: Int
    ) {
        if (index >= words.size) {
            finish("Done: $found of ${words.size} words found")
            return
        }

        val match = matches[words[index]]
        if (match == null) {
            executeSwipesSequentially(service, centers, words, matches, index + 1, found)
            return
        }

        val (sx, sy) = centers[match.start.row][match.start.col]
        val (ex, ey) = centers[match.end.row][match.end.col]
        val span = maxOf(
            abs(match.end.row - match.start.row),
            abs(match.end.col - match.start.col)
        )
        // Short words get very short swipes; long ones a little more time.
        val duration = (SWIPE_BASE_MS + SWIPE_PER_CELL_MS * span).coerceAtMost(SWIPE_MAX_MS)
        service.swipeBetween(sx, sy, ex, ey, durationMs = duration) {
            mainHandler.postDelayed({
                executeSwipesSequentially(service, centers, words, matches, index + 1, found + 1)
            }, SWIPE_GAP_MS)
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
        autoRunning = false
        mainHandler.removeCallbacks(nextStep)
        instance = null
        mediaProjection?.stop()
        cleanupProjection()
        recognizer.close()
        FloatingBubbleService.instance?.setBubbleVisible(true)
        super.onDestroy()
    }
}
