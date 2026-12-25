package com.example.amongusoverlay

import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var overlayBtn: Button
    private lateinit var usageBtn: Button
    private lateinit var ocrBtn: Button
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var statusText: TextView

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, OverlayService::class.java).apply {
                action = OverlayService.ACTION_SET_PROJECTION
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            ocrBtn.text = "✓ 3. Escáner OCR activado"
            statusText.text = "Escáner listo. Abre Among Us y usa '📷 Escanear muertos'."
        } else {
            statusText.text = "Permiso de captura cancelado."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1220"))
            setPadding(48, 80, 48, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "📝 Notas Among Us"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 12)
        }

        val subtitle = TextView(this).apply {
            text = "Activa los 2 permisos y el servicio mostrará la burbuja flotante automáticamente al abrir Among Us."
            textSize = 14f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 48)
        }

        overlayBtn = makeButton("1. Permitir ventana flotante", "#1E3A5F") {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        usageBtn = makeButton("2. Permitir acceso de uso", "#1E3A5F") {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }

        ocrBtn = makeButton("3. Activar escáner OCR (muertos)", "#0C4A6E") {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        }

        startBtn = makeButton("▶ Activar detector automático", "#16A34A") {
            if (!hasOverlayPermission() || !hasUsageStatsPermission()) {
                statusText.text = "Faltan permisos por activar."
                return@makeButton
            }
            val serviceIntent = Intent(this, OverlayService::class.java)
            ContextCompat.startForegroundService(this, serviceIntent)
            statusText.text = "Detector activo. Abre Among Us para ver la burbuja."
        }

        stopBtn = makeButton("■ Detener detector", "#7F1D1D") {
            stopService(Intent(this, OverlayService::class.java))
            statusText.text = "Detector detenido."
        }

        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#7DD3FC"))
            gravity = Gravity.CENTER
            setPadding(0, 32, 0, 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(overlayBtn)
        root.addView(usageBtn)
        root.addView(ocrBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        root.addView(statusText)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        val overlayOk = hasOverlayPermission()
        val usageOk = hasUsageStatsPermission()
        overlayBtn.text = if (overlayOk) "✓ 1. Ventana flotante activada" else "1. Permitir ventana flotante"
        usageBtn.text = if (usageOk) "✓ 2. Acceso de uso activado" else "2. Permitir acceso de uso"
        startBtn.isEnabled = overlayOk && usageOk
        statusText.text = if (overlayOk && usageOk) {
            "Todo listo. Pulsa activar detector automático."
        } else {
            "Completa los permisos para continuar."
        }
    }

    private fun makeButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 20 }

        return Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor(bgHex))
            isAllCaps = false
            textSize = 15f
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun hasOverlayPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun hasUsageStatsPermission(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }
}
