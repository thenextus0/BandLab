package dev.bandlab

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Telefonda saklanan verinin CSV metni. Yalnızca sağlık kayıtlarını alır: auth key, bileklik
 * adresi ve dosya kimlikleri bu işleve hiç verilmez.
 */
object CsvExport {
    private const val HEADER = "kayit,tarih,saat,adim,mesafe_m,aktif_kcal,nabiz,spo2,stres," +
        "gun_tamam,uyku_dk,derin_dk,hafif_dk,rem_dk,uyanik_dk,uyanma_zamani"

    /** Satır türleri: gun (günlük toplam), dakika, olcum (elle), uyku. Boş hücre: değer yok. */
    fun build(days: List<DayData>, measurements: List<Measurement>, sleep: List<SleepSession>): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val clock = SimpleDateFormat("HH:mm", Locale.ROOT)
        val clockSeconds = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        val full = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val out = StringBuilder(HEADER).append('\n')
        fun row(vararg cells: Any?) {
            val all = cells.map { it?.toString().orEmpty() }
            val width = HEADER.count { it == ',' } + 1
            out.append((all + List(width - all.size) { "" }).joinToString(",")).append('\n')
        }

        val sorted = days.sortedBy { it.date }
        for (day in sorted) {
            row(
                "gun", day.date, null, day.steps, day.distanceMeters, day.activeCalories,
                null, null, null, if (day.complete) "evet" else "hayir",
            )
        }
        for (day in sorted) {
            for (s in day.samples.sortedBy { it.time }) {
                val at = Date(s.time * 1000)
                row(
                    "dakika", date.format(at), clock.format(at), s.steps, s.distanceMeters, s.activeCalories,
                    s.heartRate, s.spo2, s.stress,
                )
            }
        }
        for (m in measurements.sortedBy { it.time }) {
            val at = Date(m.time * 1000)
            fun value(kind: MeasurementKind) = m.value.takeIf { m.kind == kind }
            row(
                "olcum", date.format(at), clockSeconds.format(at), null, null, null,
                value(MeasurementKind.HEART_RATE), value(MeasurementKind.SPO2), value(MeasurementKind.STRESS),
            )
        }
        for (s in sleep.sortedBy { it.bed }) {
            val bed = Date(s.bed * 1000)
            row(
                "uyku", date.format(bed), clock.format(bed), null, null, null, null, null, null, null,
                s.total, s.deep, s.light, s.rem, s.awake, full.format(Date(s.wake * 1000)),
            )
        }
        return out.toString()
    }
}

/** "Dışa aktar" kartı: CSV'yi İndirilenler/BandLab klasörüne yazar ve paylaşım ekranını açar. */
class ExportCard(
    private val activity: Activity,
    private val csv: () -> String,
    private val log: (String) -> Unit,
) {
    private lateinit var status: TextView

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Veriyi dışa aktar", 14f, Palette.muted))
            val params = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
            addView(pill("Dışa aktar (CSV)", Palette.track, Palette.text) { export() }, params)
            status = label("", 12f, Palette.text)
            addView(status)
            addView(
                label(
                    "Dosya sağlık verisi içerir ve İndirilenler/BandLab klasörüne yazılır; " +
                        "paylaştığın uygulama onu okuyabilir.",
                    11f, Palette.muted,
                ),
            )
        })
    }

    private fun export() {
        runCatching {
            val text = csv()
            val name = "bandlab-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date()) + ".csv"
            val uri = save(name, text)
            val rows = text.count { it == '\n' } - 1
            status.text = "Kaydedildi: İndirilenler/BandLab/$name ($rows satır)"
            log("CSV dışa aktarıldı: $name, $rows satır.")
            share(uri)
        }.onFailure {
            status.text = "Dışa aktarılamadı: ${it.message}"
            log("CSV dışa aktarılamadı: ${it.javaClass.simpleName} ${it.message}")
        }
    }

    private fun save(name: String, text: String): Uri {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/BandLab")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("dosya açılamadı")
        runCatching {
            (resolver.openOutputStream(uri) ?: error("dosya açılamadı")).use { it.write(text.toByteArray()) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        }.onFailure {
            resolver.delete(uri, null, null) // yarım kalan kendi dosyamız
            throw it
        }
        return uri
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("BandLab CSV", uri)
        activity.startActivity(Intent.createChooser(send, "CSV'yi paylaş"))
    }
}
