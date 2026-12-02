package com.sysmonitor.overlay

import android.app.Activity
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToInt

private const val PREFS_NAME = "sys_monitor_cfg"
private const val KEY_RUNNING = "running"
private const val KEY_ALPHA = "alpha"
private const val KEY_INTERVAL = "interval_ms"
private const val KEY_INVERT_MA = "invert_ma"
private const val KEY_CLICK_THROUGH = "click_through"
private const val KEY_POS_X = "pos_x"
private const val KEY_POS_Y = "pos_y"

private const val ACTION_REFRESH_CFG = "com.sysmonitor.overlay.REFRESH_CFG"

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var toggleBtn: Button
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        toggleBtn = Button(this).apply {
            setOnClickListener { onToggleClick() }
        }
        root.addView(toggleBtn)

        // 透明度设置 (20% - 90%)
        val alphaLabel = TextView(this).apply { setPadding(0, dp(16), 0, dp(4)) }
        val currentAlpha = prefs.getInt(KEY_ALPHA, 140)
        alphaLabel.text = "背景不透明度: ${(currentAlpha * 100 / 255)}%"
        root.addView(alphaLabel)

        val alphaSeek = SeekBar(this).apply {
            max = 200
            progress = (currentAlpha - 30).coerceIn(0, 200)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val a = p + 30
                    alphaLabel.text = "背景不透明度: ${(a * 100 / 255)}%"
                    if (fromUser) {
                        prefs.edit().putInt(KEY_ALPHA, a).apply()
                        notifyConfigChanged()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(alphaSeek)

        // 刷新间隔设置 (1s / 2s / 3s)
        val intervalLabel = TextView(this).apply { setPadding(0, dp(14), 0, dp(4)) }
        val currentInterval = prefs.getLong(KEY_INTERVAL, 1000L)
        intervalLabel.text = "刷新间隔: ${currentInterval / 1000.0} 秒"
        root.addView(intervalLabel)

        val intervalSeek = SeekBar(this).apply {
            max = 4 // 1s, 1.5s, 2s, 2.5s, 3s
            progress = ((currentInterval - 1000L) / 500L).toInt().coerceIn(0, 4)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val ms = 1000L + p * 500L
                    intervalLabel.text = "刷新间隔: ${ms / 1000.0} 秒"
                    if (fromUser) {
                        prefs.edit().putLong(KEY_INTERVAL, ms).apply()
                        notifyConfigChanged()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(intervalSeek)

        // 电流正负号反转
        val invertSwitch = Switch(this).apply {
            text = "反转电流正负号"
            isChecked = prefs.getBoolean(KEY_INVERT_MA, false)
            setPadding(0, dp(14), 0, dp(8))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_INVERT_MA, checked).apply()
                notifyConfigChanged()
            }
        }
        root.addView(invertSwitch)

        // 点击穿透
        val touchSwitch = Switch(this).apply {
            text = "悬浮窗点击穿透（开启后不可拖动）"
            isChecked = prefs.getBoolean(KEY_CLICK_THROUGH, false)
            setPadding(0, dp(8), 0, dp(8))
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_CLICK_THROUGH, checked).apply()
                notifyConfigChanged()
            }
        }
        root.addView(touchSwitch)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshUiState()
    }

    private fun refreshUiState() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val running = prefs.getBoolean(KEY_RUNNING, false)
        statusText.text = if (hasOverlay) {
            if (running) "状态：悬浮窗运行中" else "状态：已授权，未启动"
        } else {
            "状态：缺少悬浮窗权限，点击下方按钮授权"
        }
        toggleBtn.text = when {
            !hasOverlay -> "前往开启悬浮窗权限"
            running -> "停止悬浮窗"
            else -> "启动悬浮窗"
        }
    }

    private fun onToggleClick() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        val running = prefs.getBoolean(KEY_RUNNING, false)
        val svcIntent = Intent(this, MonitorService::class.java)
        if (running) {
            prefs.edit().putBoolean(KEY_RUNNING, false).apply()
            stopService(svcIntent)
        } else {
            prefs.edit().putBoolean(KEY_RUNNING, true).apply()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
        }
        refreshUiState()
    }

    private fun notifyConfigChanged() {
        sendBroadcast(Intent(ACTION_REFRESH_CFG).setPackage(packageName))
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}

