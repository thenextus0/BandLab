/*
 * Adım hedefini bilekliğe yazma: form ve onay.
 * Copyright (C) Gadgetbridge contributors
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Bilekliğin protokolünde yalnızca adım hedefini yazan bir komut bulunamadı: hedef, boy, kilo,
 * doğum tarihi, cinsiyet ve diğer hedeflerle aynı mesajda gidiyor. Bu yüzden hepsi kullanıcıdan
 * istenir; uygulama kendiliğinden değer uydurmaz ve kendiliğinden göndermez. Bileklikteki eski
 * değerler okunamadığı için yazma geri alınamaz. Girilen kişisel değerler günlüğe yazılmaz.
 */
class GoalCard(
    private val activity: Activity,
    private val session: () -> BandSession?,
    private val appGoal: () -> Int,
    private val log: (String) -> Unit,
) {
    private val preferences by lazy { activity.getSharedPreferences("profile", Activity.MODE_PRIVATE) }
    private lateinit var status: TextView
    private lateinit var button: TextView

    fun addCards(add: (LinearLayout) -> Unit) = with(activity) {
        add(card {
            addView(label("Adım hedefini bilekliğe yaz", 14f, Palette.muted))
            status = label("", 13f, Palette.text)
            addView(status)
            button = pill("Hedefi ve bilgileri hazırla", Palette.track, Palette.text) { askProfile() }
            addView(button, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(
                label(
                    "Bu işlem bilekliğin ayarını değiştirir ve eski değerler okunamadığı için geri alınamaz. " +
                        "Göndermeden önce ayrıca onay istenir.",
                    11f, Palette.muted,
                ),
            )
        })
    }

    fun render() {
        if (!::button.isInitialized) return
        val connected = session() != null
        button.isEnabled = connected
        button.alpha = if (connected) 1f else 0.4f
    }

    fun onReply(replyStatus: Int?) {
        if (!::status.isInitialized) return
        status.text = if (replyStatus == null || replyStatus == 0) {
            "Bileklik yanıt verdi. Hedefin değiştiğini bileklik ekranından kontrol et."
        } else {
            "Bileklik hata döndürdü (durum=$replyStatus)."
        }
    }

    private class Field(val key: String, val title: String, val range: IntRange, val input: EditText)

    private fun askProfile() {
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(24), activity.dp(8), activity.dp(24), 0)
        }
        fun field(key: String, title: String, range: IntRange, initial: Int? = null): Field {
            form.addView(activity.label(title, 12f, Palette.muted))
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                val saved = preferences.getInt(key, -1).takeIf { it >= 0 } ?: initial
                setText(saved?.toString().orEmpty())
            }
            form.addView(input)
            return Field(key, title, range, input)
        }
        val year = Calendar.getInstance().get(Calendar.YEAR)
        val fields = listOf(
            field("steps", "Adım hedefi", 500..50_000, appGoal()),
            field("height", "Boy (cm)", 100..230),
            field("weight", "Kilo (kg)", 25..250),
            field("birthYear", "Doğum yılı", 1920..year - 5),
            field("birthMonth", "Doğum ayı (1-12)", 1..12),
            field("birthDay", "Doğum günü (1-31)", 1..31),
            field("calories", "Kalori hedefi (kcal)", 50..3000),
            field("standing", "Ayakta kalma hedefi (saat)", 1..24),
            field("moving", "Hareket hedefi (dakika)", 1..600),
        )
        // Protokol değerleri: 1 = erkek, 2 = kadın. Görünüm kimlikleri ids.xml'den gelir.
        val male = RadioButton(activity).apply { text = "Erkek"; id = R.id.gender_male }
        val female = RadioButton(activity).apply { text = "Kadın"; id = R.id.gender_female }
        fun genderValue(viewId: Int) = when (viewId) { R.id.gender_male -> 1; R.id.gender_female -> 2; else -> 0 }
        val gender = RadioGroup(activity).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(male)
            addView(female)
        }
        when (preferences.getInt("gender", 0)) {
            1 -> gender.check(R.id.gender_male)
            2 -> gender.check(R.id.gender_female)
        }
        form.addView(activity.label("Cinsiyet (protokolde yalnızca bu iki değer var)", 12f, Palette.muted))
        form.addView(gender)
        val scroll = android.widget.ScrollView(activity).apply { addView(form) }
        AlertDialog.Builder(activity)
            .setTitle("Bilekliğe yazılacak bilgiler")
            .setView(scroll)
            .setPositiveButton("Devam") { _, _ ->
                val values = fields.associate { it.key to it.input.text.toString().toIntOrNull() }
                val wrong = fields.firstOrNull { values[it.key]?.let { v -> v in it.range } != true }
                when {
                    wrong != null -> status.text =
                        "Gönderilmedi: \"${wrong.title}\" ${wrong.range.first}-${wrong.range.last} olmalı."
                    genderValue(gender.checkedRadioButtonId) == 0 -> status.text = "Gönderilmedi: cinsiyet seçilmedi."
                    !validDate(values["birthYear"]!!, values["birthMonth"]!!, values["birthDay"]!!) ->
                        status.text = "Gönderilmedi: doğum tarihi geçersiz."
                    else -> {
                        val all = values.mapValues { it.value!! }
                        val genderCode = genderValue(gender.checkedRadioButtonId)
                        val edit = preferences.edit().putInt("gender", genderCode)
                        all.forEach { (key, value) -> edit.putInt(key, value) }
                        edit.apply()
                        confirm(profile(all, genderCode))
                    }
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun validDate(year: Int, month: Int, day: Int) = runCatching {
        Calendar.getInstance().apply {
            isLenient = false
            clear()
            set(year, month - 1, day)
        }.timeInMillis
    }.isSuccess

    private fun profile(values: Map<String, Int>, gender: Int): BandProfile {
        val now = Calendar.getInstance()
        val month = values.getValue("birthMonth")
        val day = values.getValue("birthDay")
        val beforeBirthday = now.get(Calendar.MONTH) + 1 < month ||
            (now.get(Calendar.MONTH) + 1 == month && now.get(Calendar.DAY_OF_MONTH) < day)
        val age = now.get(Calendar.YEAR) - values.getValue("birthYear") - if (beforeBirthday) 1 else 0
        // Yaş formülü.
        val maxHeart = (if (age <= 40) 220.0 - age else 207 - 0.7 * age).roundToInt()
            .takeIf { it in 100..220 } ?: 175
        return BandProfile(
            heightCm = values.getValue("height"),
            weightKg = values.getValue("weight"),
            birthday = values.getValue("birthYear") * 10_000 + month * 100 + day,
            gender = gender,
            maxHeartRate = maxHeart,
            goalCalories = values.getValue("calories"),
            goalSteps = values.getValue("steps"),
            goalStandingHours = values.getValue("standing"),
            goalMovingMinutes = values.getValue("moving"),
        )
    }

    private fun confirm(p: BandProfile) {
        val summary = "Adım hedefi: ${p.goalSteps}\nBoy: ${p.heightCm} cm · Kilo: ${p.weightKg} kg\n" +
            "Doğum: %02d.%02d.%d".format(p.birthday % 100, p.birthday / 100 % 100, p.birthday / 10_000) +
            " · ${if (p.gender == 1) "Erkek" else "Kadın"}\nEn yüksek nabız (yaştan): ${p.maxHeartRate}\n" +
            "Kalori: ${p.goalCalories} kcal · Ayakta: ${p.goalStandingHours} saat · " +
            "Hareket: ${p.goalMovingMinutes} dk\n\n" +
            "Bunlar bileklikteki mevcut değerlerin üstüne yazılır. Eski değerler okunamadığı için " +
            "geri alınamaz."
        AlertDialog.Builder(activity)
            .setTitle("Bilekliğe yazılsın mı?")
            .setMessage(summary)
            .setPositiveButton("Bilekliğe yaz") { _, _ ->
                if (session()?.sendProfile(p) == true) {
                    status.text = "Gönderildi, bilekliğin yanıtı bekleniyor…"
                    log("Kullanıcı onayladı: adım hedefi ${p.goalSteps} ve kullanıcı bilgisi gönderildi.")
                } else {
                    status.text = "Gönderilemedi: bileklik bağlı değil."
                }
            }
            .setNegativeButton("Vazgeç", null)
            .show()
    }
}
