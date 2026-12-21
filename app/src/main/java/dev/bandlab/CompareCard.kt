package dev.bandlab

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Uygulamanın karşılaştırma anında gösterdiği bugünkü değerler. */
data class AppTotals(val steps: Int, val distanceMeters: Int?, val activeCalories: Int?, val readAt: String)

/**
 * Uygulamadaki adım ve kaloriyi, kullanıcının bileklik ekranından okuyup yazdığı sayılarla
 * karşılaştırır. İki taraf aynı satırda günlüğe yazılır. Bilekliğe hiçbir şey gönderilmez.
 */
class CompareCard(
    private val activity: Activity,
    private val totals: () -> AppTotals?,
    private val log: (String) -> Unit,
) {
    private val preferences by lazy { activity.getSharedPreferences("compare", Activity.MODE_PRIVATE) }
    private lateinit var result: TextView

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Bileklikle karşılaştır", 14f, Palette.muted))
            result = label(preferences.getString("last", null) ?: "Henüz karşılaştırma yapılmadı.", 13f, Palette.text)
            addView(result, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(
                pill("Bileklikteki sayıları gir", Palette.track, Palette.text) { ask() },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) },
            )
            addView(
                label(
                    "Önce bağlan ve yürümeyi bırak; kayıt dakikada bir yenilenir. Sonra bileklik ekranındaki " +
                        "bugünkü sayıları yaz.",
                    11f, Palette.muted,
                ),
            )
        })
    }

    private fun ask() {
        // Pencere açıldığı andaki değerler alınır; kullanıcı yazarken yenilense de değişmez.
        val app = totals() ?: run {
            result.text = "Bugünün kaydı henüz okunmadı. Önce bağlan."
            return
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(24), activity.dp(8), activity.dp(24), 0)
        }
        form.addView(
            activity.label(
                "Uygulama (${app.readAt}): ${app.steps} adım · ${app.activeCalories ?: "--"} kcal · " +
                    "${app.distanceMeters ?: "--"} m",
                14f,
            ),
        )
        fun field(hint: String) = EditText(activity).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER
            form.addView(this)
        }
        val steps = field("Bileklikteki adım")
        val calories = field("Bileklikteki kalori (kcal), yoksa boş")
        val distance = field("Bileklikteki mesafe (metre), yoksa boş")
        AlertDialog.Builder(activity)
            .setTitle("Bileklik ekranı ne diyor?")
            .setView(form)
            .setPositiveButton("Karşılaştır") { _, _ ->
                compare(
                    app,
                    steps.text.toString().toIntOrNull(),
                    calories.text.toString().toIntOrNull(),
                    distance.text.toString().toIntOrNull(),
                )
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun compare(app: AppTotals, steps: Int?, calories: Int?, distance: Int?) {
        if (steps == null) {
            result.text = "Adım sayısı girilmedi; karşılaştırma yapılmadı."
            return
        }
        val rows = listOfNotNull(
            row("Adım", app.steps, steps, ""),
            calories?.let { band -> app.activeCalories?.let { row("Kalori", it, band, " kcal") } },
            distance?.let { band -> app.distanceMeters?.let { row("Mesafe", it, band, " m") } },
        )
        val time = SimpleDateFormat("d MMM HH:mm", Locale.forLanguageTag("tr-TR")).format(Date())
        val text = "$time · uygulama kaydı ${app.readAt}\n" + rows.joinToString("\n")
        result.text = text
        preferences.edit().putString("last", text).apply()
        log(
            "KARŞILAŞTIRMA uygulama adım=${app.steps} kcal=${app.activeCalories} mesafe=${app.distanceMeters} " +
                "(okundu ${app.readAt}) | bileklik (elle girildi) adım=$steps kcal=$calories mesafe=$distance",
        )
    }

    private fun row(name: String, app: Int, band: Int, unit: String): String {
        val difference = app - band
        val sign = if (difference > 0) "+" else ""
        val percent = if (band > 0) " (%%%.1f)".format(Locale.forLanguageTag("tr-TR"), difference * 100.0 / band) else ""
        return "$name: uygulama $app$unit, bileklik $band$unit, fark $sign$difference$percent"
    }
}
