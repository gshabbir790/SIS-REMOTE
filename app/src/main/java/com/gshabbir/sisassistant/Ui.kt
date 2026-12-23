package com.gshabbir.sisassistant

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Colours for light and dark mode (follows the system setting). */
class Theme(val dark: Boolean) {
    val bg = if (dark) 0xFF0B1220.toInt() else 0xFFF3F6FC.toInt()
    val surface = if (dark) 0xFF131C30.toInt() else 0xFFFFFFFF.toInt()
    val surface2 = if (dark) 0xFF1A2540.toInt() else 0xFFEEF3FB.toInt()
    val ink = if (dark) 0xFFE8EEFA.toInt() else 0xFF0F1B33.toInt()
    val muted = if (dark) 0xFF9DB0CC.toInt() else 0xFF5A6B85.toInt()
    val line = if (dark) 0xFF26324F.toInt() else 0xFFE1E8F3.toInt()
    val pri = if (dark) 0xFF6F96FF.toInt() else 0xFF2457D6.toInt()
    val priInk = if (dark) 0xFF07101F.toInt() else 0xFFFFFFFF.toInt()
    val navy = 0xFF0B1B3F.toInt()
    val ok = if (dark) 0xFF4ADE80.toInt() else 0xFF0F7A43.toInt()
    val bad = if (dark) 0xFFF87171.toInt() else 0xFFB42318.toInt()
    val warn = if (dark) 0xFFFBBF24.toInt() else 0xFF9A5806.toInt()
    val info = if (dark) 0xFF8DB1FF.toInt() else 0xFF1D4ED8.toInt()
    val okBg = if (dark) 0xFF0F3B26.toInt() else 0xFFDCFCE7.toInt()
    val badBg = if (dark) 0xFF4A1C1C.toInt() else 0xFFFEE2E2.toInt()
    val warnBg = if (dark) 0xFF47340A.toInt() else 0xFFFEF3C7.toInt()
    val infoBg = if (dark) 0xFF15305F.toInt() else 0xFFDBEAFE.toInt()
    val offBg = if (dark) 0xFF26324A.toInt() else 0xFFE6E9EF.toInt()
    val offInk = if (dark) 0xFFC6D2E6.toInt() else 0xFF374151.toInt()
}

object Ui {
    fun theme(c: Context): Theme =
        Theme((c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()

    fun round(c: Context, color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(c, radiusDp).toFloat()
        if (strokeColor != null) g.setStroke(dp(c, 1), strokeColor)
        return g
    }

    fun text(c: Context, s: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        val t = TextView(c)
        t.text = s
        t.textSize = sizeSp
        t.setTextColor(color)
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD)
        return t
    }

    fun lp(w: Int, h: Int, top: Int = 0, bottom: Int = 0, c: Context? = null): LinearLayout.LayoutParams {
        val p = LinearLayout.LayoutParams(w, h)
        if (c != null) { p.topMargin = dp(c, top); p.bottomMargin = dp(c, bottom) }
        return p
    }

    /** Rounded white/navy card with a soft shadow. */
    fun card(c: Context, t: Theme): LinearLayout {
        val l = LinearLayout(c)
        l.orientation = LinearLayout.VERTICAL
        l.setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 14))
        l.background = round(c, t.surface, 18, t.line)
        l.elevation = dp(c, 2).toFloat()
        return l
    }

    fun chip(c: Context, s: String, fg: Int, bg: Int): TextView {
        val t = text(c, s, 12f, fg, true)
        t.setPadding(dp(c, 10), dp(c, 4), dp(c, 10), dp(c, 4))
        t.background = round(c, bg, 20)
        return t
    }

    fun button(c: Context, label: String, t: Theme, filled: Boolean = true, onClick: () -> Unit): Button {
        val b = Button(c)
        b.text = label
        b.isAllCaps = false
        b.textSize = 15f
        b.setTypeface(Typeface.DEFAULT_BOLD)
        b.setTextColor(if (filled) t.priInk else t.ink)
        b.background = if (filled) round(c, t.pri, 14) else round(c, t.surface2, 14, t.line)
        b.minimumHeight = dp(c, 48)
        b.setOnClickListener { onClick() }
        return b
    }

    fun space(c: Context, hDp: Int): View {
        val v = View(c)
        v.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, hDp))
        return v
    }

    /** Small coloured circle behind an icon. */
    fun iconBadge(c: Context, icon: String, fg: Int, bg: Int, sizeDp: Int = 42): LinearLayout {
        val l = LinearLayout(c)
        l.gravity = Gravity.CENTER
        l.background = round(c, bg, sizeDp / 3)
        l.addView(IconView(c, icon, fg), LinearLayout.LayoutParams(dp(c, sizeDp * 5 / 9), dp(c, sizeDp * 5 / 9)))
        l.layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        return l
    }
}

