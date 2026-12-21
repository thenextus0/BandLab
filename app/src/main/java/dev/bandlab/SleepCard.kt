package dev.bandlab

import android.app.Activity
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Okunan uyku oturumlarını (en çok 7) listeler. */
class SleepCard(private val activity: Activity) {
    private lateinit var list: TextView

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Uyku", 14f, Palette.muted))
            list = label("", 13f, Palette.text)
            addView(list, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(label("Bileklik geceyi kaydedince bağlanırken okunur.", 11f, Palette.muted))
        })
    }

    fun render(sessions: List<SleepSession>) {
        val day = SimpleDateFormat("d MMM", Locale.forLanguageTag("tr-TR"))
        val clock = SimpleDateFormat("HH:mm", Locale.ROOT)
        list.text = if (sessions.isEmpty()) {
            "Henüz uyku kaydı okunmadı."
        } else {
            sessions.take(7).joinToString("\n\n") { s ->
                val parts = listOfNotNull(
                    s.deep?.let { "derin ${hours(it)}" },
                    s.light?.let { "hafif ${hours(it)}" },
                    s.rem?.let { "REM ${hours(it)}" },
                    s.awake?.let { "uyanık ${hours(it)}" },
                )
                val head = "${day.format(Date(s.wake * 1000))} · ${clock.format(Date(s.bed * 1000))}–" +
                    "${clock.format(Date(s.wake * 1000))} · ${hours(s.total)}"
                if (parts.isEmpty()) head else head + "\n" + parts.joinToString(" · ")
            }
        }
    }

    private fun hours(minutes: Int) = if (minutes >= 60) "${minutes / 60} sa ${minutes % 60} dk" else "$minutes dk"
}
