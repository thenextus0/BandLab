package dev.bandlab

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Bilekliğin alarmlarını listeler ve yeni alarm kurar. Alarm silme/düzenleme bilerek yoktur:
 * mevcut alarmlar bileklikten (ya da Mi Fitness'tan) yönetilir.
 */
class AlarmCard(
    private val activity: Activity,
    private val session: () -> BandSession?,
    private val log: (String) -> Unit,
) {
    private lateinit var status: TextView
    private lateinit var readButton: TextView
    private lateinit var createButton: TextView
    private var full = false

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Alarm", 14f, Palette.muted))
            status = label("Bağlanınca \"Alarmları oku\" ile liste gelir.", 13f, Palette.text)
            addView(status, spaced())
            readButton = pill("Alarmları oku", Palette.track, Palette.text) {
                if (session()?.requestAlarms() != true) status.text = "Bileklik bağlı değil."
            }
            addView(readButton, spaced())
            createButton = pill("Yeni alarm kur", Palette.track, Palette.text) { pickTime() }
            addView(createButton, spaced())
            addView(label("Yalnızca yeni alarm ekler; alarm silmez ya da değiştirmez.", 11f, Palette.muted))
        })
    }

    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(8) }

    fun render() {
        val connected = session() != null
        readButton.isEnabled = connected
        readButton.alpha = if (connected) 1f else 0.4f
        val canCreate = connected && !full
        createButton.isEnabled = canCreate
        createButton.alpha = if (canCreate) 1f else 0.4f
    }

    fun onAlarms(alarms: List<BandAlarm>, max: Int) {
        full = max > 0 && alarms.size >= max
        status.text = if (alarms.isEmpty()) {
            "Bilekte alarm yok (en çok $max)."
        } else {
            alarms.sortedBy { it.hour * 60 + it.minute }.joinToString("\n") { describe(it) } + "\n(en çok $max)"
        }
        render()
    }

    private fun describe(alarm: BandAlarm): String {
        val time = "%02d:%02d".format(alarm.hour, alarm.minute)
        val repeat = when (alarm.repeat) {
            REPEAT_ONCE -> "bir kez"
            REPEAT_DAILY -> "her gün"
            REPEAT_WEEKLY -> days(alarm.days)
            else -> "tekrar ${alarm.repeat}"
        }
        return "$time · $repeat · ${if (alarm.enabled) "açık" else "kapalı"}"
    }

    private fun days(mask: Int): String = when (mask) {
        WEEKDAYS -> "hafta içi"
        WEEKEND -> "hafta sonu"
        127 -> "her gün"
        else -> listOf("Pzt", "Sal", "Çar", "Per", "Cum", "Cmt", "Paz")
            .filterIndexed { i, _ -> mask and (1 shl i) != 0 }.joinToString(" ")
    }

    private fun pickTime() {
        TimePickerDialog(activity, { _, hour, minute -> pickRepeat(hour, minute) }, 7, 0, true).show()
    }

    private fun pickRepeat(hour: Int, minute: Int) {
        val options = listOf(
            "Bir kez" to (REPEAT_ONCE to 0),
            "Her gün" to (REPEAT_DAILY to 0),
            "Hafta içi" to (REPEAT_WEEKLY to WEEKDAYS),
            "Hafta sonu" to (REPEAT_WEEKLY to WEEKEND),
        )
        AlertDialog.Builder(activity)
            .setTitle("%02d:%02d alarmı: tekrar".format(hour, minute))
            .setItems(options.map { it.first }.toTypedArray()) { _, index ->
                val (repeat, days) = options[index].second
                if (session()?.createAlarm(hour, minute, repeat, days) == true) {
                    status.text = "Alarm kuruldu, liste yenileniyor…"
                } else {
                    status.text = "Alarm kurulamadı: bileklik bağlı değil."
                }
                log("Alarm kurma istendi.")
            }
            .show()
    }
}
