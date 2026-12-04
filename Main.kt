package com.sysmonitor.overlay

import android.Manifest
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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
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
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val PREFS_NAME = "sys_monitor_cfg"
private const val KEY_ALPHA = "alpha"
private const val KEY_INTERVAL = "interval_ms"
private const val KEY_INVERT_MA = "invert_ma"
private const val KEY_CLICK_THROUGH = "click_through"
private const val KEY_POS_X = "pos_x"
private const val KEY_POS_Y = "pos_y"

private const val ACTION_REFRESH_CFG = "com.sysmonitor.overlay.REFRESH_CFG"
private const val NOTIF_ID = 1

// 背景不透明度下限抬高到 40/255，避免白字压在浅色应用上完全看不清
private const val MIN_ALPHA = 40
private const val MAX_ALPHA = 230

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var toggleBtn: Button
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        askNotificationPermission()

        val pad = dp(16)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val root = ScrollView(this).apply { addView(column) }   // 大字号/横屏下可滚动

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(statusText)

        toggleBtn = Button(this).apply {
            setOnClickListener { onToggleClick() }
        }
        column.addView(toggleBtn)

        // 透明度设置
        val alphaLabel = TextView(this).apply { setPadding(0, dp(16), 0, dp(4)) }
        val currentAlpha = prefs.getInt(KEY_ALPHA, 150).coerceIn(MIN_ALPHA, MAX_ALPHA)
        alphaLabel.text = "背景不透明度: ${currentAlpha * 100 / 255}%"
        column.addView(alphaLabel)

        val alphaSeek = SeekBar(this).apply {
            max = MAX_ALPHA - MIN_ALPHA
            progress = currentAlpha - MIN_ALPHA
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val a = p + MIN_ALPHA
                    alphaLabel.text = "背景不透明度: ${a * 100 / 255}%"
                    if (fromUser) {
                        prefs.edit().putInt(KEY_ALPHA, a).apply()
                        notifyConfigChanged()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        column.addView(alphaSeek)

        // 刷新间隔设置 (1s / 1.5s / 2s / 2.5s / 3s)
        val intervalLabel = TextView(this).apply { setPadding(0, dp(14), 0, dp(4)) }
        val currentInterval = prefs.getLong(KEY_INTERVAL, 1000L)
        intervalLabel.text = "刷新间隔: ${currentInterval / 1000.0} 秒"
        column.addView(intervalLabel)

        val intervalSeek = SeekBar(this).apply {
            max = 4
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
        column.addView(intervalSeek)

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
        column.addView(invertSwitch)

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
        column.addView(touchSwitch)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        refreshUiState()
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
    }

    private fun refreshUiState() {
        val hasOverlay = Settings.canDrawOverlays(this)
        // 以服务实体是否存活为准，避免进程被杀后 prefs 里仍写着“运行中”
        val running = hasOverlay && MonitorService.alive
        statusText.text = when {
            !hasOverlay -> "状态：缺少悬浮窗权限，点击下方按钮授权"
            running -> "状态：悬浮窗运行中"
            else -> "状态：已授权，未启动"
        }
        toggleBtn.text = when {
            !hasOverlay -> "前往开启悬浮窗权限"
            running -> "停止悬浮窗"
            else -> "启动悬浮窗"
        }
    }

    private fun onToggleClick() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        val svcIntent = Intent(this, MonitorService::class.java)
        if (MonitorService.alive) {
            stopService(svcIntent)
            // onDestroy 是异步的，稍后再刷新一次状态
            statusText.postDelayed({ refreshUiState() }, 500)
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
            statusText.postDelayed({ refreshUiState() }, 500)
        }
        refreshUiState()
    }

    private fun notifyConfigChanged() {
        if (!MonitorService.alive) return   // 服务没跑就不必打扰它
        runCatching {
            startService(Intent(this, MonitorService::class.java).setAction(ACTION_REFRESH_CFG))
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            resources.displayMetrics
        ).toInt()

    private companion object {
        const val REQ_NOTIF = 1001
    }
}

class MonitorService : Service() {

    companion object {
        /** 服务是否真的在运行。Activity 与服务同进程，用它比读 prefs 准 */
        @Volatile
        var alive = false
            private set
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var overlayView: OverlayView
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile
    private var intervalMs = 1000L

    @Volatile
    private var invertMa = false

    @Volatile
    private var isScreenOn = true

    private var ready = false

    private lateinit var batteryManager: BatteryManager
    private lateinit var activityManager: ActivityManager
    private val memInfo = ActivityManager.MemoryInfo()

    private var prevCpuTotal = -1L
    private var prevCpuIdle = -1L
    private var procFailCount = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isScreenOn || !ready) return
            // 采样放到后台线程：/proc 与 cpufreq 都是磁盘 IO，不该占主线程
            worker.execute {
                val cur = buildCurrent()
                val mem = buildMem()
                val cpu = buildCpu()
                handler.post {
                    if (ready && isScreenOn) overlayView.updateValues(cur, mem, cpu)
                }
            }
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
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        // 权限校验必须在建视图之前，否则 addView 会抛 SecurityException 直接崩
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        batteryManager = getSystemService(BATTERY_SERVICE) as BatteryManager
        activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager

        if (!startAsForeground()) {
            stopSelf()
            return
        }

        if (!createOverlay()) {
            stopSelf()
            return
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }

        ready = true          // 先置位，applyConfig 内部会据此放行
        applyConfig()
        alive = true
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ready) {
            stopSelf()
            return START_NOT_STICKY
        }
        applyConfig()   // 设置改动通过 startService 通知，顺带幂等刷新
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!ready) return
        overlayView.refreshMetrics()   // 字号/密度变化后重算文字尺寸
        overlayView.post { clampAndApply() }
    }

    override fun onDestroy() {
        ready = false
        alive = false
        handler.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {}
        try {
            wm.removeView(overlayView)
        } catch (_: Exception) {}
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForeground(): Boolean {
        val channelId = "sys_monitor_ch"
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                channelId, "系统状态悬浮窗", NotificationManager.IMPORTANCE_MIN
            ).apply {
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

        // Android 12+ 后台启动前台服务受限，可能抛 ForegroundServiceStartNotAllowedException
        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun createOverlay(): Boolean {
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
            x = prefs.getInt(KEY_POS_X, dp(16))
            y = prefs.getInt(KEY_POS_Y, dp(120))
        }

        overlayView.onDrag = { dx, dy ->
            layoutParams.x += dx
            layoutParams.y += dy
            clampAndApply()
        }
        overlayView.onDragEnd = {
            prefs.edit()
                .putInt(KEY_POS_X, layoutParams.x)
                .putInt(KEY_POS_Y, layoutParams.y)
                .apply()
        }
        // 首次量出尺寸、旋转、字号变化后都会回调，用来把窗口夹回屏幕内
        overlayView.onResized = { clampAndApply() }

        try {
            wm.addView(overlayView, layoutParams)
        } catch (_: Exception) {
            return false
        }
        return true
    }

    /** 把悬浮窗限制在屏幕内，避免拖出去后再也找不到 */
    private fun clampAndApply() {
        if (!::layoutParams.isInitialized || !::overlayView.isInitialized) return
        val m = resources.displayMetrics
        val vw = overlayView.width.takeIf { it > 0 } ?: 0
        val vh = overlayView.height.takeIf { it > 0 } ?: 0
        layoutParams.x = layoutParams.x.coerceIn(0, (m.widthPixels - vw).coerceAtLeast(0))
        layoutParams.y = layoutParams.y.coerceIn(0, (m.heightPixels - vh).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(overlayView, layoutParams) }
    }

    private fun applyConfig() {
        if (!ready) return
        intervalMs = prefs.getLong(KEY_INTERVAL, 1000L)
        invertMa = prefs.getBoolean(KEY_INVERT_MA, false)
        overlayView.bgAlpha = prefs.getInt(KEY_ALPHA, 150)

        val clickThrough = prefs.getBoolean(KEY_CLICK_THROUGH, false)
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        layoutParams.flags = if (clickThrough) {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        runCatching { wm.updateViewLayout(overlayView, layoutParams) }
        overlayView.invalidate()
    }

    // ---- 三个数值，全部无标签 ----

    private fun buildCurrent(): String {
        val raw = try {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        } catch (_: Exception) {
            Int.MIN_VALUE
        }
        // API 约定单位是微安；不支持时返回 Int.MIN_VALUE，部分机型会返回 0
        if (raw == Int.MIN_VALUE || raw == 0) return "N/A"
        var ma = raw / 1000.0          // 用浮点除，别丢精度
        if (invertMa) ma = -ma
        return String.format(Locale.ROOT, "%+.0fmA", ma)
    }

    private fun buildMem(): String {
        activityManager.getMemoryInfo(memInfo)
        val total = memInfo.totalMem.coerceAtLeast(1L)
        val used = (total - memInfo.availMem).coerceAtLeast(0L)
        val usedGb = used / (1024.0 * 1024.0 * 1024.0)
        val pct = (used * 100L / total).toInt()
        return String.format(Locale.ROOT, "%.1fG/%d%%", usedGb, pct)
    }

    private fun buildCpu(): String {
        if (procFailCount < 3) {
            try {
                RandomAccessFile("/proc/stat", "r").use { raf ->
                    val line = raf.readLine()
                    if (line != null && line.startsWith("cpu ")) {
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 5) {
                            var total = 0L
                            for (i in 1 until parts.size) total += parts[i].toLongOrNull() ?: 0L
                            val idle = (parts[4].toLongOrNull() ?: 0L) +
                                (parts.getOrNull(5)?.toLongOrNull() ?: 0L)
                            procFailCount = 0
                            if (prevCpuTotal >= 0L && total > prevCpuTotal) {
                                val totalDiff = total - prevCpuTotal
                                val idleDiff = (idle - prevCpuIdle).coerceAtLeast(0L)
                                val usage = ((totalDiff - idleDiff) * 100L / totalDiff)
                                    .toInt().coerceIn(0, 100)
                                prevCpuTotal = total
                                prevCpuIdle = idle
                                return "$usage%"
                            }
                            prevCpuTotal = total
                            prevCpuIdle = idle
                            return "--%"
                        }
                    }
                    // 能打开但拿不到有效行，计一次失败，连续 3 次就永久走频率估算
                    procFailCount++
                }
            } catch (_: Exception) {
                procFailCount = 3
            }
        }
        return cpuFreqFallback()
    }

    private fun cpuFreqFallback(): String {
        return try {
            var sum = 0f
            var count = 0
            val cores = Runtime.getRuntime().availableProcessors().coerceAtMost(8)
            for (i in 0 until cores) {
                val cur = readNum("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                    ?: continue
                val max = readNum("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                    ?: continue
                if (max > 0f) {
                    sum += (cur / max) * 100f
                    count++
                }
            }
            if (count > 0) "~${(sum / count).roundToInt()}%" else "N/A"
        } catch (_: Exception) {
            "N/A"
        }
    }

    private fun readNum(path: String): Float? = try {
        File(path).takeIf { it.canRead() }?.readText()?.trim()?.toFloatOrNull()
    } catch (_: Exception) {
        null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/**
 * 单行显示：-412mA  5.8G/76%  37%
 * 只给数值 + 单位 + 分隔，不做文字说明；三段用不同颜色区分，避免无标签时看不清哪段是什么。
 * 每段的槽位宽度只增不减，避免每秒重排导致背景框来回伸缩。
 */
private class OverlayView(context: Context) : View(context) {
    var bgAlpha = 150
    var onDrag: ((Int, Int) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null
    var onResized: (() -> Unit)? = null

    private var sCurrent = "--mA"
    private var sMem = "--G/--%"
    private var sCpu = "--%"

    private val density = resources.displayMetrics.density
    private val padH = 7f * density
    private val padV = 4f * density
    private val gap = 7f * density
    private val radius = 5f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val paintCurrent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7FD8FF")
        typeface = Typeface.MONOSPACE
    }
    private val paintMem = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.MONOSPACE
    }
    private val paintCpu = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFCF6B")
        typeface = Typeface.MONOSPACE
    }

    private var w1 = 0f
    private var w2 = 0f
    private var w3 = 0f
    private var lineHeight = 0f
    private var baselineOffset = 0f

    private val bgRect = RectF()

    private var lastX = 0f
    private var lastY = 0f

    init {
        refreshMetrics()
    }

    /** 字号/字体缩放变化时重算尺寸（槽位宽度只增不减，避免背景框每秒伸缩） */
    fun refreshMetrics() {
        val size = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics
        )
        val shadowRadius = 2f * density
        listOf(paintCurrent, paintMem, paintCpu).forEach {
            it.textSize = size
            it.setShadowLayer(shadowRadius, 0f, density, Color.argb(180, 0, 0, 0))
        }
        val fm = paintMem.fontMetrics
        lineHeight = (fm.descent - fm.ascent) * 1.15f
        baselineOffset = -fm.ascent

        // 用“最长可能值”兜住槽位，抑制数值宽度变化引起的抖动
        w1 = maxOf(
            w1,
            paintCurrent.measureText("+9999mA"),
            paintCurrent.measureText("-9999mA")
        )
        w2 = maxOf(w2, paintMem.measureText("99.9G/100%"))
        w3 = maxOf(w3, paintCpu.measureText("100%"))

        requestLayout()
        invalidate()
    }

    fun updateValues(cur: String, mem: String, cpu: String) {
        if (cur == sCurrent && mem == sMem && cpu == sCpu) return
        sCurrent = cur
        sMem = mem
        sCpu = cpu
        contentDescription = "$cur $mem $cpu"   // 让 TalkBack 读得到

        var grow = false
        val need1 = paintCurrent.measureText(cur)
        if (need1 > w1) {
            w1 = need1
            grow = true
        }
        val need2 = paintMem.measureText(mem)
        if (need2 > w2) {
            w2 = need2
            grow = true
        }
        val need3 = paintCpu.measureText(cpu)
        if (need3 > w3) {
            w3 = need3
            grow = true
        }
        if (grow) requestLayout()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) post { onResized?.invoke() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            (padH * 2 + w1 + gap + w2 + gap + w3).toInt(),
            (lineHeight + padV * 2).toInt()
        )
    }

    override fun onDraw(canvas: Canvas) {
        bgPaint.color = Color.argb(bgAlpha.coerceIn(MIN_ALPHA, MAX_ALPHA), 0, 0, 0)
        bgRect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

        val baseline = padV + baselineOffset
        var x = padH
        canvas.drawText(sCurrent, x, baseline, paintCurrent)
        x += w1 + gap
        canvas.drawText(sMem, x, baseline, paintMem)
        x += w2 + gap
        canvas.drawText(sCpu, x, baseline, paintCpu)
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