/** Thin line icons drawn with Canvas paths: no image files, always sharp, tinted to the theme. */
class IconView(context: Context, private val name: String, private var tint: Int) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setTint(c: Int) { tint = c; invalidate() }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        c.save()
        c.translate((width - s) / 2f, (height - s) / 2f)
        p.color = tint
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = s * 0.085f
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1 * s, y1 * s, x2 * s, y2 * s, p)
        fun rr(l: Float, t: Float, r: Float, b: Float, rad: Float) = c.drawRoundRect(RectF(l * s, t * s, r * s, b * s), rad * s, rad * s, p)
        when (name) {
            "grid" -> { rr(.14f, .14f, .45f, .45f, .08f); rr(.55f, .14f, .86f, .45f, .08f); rr(.14f, .55f, .45f, .86f, .08f); rr(.55f, .55f, .86f, .86f, .08f) }
            "pulse" -> {
                val path = Path()
                path.moveTo(.08f * s, .55f * s); path.lineTo(.30f * s, .55f * s); path.lineTo(.40f * s, .22f * s)
                path.lineTo(.56f * s, .82f * s); path.lineTo(.66f * s, .45f * s); path.lineTo(.73f * s, .55f * s); path.lineTo(.92f * s, .55f * s)
                c.drawPath(path, p)
            }
            "report" -> { rr(.2f, .1f, .8f, .9f, .08f); line(.33f, .36f, .67f, .36f); line(.33f, .53f, .67f, .53f); line(.33f, .70f, .55f, .70f) }
            "book" -> { rr(.1f, .2f, .48f, .8f, .05f); rr(.52f, .2f, .9f, .8f, .05f); line(.2f, .38f, .38f, .38f); line(.62f, .38f, .8f, .38f) }
            "gear" -> {
                c.drawCircle(.5f * s, .5f * s, .15f * s, p)
                c.drawCircle(.5f * s, .5f * s, .31f * s, p)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    val cx = Math.cos(a).toFloat(); val cy = Math.sin(a).toFloat()
                    line(.5f + cx * .31f, .5f + cy * .31f, .5f + cx * .42f, .5f + cy * .42f)
                }
            }
            "shield" -> {
                val path = Path()
                path.moveTo(.5f * s, .08f * s); path.lineTo(.84f * s, .2f * s); path.lineTo(.84f * s, .5f * s)
                path.cubicTo(.84f * s, .72f * s, .66f * s, .85f * s, .5f * s, .92f * s)
                path.cubicTo(.34f * s, .85f * s, .16f * s, .72f * s, .16f * s, .5f * s)
                path.lineTo(.16f * s, .2f * s); path.close()
                c.drawPath(path, p)
            }
            "wifi" -> {
                for (r in floatArrayOf(.16f, .29f, .42f)) c.drawArc(RectF((.5f - r) * s, (.78f - r) * s, (.5f + r) * s, (.78f + r) * s), 230f, 80f, false, p)
                p.style = Paint.Style.FILL; c.drawCircle(.5f * s, .78f * s, .045f * s, p)
            }
            "check" -> { line(.2f, .55f, .42f, .76f); line(.42f, .76f, .8f, .28f) }
            "import" -> { line(.5f, .1f, .5f, .62f); line(.3f, .44f, .5f, .64f); line(.7f, .44f, .5f, .64f); line(.15f, .66f, .15f, .86f); line(.15f, .86f, .85f, .86f); line(.85f, .86f, .85f, .66f) }
            "person" -> { c.drawCircle(.5f * s, .2f * s, .1f * s, p); line(.2f, .42f, .8f, .42f); line(.5f, .42f, .5f, .68f); line(.5f, .68f, .32f, .92f); line(.5f, .68f, .68f, .92f) }
            "battery" -> { rr(.1f, .3f, .8f, .7f, .06f); line(.88f, .42f, .88f, .58f) }
            "reset" -> {
                c.drawArc(RectF(.18f * s, .18f * s, .82f * s, .82f * s), 300f, 280f, false, p)
                line(.5f, .06f, .5f, .3f); line(.5f, .06f, .72f, .18f)
            }
            "panel" -> { rr(.12f, .18f, .88f, .82f, .08f); rr(.5f, .5f, .8f, .74f, .04f) }
            "play" -> { val path = Path(); path.moveTo(.28f * s, .16f * s); path.lineTo(.8f * s, .5f * s); path.lineTo(.28f * s, .84f * s); path.close(); c.drawPath(path, p) }
            "pause" -> { line(.35f, .2f, .35f, .8f); line(.65f, .2f, .65f, .8f) }
            "stop" -> rr(.22f, .22f, .78f, .78f, .08f)
            "lock" -> { rr(.22f, .44f, .78f, .88f, .08f); c.drawArc(RectF(.32f * s, .12f * s, .68f * s, .6f * s), 180f, 180f, false, p) }
            "device" -> { rr(.2f, .08f, .8f, .92f, .09f); line(.44f, .8f, .56f, .8f) }
            "save" -> { line(.5f, .1f, .5f, .6f); line(.3f, .42f, .5f, .62f); line(.7f, .42f, .5f, .62f); rr(.15f, .68f, .85f, .88f, .05f) }
            else -> c.drawCircle(.5f * s, .5f * s, .3f * s, p)
        }
        c.restore()
    }
}

