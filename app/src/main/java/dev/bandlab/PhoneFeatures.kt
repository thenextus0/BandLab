package dev.bandlab

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

private const val MUSIC_POLL_MS = 3_000L
private const val MUSIC_AFTER_BUTTON_MS = 600L
private const val WEATHER_FRESH_MS = 30 * 60_000L
private const val WEATHER_REPEAT_MS = 60_000L

/**
 * Bilekliğe veri gönderen özellikler: bildirim, müzik kumandası ve hava durumu.
 * [session] yalnızca doğrulanmış, açık oturum varsa onu döndürür.
 */
@SuppressLint("SetTextI18n")
class PhoneFeatures(
    private val activity: Activity,
    private val session: () -> BandSession?,
    private val log: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val preferences = activity.getSharedPreferences("bandlab", Activity.MODE_PRIVATE)
    private val media = PhoneMedia(activity)

    private lateinit var testButton: TextView
    private lateinit var forwardButton: TextView
    private lateinit var forwardStatus: TextView
    private lateinit var musicButton: TextView
    private lateinit var musicStatus: TextView
    private lateinit var cityButton: TextView
    private lateinit var weatherButton: TextView
    private lateinit var weatherStatus: TextView

    private var forwarding
        get() = preferences.getBoolean("forwardNotifications", false)
        set(value) = preferences.edit().putBoolean("forwardNotifications", value).apply()
    private var musicEnabled
        get() = preferences.getBoolean("music", true)
        set(value) = preferences.edit().putBoolean("music", value).apply()

    private var forwardedCount = 0
    private var testId = 1000

    /** Bileklik bu bağlantıda müzik sorduysa true; ancak o zaman değişiklikler gönderilir. */
    private var musicWanted = false
    private var lastMusic: MusicState? = null

    private var report: WeatherReport? = null
    private var weatherLoading = false
    private var weatherSentAt = 0L

    private fun city(): City? {
        val name = preferences.getString("cityName", null) ?: return null
        val latitude = preferences.getString("cityLatitude", null)?.toDoubleOrNull() ?: return null
        val longitude = preferences.getString("cityLongitude", null)?.toDoubleOrNull() ?: return null
        return City(name, latitude, longitude)
    }

    fun attach() {
        PhoneNotifications.sink = { notification ->
            val sent = forwarding && session()?.sendNotification(notification) == true
            if (sent) {
                forwardedCount++
                render()
            }
            sent
        }
    }

    fun detach() {
        PhoneNotifications.sink = null
        main.removeCallbacks(pollMusic)
    }


    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Bildirimler", 14f, Palette.muted))
            testButton = pill("Test bildirimi gönder", Palette.track, Palette.text) { askNotification() }
            addView(testButton, spaced())
            forwardButton = pill("", Palette.track, Palette.text) { toggleForwarding() }
            addView(forwardButton, spaced())
            forwardStatus = label("", 11f, Palette.muted)
            addView(forwardStatus, spaced())
        })
        add(card {
            addView(label("Müzik kumandası", 14f, Palette.muted))
            musicButton = pill("", Palette.track, Palette.text) {
                musicEnabled = !musicEnabled
                lastMusic = null
                render()
            }
            addView(musicButton, spaced())
            musicStatus = label("Bağlıyken bileklikte müzik ekranını aç.", 12f, Palette.muted)
            addView(musicStatus, spaced())
        })
        add(card {
            addView(label("Hava durumu", 14f, Palette.muted))
            cityButton = pill("", Palette.track, Palette.text) { askCity() }
            addView(cityButton, spaced())
            weatherButton = pill("Bilekliğe gönder", Palette.track, Palette.text) { sendWeather(manual = true) }
            addView(weatherButton, spaced())
            weatherStatus = label("", 12f, Palette.muted)
            addView(weatherStatus, spaced())
            addView(label("Veri: Open-Meteo.com. Dışarıya yalnızca seçtiğin şehir gider; telefon konumu kullanılmaz.", 11f, Palette.muted), spaced())
        })
    }

    private fun spaced() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(8) }

    /** Bağlantı durumu ya da ayarlar değişince çağrılır. */
    fun render() {
        if (!::weatherStatus.isInitialized) return
        val connected = session() != null
        fun enable(view: TextView, enabled: Boolean) {
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.4f
        }
        enable(testButton, connected)
        enable(weatherButton, connected && city() != null && !weatherLoading)

        val access = PhoneNotifications.hasAccess(activity)
        forwardButton.text = "Telefon bildirimlerini aktar: ${if (forwarding && access) "Açık" else "Kapalı"}"
        forwardStatus.text = when {
            !access -> "Aktarım ve şarkı adı için Android'in \"bildirim erişimi\" izni gerekiyor."
            forwarding -> "Bağlıyken yeni bildirimler bilekliğe gider ($forwardedCount iletildi). İçerik saklanmaz."
            else -> "Bildirim erişimi verildi."
        }
        musicButton.text = "Bileklikten müzik kontrolü: ${if (musicEnabled) "Açık" else "Kapalı"}"
        cityButton.text = city()?.let { "Şehir: ${it.name}" } ?: "Şehir seç"
    }


    private fun askNotification() {
        val input = EditText(activity).apply {
            setText("BandLab'dan merhaba!")
            filters = arrayOf(InputFilter.LengthFilter(200))
            selectAll()
        }
        AlertDialog.Builder(activity)
            .setTitle("Bilekliğe gönderilecek metin")
            .setView(input)
            .setPositiveButton("Gönder") { _, _ ->
                val text = input.text.toString().ifBlank { "BandLab'dan merhaba!" }
                val sent = session()?.sendNotification(
                    BandNotification(testId++, "BandLab", activity.packageName, "BandLab", text),
                ) == true
                forwardStatus.text = if (sent) "Test bildirimi gönderildi; bilekliğe bak." else "Bağlantı yok, gönderilemedi."
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun toggleForwarding() {
        if (PhoneNotifications.hasAccess(activity)) {
            forwarding = !forwarding
            return render()
        }
        AlertDialog.Builder(activity)
            .setTitle("Bildirim erişimi")
            .setMessage(
                "Bu izni verirsen BandLab telefonundaki TÜM bildirimleri okuyabilir (mesajlar ve doğrulama " +
                    "kodları dahil). Aktarım açıkken ve bileklik bağlıyken bunlar bilekliğe gönderilir. " +
                    "BandLab içeriği saklamaz, günlüğe yazmaz, internete göndermez. İzni aynı ekrandan geri alabilirsin.",
            )
            .setPositiveButton("Ayarları aç") { _, _ ->
                forwarding = true
                try {
                    activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    forwardStatus.text = "Ayar ekranı açılamadı."
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }


    fun onMusicRequest() {
        if (!musicEnabled) return
        musicWanted = true
        lastMusic = null
        pushMusic()
        main.removeCallbacks(pollMusic)
        main.postDelayed(pollMusic, MUSIC_POLL_MS)
    }

    fun onMusicButton(button: MusicButton, volume: Int) {
        if (!musicEnabled) return
        media.press(button, volume)
        musicStatus.text = "Bileklikten: ${button.title} · ${time()}"
        main.postDelayed({ pushMusic() }, MUSIC_AFTER_BUTTON_MS)
    }

    private val pollMusic: Runnable = object : Runnable {
        override fun run() {
            if (!musicWanted || session() == null) return
            pushMusic()
            main.postDelayed(this, MUSIC_POLL_MS)
        }
    }

    /** Yalnızca durum, ses, şarkı ya da sanatçı değiştiyse gönderir. */
    private fun pushMusic() {
        if (!musicEnabled || !musicWanted) return
        val state = media.state()
        if (state.copy(position = 0) == lastMusic?.copy(position = 0)) return
        if (session()?.sendMusic(state) == true) lastMusic = state
    }

    /** Oturum kapandığında. */
    fun onDisconnected() {
        musicWanted = false
        lastMusic = null
        main.removeCallbacks(pollMusic)
    }


    private fun askCity() {
        val input = EditText(activity).apply {
            hint = "Örn. Ankara"
            setText(city()?.name.orEmpty())
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(60))
        }
        AlertDialog.Builder(activity)
            .setTitle("Şehir (Open-Meteo'ya gönderilir)")
            .setView(input)
            .setPositiveButton("Ara") { _, _ -> findCity(input.text.toString()) }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun findCity(query: String) {
        if (query.isBlank()) return
        weatherStatus.text = "Şehir aranıyor…"
        thread {
            val result = runCatching { WeatherSource.findCity(query) }
            main.post {
                val found = result.getOrNull()
                if (found == null) {
                    weatherStatus.text = if (result.isFailure) "İnternete ulaşılamadı." else "Şehir bulunamadı."
                    return@post
                }
                preferences.edit()
                    .putString("cityName", found.name)
                    .putString("cityLatitude", found.latitude.toString())
                    .putString("cityLongitude", found.longitude.toString())
                    .apply()
                report = null
                render()
                sendWeather(manual = true)
            }
        }
    }

    /** Bilekliğin isteğine verilen yanıtlar dakikada birle sınırlıdır. */
    fun onWeatherRequest() {
        if (System.currentTimeMillis() - weatherSentAt >= WEATHER_REPEAT_MS) sendWeather(manual = false)
    }

    private fun sendWeather(manual: Boolean) {
        val city = city() ?: return
        val cached = report
        if (cached != null && !manual && System.currentTimeMillis() - cached.time * 1000 < WEATHER_FRESH_MS) {
            return deliver(cached)
        }
        if (weatherLoading) return
        weatherLoading = true
        weatherStatus.text = "Hava durumu alınıyor…"
        render()
        thread {
            val result = runCatching { WeatherSource.fetch(city) }
            main.post {
                weatherLoading = false
                render()
                result.onSuccess {
                    report = it
                    deliver(it)
                }.onFailure {
                    log("Hava durumu alınamadı: ${it.javaClass.simpleName}")
                    weatherStatus.text = "Hava durumu alınamadı (internet?)."
                }
            }
        }
    }

    private fun deliver(report: WeatherReport) {
        val sent = session()?.sendWeather(report) == true
        if (sent) weatherSentAt = System.currentTimeMillis()
        val today = report.days.firstOrNull()?.let { " (${it.min}° / ${it.max}°)" }.orEmpty()
        weatherStatus.text = "${report.city}: ${report.temperature}°C, ${WeatherSource.describe(report.code)}$today\n" +
            if (sent) "Bilekliğe gönderildi · ${time()}" else "Bağlantı yok, gönderilemedi."
    }

    private fun time() = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
}
