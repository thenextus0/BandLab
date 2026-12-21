package dev.bandlab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Elle ölçümler ve hangi ölçüm dosyalarının okunduğu; uygulamanın özel klasöründe saklanır. */
class MeasurementStore(context: Context) {
    private val file = File(context.filesDir, "measurements.json")
    private val items = LinkedHashSet<Measurement>()
    private val readFiles = HashSet<String>()

    init {
        runCatching {
            val json = JSONObject(file.readText())
            val rows = json.getJSONArray("items")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val kind = MeasurementKind.of(row.getInt(1)) ?: continue
                items.add(Measurement(row.getLong(0), kind, row.getInt(2)))
            }
            val read = json.getJSONArray("files")
            for (i in 0 until read.length()) readFiles.add(read.getString(i))
        }
    }

    /** Yeniden eskiye. */
    fun all(): List<Measurement> = items.sortedByDescending { it.time }

    fun wasRead(fileKey: String) = fileKey in readFiles

    /** Aynı ölçüm ikinci kez eklenmez. */
    fun add(fileKey: String, measurements: List<Measurement>) {
        items.addAll(measurements)
        readFiles.add(fileKey)
        val rows = JSONArray()
        items.forEach { rows.put(JSONArray().put(it.time).put(it.kind.code).put(it.value)) }
        file.writeText(JSONObject().put("items", rows).put("files", JSONArray(readFiles.toList())).toString())
    }
}
