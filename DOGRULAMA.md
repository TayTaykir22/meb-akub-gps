# AKUB 2.3 • Harita ve yol tarifi denetimleri

tr.akub.field • 2.3.0 (5) • Room 4

- JVM testleri rota koordinat sırasını, araç ve yaya hizmetlerini, geo bağlantısındaki Türkçe karakterleri, geçersiz GeoJSON yanıtlarını, süre ve mesafe gösterimini ve WGS84 çizgi uzunluğunu kapsar. Önceki testlerle birlikte 23 test geçti.
- Ağ bağlantısı kapalı Android 37 emülatöründe dört cihaz testi geçti. Konum izni ve örnek GNSS koordinatıyla tam ekran, konuma dönme, haritada nokta seçimi, Yol Tarifi, çevrimdışı hedef, Android Geri ve Rotayı Kapat adımları ayrıca gözlendi. Çevrimdışı denemede temel harita arşivi yüklenmedi. Tam ekrandan çıkarken etkin rota korundu.
- İki OSRM hizmeti örnek koordinatlarla ayrı ayrı denendi. Sunucular farklı mesafe ve sürelerle geçerli GeoJSON yanıtı verdi. Fiziksel cihazda çevrimiçi sürüş, yaya rotası, sesli navigasyon ve canlı ekip hareketi henüz sınanmadı. GitHub yayını veya Firebase dağıtımı yapılmadı.
- Tam ekran denemesinden sonra kaydedilmemiş hedeflerin tür etiketi ve Android bağlantı oluşturma yöntemi güncellendi.

---

## AKUB 2.2 • Geçmiş sürüm notları

tr.akub.field • 2.2.0 (4) • Room 4

- Firebase kaynaklarıyla oluşturulan debug APK imza denetiminden geçti. Android lint 21 uyarı verdi, hata bildirmedi.
- 18 JVM testi ve çevrimdışı Android 37 emülatöründe 3 cihaz testi geçti. Kapsamda şifre karşılaştırması, sürüm sıralaması, etkin üyelik, başka yazara ait bağlı kayıtta işlemin geri alınması, işaret silme ve kalıcı kuyruk bulunur.
- Yerel Firestore emülatöründe DRILL, REAL ve eski odalarda silme politikası, pasif üyelik ve kayıt sahipliği sınandı. KSP geçiş SQL'i örnek kayıtlarla SQLite üzerinde 1 → 2 → 3 → 4 sırasıyla çalıştırıldı.
- Gerçek cihazlarla uçtan uca bulut eşitlemesi, ekrandan şifre girişi ve bir sonraki imzalı APK ile güncelleme henüz sınanmadı. Canlı kurallar değiştirilmedi.
- Dağıtımdan önce iki ayrı UID ile oda oluşturun ve katılın. Uçak modunda kendi tatbikat kaydınızı silip tekrar bağlanın. Karşı cihazda değişikliği kontrol edin. Gerçek operasyonda Sil düğmesinin kullanılamadığını doğrulayın.

---

## AKUB 2.1 • Geçmiş sürüm notları

18 Aralık 2026 • tr.akub.field • 2.1.0 (3)

- Debug APK Firebase istemci kaynaklarıyla derlendi. APK imzası doğrulandı. Kaynak arşivine google-services.json eklenmedi.
- JVM testlerinin 16'sı da geçti. Android lint denetimi hata vermedi, 21 uyarı bildirdi.
- Firestore emülatöründe değiştirilemez sahip ve tür, DRILL sahibi, diğer üyeler, kimliksiz kullanıcı, REAL ve tür bilgisi olmayan odalar sınandı. Kurallar canlı ortama dağıtılmadı.
- Üretilen Room 1 → 2 → 3 geçiş kodu bellek içindeki SQLite üzerinde sınandı. Eski kayıtlar ve kuyruk korundu. RESTRICT kısıtı çalıştı.
- Android emülatöründeki deletionPolicy testi yetkisiz ve eski onaylı isteklerin reddini, işlem geri almayı, tekil ve toplu silmeyi, alt noktaların kaldırılmasını ve kuyruğu sınar.
- İki gerçek cihaz arasında Firebase ile çevrimdışı silme ve tekrar bağlanma doğrulanmadı. Sahaya çıkmadan önce ayrı bir test projesiyle bu senaryoyu sınayın.

---

## AKUB 2.0 • Geçmiş sürüm notları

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