class MonitorService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var overlayView: OverlayView
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val handler = Handler(Looper.getMainLooper())
    private var intervalMs = 1000L
    private var invertMa = false
    private var isScreenOn = true

    private lateinit var batteryManager: BatteryManager
    private lateinit var activityManager: ActivityManager
    private val memInfo = ActivityManager.MemoryInfo()

    private var prevCpuTotal = -1L
    private var prevCpuIdle = -1L
    private var procStatDenied = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isScreenOn) return
            updateStats()
            handler.postDelayed(this, intervalMs)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    handler.removeCallbacks(tickRunnable)
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    handler.removeCallbacks(tickRunnable)
                    handler.post(tickRunnable)
                }
                ACTION_REFRESH_CFG -> applyConfig()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        batteryManager = getSystemService(BATTERY_SERVICE) as BatteryManager
        activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager

        startAsForeground()
        createOverlay()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(ACTION_REFRESH_CFG)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        applyConfig()
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {}
        try {
            wm.removeView(overlayView)
        } catch (_: Exception) {}
        prefs.edit().putBoolean(KEY_RUNNING, false).apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground() {
        val channelId = "sys_monitor_ch"
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(channelId, "系统状态悬浮窗", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("系统状态监控运行中")
            .setContentText("息屏自动休眠以节省电量")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        startForeground(1, notification)
    }

    private fun createOverlay() {
        overlayView = OverlayView(this)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_POS_X, 24)
            y = prefs.getInt(KEY_POS_Y, 120)
        }

        overlayView.onDrag = { dx, dy ->
            layoutParams.x += dx
            layoutParams.y += dy
            wm.updateViewLayout(overlayView, layoutParams)
        }
        overlayView.onDragEnd = {
            prefs.edit().putInt(KEY_POS_X, layoutParams.x).putInt(KEY_POS_Y, layoutParams.y).apply()
        }

        wm.addView(overlayView, layoutParams)
    }

    private fun applyConfig() {
        intervalMs = prefs.getLong(KEY_INTERVAL, 1000L)
        invertMa = prefs.getBoolean(KEY_INVERT_MA, false)
        overlayView.bgAlpha = prefs.getInt(KEY_ALPHA, 140)
        overlayView.invalidate()

        val clickThrough = prefs.getBoolean(KEY_CLICK_THROUGH, false)
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        layoutParams.flags = if (clickThrough) {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        try {
            wm.updateViewLayout(overlayView, layoutParams)
        } catch (_: Exception) {}
    }

    private fun updateStats() {
        val currentText = readCurrentText()
        val memText = readMemoryText()
        val cpuText = readCpuText()
        overlayView.updateLines(currentText, memText, cpuText)
    }

    private fun readCurrentText(): String {
        var raw = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (raw == Int.MIN_VALUE) return "I: N/A"
        var ma = if (abs(raw) > 10_000) raw / 1000 else raw
        if (invertMa) ma = -ma
        val sign = if (ma > 0) "+" else ""
        return "I: ${sign}${ma}mA"
    }

    private fun readMemoryText(): String {
        activityManager.getMemoryInfo(memInfo)
        val total = memInfo.totalMem.coerceAtLeast(1L)
        val used = (total - memInfo.availMem).coerceAtLeast(0L)
        val pct = (used * 100L / total).toInt()
        val usedGb = used / (1024f * 1024f * 1024f)
        return "M: %.1fG(%d%%)".format(usedGb, pct)
    }

    private fun readCpuText(): String {
        if (!procStatDenied) {
            try {
                RandomAccessFile("/proc/stat", "r").use { raf ->
                    val line = raf.readLine()
                    if (line != null && line.startsWith("cpu ")) {
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 5) {
                            var total = 0L
                            for (i in 1 until parts.size) {
                                total += parts[i].toLongOrNull() ?: 0L
                            }
                            val idle = (parts[4].toLongOrNull() ?: 0L) + (parts.getOrNull(5)?.toLongOrNull() ?: 0L)
                            if (prevCpuTotal >= 0L && total > prevCpuTotal) {
                                val totalDiff = total - prevCpuTotal
                                val idleDiff = (idle - prevCpuIdle).coerceAtLeast(0L)
                                val usage = ((totalDiff - idleDiff) * 100L / totalDiff).toInt().coerceIn(0, 100)
                                prevCpuTotal = total
                                prevCpuIdle = idle
                                return "C: $usage%"
                            }
                            prevCpuTotal = total
                            prevCpuIdle = idle
                            return "C: --%"
                        }
                    }
                }
            } catch (_: Exception) {
                procStatDenied = true
            }
        }
        return readCpuFreqFallback()
    }

    private fun readCpuFreqFallback(): String {
        return try {
            var sumPct = 0f
            var count = 0
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(16)
            for (i in 0 until cores) {
                val curFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                val maxFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                if (curFile.canRead() && maxFile.canRead()) {
                    val cur = curFile.readText().trim().toFloatOrNull() ?: continue
                    val max = maxFile.readText().trim().toFloatOrNull() ?: continue
                    if (max > 0f) {
                        sumPct += (cur / max) * 100f
                        count++
                    }
                }
            }
            if (count > 0) "C: ~${(sumPct / count).roundToInt()}%" else "C: N/A"
        } catch (_: Exception) {
            "C: N/A"
        }
    }
}

private class OverlayView(context: Context) : View(context) {
    var bgAlpha = 140
    var onDrag: ((Int, Int) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null

    private var line1 = "I: --mA"
    private var line2 = "M: --G(--%)"
    private var line3 = "C: --%"

    private val density = resources.displayMetrics.density
    private val padH = 8f * density
    private val padV = 5f * density
    private val radius = 6f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * resources.displayMetrics.scaledDensity
        typeface = Typeface.MONOSPACE
    }
    private val bgRect = RectF()
    private val lineHeight: Float
    private val baselineOffset: Float

    private var lastX = 0f
    private var lastY = 0f

    init {
        val fm = textPaint.fontMetrics
        lineHeight = (fm.descent - fm.ascent) * 1.1f
        baselineOffset = -fm.ascent
    }

    fun updateLines(l1: String, l2: String, l3: String) {
        if (l1 == line1 && l2 == line2 && l3 == line3) return
        line1 = l1
        line2 = l2
        line3 = l3
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (textPaint.measureText("M: 99.9G(100%)") + padH * 2).toInt()
        val h = (lineHeight * 3 + padV * 2).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        bgPaint.color = Color.argb(bgAlpha.coerceIn(20, 240), 0, 0, 0)
        bgRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

        val x = padH
        var y = padV + baselineOffset
        canvas.drawText(line1, x, y, textPaint)
        y += lineHeight
        canvas.drawText(line2, x, y, textPaint)
        y += lineHeight
        canvas.drawText(line3, x, y, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.rawX
                lastY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - lastX).toInt()
                val dy = (event.rawY - lastY).toInt()
                if (dx != 0 || dy != 0) {
                    lastX = event.rawX
                    lastY = event.rawY
                    onDrag?.invoke(dx, dy)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onDragEnd?.invoke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
