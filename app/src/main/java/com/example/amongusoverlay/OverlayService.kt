package com.example.amongusoverlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject

class OverlayService : Service() {

    companion object {
        private const val TARGET_PACKAGE = "com.innersloth.spacemafia"
        private const val CHANNEL_ID = "among_us_overlay_channel"
        private const val PREFS_NAME = "au_overlay_prefs"
        private const val POLL_INTERVAL_ACTIVE_MS = 1500L
        private const val POLL_INTERVAL_IDLE_MS = 3000L
        const val ACTION_SET_PROJECTION = "com.example.amongusoverlay.SET_PROJECTION"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
    }

    data class Player(
        val id: Int,
        var name: String,
        val colorHex: String,
        var status: Int = 0 // 0=Neutral, 1=Descartado, 2=Sospechoso, 3=Eliminado
    )

    private val statusLabels = listOf("Neutral", "Descartado", "Sospechoso", "Eliminado")
    private val statusColors = listOf("#64748B", "#22C55E", "#EF4444", "#334155")
    private val tabKeys = listOf("principal", "cambiaforma", "sierpe", "espectro")
    private val tabLabels = listOf("Principal", "Cambiaforma", "Sierpe", "Espectro")

    private lateinit var windowManager: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var bubbleView: View? = null
    private var panelView: View? = null
    private var isShowing = false
    private var isExpanded = false
    private var editingId: Int? = null
    private var currentTabIndex = 0
    private val playersByTab = mutableMapOf<String, MutableList<Player>>()
    private var nextId = 19
    private var resetArmed = false
    private var lastForegroundPkg: String? = null
    private var panelX = 0
    private var panelY = 40
    private var panelPositionInitialized = false
    private var mediaProjection: MediaProjection? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var lastScanMessage: String = ""
    private val textRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private fun currentTabKey(): String = tabKeys[currentTabIndex]

    private fun currentPlayers(): MutableList<Player> {
        val key = currentTabKey()
        return playersByTab.getOrPut(key) { defaultPlayers() }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val topPkg = getForegroundPackage()
            val shouldShow = (topPkg == TARGET_PACKAGE)
            if (shouldShow && !isShowing) {
                showOverlay()
            } else if (!shouldShow && isShowing) {
                hideOverlay()
            }
            val nextDelay = if (isShowing) POLL_INTERVAL_ACTIVE_MS else POLL_INTERVAL_IDLE_MS
            handler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadPlayers()
        startForeground(1, buildNotification())
        handler.post(pollRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SET_PROJECTION) {
            val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (code == Activity.RESULT_OK && data != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        1,
                        buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                }
                setupProjection(code, data)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(pollRunnable)
        releaseProjection()
        hideOverlay()
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data) ?: return
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val dpi = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val vd = projection.createVirtualDisplay(
            "AmongUsOCR",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        mediaProjection = projection
        imageReader = reader
        virtualDisplay = vd
        lastScanMessage = "Escáner OCR listo"
    }

    private fun releaseProjection() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
    }

