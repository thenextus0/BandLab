/*
 * Bildirim, müzik, hava durumu ve alarm mesajları.
 * Copyright (C) Gadgetbridge contributors
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 *
 * Silme komutları (bildirim, konum, alarm vb.) bilerek yoktur.
 */
package dev.bandlab

import dev.bandlab.Proto.blob
import dev.bandlab.Proto.num
import dev.bandlab.Proto.sub
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

const val TYPE_NOTIFICATION = 7
const val TYPE_WEATHER = 10
const val TYPE_SCHEDULE = 17
const val TYPE_MUSIC = 18

/** Kullanıcı bilgisi, sağlık komut tipinin 0 numaralı alt tipidir. */
const val TYPE_USER_INFO = 8
const val CMD_USER_INFO_SET = 0

const val CMD_ALARMS_GET = 0
const val CMD_ALARMS_CREATE = 1

/** Alarm tekrarı: bir kez, her gün ya da seçilen haftanın günleri. */
const val REPEAT_ONCE = 0
const val REPEAT_DAILY = 1
const val REPEAT_WEEKLY = 5

/** Haftalık tekrarın gün bitleri: pazartesi 1, salı 2, ... cumartesi 32, pazar 64. */
const val WEEKDAYS = 31
const val WEEKEND = 96

const val CMD_NOTIFICATION_SEND = 0

const val CMD_MUSIC_GET = 0
const val CMD_MUSIC_SEND = 1
const val CMD_MUSIC_BUTTON = 2

const val CMD_WEATHER_CURRENT = 0
const val CMD_WEATHER_DAILY = 1
const val CMD_WEATHER_CONDITIONS_REQUEST = 3
const val CMD_WEATHER_ADD_LOCATION = 7

/** Bilekliğin alarm listesindeki bir kayıt. [id] bileklikte 1'den başlar. */
data class BandAlarm(val id: Int, val hour: Int, val minute: Int, val enabled: Boolean, val repeat: Int, val days: Int)

/** Bilekliğe gönderilen bildirim. */
data class BandNotification(val id: Int, val app: String, val packageName: String, val title: String, val body: String)

/** Bilekliğe yazılan kullanıcı bilgisi ve hedefler (tek mesajda gider). [gender] 1 erkek, 2 kadın. */
data class BandProfile(
    val heightCm: Int,
    val weightKg: Int,
    val birthday: Int, // YYYYAAGG
    val gender: Int,
    val maxHeartRate: Int,
    val goalCalories: Int,
    val goalSteps: Int,
    val goalStandingHours: Int,
    val goalMovingMinutes: Int,
)

/** Metni en çok [limit] karaktere indirir; emojileri ortadan bölmez. */
fun String.clip(limit: Int): String {
    if (length <= limit) return this
    var end = limit - 1
    if (Character.isHighSurrogate(this[end - 1])) end--
    return substring(0, end) + "…"
}

/** 0 çalan yok, 1 çalıyor, 2 duraklatıldı. [position] ve [duration] saniyedir. */
data class MusicState(
    val state: Int,
    val volume: Int,
    val track: String,
    val artist: String,
    val position: Int,
    val duration: Int,
)

enum class MusicButton(val title: String) { PLAY("Oynat"), PAUSE("Duraklat"), PREVIOUS("Önceki"), NEXT("Sonraki"), VOLUME("Ses") }

data class WeatherDay(val code: Int, val min: Int, val max: Int, val sunrise: Long, val sunset: Long)

/** Sıcaklıklar °C, rüzgâr Beaufort, basınç hPa, zamanlar saniye. [code] Xiaomi hava kodudur. */
data class WeatherReport(
    val city: String,
    val time: Long,
    val code: Int,
    val temperature: Int,
    val humidity: Int,
    val windBeaufort: Int,
    val windDirection: Int,
    val uv: Int,
    val pressure: Float,
    val days: List<WeatherDay>,
) {
    val locationKey: String get() = "accu:${Math.floorMod(city.hashCode(), 1_000_000)}"
}

