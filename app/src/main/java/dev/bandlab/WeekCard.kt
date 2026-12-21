package dev.bandlab

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Haftanın bir günü. [steps] null ise o günden adım verisi yok. Nabız değerleri dakikalık
 * kayıtlardan çıkar; hiç ölçüm yoksa üçü de null olur. [partial]: günün dakikaları eksik okundu.
 */
data class WeekDay(
    val date: String,
    val label: String,
    val steps: Int?,
    val heartMin: Int?,
    val heartAverage: Int?,
    val heartMax: Int?,
    val heartMinutes: Int,
    val partial: Boolean,
)

object WeekSummary {
    /** Bugünle biten 7 takvim günü, eskiden yeniye. Kaydı olmayan günler boş kalır. */
    fun lastSeven(days: Map<String, DayData>, now: Long = System.currentTimeMillis()): List<WeekDay> {
        val key = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val short = SimpleDateFormat("EEE d", Locale.forLanguageTag("tr-TR"))
        return (6 downTo 0).map { back ->
            val calendar = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_MONTH, -back)
            }
            val date = key.format(calendar.time)
            val day = days[date]
            val heart = day?.samples.orEmpty().mapNotNull { it.heartRate }
            WeekDay(
                date, short.format(calendar.time), day?.steps,
                heart.minOrNull(), heart.takeIf { it.isNotEmpty() }?.average()?.roundToInt(), heart.maxOrNull(),
                heart.size, day != null && !day.complete,
            )
        }
    }

    fun text(week: List<WeekDay>): String {
        val walked = week.mapNotNull { it.steps }
        val steps = if (walked.isEmpty()) {
            "Adım: kayıt yok"
        } else {
            "Adım: toplam ${walked.sum()} · kayıtlı ${walked.size} günün ortalaması ${walked.average().roundToInt()}\n" +
                "Günlük en az ${walked.minOf { it }}, en çok ${walked.maxOf { it }}"
        }
        val measured = week.filter { it.heartAverage != null }
        val heart = if (measured.isEmpty()) {
            "Nabız: kayıt yok"
        } else {
            // Haftalık ortalama dakika başına eşit ağırlıklıdır (gün ortalamalarının ortalaması değil).
            val minutes = measured.sumOf { it.heartMinutes }
            val average = measured.sumOf { it.heartAverage!!.toLong() * it.heartMinutes } / minutes.toDouble()
            "Nabız: ortalama ${average.roundToInt()} · en az ${measured.minOf { it.heartMin!! }} · " +
                "en çok ${measured.maxOf { it.heartMax!! }} bpm ($minutes dk ölçüm)"
        }
        val partial = week.count { it.partial }
        return steps + "\n" + heart + if (partial > 0) "\n* $partial gün eksik okundu" else ""
    }
}

/** "Haftalık özet" kartı: yazılı özet, günlük adım sütunları ve günlük nabız aralığı. */
class WeekCard(private val activity: Activity) {
    private lateinit var summary: TextView
    private lateinit var stepChart: WeekStepsView
    private lateinit var heartChart: WeekHeartView

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Haftalık özet (son 7 gün)", 14f, Palette.muted))
            summary = label("", 13f, Palette.text)
            addView(summary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(label("Adım", 12f, Palette.muted), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            stepChart = WeekStepsView(context)
            addView(stepChart)
            addView(
                label("Nabız: çubuk en az–en çok, nokta ortalama", 12f, Palette.muted),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) },
            )
            heartChart = WeekHeartView(context)
            addView(heartChart)
        })
    }

    fun render(week: List<WeekDay>) {
        if (!::summary.isInitialized) return
        summary.text = WeekSummary.text(week)
        stepChart.set(week)
        heartChart.set(week)
    }
}

private fun View.textSize(sp: Float) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

private fun WeekDay.axisLabel() = if (partial) "$label*" else label