/** Progress bar that glides to its new value and shows a soft moving highlight while a job is running. */
class BarView(context: Context, private val t: Theme) : View(context) {
    private var shown = 0f
    private var color = t.info
    private var running = false
    private var phase = 0f
    private var glide: ValueAnimator? = null
    private var shine: ValueAnimator? = null
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(pct: Int, color: Int, running: Boolean) {
        this.color = color
        this.running = running
        val target = pct.coerceIn(0, 100).toFloat()
        glide?.cancel()
        val a = ValueAnimator.ofFloat(shown, target)
        a.duration = 450
        a.addUpdateListener { shown = it.animatedValue as Float; invalidate() }
        glide = a
        a.start()
        if (running && shine == null && isAttachedToWindow) startShine()
        if (!running) stopShine()
    }

    private fun startShine() {
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = 1500
        a.repeatCount = ValueAnimator.INFINITE
        a.addUpdateListener { phase = it.animatedValue as Float; invalidate() }
        shine = a
        a.start()
    }

    private fun stopShine() { shine?.cancel(); shine = null }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && shine == null) startShine()
    }

    override fun onDetachedFromWindow() {
        glide?.cancel()
        stopShine()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        trackPaint.color = t.line
        c.drawRoundRect(RectF(0f, 0f, w, h), r, r, trackPaint)
        val fw = maxOf(w * shown / 100f, if (shown > 0f) h else 0f)
        if (fw <= 0f) return
        fillPaint.color = color
        val rect = RectF(0f, 0f, fw, h)
        c.drawRoundRect(rect, r, r, fillPaint)
        if (running) {
            c.save()
            val clip = Path()
            clip.addRoundRect(rect, r, r, Path.Direction.CW)
            c.clipPath(clip)
            val x = -h * 3 + (fw + h * 6) * phase
            shinePaint.shader = LinearGradient(x, 0f, x + h * 3, 0f, intArrayOf(0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
            c.drawRect(rect, shinePaint)
            c.restore()
        }
    }
}
