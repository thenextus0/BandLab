package dev.bandlab

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Arayüzde kullanılan renkler. */
object Palette {
    val background = Color.parseColor("#0E1014")
    val card = Color.parseColor("#1A1E27")
    val track = Color.parseColor("#2A303C")
    val text = Color.parseColor("#F3F5F9")
    val muted = Color.parseColor("#9AA3B5")
    val accent = Color.parseColor("#FF8A3D")
    val steps = Color.parseColor("#3DDC97")
    val heart = Color.parseColor("#FF5C7A")
    val blue = Color.parseColor("#5AA9FF")
    val purple = Color.parseColor("#B197FC")
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

private fun View.sp(value: Float) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

fun Context.label(text: String, size: Float, color: Int = Palette.text, bold: Boolean = false) =
    TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

fun Context.card(build: LinearLayout.() -> Unit) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Palette.card, dp(20).toFloat())
    setPadding(dp(18), dp(16), dp(18), dp(16))
    build()
}

/** Dolgulu, yuvarlak köşeli düğme. */
fun Context.pill(text: String, fill: Int, textColor: Int, onClick: () -> Unit) =
    label(text, 16f, textColor, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(52)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(fill, dp(26).toFloat()), null)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

/** Dokununca hafif dalga gösteren yuvarlak köşeli arka plan. */
fun Context.tappable(fill: Int, radius: Float) =
    RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), rounded(fill, radius), null)

/** Liste satırı: başlık, sağda kısa not ve ok. */
fun Context.menuRow(title: String, hint: String, onClick: () -> Unit) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    minimumHeight = dp(56)
    setPadding(dp(18), dp(8), dp(14), dp(8))
    background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), null, ColorDrawable(Color.WHITE))
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
    addView(label(title, 16f), LinearLayout.LayoutParams(0, -2, 1f))
    if (hint.isNotEmpty()) addView(label(hint, 13f, Palette.muted))
    addView(label("›", 22f, Palette.muted).apply { setPadding(dp(10), 0, 0, 0) })
}

/** Satırları ince çizgilerle ayıran tek kart. */
fun Context.menuCard(rows: List<View>) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Palette.card, dp(20).toFloat())
    clipToOutline = true
    rows.forEachIndexed { i, row ->
        if (i > 0) addView(
            View(context).apply { setBackgroundColor(Palette.track) },
            LinearLayout.LayoutParams(-1, 1).apply { marginStart = dp(18) },
        )
        addView(row, LinearLayout.LayoutParams(-1, -2))
    }
}

/** Küçük özet kutusu: başlık, büyük değer, alt not. Dokununca [onClick] çalışır. */
fun Context.tile(title: String, color: Int, hint: String, onClick: () -> Unit): Pair<LinearLayout, TextView> {
    val value = label("--", 22f, color, bold = true)
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = tappable(Palette.card, dp(20).toFloat())
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(label(title, 13f, Palette.muted))
        addView(value, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(label(hint, 11f, Palette.muted))
    }
    return box to value
}

/** Adım halkası: hedefe göre dolan yay ve ortada adım sayısı. */
class StepRingView(context: Context) : View(context) {
    var steps: Int? = null
        set(value) { field = value; refresh() }
    var goal: Int = 8000
        set(value) { field = value; refresh() }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val bounds = RectF()

    private fun refresh() {
        contentDescription = "Adım ${steps ?: "yok"}, hedef $goal"
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(200))

