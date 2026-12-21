package dev.bandlab

import android.content.Context
import android.util.Log
import android.bluetooth.le.ScanResult
import android.annotation.SuppressLint
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Günlük hem logcat'e hem de adb ile okunabilen bir dosyaya yazılır. */
object BandLog {
    fun write(context: Context, line: String) {
        Log.i("BANDLAB", line)
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        runCatching { File(context.getExternalFilesDir(null), "bandlab-log.txt").appendText("$stamp $line\n") }
    }
}

@SuppressLint("MissingPermission")
fun nameOf(result: ScanResult): String = result.scanRecord?.deviceName ?: result.device.name ?: "(isimsiz)"

fun looksLikeBand(name: String) =
    listOf("band", "xiaomi", "redmi", "mi ").any { name.contains(it, ignoreCase = true) }
