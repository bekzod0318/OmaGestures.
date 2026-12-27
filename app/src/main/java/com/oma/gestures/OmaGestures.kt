package com.oma.gestures

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.*
import kotlin.math.abs

data class Config(
    val master: Boolean, val backLeft: Boolean, val backRight: Boolean,
    val home: Boolean, val recents: Boolean,
    val sideW: Int, val sideH: Int, val botW: Int, val botH: Int,
    val sens: Int, val transp: Int, val holdMs: Int
) {
    companion object {
        fun prefs(c: Context): SharedPreferences =
            c.getSharedPreferences("oma_gestures", Context.MODE_PRIVATE)

        fun load(c: Context): Config {
            val p = prefs(c)
            return Config(
                p.getBoolean("master", true), p.getBoolean("backLeft", true),
                p.getBoolean("backRight", true), p.getBoolean("home", true),
                p.getBoolean("recents", true),
                p.getInt("sideW", 18), p.getInt("sideH", 60),
                p.getInt("botW", 50), p.getInt("botH", 16),
                p.getInt("sens", 50), p.getInt("transp", 80), p.getInt("holdMs", 350)
            )
        }
    }
}

enum class Zone { LEFT, RIGHT, BOTTOM }
enum class Act { BACK, HOME, RECENTS }

/** Точка расширения для будущего «жидкого стекла». */
interface ZoneStyle { fun draw(canvas: Canvas, view: View, opacity: Int) }

object FlatStyle : ZoneStyle {
    override fun draw(canvas: Canvas, view: View, opacity: Int) {
        if (opacity > 0) canvas.drawColor(Color.argb(opacity * 255 / 100, 108, 140, 255))
    }
}

class ZoneView(
    ctx: Context,
    private val zone: Zone,
    private val cfg: Config,
    private val style: ZoneStyle = FlatStyle,
    private val onAct: (Act) -> Unit
) : View(ctx) {

    private val dp = resources.displayMetrics.density
    private val thr = (80f - cfg.sens * 0.6f) * dp
    private val handler = Handler(Looper.getMainLooper())
    private var sx = 0f
    private var sy = 0f
    private var ax = 0f
    private var ay = 0f
    private var dead = false
    private var passed = false

    private val holdRun = Runnable {
        if (passed && !dead) { dead = true; fire(Act.RECENTS) }
    }

    override fun onDraw(canvas: Canvas) {
        style.draw(canvas, this, 100 - cfg.transp)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(holdRun)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                sx = e.rawX; sy = e.rawY; ax = sx; ay = sy
                dead = false; passed = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancel()
            MotionEvent.ACTION_MOVE -> if (!dead) move(e.rawX, e.rawY)
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(holdRun)
                if (!dead && passed) { dead = true; fire(Act.HOME) }
            }
        }
        return true
    }

    private fun cancel() { dead = true; handler.removeCallbacks(holdRun) }

    private fun move(x: Float, y: Float) {
        val dx = x - sx
        val dy = y - sy
        if (zone == Zone.BOTTOM) {
            val up = -dy
            if (abs(dx) > thr && abs(dx) > up) { cancel(); return }
            if (!passed && up >= thr && abs(dx) <= up * 0.8f) {
                passed = true; ax = x; ay = y
                if (cfg.recents) handler.postDelayed(holdRun, cfg.holdMs.toLong())
                else if (cfg.home) { dead = true; fire(Act.HOME) }
            } else if (passed) {
                if (up < thr * 0.6f) {
                    passed = false; handler.removeCallbacks(holdRun)
                } else if (cfg.recents && abs(x - ax) + abs(y - ay) > 8 * dp) {
                    ax = x; ay = y
                    handler.removeCallbacks(holdRun)
                    handler.postDelayed(holdRun, cfg.holdMs.toLong())
                }
            }
        } else {
            val inward = if (zone == Zone.LEFT) dx else -dx
            if (abs(dy) > thr && abs(dy) > inward) { cancel(); return }
            if (inward >= thr && abs(dy) <= inward * 0.7f) { dead = true; fire(Act.BACK) }
        }
    }

    private fun fire(a: Act) {
        if (a == Act.HOME && !cfg.home) return
        if (a == Act.RECENTS && !cfg.recents) return
        val now = SystemClock.uptimeMillis()
        if (now - last < 350) return
        last = now
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        onAct(a)
    }

    private companion object { var last = 0L }
}

class GestureService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {

