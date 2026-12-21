package dev.bandlab

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import kotlin.math.roundToInt

data class City(val name: String, val latitude: Double, val longitude: Double)

/**
 * Hava verisi Open-Meteo'dan alınır (anahtar istemez; veri CC BY 4.0, https://open-meteo.com).
 * Dışarıya yalnızca kullanıcının yazdığı şehir adı ve o şehrin koordinatı gider; telefonun konumu kullanılmaz.
 * Çağrılar ağda beklediği için ana iş parçacığında yapılmaz.
 */
object WeatherSource {
    fun findCity(query: String): City? {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val json = get("https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=tr&format=json")
        val first = json.optJSONArray("results")?.optJSONObject(0) ?: return null
        return City(first.getString("name"), first.getDouble("latitude"), first.getDouble("longitude"))
    }

    fun fetch(city: City): WeatherReport {
        val json = get(
            "https://api.open-meteo.com/v1/forecast?latitude=${city.latitude}&longitude=${city.longitude}" +
                "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,surface_pressure" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max" +
                "&forecast_days=6&timeformat=unixtime&timezone=auto",
        )
        val current = json.getJSONObject("current")
        val daily = json.getJSONObject("daily")
        val days = (0 until daily.getJSONArray("time").length()).map { i ->
            WeatherDay(
                code = xiaomiCode(daily.getJSONArray("weather_code").getInt(i)),
                min = daily.getJSONArray("temperature_2m_min").getDouble(i).roundToInt(),
                max = daily.getJSONArray("temperature_2m_max").getDouble(i).roundToInt(),
                sunrise = daily.getJSONArray("sunrise").getLong(i),
                sunset = daily.getJSONArray("sunset").getLong(i),
            )
        }
        return WeatherReport(
            city = city.name,
            time = System.currentTimeMillis() / 1000,
            code = xiaomiCode(current.getInt("weather_code")),
            temperature = current.getDouble("temperature_2m").roundToInt(),
            humidity = current.getDouble("relative_humidity_2m").roundToInt(),
            windBeaufort = beaufort(current.getDouble("wind_speed_10m")),
            windDirection = current.getDouble("wind_direction_10m").roundToInt(),
            uv = daily.getJSONArray("uv_index_max").optDouble(0, 0.0).roundToInt(),
            pressure = current.getDouble("surface_pressure").toFloat(),
            days = days,
        )
    }

    private fun get(address: String): JSONObject {
        val connection = URI(address).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("User-Agent", "BandLab")
        try {
            check(connection.responseCode == 200) { "sunucu ${connection.responseCode} döndü" }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    /** km/sa -> Beaufort. */
    private fun beaufort(speed: Double): Int {
        val limits = doubleArrayOf(1.0, 6.0, 12.0, 20.0, 29.0, 39.0, 50.0, 62.0, 75.0, 89.0, 103.0, 118.0)
        val index = limits.indexOfFirst { speed < it }
        return if (index < 0) 12 else index
    }

    /** WMO hava kodu -> Xiaomi simge kodu. 33'ün üstü bazı cihazlarda çökmeye yol açıyormuş. */
    private fun xiaomiCode(wmo: Int) = when (wmo) {
        0 -> 0               // açık
        1, 2 -> 1            // parçalı bulutlu
        3 -> 2               // kapalı
        45, 48 -> 18         // sis
        51, 53, 55, 61 -> 7  // çisenti, hafif yağmur
        63 -> 8
        65 -> 10
        56, 57, 66, 67 -> 19 // dondurucu yağmur
        71, 77 -> 14
        73 -> 15
        75 -> 16
        80, 81 -> 3          // sağanak
        82 -> 9
        85, 86 -> 13
        95 -> 4              // gök gürültülü
        96, 99 -> 5          // dolu
        else -> 0
    }

    fun describe(code: Int) = when (code) {
        0 -> "Açık"
        1 -> "Parçalı bulutlu"
        2 -> "Kapalı"
        3, 9 -> "Sağanak"
        4 -> "Gök gürültülü"
        5 -> "Dolu"
        7, 8, 10 -> "Yağmurlu"
        13, 14, 15, 16 -> "Karlı"
        18 -> "Sisli"
        19 -> "Dondurucu yağmur"
        else -> "Hava kodu $code"
    }
}