    private fun scanDeadPlayersFromScreen() {
        val reader = imageReader
        if (mediaProjection == null || reader == null) {
            lastScanMessage = "Activa '3. Escáner OCR' en la app principal"
            showPanel()
            return
        }

        // Hide panel briefly so it doesn't cover the meeting screen
        removePanel()
        handler.postDelayed({
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            if (image == null) {
                lastScanMessage = "No se pudo capturar. Intenta de nuevo."
                if (isShowing) showPanel()
                return@postDelayed
            }

            val bitmap = try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * image.width
                val raw = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                raw.copyPixelsFromBuffer(buffer)
                Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
            } catch (_: Exception) {
                null
            } finally {
                image.close()
            }

            if (bitmap == null) {
                lastScanMessage = "Error procesando la captura."
                if (isShowing) showPanel()
                return@postDelayed
            }

            val inputImage = InputImage.fromBitmap(bitmap, 0)
            textRecognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val players = currentPlayers()
                    var markedCount = 0
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val txt = line.text.trim().lowercase()
                            if (txt.length < 2) continue
                            val box = line.boundingBox ?: continue
                            val matched = players.firstOrNull { p ->
                                val pn = p.name.trim().lowercase()
                                pn.length >= 2 && (txt.contains(pn) || pn.contains(txt))
                            }
                            if (matched != null && matched.status != 3) {
                                if (isRegionDeadOrDimmed(bitmap, box)) {
                                    matched.status = 3 // Solo cambia a Eliminado
                                    markedCount++
                                }
                            }
                        }
                    }
                    if (markedCount > 0) savePlayers()
                    lastScanMessage = if (markedCount > 0) {
                        "Escaneo listo: $markedCount marcado(s) Eliminado"
                    } else {
                        "Escaneo listo: sin nuevos muertos"
                    }
                    bitmap.recycle()
                    if (isShowing) showPanel()
                }
                .addOnFailureListener {
                    lastScanMessage = "Error en OCR."
                    bitmap.recycle()
                    if (isShowing) showPanel()
                }
        }, 250L)
    }

    private fun isRegionDeadOrDimmed(bitmap: Bitmap, box: Rect): Boolean {
        val left = (box.left - box.height()).coerceIn(0, bitmap.width - 1)
        val right = (box.right + box.height()).coerceIn(left + 1, bitmap.width)
        val top = (box.top - 4).coerceIn(0, bitmap.height - 1)
        val bottom = (box.bottom + 4).coerceIn(top + 1, bitmap.height)

        var total = 0
        var sumLum = 0.0
        var redMarkPixels = 0

        val stepX = ((right - left) / 24).coerceAtLeast(1)
        val stepY = ((bottom - top) / 10).coerceAtLeast(1)

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val c = bitmap.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                sumLum += (0.299 * r + 0.587 * g + 0.114 * b)
                if (r > 150 && r - g > 70 && r - b > 70) {
                    redMarkPixels++
                }
                total++
                x += stepX
            }
            y += stepY
        }

        if (total == 0) return false
        val avgLum = sumLum / total
        val redRatio = redMarkPixels.toDouble() / total
        // In Among Us meetings, dead cards are dimmed (darker) or have a red X mark
        return avgLum < 125.0 || redRatio > 0.06
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Notas Among Us",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Notas Among Us activo")
            .setContentText("Esperando a que abras Among Us...")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setOngoing(true)
            .build()
    }

    private fun getForegroundPackage(): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val start = end - 10_000L
        val events = usm.queryEvents(start, end)
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                val pkg = event.packageName
                if (pkg != "com.android.systemui" && pkg != packageName) {
                    lastForegroundPkg = pkg
                }
            }
        }
        return lastForegroundPkg
    }

    private fun overlayType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun showOverlay() {
        isShowing = true
        // Resume VirtualDisplay surface only while in Among Us
        try {
            val reader = imageReader
            if (virtualDisplay != null && reader != null) {
                virtualDisplay?.surface = reader.surface
            }
        } catch (_: Exception) {}
        if (isExpanded) showPanel() else showBubble()
    }

    private fun hideOverlay() {
        isShowing = false
        // Pause VirtualDisplay rendering while outside Among Us to save battery
        try {
            virtualDisplay?.surface = null
        } catch (_: Exception) {}
        removeBubble()
        removePanel()
    }

    private fun removeBubble() {
        bubbleView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        bubbleView = null
    }

    private fun removePanel() {
        panelView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        panelView = null
    }

    private fun showBubble() {
        removePanel()
        if (bubbleView != null) return

        val params = WindowManager.LayoutParams(
            dp(54),
            dp(54),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(90)
        }

        val bubble = TextView(this).apply {
            text = "📝"
            textSize = 22f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0EA5E9"))
                setStroke(dp(2), Color.parseColor("#7DD3FC"))
            }
        }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = e.rawX
                    touchY = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - e.rawX).toInt()
                    val dy = (e.rawY - touchY).toInt()
                    if (Math.abs(dx) > 10 || Math.abs(dy) > 10) moved = true
                    params.x = startX + dx
                    params.y = startY + dy
                    try { windowManager.updateViewLayout(bubble, params) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        isExpanded = true
                        showPanel()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = bubble
        windowManager.addView(bubble, params)
    }

    private fun showPanel() {
        removeBubble()
        removePanel()

        if (!panelPositionInitialized) {
            panelY = dp(40)
            panelPositionInitialized = true
        }

        val params = WindowManager.LayoutParams(
            dp(320),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = panelX
            y = panelY
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#66111827"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#6694A3B8"))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val title = TextView(this).apply {
            text = "⠿ 📝 Notas Among Us"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        var dragStartX = 0
        var dragStartY = 0
        var dragTouchX = 0f
        var dragTouchY = 0f
        header.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = params.x
                    dragStartY = params.y
                    dragTouchX = e.rawX
                    dragTouchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = dragStartX + (e.rawX - dragTouchX).toInt()
                    params.y = dragStartY + (e.rawY - dragTouchY).toInt()
                    panelX = params.x
                    panelY = params.y
                    try { windowManager.updateViewLayout(card, params) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }
        val minBtn = Button(this).apply {
            text = "Minimizar —"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.parseColor("#7DD3FC"))
            setBackgroundColor(Color.parseColor("#1E3A5F"))
            setOnClickListener {
                isExpanded = false
                showBubble()
            }
        }
        header.addView(title)
        header.addView(minBtn)
        card.addView(header)

        // Tabs row: Principal, Cambiaforma, Sierpe, Espectro
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        tabLabels.forEachIndexed { idx, label ->
            val isActive = (idx == currentTabIndex)
            val tabBtn = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 10f
                setPadding(dp(2), dp(4), dp(2), dp(4))
                setTextColor(if (isActive) Color.parseColor("#E0F2FE") else Color.parseColor("#94A3B8"))
                background = GradientDrawable().apply {
                    setColor(if (isActive) Color.parseColor("#990C4A6E") else Color.parseColor("#551E293B"))
                    cornerRadius = dp(7).toFloat()
                    if (isActive) setStroke(dp(1), Color.parseColor("#38BDF8"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    if (idx < tabLabels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    if (currentTabIndex != idx) {
                        currentTabIndex = idx
                        editingId = null
                        resetArmed = false
                        showPanel()
                    }
                }
            }
            tabsRow.addView(tabBtn)
        }
        card.addView(tabsRow)

        val players = currentPlayers()

        // Scan dead players button (available in every tab)
        val scanBtn = Button(this).apply {
            text = "📷 Escanear muertos (${tabLabels[currentTabIndex]})"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#997F1D1D"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#EF4444"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(34)
            ).apply { bottomMargin = dp(4) }
            setOnClickListener { scanDeadPlayersFromScreen() }
        }
        card.addView(scanBtn)

        if (lastScanMessage.isNotEmpty()) {
            val scanMsgTv = TextView(this).apply {
                text = lastScanMessage
                textSize = 10f
                setTextColor(Color.parseColor("#FCA5A5"))
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(6))
            }
            card.addView(scanMsgTv)
        }

        // Add player row
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val addInput = EditText(this).apply {
            hint = "Nuevo jugador..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#660F172A"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addBtn = Button(this).apply {
            text = "+"
            setTextColor(Color.parseColor("#082F49"))
            setBackgroundColor(Color.parseColor("#38BDF8"))
            setOnClickListener {
                val name = addInput.text.toString().trim()
                if (name.isNotEmpty()) {
                    val palette = listOf("#38BDF8", "#A3E635", "#F472B6", "#FB923C", "#C084FC")
                    players.add(Player(nextId++, name, palette[nextId % palette.size], 0))
                    savePlayers()
                    showPanel()
                }
            }
        }
        addRow.addView(addInput)
        addRow.addView(addBtn)
        card.addView(addRow)

        // Player list
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(230)
            )
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        players.forEach { p ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(5) }
                background = GradientDrawable().apply {
                    setColor(
                        when (p.status) {
                            1 -> Color.parseColor("#6614532D")
                            2 -> Color.parseColor("#667F1D1D")
                            else -> Color.parseColor("#551E293B")
                        }
                    )
                    cornerRadius = dp(9).toFloat()
                }
            }

            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(8) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(p.colorHex))
                }
            }
            row.addView(dot)

            if (editingId == p.id) {
                val editInput = EditText(this).apply {
                    setText(p.name)
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#0F172A"))
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val okBtn = Button(this).apply {
                    text = "✓"
                    setTextColor(Color.parseColor("#052E16"))
                    setBackgroundColor(Color.parseColor("#22C55E"))
                    setOnClickListener {
                        val v = editInput.text.toString().trim()
                        if (v.isNotEmpty()) p.name = v
                        editingId = null
                        savePlayers()
                        showPanel()
                    }
                }
                row.addView(editInput)
                row.addView(okBtn)
            } else {
                val nameTv = TextView(this).apply {
                    text = p.name
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        editingId = p.id
                        showPanel()
                    }
                }
                val statusBtn = Button(this).apply {
                    text = statusLabels[p.status]
                    isAllCaps = false
                    textSize = 11f
                    setTextColor(if (p.status == 1) Color.parseColor("#052E16") else Color.WHITE)
                    setBackgroundColor(Color.parseColor(statusColors[p.status]))
                    setOnClickListener {
                        p.status = (p.status + 1) % statusLabels.size
                        savePlayers()
                        // Actualiza solo esta fila sin reiniciar el scroll
                        text = statusLabels[p.status]
                        setTextColor(if (p.status == 1) Color.parseColor("#052E16") else Color.WHITE)
                        setBackgroundColor(Color.parseColor(statusColors[p.status]))
                        row.background = GradientDrawable().apply {
                            setColor(
                                when (p.status) {
                                    1 -> Color.parseColor("#6614532D")
                                    2 -> Color.parseColor("#667F1D1D")
                                    else -> Color.parseColor("#551E293B")
                                }
                            )
                            cornerRadius = dp(9).toFloat()
                        }
                    }
                }
                row.addView(nameTv)
                row.addView(statusBtn)
            }
            list.addView(row)
        }
        scroll.addView(list)
        card.addView(scroll)

        // Quick notes (per tab)
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val notesKey = if (currentTabKey() == "principal") "notes" else "notes_${currentTabKey()}"
        val notes = EditText(this).apply {
            hint = "Notas (${tabLabels[currentTabIndex]})..."
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#660F172A"))
            textSize = 12f
            minLines = 2
            setText(prefs.getString(notesKey, ""))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    prefs.edit().putString(notesKey, s?.toString() ?: "").apply()
                }
            })
        }
        card.addView(notes)

        // Reset button
        val resetBtn = Button(this).apply {
            text = if (resetArmed) "¿Confirmar reinicio?" else "Reiniciar estados"
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.parseColor("#FCA5A5"))
            setBackgroundColor(Color.parseColor("#450A0A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                if (!resetArmed) {
                    resetArmed = true
                    text = "¿Confirmar reinicio?"
                    handler.postDelayed({ resetArmed = false; text = "Reiniciar estados" }, 2500)
                } else {
                    players.forEach { it.status = 0 }
                    resetArmed = false
                    savePlayers()
                    showPanel()
                }
            }
        }
        card.addView(resetBtn)

        panelView = card
        windowManager.addView(card, params)
    }

    private fun defaultPlayers(): MutableList<Player> = mutableListOf(
        Player(1, "Rojo", "#C51111", 0),
        Player(2, "Azul", "#132ED1", 0),
        Player(3, "Verde", "#117F2D", 0),
        Player(4, "Rosa", "#ED54BA", 0),
        Player(5, "Naranja", "#EF7D0E", 0),
        Player(6, "Amarillo", "#F5F557", 0),
        Player(7, "Negro", "#3F474E", 0),
        Player(8, "Blanco", "#D6E0F0", 0),
        Player(9, "Morado", "#6B2FBB", 0),
        Player(10, "Marrón", "#71491E", 0),
        Player(11, "Cian", "#38FEDC", 0),
        Player(12, "Lima", "#50EF39", 0),
        Player(13, "Bronceado", "#918877", 0),
        Player(14, "Rosáceo", "#ECC0D3", 0),
        Player(15, "Banana", "#F0E7A8", 0),
        Player(16, "Gris", "#758593", 0),
        Player(17, "Guinda", "#5F1D2E", 0),
        Player(18, "Coral", "#D76464", 0)
    )

    private fun playersPrefKey(tabKey: String): String {
        return if (tabKey == "principal") "players_v3" else "players_${tabKey}_v1"
    }

    private fun loadPlayers() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        var maxId = 18
        tabKeys.forEach { key ->
            val raw = prefs.getString(playersPrefKey(key), null)
            val list = mutableListOf<Player>()
            if (raw != null) {
                try {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val p = Player(o.getInt("id"), o.getString("name"), o.getString("color"), o.getInt("status"))
                        list.add(p)
                        if (p.id > maxId) maxId = p.id
                    }
                } catch (_: Exception) {}
            }
            playersByTab[key] = if (list.isNotEmpty()) list else defaultPlayers()
        }
        nextId = maxId + 1
    }

    private fun savePlayers() {
        val key = currentTabKey()
        val arr = JSONArray()
        currentPlayers().forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("color", p.colorHex)
                put("status", p.status)
            })
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putString(playersPrefKey(key), arr.toString())
            .apply()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