/** Yedi günün adım sütunları; her sütunun üstünde sayısı, altında günü yazar. */
class WeekStepsView(context: Context) : View(context) {
    private var week: List<WeekDay> = emptyList()
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    fun set(week: List<WeekDay>) {
        this.week = week
        contentDescription = "Haftalık adım grafiği: " +
            week.joinToString(", ") { "${it.label} ${it.steps ?: "yok"}" }
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(140))

    override fun onDraw(canvas: Canvas) {
        if (week.isEmpty()) return
        val top = context.dp(20).toFloat()
        val bottom = height - context.dp(20).toFloat()
        val slot = width.toFloat() / week.size
        val highest = max(week.maxOf { it.steps ?: 0 }, 1)
        text.textSize = textSize(10f)
        week.forEachIndexed { i, day ->
            val centre = i * slot + slot / 2
            val barHeight = max((bottom - top) * (day.steps ?: 0) / highest, context.dp(3).toFloat())
            bar.color = if ((day.steps ?: 0) > 0) Palette.steps else Palette.track
            rect.set(centre - slot * 0.3f, bottom - barHeight, centre + slot * 0.3f, bottom)
            canvas.drawRoundRect(rect, slot * 0.12f, slot * 0.12f, bar)
            text.color = Palette.text
            canvas.drawText(day.steps?.toString() ?: "–", centre, bottom - barHeight - textSize(4f), text)
            text.color = Palette.muted
            canvas.drawText(day.axisLabel(), centre, height - textSize(4f), text)
        }
    }
}

/** Yedi günün nabız aralığı: dikey çubuk en az–en çok, nokta ortalama. Verisiz gün boş kalır. */
class WeekHeartView(context: Context) : View(context) {
    private var week: List<WeekDay> = emptyList()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val grid = Paint().apply { color = Palette.track }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(week: List<WeekDay>) {
        this.week = week
        contentDescription = "Haftalık nabız grafiği: " + week.joinToString(", ") {
            if (it.heartAverage == null) "${it.label} yok"
            else "${it.label} en az ${it.heartMin}, ortalama ${it.heartAverage}, en çok ${it.heartMax}"
        }
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), context.dp(150))

    override fun onDraw(canvas: Canvas) {
        text.textSize = textSize(10f)
        text.color = Palette.muted
        val measured = week.filter { it.heartAverage != null }
        if (measured.isEmpty()) {
            text.textAlign = Paint.Align.CENTER
            canvas.drawText("Henüz nabız verisi yok", width / 2f, height / 2f, text)
            return
        }
        val left = context.dp(26).toFloat()
        val top = context.dp(10).toFloat()
        val bottom = height - context.dp(22).toFloat()
        val low = measured.minOf { it.heartMin!! } - 5f
        val high = max(measured.maxOf { it.heartMax!! } + 5f, low + 20f)
        fun py(value: Float) = bottom - (bottom - top) * ((value - low) / (high - low))
        text.textAlign = Paint.Align.LEFT
        for (value in listOf(high, (high + low) / 2, low)) {
            canvas.drawLine(left, py(value), width.toFloat(), py(value), grid)
            canvas.drawText(value.roundToInt().toString(), 0f, py(value) + textSize(3f), text)
        }
        val slot = (width - left) / week.size
        text.textAlign = Paint.Align.CENTER
        week.forEachIndexed { i, day ->
            val centre = left + i * slot + slot / 2
            text.color = Palette.muted
            canvas.drawText(day.axisLabel(), centre, height - textSize(4f), text)
            val average = day.heartAverage ?: return@forEachIndexed
            line.color = Palette.heart
            line.alpha = 110
            line.strokeWidth = context.dp(8).toFloat()
            canvas.drawLine(centre, py(day.heartMin!!.toFloat()), centre, py(day.heartMax!!.toFloat()), line)
            line.alpha = 255
            canvas.drawCircle(centre, py(average.toFloat()), context.dp(4).toFloat(), line)
            text.color = Palette.text
            canvas.drawText(average.toString(), centre + context.dp(13), py(average.toFloat()) + textSize(3f), text)
        }
    }
}