    private val handler = Handler(Looper.getMainLooper())
    private val views = mutableListOf<View>()
    private val rebuildRun = Runnable { rebuild() }
    private lateinit var wm: WindowManager

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        Config.prefs(this).registerOnSharedPreferenceChangeListener(this)
        rebuild()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onSharedPreferenceChanged(p: SharedPreferences?, key: String?) {
        handler.removeCallbacks(rebuildRun)
        handler.postDelayed(rebuildRun, 120)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::wm.isInitialized) rebuild()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        Config.prefs(this).unregisterOnSharedPreferenceChangeListener(this)
        if (::wm.isInitialized) clear()
        super.onDestroy()
    }

    private fun clear() {
        views.forEach { try { wm.removeView(it) } catch (_: Exception) {} }
        views.clear()
    }

    private fun rebuild() {
        clear()
        val c = Config.load(this)
        if (!c.master) return
        val b = wm.maximumWindowMetrics.bounds
        val d = resources.displayMetrics.density
        val sideW = (c.sideW * d).toInt()
        val sideH = (b.height() * c.sideH / 100f).toInt()

        if (c.backLeft) add(ZoneView(this, Zone.LEFT, c) { perform(it) },
            sideW, sideH, Gravity.START or Gravity.CENTER_VERTICAL)
        if (c.backRight) add(ZoneView(this, Zone.RIGHT, c) { perform(it) },
            sideW, sideH, Gravity.END or Gravity.CENTER_VERTICAL)
        if (c.home || c.recents) add(ZoneView(this, Zone.BOTTOM, c) { perform(it) },
            (b.width() * c.botW / 100f).toInt(), (c.botH * d).toInt(),
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
    }

    private fun add(v: View, w: Int, h: Int, gravity: Int) {
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = gravity
        lp.layoutInDisplayCutoutMode =
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        try { wm.addView(v, lp); views.add(v) } catch (_: Exception) {}
    }

    private fun perform(a: Act) {
        performGlobalAction(
            when (a) {
                Act.BACK -> GLOBAL_ACTION_BACK
                Act.HOME -> GLOBAL_ACTION_HOME
                Act.RECENTS -> GLOBAL_ACTION_RECENTS
            }
        )
    }
}

class MainActivity : Activity() {

    private lateinit var status: TextView
    private val prefs by lazy { Config.prefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = Config.load(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(16); setPadding(p, p, p, p)
        }

        status = TextView(this).apply { textSize = 16f }
        col.addView(status)
        col.addView(Button(this).apply {
            text = "Открыть спец. возможности"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })
        col.addView(TextView(this).apply {
            text = "Найдите OmaGestures в «Установленных службах» и включите. " +
                "На MIUI также: Автозапуск — вкл., Экономия заряда — «Нет ограничений»."
            textSize = 12f
        })

        col.addView(header("Общее"))
        col.addView(toggle("Приложение активно", "master", c.master))

        col.addView(header("Жесты"))
        col.addView(toggle("Назад — свайп от левого края", "backLeft", c.backLeft))
        col.addView(toggle("Назад — свайп от правого края", "backRight", c.backRight))
        col.addView(toggle("Домой — свайп снизу вверх", "home", c.home))
        col.addView(toggle("Недавние — свайп вверх с удержанием", "recents", c.recents))

        col.addView(header("Зоны"))
        col.addView(slider("Ширина боковых зон", "sideW", 8, 40, c.sideW, "dp"))
        col.addView(slider("Высота боковых зон", "sideH", 20, 100, c.sideH, "%"))
        col.addView(slider("Ширина нижней зоны", "botW", 30, 100, c.botW, "%"))
        col.addView(slider("Высота нижней зоны", "botH", 8, 40, c.botH, "dp"))
        col.addView(slider("Прозрачность зон (100% = невидимы)", "transp", 0, 100, c.transp, "%"))

        col.addView(header("Распознавание"))
        col.addView(slider("Чувствительность", "sens", 0, 100, c.sens, "%"))
        col.addView(slider("Пауза для «Недавних»", "holdMs", 200, 800, c.holdMs, "мс"))

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        status.text = if (serviceOn()) "Служба включена ✓"
        else "Служба выключена — включите её в спец. возможностях"
    }

    private fun serviceOn(): Boolean {
        val s = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return s.split(':').any { it.startsWith("$packageName/") }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun header(t: String) = TextView(this).apply {
        text = t; textSize = 14f
        setPadding(0, dp(20), 0, dp(4))
        alpha = 0.7f
    }

    private fun toggle(label: String, key: String, value: Boolean) = Switch(this).apply {
        text = label
        isChecked = value
        setPadding(0, dp(8), 0, dp(8))
        setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(key, on).apply() }
    }

    private fun slider(label: String, key: String, min: Int, max: Int, value: Int, unit: String): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val tv = TextView(this).apply { text = "$label: $value $unit" }
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = value - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    tv.text = "$label: ${p + min} $unit"
                    if (fromUser) prefs.edit().putInt(key, p + min).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        box.addView(tv); box.addView(sb)
        return box
    }
}