    override fun onDraw(canvas: Canvas) {
        val stroke = context.dp(16).toFloat()
        val radius = min(width, height) / 2f - stroke
        val cx = width / 2f
        val cy = height / 2f
        bounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        ring.strokeWidth = stroke
        ring.color = Palette.track
        canvas.drawArc(bounds, 135f, 270f, false, ring)
        val progress = ((steps ?: 0).toFloat() / goal).coerceIn(0f, 1f)
        if (progress > 0f) {
            ring.color = Palette.steps
            canvas.drawArc(bounds, 135f, 270f * progress, false, ring)
        }

        textPaint.color = Palette.text
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = sp(46f)
        canvas.drawText(steps?.toString() ?: "--", cx, cy + sp(10f), textPaint)

        textPaint.color = Palette.muted
        textPaint.typeface = Typeface.DEFAULT
        textPaint.textSize = sp(14f)
        canvas.drawText("adım", cx, cy + sp(34f), textPaint)
        val percent = steps?.let { " · %${it * 100 / goal}" }.orEmpty()
        canvas.drawText("hedef $goal$percent", cx, cy + radius * 1.0f, textPaint)
    }
}

/**
 * Basit çizgi grafik. x değerleri [xMin, xMax] aralığında; iki nokta arası [gap]'ten büyükse
 * çizgi kesilir, yani ölçüm olmayan yerler doldurulmaz.
 */
class LineChartView(context: Context, private val color: Int, private val name: String) : View(context) {
    private var points: List<PointF> = emptyList()
    private var xMin = 0f
    private var xMax = 1f
    private var gap = Float.MAX_VALUE
    private var startLabel = ""
    private var endLabel = ""

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val grid = Paint().apply { color = Palette.track }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    fun set(points: List<PointF>, xMin: Float, xMax: Float, gap: Float, startLabel: String, endLabel: String) {
        this.points = points
        this.xMin = xMin
        this.xMax = xMax
        this.gap = gap
        this.startLabel = startLabel
        this.endLabel = endLabel
        contentDescription = if (points.isEmpty()) "$name grafiği: veri yok" else
            "$name grafiği: en az ${points.minOf { it.y }.toInt()}, en çok ${points.maxOf { it.y }.toInt()}"
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(130))

    override fun onDraw(canvas: Canvas) {
        textPaint.textSize = sp(11f)
        textPaint.color = Palette.muted
        if (points.isEmpty()) {
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("Henüz veri yok", width / 2f, height / 2f, textPaint)
            return
        }
        val left = context.dp(30).toFloat()
        val right = width - context.dp(6).toFloat()
        val top = context.dp(8).toFloat()
        val bottom = height - context.dp(20).toFloat()
        val low = points.minOf { it.y } - 5f
        val high = max(points.maxOf { it.y } + 5f, low + 20f)
        fun px(x: Float) = left + (right - left) * ((x - xMin) / max(xMax - xMin, 1f))
        fun py(y: Float) = bottom - (bottom - top) * ((y - low) / (high - low))

        textPaint.textAlign = Paint.Align.LEFT
        for (value in listOf(high, (high + low) / 2, low)) {
            canvas.drawLine(left, py(value), right, py(value), grid)
            canvas.drawText(String.format(Locale.ROOT, "%.0f", value), 0f, py(value) + sp(4f), textPaint)
        }
        canvas.drawText(startLabel, left, height - sp(3f), textPaint)
        textPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(endLabel, right, height - sp(3f), textPaint)

        line.color = color
        line.strokeWidth = context.dp(2).toFloat()
        path.reset()
        points.forEachIndexed { i, p ->
            if (i == 0 || p.x - points[i - 1].x > gap) path.moveTo(px(p.x), py(p.y))
            else path.lineTo(px(p.x), py(p.y))
        }
        canvas.drawPath(path, line)
        val last = points.last()
        line.strokeWidth = context.dp(6).toFloat()
        canvas.drawPoint(px(last.x), py(last.y), line)
    }
}

/**
 * Kaydı olan günlerin adım sütunları. Aralarda boş takvim günleri gösterilmez.
 * Henüz okunmamış günün değeri null'dır; sütuna dokununca [onSelect] çağrılır.
 */
