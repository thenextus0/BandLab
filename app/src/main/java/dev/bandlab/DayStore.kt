package dev.bandlab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Okunmuş bir gün. [closed]: okunduğunda daha yeni bir günün kaydı vardı,
 * yani bu günün verisi artık değişmez ve yeniden okumaya gerek yok.
 */
data class StoredDay(val day: DayData, val readAt: String, val closed: Boolean) {
    val isFinal get() = day.complete && closed
}

/** Okunan günler, uygulamanın özel klasöründe gün başına bir JSON dosyası olarak saklanır. */
class DayStore(context: Context) {
    private val folder = File(context.filesDir, "days")

    fun load(): Map<String, StoredDay> =
        folder.listFiles { file -> file.extension == "json" }.orEmpty()
            .mapNotNull { runCatching { read(it.readText()) }.getOrNull() }
            .associateBy { it.day.date }

    fun save(stored: StoredDay) {
        folder.mkdirs()
        val day = stored.day
        val samples = JSONArray()
        day.samples.forEach {
            samples.put(
                JSONArray()
                    .put(it.time).put(it.steps).put(it.distanceMeters).put(it.activeCalories)
                    .put(it.heartRate ?: 0).put(it.spo2 ?: 0).put(it.stress ?: 0),
            )
        }
        val json = JSONObject()
            .put("date", day.date)
            .put("summarySteps", day.summarySteps ?: -1)
            .put("complete", day.complete)
            .put("readAt", stored.readAt)
            .put("closed", stored.closed)
            .put("samples", samples)
        File(folder, "${day.date}.json").writeText(json.toString())
    }

    private fun read(text: String): StoredDay {
        val json = JSONObject(text)
        val array = json.getJSONArray("samples")
        val samples = (0 until array.length()).map { index ->
            val row = array.getJSONArray(index)
            // Ölçümlerde 0, "ölçüm yok" demektir.
            fun measured(column: Int) = row.getInt(column).takeIf { it > 0 }
            MinuteSample(
                row.getLong(0), row.getInt(1), row.getInt(2), row.getInt(3),
                measured(4), measured(5), measured(6),
            )
        }
        val day = DayData(
            json.getString("date"),
            json.getInt("summarySteps").takeIf { it >= 0 },
            samples,
            json.getBoolean("complete"),
        )
        return StoredDay(day, json.getString("readAt"), json.getBoolean("closed"))
    }
}
