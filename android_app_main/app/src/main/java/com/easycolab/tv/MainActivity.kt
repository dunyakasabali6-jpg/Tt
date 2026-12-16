package com.easycolab.tv

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    @Volatile private var port = TvPanelPortConfig.DEFAULT_PORT
    private var pollExecutor: ScheduledExecutorService? = null

    private lateinit var statusPill: TextView
    private lateinit var qrImage: ImageView
    private lateinit var urlText: TextView
    private lateinit var detailText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var portBtn: Button
    private lateinit var batteryBtn: Button
    private var portReceiverRegistered = false

    @Volatile private var serverActive = false
    private var lastQrUrl: String = ""
    private var qrBitmap: Bitmap? = null
    private val portReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val newPort = intent?.getIntExtra(TvPanelPortConfig.EXTRA_PORT, -1) ?: -1
            if (newPort in 1024..65535 && newPort != port) {
                port = newPort
                pollExecutor?.execute { pollOnce() }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        port = TvPanelPortConfig.readActivePort(applicationContext)
            ?: TvPanelPortConfig.loadPreferredPort(applicationContext)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                runCatching { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001) }
            }
        }

        buildUi()
        EasyColabTvService.start(applicationContext)
    }

    override fun onStart() {
        super.onStart()
        registerPortReceiver()
        startPolling()
    }

    override fun onStop() {
        stopPolling()
        unregisterPortReceiver()
        releaseQrBitmap()
        super.onStop()
    }

    override fun onDestroy() {
        stopPolling()
        unregisterPortReceiver()
        releaseQrBitmap()
        super.onDestroy()
    }

    private fun releaseQrBitmap() {
        if (::qrImage.isInitialized) qrImage.setImageDrawable(null)
        qrBitmap?.let { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        qrBitmap = null
        // Force QR recreation when the Activity becomes visible again.
        lastQrUrl = ""
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0C1220"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "EasyColab TV Panel"
            setTextColor(Color.parseColor("#E8EDF9"))
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(this).apply {
            text = "Scan the QR code or open the address from your phone"
            setTextColor(Color.parseColor("#8F9BB9"))
            textSize = 13f
        })
        header.addView(titleCol)

        statusPill = TextView(this).apply {
            text = "Starting…"
            setTextColor(Color.parseColor("#E8EDF9"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBox("#141C30", "#2A3760", 99)
        }
        header.addView(statusPill)
        root.addView(header)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(22), dp(22), dp(22))
            background = roundedBox("#141C30", "#2A3760", 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }

        val qrFrame = LinearLayout(this).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = roundedBox("#FFFFFF", "#FFFFFF", 12)
            layoutParams = LinearLayout.LayoutParams(dp(190), dp(190))
        }
        qrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        qrFrame.addView(qrImage)
        card.addView(qrFrame)

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(22)
            }
        }
        infoCol.addView(TextView(this).apply {
            text = "Local network address"
            setTextColor(Color.parseColor("#8F9BB9"))
            textSize = 13f
        })
        urlText = TextView(this).apply {
            text = TvNetworkUtils.primaryPanelUrl(port)
            setTextColor(Color.parseColor("#6B9BFF"))
            textSize = 21f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, dp(10))
        }
        infoCol.addView(urlText)

        detailText = TextView(this).apply {
            text = "Preparing server…"
            setTextColor(Color.parseColor("#B9C6E6"))
            textSize = 13.5f
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        infoCol.addView(detailText)
        card.addView(infoCol)
        root.addView(card)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }

        toggleBtn = Button(this).apply {
            text = "Stop TV Server"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8EDF9"))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = focusableButtonDrawable("#1C2744", "#6B9BFF")
            setOnClickListener {
                if (serverActive) EasyColabTvService.stop(applicationContext)
                else EasyColabTvService.start(applicationContext)
                pollExecutor?.schedule({ pollOnce() }, 500, TimeUnit.MILLISECONDS)
            }
        }
        btnRow.addView(toggleBtn)

        portBtn = Button(this).apply {
            text = "Port: $port"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8EDF9"))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = focusableButtonDrawable("#1C2744", "#6B9BFF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
            setOnClickListener { showPortDialog() }
        }
        btnRow.addView(portBtn)

        batteryBtn = Button(this).apply {
            text = "Disable battery optimization"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8EDF9"))
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = focusableButtonDrawable("#1C2744", "#6B9BFF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(12) }
            setOnClickListener { requestIgnoreBatteryOptimization() }
        }
        btnRow.addView(batteryBtn)
        root.addView(btnRow)

        root.addView(TextView(this).apply {
            text = "Tip: if the TV sleeps, open TV Settings > Power and Energy > Power Modes and enable Enhanced."
            setTextColor(Color.parseColor("#8F9BB9"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        })

        rootScroll.addView(root)
        setContentView(rootScroll)
        toggleBtn.requestFocus()
    }

    private fun roundedBox(fillHex: String, strokeHex: String, radiusDp: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun focusableButtonDrawable(normalHex: String, focusedBorderHex: String): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor("#283963"))
            setStroke(dp(2), Color.parseColor(focusedBorderHex))
            cornerRadius = dp(10).toFloat()
        }
        val normal = roundedBox(normalHex, "#2A3760", 10)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun startPolling() {
        if (pollExecutor != null) return
        pollExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ec-ui-poll").apply { isDaemon = true }
        }.also { exec ->
            exec.scheduleWithFixedDelay({ pollOnce() }, 0, 2500, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopPolling() {
        pollExecutor?.shutdownNow()
        pollExecutor = null
    }

    private fun pollOnce() {
        val livePort = TvPanelPortConfig.readActivePort(applicationContext)
            ?: TvPanelPortConfig.loadPreferredPort(applicationContext)
        port = livePort
        val ips = TvNetworkUtils.getLanIpv4Addresses()
        val urlsText = if (ips.isNotEmpty()) ips.joinToString("\n") { "http://$it:$livePort" } else "http://127.0.0.1:$livePort"
        val primaryUrl = if (ips.isNotEmpty()) "http://${ips.first()}:$livePort" else "http://127.0.0.1:$livePort"
        val statusObj = fetchLoopbackStatus(livePort)
        val batteryOk = isBatteryOptimizationIgnored()

        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread

            portBtn.text = "Port: $livePort"
            urlText.text = urlsText
            if (primaryUrl != lastQrUrl) {
                lastQrUrl = primaryUrl
                val newBmp = generateQrBitmap(primaryUrl, 440)
                qrImage.setImageBitmap(newBmp)
                qrBitmap?.recycle()
                qrBitmap = newBmp
            }

            batteryBtn.visibility = if (batteryOk) View.GONE else View.VISIBLE

            if (statusObj == null) {
                serverActive = false
                statusPill.text = "● Server stopped"
                statusPill.setTextColor(Color.parseColor("#FF7A7A"))
                detailText.text = "The background TV service is not running."
                toggleBtn.text = "Start TV Server"
            } else {
                serverActive = true
                toggleBtn.text = "Stop TV Server"
                val waking = statusObj.optBoolean("waking", false)
                val connected = statusObj.optBoolean("connected", false)
                val loggedIn = statusObj.optBoolean("loggedIn", false)
                val gpu = statusObj.optString("gpu", "")
                val msg = statusObj.optString("msg", "")
                val driveState = statusObj.optJSONObject("drive")?.optString("state", "off") ?: "off"
                val vram = statusObj.optJSONObject("vram")
                val ram = statusObj.optJSONObject("ram")
                val disk = statusObj.optJSONObject("disk")

                when {
                    waking -> {
                        statusPill.text = "● Starting Colab…"
                        statusPill.setTextColor(Color.parseColor("#FFBD5C"))
                    }
                    connected -> {
                        statusPill.text = "● Connected (${gpu.ifEmpty { "Ready" }})"
                        statusPill.setTextColor(Color.parseColor("#4FD6A0"))
                    }
                    else -> {
                        statusPill.text = "● Ready to connect"
                        statusPill.setTextColor(Color.parseColor("#6B9BFF"))
                    }
                }

                detailText.text = buildString {
                    append("Account: ")
                    append(if (loggedIn) "Connected" else "Disconnected (sign in from your phone)")
                    append("\nGoogle Drive: ")
                    append(
                        when (driveState) {
                            "on" -> "Connected (/content/drive/MyDrive)"
                            "wait" -> "Connecting…"
                            "err" -> "Hata"
                            else -> "Disconnected"
                        }
                    )
                    if (connected && vram != null && ram != null && disk != null) {
                        append(
                            String.format(
                                Locale.US,
                                "\nVRAM: %.1f / %.1f GB  ·  RAM: %.1f / %.1f GB  ·  Disk: %.1f / %.1f GB",
                                vram.optDouble("used", 0.0), vram.optDouble("total", 0.0),
                                ram.optDouble("used", 0.0), ram.optDouble("total", 0.0),
                                disk.optDouble("used", 0.0), disk.optDouble("total", 0.0)
                            )
                        )
                    } else if (msg.isNotBlank()) {
                        append("\n").append(msg)
                    }
                }
            }
        }
    }

    private fun fetchLoopbackStatus(targetPort: Int): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$targetPort/api/status").openConnection() as HttpURLConnection).apply {
                connectTimeout = 800
                readTimeout = 1000
                requestMethod = "GET"
            }
            if (conn.responseCode == 200) {
                val txt = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(txt)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun generateQrBitmap(content: String, sizePx: Int): Bitmap? {
        if (content.isBlank()) return null
        return try {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h) { idx ->
                if (matrix[idx % w, idx / w]) Color.BLACK else Color.WHITE
            }
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, w, 0, 0, w, h)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isBatteryOptimizationIgnored(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun registerPortReceiver() {
        if (portReceiverRegistered) return
        val filter = IntentFilter(TvPanelPortConfig.ACTION_PORT_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(portReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(portReceiver, filter)
        }
        portReceiverRegistered = true
    }

    private fun unregisterPortReceiver() {
        if (!portReceiverRegistered) return
        unregisterReceiver(portReceiver)
        portReceiverRegistered = false
    }

    private fun showPortDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1024 - 65535"
            setText(TvPanelPortConfig.loadPreferredPort(applicationContext).toString())
            setSelection(text.length)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Local panel port")
            .setMessage("If the selected port is busy, the server moves to an available fallback port.")
            .setView(input)
            .setPositiveButton("Save and apply") { _, _ ->
                val chosen = input.text.toString().trim().toIntOrNull()
                if (chosen == null || chosen !in 1024..65535) {
                    Toast.makeText(this, "Enter a port between 1024 and 65535.", Toast.LENGTH_SHORT).show()
                } else {
                    applyPortChoice(chosen)
                }
            }
            .setNeutralButton("Default") { _, _ -> applyPortChoice(TvPanelPortConfig.DEFAULT_PORT) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyPortChoice(chosenPort: Int) {
        val savedPort = try {
            TvPanelPortConfig.savePreferredPort(applicationContext, chosenPort)
        } catch (error: Exception) {
            Toast.makeText(this, "Port kaydedilemedi: ${error.message}", Toast.LENGTH_LONG).show()
            return
        }
        port = savedPort
        EasyColabTvService.restartWithPort(applicationContext, savedPort)
        pollExecutor?.schedule({ pollOnce() }, 450, TimeUnit.MILLISECONDS)
        Toast.makeText(this, "Panel port $savedPort is being applied…", Toast.LENGTH_SHORT).show()
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimization() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { startActivity(direct); true }.getOrDefault(false)
        if (!ok) {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            }
        }
    }
}