class DayBarsView(context: Context, private val onSelect: (Int) -> Unit) : View(context) {
    private var labels: List<String> = emptyList()
    private var values: List<Int?> = emptyList()
    private var selected = -1
    private var touched = -1
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun set(labels: List<String>, values: List<Int?>, selected: Int) {
        this.labels = labels
        this.values = values
        this.selected = selected
        contentDescription = "Günlük adım grafiği: ${values.size} gün"
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(150))

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (values.isEmpty()) return false
        val index = (event.x / (width.toFloat() / values.size)).toInt().coerceIn(0, values.size - 1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touched = index
            MotionEvent.ACTION_UP -> if (index == touched) performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (touched in values.indices) onSelect(touched)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        textPaint.textSize = sp(11f)
        textPaint.textAlign = Paint.Align.CENTER
        if (values.isEmpty()) {
            textPaint.color = Palette.muted
            canvas.drawText("Henüz veri yok", width / 2f, height / 2f, textPaint)
            return
        }
        val top = context.dp(22).toFloat()
        val bottom = height - context.dp(20).toFloat()
        val slot = width.toFloat() / values.size
        val highest = max(values.maxOf { it ?: 0 }, 1)
        values.forEachIndexed { i, value ->
            val x = i * slot + slot * 0.2f
            val barHeight = max((bottom - top) * (value ?: 0) / highest, context.dp(3).toFloat())
            bar.color = when {
                i == selected -> Palette.accent
                (value ?: 0) > 0 -> Palette.steps
                else -> Palette.track
            }
            rect.set(x, bottom - barHeight, x + slot * 0.6f, bottom)
            canvas.drawRoundRect(rect, slot * 0.15f, slot * 0.15f, bar)
        }
        // Yer dar olduğu için yalnızca ilk, son ve seçili günün etiketi yazılır.
        fun centre(i: Int) = (i * slot + slot / 2).coerceIn(sp(18f), width - sp(18f))
        textPaint.color = Palette.muted
        for (i in listOf(0, values.size - 1)) {
            val nearSelected = selected >= 0 && abs(centre(i) - centre(selected)) < sp(36f) && i != selected
            if (!nearSelected) canvas.drawText(labels[i], centre(i), height - sp(3f), textPaint)
        }
        if (selected in values.indices) {
            textPaint.color = Palette.text
            canvas.drawText(labels[selected], centre(selected), height - sp(3f), textPaint)
            canvas.drawText(values[selected]?.toString() ?: "…", centre(selected), sp(12f), textPaint)
        }
    }
}

/** Günün 24 saati için sütun grafik. */
class HourBarsView(context: Context, private val color: Int) : View(context) {
    private var values = IntArray(24)
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun set(hourly: IntArray) {
        values = hourly
        contentDescription = "Saatlik adım grafiği: toplam ${hourly.sum()}"
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(120))

    override fun onDraw(canvas: Canvas) {
        val bottom = height - context.dp(20).toFloat()
        val top = context.dp(18).toFloat()
        val slot = width / 24f
        val highest = values.maxOrNull() ?: 0
        for (hour in 0 until 24) {
            val x = hour * slot + slot * 0.18f
            val barHeight = if (highest == 0) 0f else (bottom - top) * values[hour] / highest
            bar.color = if (values[hour] > 0) color else Palette.track
            rect.set(x, bottom - max(barHeight, context.dp(3).toFloat()), x + slot * 0.64f, bottom)
            canvas.drawRoundRect(rect, slot * 0.2f, slot * 0.2f, bar)
        }
        textPaint.color = Palette.muted
        textPaint.textSize = sp(11f)
        textPaint.textAlign = Paint.Align.CENTER
        for (hour in listOf(0, 6, 12, 18, 23)) {
            val x = (hour * slot + slot / 2).coerceIn(sp(8f), width - sp(8f))
            canvas.drawText(String.format(Locale.ROOT, "%02d", hour), x, height - sp(3f), textPaint)
        }
        textPaint.textAlign = Paint.Align.LEFT
        if (highest > 0) canvas.drawText("en yoğun saat: $highest adım", 0f, sp(11f), textPaint)
    }
}
