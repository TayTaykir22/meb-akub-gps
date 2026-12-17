# AKUB 2.0 • Doğrulama notları

17 Aralık 2026 • Windows, JDK 21, Android SDK 36, Android 37 emülatörü. Cihaz görüntülerindeki konumlar ve olay verileri test amaçlıdır.

## Denetlenmiş davranışlar

- JVM testlerinde 15 senaryo çalıştırıldı. Bunlar DD, DMS, UTM, MGRS, jeodezik ölçümler, EGM96, SMS, dosya dönüşümleri, XML reddi, sektör geometrisi, çalışma alanları, paylaşım aralığı, son konum yaşı, oda kodları, paket doğrulama ve hava uyarılarını içerir. Open-Meteo'nun Ankara örnek isteği ayrıca 24 saatlik yanıt verdi.
- Android emülatöründe uçak modunda iki bütünleşme testi geçti. Birincisi örnek MBTiles ve OSMDroid SQLite dosyalarını açıp bir raster karoyu karşılaştırdı. İkincisi bellekte Room kayıtlarını oluşturup Android XML ayrıştırıcısıyla GPX/KML dönüşümünü ve üst kayıt silme davranışını denetledi.
- Emülatörde A sektörü çizildi ve A-1 çalışma alanı oluşturuldu. Tehlike ve kişi sayıları kartta göründü. Haritadan seçilen noktaya mesafe ve azimut hesaplandı. Yön sensörü hazır olmadığında yön oku gizlendi. Yerel odada durum ve konum ekli hızlı mesaj kuyruğu gözlendi. Ağ varken model verisi alındı, uçak modunda önbellek etiketi ve kayıt zamanı görüldü.
- Firestore yerel emülatöründe kimliksiz erişim, oda listeleme, birden çok kullanıcı, üyelik, farklı belge türleri, başka üyeye ait belgeye yazma, eski konum, boyut sınırı, ayrılma ve süre sonu kuralları sınandı. İstemci tarafındaki Firebase bağlantısı gerçek proje üzerinden sınanmadı.
- KSP tarafından üretilen 1 → 2 geçişi ayrı bir SQLite belleğinde çalıştırıldı. Önceki noktalar korundu. Bağlı çalışma alanı olan sektörün silinmesi ve eski sürüm onayıyla yeni kuyruk kaydının kaldırılması engellendi.

## Kapsam sınırları

Android emülatöründeki görsel kontrollerden sonra boş harita karolarının gece rengi ve eski Android yedekleme bildirimi güncellendi. Fiziksel cihaz, uzun süreli güç tüketimi, pusula doğruluğu, sert hava koşulları, gerçek afet bölgesi harita arşivi veya canlı çok cihazlı Firebase deneyi yapılmadı. Ekranlar ve işaretleme akışı kurum tarafından onaylanmadı.

İmzalı debug APK yalnızca deneme içindir. Release APK kurum imzası olmadan yüklenemez. Her iki paket kurum Firebase yapılandırması olmadan derlendi. Gerçek dağıtım öncesinde README.md ve FIREBASE.md belgelerindeki kontrolleri uygulayın.