object BandMessages {
    fun notification(notification: BandNotification, now: Long = System.currentTimeMillis()) =
        XiaomiAuth.command(TYPE_NOTIFICATION, CMD_NOTIFICATION_SEND) {
            message(9) { // Command.notification
                message(3) { // Notification.notification2
                    message(1) { // Notification2.notification3
                        string(1, notification.packageName)
                        string(2, notification.app)
                        string(3, notification.title)
                        string(4, "")
                        string(5, notification.body)
                        string(6, SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT).format(Date(now)))
                        int(7, notification.id)
                    }
                }
            }
        }

    fun music(state: MusicState) = XiaomiAuth.command(TYPE_MUSIC, CMD_MUSIC_SEND) {
        message(20) { // Command.music
            message(1) { // Music.musicInfo
                int(1, state.state)
                int(2, state.volume)
                if (state.state != 0) {
                    string(4, state.track)
                    string(5, state.artist)
                    int(6, state.position)
                    int(7, state.duration)
                }
            }
        }
    }

    /** Bileklikte basılan müzik düğmesi ve (ses için) istenen düzey. */
    fun musicButton(command: Map<Int, Any>): Pair<MusicButton, Int>? {
        val key = command.sub(20)?.sub(2) ?: return null
        val button = when (key.num(1) ?: 0) {
            0 -> MusicButton.PLAY
            1 -> MusicButton.PAUSE
            3 -> MusicButton.PREVIOUS
            4 -> MusicButton.NEXT
            5 -> MusicButton.VOLUME
            else -> return null
        }
        return button to (key.num(2) ?: 0)
    }

    /** Kullanıcı bilgisi mesajı: health (tip 8), alt tip 0. */
    fun userInfo(profile: BandProfile) = XiaomiAuth.command(TYPE_USER_INFO, CMD_USER_INFO_SET) {
        message(10) { // Command.health
            message(1) { // Health.userInfo
                int(1, profile.heightCm)
                float(2, profile.weightKg.toFloat())
                int(3, profile.birthday)
                int(4, profile.gender)
                int(5, profile.maxHeartRate)
                int(6, profile.goalCalories)
                int(7, profile.goalSteps)
                int(9, profile.goalStandingHours)
                int(11, profile.goalMovingMinutes)
            }
        }
    }

    fun alarmsGet() = XiaomiAuth.command(TYPE_SCHEDULE, CMD_ALARMS_GET)

    /** Yeni alarm ekler; var olan alarmlara dokunmaz. Bileklik numarayı kendisi verir. */
    fun alarmCreate(hour: Int, minute: Int, repeat: Int, days: Int) =
        XiaomiAuth.command(TYPE_SCHEDULE, CMD_ALARMS_CREATE) {
            message(19) { // Command.schedule
                message(2) { // Schedule.createAlarm (AlarmDetails)
                    message(2) { // time
                        int(1, hour)
                        int(2, minute)
                    }
                    int(3, repeat)
                    if (repeat == REPEAT_WEEKLY) int(4, days)
                    int(5, 1) // etkin
                    int(7, 2) // 2 normal, 1 akıllı uyandırma
                }
            }
        }

    /** Alarm listesi yanıtı: (alarmlar, bileklikteki en çok alarm sayısı). */
    fun alarms(command: Map<Int, Any>): Pair<List<BandAlarm>, Int>? {
        val list = command.sub(19)?.blob(1) ?: return null // Schedule.alarms
        val max = Proto.parse(list).num(2) ?: 0
        val alarms = Proto.repeated(list, 1).mapNotNull { raw ->
            val alarm = Proto.parse(raw)
            val id = alarm.num(1) ?: return@mapNotNull null
            val details = alarm.sub(2) ?: return@mapNotNull null
            val time = details.sub(2) ?: return@mapNotNull null
            BandAlarm(id, time.num(1) ?: 0, time.num(2) ?: 0, details.num(5) == 1, details.num(3) ?: 0, details.num(4) ?: 0)
        }
        return alarms to max
    }

    fun weatherAddLocation(report: WeatherReport) = XiaomiAuth.command(TYPE_WEATHER, CMD_WEATHER_ADD_LOCATION) {
        message(12) {
            message(5) {
                string(1, report.locationKey)
                string(2, report.city)
            }
        }
    }

    fun weatherCurrent(report: WeatherReport) = XiaomiAuth.command(TYPE_WEATHER, CMD_WEATHER_CURRENT) {
        message(12) { // Command.weather
            message(1) { // Weather.current
                message(1) { metadata(report) }
                int(2, report.code)
                message(3) { unitValue("℃", report.temperature) }
                message(4) { unitValue("%", report.humidity) }
                message(5) { unitValue(report.windDirection.toString(), report.windBeaufort) }
                message(6) { unitValue("", report.uv) }
                message(7) { unitValue("Unknown", 0) }
                message(8) { } // uyarı yok
                float(9, report.pressure * 100f)
            }
        }
    }

    fun weatherDaily(report: WeatherReport) = XiaomiAuth.command(TYPE_WEATHER, CMD_WEATHER_DAILY) {
        message(12) {
            message(2) { // Weather.forecast
                message(1) { metadata(report) }
                message(2) { // entries
                    report.days.forEach { day ->
                        message(1) {
                            message(1) { unitValue("Unknown", 0) }
                            message(2) { range(day.code, day.code) }
                            message(3) { range(day.max, day.min) } // sıra: yüksek, düşük
                            string(4, "℃")
                            message(5) {
                                string(1, isoTime(day.sunrise))
                                string(2, isoTime(day.sunset))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun Proto.Writer.metadata(report: WeatherReport) {
        string(1, isoTime(report.time))
        string(2, "")
        string(3, report.city)
        string(4, report.locationKey)
        int(5, 1)
    }

    private fun Proto.Writer.unitValue(unit: String, value: Int) {
        string(1, unit)
        sint(2, value)
    }

    private fun Proto.Writer.range(from: Int, to: Int) {
        sint(1, from)
        sint(2, to)
    }

    /** 2026-11-27T14:05:00+03:00 */
    private fun isoTime(seconds: Long) =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date(seconds * 1000))
}
