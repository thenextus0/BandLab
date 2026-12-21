# BandLab

Xiaomi Smart Band 8 Active'i kendi Android uygulamamızla kullanıyoruz. Veriler Bluetooth Low Energy (BLE) üzerinden doğrudan bileklikten okunuyor.

Bu proje Buğra Erkorkmaz ve Yakuphan Üslü tarafından yapılmıştır.

## Neler yapıyor

- Pil, canlı nabız, saat ayarlama
- Günlük adım, mesafe, kalori; nabız ve adım grafikleri
- Geçmiş günler, haftalık özet, CSV dışa aktarma
- Elle yapılan nabız, SpO2 ve stres ölçümleri
- Uyku kayıtları (gerçek bir uyku dosyasıyla henüz denenmedi)
- Adım hedefi, alarm, bildirim, müzik kumandası, hava durumu, saat yüzü

## Nasıl yaptık

1. **Doğrulama:** Bileklik 16 baytlık bir anahtar ister. Doğrulama HMAC-SHA256 ile, sonraki şifreli mesajlar AES-CCM ile yapılır.
2. **Veri:** Mesajlar protobuf biçimindedir. Okunan günler telefonda saklanır.

| Dosya | Görevi |
|---|---|
| `BandSession.kt` | BLE bağlantısı ve paketler |
| `XiaomiProtocol.kt` | Doğrulama ve şifreleme |
| `*Records.kt` | Bileklik dosyalarını çözme |
| `MainActivity.kt`, `*Card.kt` | Arayüz |

## Bağlantı planı

1. **Tarama:** Uygulama BLE taraması başlatır ve adında "Band 8 Active" geçen cihazı bulunca taramayı durdurur. 15 saniyede bulunamazsa tarama zaman aşımına uğrar.
2. **GATT bağlantısı:** Bulunan cihaza `connectGatt` ile bağlanılır, MTU 512 istenir ve bileklikten bildirim alınacak kanallar açılır.
3. **Doğrulama:** Anahtarla HMAC-SHA256 doğrulaması yapılır. Başarılı olunca uygulama "Bağlı · doğrulandı" gösterir ve sonraki mesajlar AES-CCM ile şifrelenir.
4. **Veri okuma:** Önce pil, saat ve canlı nabız istenir. Ardından bileklikteki günlük kayıtlar (adım, nabız, uyku, elle ölçümler) okunur, çözülür ve telefonda saklanır.
5. **Bağlantı koparsa:** Bağlantı kendiliğinden kopar ve kullanıcı kesmediyse, uygulama 5 saniye arayla en fazla 20 kez yeniden bağlanmayı dener. Kullanıcı "Bağlantıyı kes" derse yeniden denemez.

## Test

Galaxy A12 (Android 13) ile gerçek Xiaomi Smart Band 8 Active üzerinde denendi, hepsi çalıştı:

- Bağlantı ve doğrulama
- Pil ve adım verisi
- Telefon bildiriminin bilekliğe gelmesi
- Canlı nabız
- Bileklikten telefondaki müziği kontrol etme
- Şehir seçince hava durumunun bileklikte görünmesi

## Çalıştırma

Android SDK, JDK 21 ve Gradle 9.5.0 gerekir (en az Android 12).

Anahtar, bileklik Mi Fitness ile eşleştirilince oluşur. Mi Fitness'ın günlük dosyasından (`/sdcard/Android/data/com.xiaomi.wearable/files/log/`, `encryptKey` alanı) bir kez alınıp `authkey.local.txt` dosyasına yazılır. Bu dosya repoya eklenmez.

```bash
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb exec-in run-as dev.bandlab sh -c 'mkdir -p files && cat > files/authkey.txt' < authkey.local.txt
```

Sonra Mi Fitness'ı zorla durdurup uygulamada **Bağlan**'a basın.
