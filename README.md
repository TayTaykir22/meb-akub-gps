# MEB AKUB · Saha GPS

Türkçe arayüzlü Android saha uygulaması. Kurumsal onay veya saha sertifikası yoktur. Dağıtımdan önce aşağıdaki doğrulama listesini gerçek cihazlarda tamamlayın.

## Sürüm 2.3 • Saha kullanımı

| Sekme | İşlem |
| --- | --- |
| Harita | Canlı ölçümler, hedef kilidi, iz kaydı, sektör çizimi ve işaretler. Koordinatlar düğmesi ayrıntılı ölçümleri, Veri düğmesi arşiv ve aktarım işlemlerini açar. |
| Sektörler | Harf kodlu alanlar, bağlı çalışma alanları, işaret önizlemesi, durum değişikliği ve kayıtlı izler. |
| Ekip | Operasyon odası, durum, sohbet ve çevrimdışı SMS/QR metni. |
| Hava Durumu | Güncel model verisi, 24 saatlik tahmin ve çevrimdışı son kayıt. |

**Bulut bağlantısı isteğe bağlıdır.** [Firebase kurulumu, Firestore şeması, güvenlik kuralları ve kota hesabı](FIREBASE.md) ayrı belgede açıklanır. Yapılandırma olmadan oluşturulan APK yerel kipte çalışır. Veriler başka cihazlara kendiliğinden ulaşmaz. Bluetooth veya telsiz ağı kurulmaz.

### Tam ekran harita ve yol tarifi

- Sağ üstteki köşe simgesi tam ekranı açar. Aynı düğmeyle veya Android Geri tuşuyla çıkın. Konum simgesi güncel konuma döner. Tam ekrandan çıkmak rotayı kapatmaz.
- Haritada bir ekip üyesine, işarete, çalışma alanına veya boş bir noktaya dokunun. **Hedef** yalnızca pusula kilidini açar. **Yol Tarifi** için **Araç** veya **Yaya** seçebilirsiniz. **Haritalarda Aç** hedef koordinatını ve adını Android üzerinden bir harita uygulamasına iletir. Sesli yönlendirmeyi o uygulamada başlatın.
- Çevrimiçi yol isteği, başlangıç ve hedef koordinatlarını üçüncü taraf OSRM sunucusuna gönderir. Hassas konumlarda kurumun veri paylaşım kurallarını gözetin. Yeşil çizgi, sorgu anındaki yol ve süre tahminidir. Yolun açık veya güvenli olduğunu göstermez. Haritadaki kuş uçuşu mesafesi, gerçek kuzeye göre yön ve yükseklik farkı güncel konumla değişir.
- Çevrimdışı veya servis hatasında kesikli sarı çizgi doğrudan WGS84 yönünü gösterir. Engel veya geçilebilirlik hesabı içermez. Güncel konum alınana kadar çizgi bekler. Hedef 30 metreden fazla yer değiştirirse eski yol tahmini yerine doğrudan yön gösterilir. Yeniden yol tarifi için hedefe tekrar dokunun. **Rotayı Kapat** çizgiyi ve hedef kilidini kaldırır.
- [OSRM deneme hizmeti](https://github.com/Project-OSRM/osrm-backend/wiki/Demo-server) kesintisiz hizmet garantisi vermez. İstekler yalnızca kullanıcı eylemiyle başlatılır ve aralarında en az 1,1 saniye bırakılır. Geniş çaplı kullanım için kurumun yönlendirme altyapısını planlayın.

### Operasyon odası ve güncelleme

Ekip sekmesinde oda oluştururken Tatbikat veya Gerçek Operasyon seçin ve oda oluşturma şifresini girin. Katılım için yalnızca davet kodu veya QR gerekir. İlk üyelik doğrulaması için Firebase bağlantısı gereklidir. Üyelik doğrulandıktan sonra aynı kullanıcı oda süresi içinde çevrimdışı çalışabilir.

Sektör çizmek, sektör içeren dosyaları içe aktarmak ve çalışma alanı eklemek veya düzenlemek için aktif oda gerekir. Sadece tatbikatta, kendi oluşturduğunuz kayıtları silebilirsiniz. Başkasının çalışma alanını içeren sektör silinemez. Önceki sürümden gelen yazarı belirsiz kayıtlar korunur.

Uygulama, operasyon dışında GitHub üzerindeki son kararlı sürümü kontrol eder. Güncelleme isteğe bağlıdır. Sürüm etiketini ve kurulum imzasını doğrulayın. Ayrıntılar [Firebase ve sürüm notlarında](FIREBASE.md) bulunur.

### Şehir sektörleri ve enkaz kaydı

1. Harita üzerinden **Sektör çiz** ile en az üç köşe seçin. Koordinat girerek de köşe eklenebilir. A, B, C veya AA gibi benzersiz harf kodları kullanın. Eski serbest adlar listede kalır. Yeni çalışma alanları için bir ila üç Latin harfli sektör gerekir.
2. Sektör içinde haritaya dokunup **Çalışma alanı ekle** seçin. Ortak sınır veya örtüşme varsa doğru üst sektörü seçin. Örneğin B sektöründe 4a girilirse B-4a oluşur. Ekip kodunu, triyajı, ASR seviyesini, çıkarılan canlı ve vefat eden kişi sayılarını, beklenen kişi sayısını, tehlikeleri ve durumu kaydedin. Bilinmeyen beklenen sayısını boş bırakın.
3. Sektörler sekmesinde **Güncelle** ile kaydı düzenleyin. Tamamlandı seçeneği kart ve harita işaretini yatay çizgiyle gösterir. Haritadaki triyaj ve durum filtreleri birlikte kullanılabilir. Ekip kayıtları oda üzerinden görüntülenir. Kayıt sahibi kendi işaretini günceller.
4. Önizleme [INSARAG Cilt II, El Kitabı B, bölüm 5–6](https://insarag.org/wp-content/uploads/2021/06/INSARAG20Guidelines20Vol20II2C20Man20B.pdf) temel alınarak hazırlanmıştır. Uygulamada talep edilen ASR-1 ile ASR-4 ve dört renkli triyaj gösterilir. İşaret önizlemesi, saha amirinin doğrulaması veya AFAD onayı anlamına gelmez. Fiziksel işaretleme ve alan kapatma kararları yetkili koordinasyon tarafından verilir.
5. Çalışma alanları GPX ve KML'de nokta olarak görünür. Açıklamadaki AKUB-SITE/1 satırı ek bilgileri taşır. Uygulama, üst sektör ve bu satır korunmuşsa çalışma alanını geri yükler. Paylaşım izinleri ve kişi günlüğü dışa aktarılmaz. Üçüncü taraf GIS araçları açıklama ve özel alanları değiştirebilir.

### Hava ve saha uyarıları

Hava Durumu sekmesini açtığınızda geçerli koordinatlar [Open-Meteo](https://open-meteo.com/en/docs) sunucusuna gönderilir. Bu işlem ekip konum anahtarından bağımsızdır. Son başarılı sonuç Room içinde saklanır. Son konumdan 3 km'den fazla uzaktaysanız uyarı gösterilir. Tahmin zamanı cihaz saat dilimine göre görüntülenir. Güncel yağış olasılığı içinde bulunulan tahmin saatine aittir. Bağlantı kesilince kayıt zamanı ve tahmin konumunu doğrulayın.

Rüzgar 35 km/sa değerini aşınca, sıcaklık 4 °C altına düşünce veya yağış olasılığı %60 değerini aşınca ilgili uyarı gösterilir. Bunlar istenen sabit eşiklerdir. Tıbbi değerlendirme, resmî meteorolojik uyarı veya saha ölçümü değildir. Ücretsiz uç nokta için [Open-Meteo kullanım koşullarını](https://open-meteo.com/en/terms) ve kurum kullanımının uygunluğunu kontrol edin.

### Yazılım düzeni

Kotlin kaynakları app/src/main/java/tr/akub/field altındadır. Coordination.kt içinde Room tabloları, kuyruk ve alan doğrulaması yer alır. TeamSyncRepository.kt Firestore iletişimini ve WorkManager işini, LocationSharingService.kt isteğe bağlı canlı gönderimi, Weather.kt Retrofit istemcisini ve hava ekranını içerir. Worksites.kt ve TeamRoom.kt çalışma alanı ve ekip ekranlarıdır. FieldDb 1 → 2 geçişi Room tarafından üretilir. Şema dosyaları app/schemas altında saklanır. SMS okuma, kamera veya sürekli arka plan konumu gerekmez. Dosya seçici yalnızca seçtiğiniz belgeler için erişim verir.

## Derleme

Android Studio ile bu klasörü açın. Gradle JDK olarak 21 seçin. Android SDK 36 ve Build Tools 35.0.0 gerekir. En düşük sürüm Android 8.0 (API 26). İlk derleme bağımlılıklar için ağ kullanır. Harita ve ölçüm çalışması için Gradle gerekmez.

```powershell
$env:JAVA_HOME = "$HOME\.jdks\jbr-21.0.11"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat testDebugUnitTest assembleDebug
.\gradlew.bat connectedDebugAndroidTest
.\gradlew.bat lintDebug
```

Bu bilgisayara özgü ilk iki satırı kendi JDK ve SDK konumlarınıza uyarlayın. Linux ve macOS için `sh gradlew testDebugUnitTest assembleDebug` kullanılabilir. Test APK'sı `app/build/outputs/apk/debug/app-debug.apk` altında oluşur. Cihaz testleri için emülatör veya yetkilendirilmiş Android cihaz gerekir. Kurum anahtarı depoya eklenmedi. Dağıtım için uygulama kimliğini doğrulayın, Android Studio'da imzalı release APK/AAB oluşturun ve güncelleme yolunu sınayın.

## Görev öncesi

1. **Harita → Veri → Harita arşivi yükle** yolundan bölgeyi kapsayan lisanslı, raster Web Mercator arşivi seçin. Uygulama bir arşivi özel depolamaya kopyalar. Değiştirme işlemi önceki yerel kopyanın yerini alır. Asıl dosya korunur. Bölge haritası pakete dahil değildir.
2. Desteklenen şemalar TMS satır sıralı MBTiles (`tiles(zoom_level,tile_column,tile_row,tile_data)`) ve tek kaynaklı OSMDroid SQLite (`tiles(key,provider,tile)`). Vektör PBF, XYZ sıralı MBTiles ve diğer SQLite biçimleri desteklenmez. İlk karo arşiv açılış konumunu belirler. Çevrimdışı kipte ağdan eksik karo istenmez. Arşivde bulunmayan alanlar ve ölçekler boş görünebilir.
3. Uçak modunda **Arşive git** seçeneğini ve görev bölgesindeki tüm yakınlaştırma düzeylerini kontrol edin. Arşiv kapalıyken çevrimiçi haritanın renkleri gece kullanımı için ters çevrilir. Yerel arşiv renkleri korunur. Çevrimiçi kullanımda görüntülenen bölge harita sunucusuna iletilir. Önbellek eksiksiz kapsama sağlamaz. [OpenStreetMap kullanım koşulları](https://operations.osmfoundation.org/policies/tiles/) toplu indirmeye izin vermez.
4. **Harita → Koordinatlar** ekranında hassas konum izni verin. Uydu sayısını ve doğruluk değerlerini kontrol edin. Doğrulanmış ağ yoksa yalnızca GPS_PROVIDER ölçümleri kabul edilir. Ağ varken Google birleşik konumu da dinlenir. Güncel ölçüm 15 saniye içinde yenilenmezse konum ve yönlendirme gizlenir. Yatay doğruluğu zayıf ölçümler otomatik elenmez.
5. **İz kaydı** uygulama görünürken başlatılır. İlk geçerli ölçümden sonra son noktaya göre en az 3 saniye ve 3 metre koşulu birlikte aranır. Bildirimden veya uygulamadan durdurun. [Android konum ön plan hizmeti](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) kullanılır. Sürekli arka plan izni istenmez. Bildirim reddedilirse uygulama içi durdurma kullanılabilir. İşlem sonlandırılırsa veya cihaz yeniden başlarsa yeni kayıt başlatın. Son kaydedilen noktalar Room'da kalır. Ölçüm kesintilerinin iki ucu düz çizgiyle bağlanabilir.
6. **Harita** üzerinde boş bir noktaya dokunun veya koordinat girin. Alan çiziminde en az üç köşe seçin. **Sektörler → Durum değiştir** sırasıyla sarı Taranacak, mavi Taranıyor ve yeşil Tamamlandı durumlarını kullanır. Renkler ekip beyanıdır. Geçilen izler alanı otomatik olarak tamamlamaz.
7. Hedef için işarete dokunun. Ok gerçek kuzeye göre hesaplanan başlangıç azimutundan cihazın gerçek yönünü çıkarır. Telefonun üst kenarını ileri yöneltin. Yön sensörü eksikse veya güvensizse ok gizlenir. Δh hedef eksi mevcut elipsoit yüksekliğidir. İki yükseklikten biri yoksa gösterilmez. Mesafe WGS84 üzerinde doğrudan jeodezik uzaklıktır. Arazi ve engeller değerlendirilmez.

## Haberleşme ve aktarım

**Ekip → SMS / QR** ekranında çağrı kodunu ve durumu girin. SMS seçeneği taslak açar. Gönderim kullanıcıya aittir ve GSM hizmeti gerektirir. QR bir anlık konum kaydıdır. Karşı cihazın QR okuyucusundan veya SMS'ten metni **Ekip Konumu Ekle** alanına yapıştırın. Kamera ve SMS okuma izinleri istenmez.

```text
AKUB|ID:Lider1|41.677129,26.555715|ALT:42.0m|DURUM:AKTIF|T:1700000000
```

T, Unix saniyesidir. Eksikse alım zamanı kullanılır. ALT elipsoit yüksekliğidir, bilinmiyorsa ? yazılır. Saatleri eşitleyin. Beş dakikadan fazla gelecekteki iletiler reddedilir. Aynı çağrı kodunun en yeni tarihli kaydı haritada gösterilir. Geçmiş kayıtlar personel günlüğünde kalır. İletiler doğrulama imzası veya uçtan uca şifreleme içermez. Kimliği bağımsız doğrulayın. Personel günlüğü GIS dışa aktarımına dahil edilmez.

**Harita → Veri** ekranında Android dosya seçicisiyle GPX 1.1 veya KML 2.2 okuyun ve yazın. Geniş depolama izni gerekmez. GPX'te sektör, tipi AKUB: ile başlayan kapalı izdir. KML'de Polygon ve ExtendedData kullanılır. GPX iz segmentleri ayrı iz olarak açılır. İçe aktarma mevcut kayıtları korur ve yinelenenleri ayıklamaz. Basit noktalar, rotalar, çizgiler ve dış halkalar desteklenir. KML MultiGeometry, delikli alanlar, gx:Track ve KMZ desteklenmez. En çok 16 MiB, 150.000 nokta ve alan başına 1.000 köşe kabul edilir. Tarih çizgisini geçen alanlar reddedilir. Yalnızca güvenilir arşiv ve görev dosyaları kullanın.

GPX ele ve mutlak KML yükseklikleri deniz seviyesine göre yorumlanır. H = h − N hesabında [EGM96 15′ küresel ızgarası](https://github.com/OSGeo/proj-datumgrid/blob/master/egm96_15.gtx) ve çift doğrusal enterpolasyon kullanılır. Uygulama içi yükseklik WGS84 elipsoidine göredir. Düşey doğruluk cihazın bildirdiği değerdir. Basınç ayrı sensör ölçümüdür. Yerel düşey datum farklı olabilir. UTM ve MGRS kapsamı 80°G–84°K ile sınırlıdır. UTM bölge numarasının yanındaki N/S yarım küredir. MGRS harfi enlem kuşağıdır. Basamak sayısı ölçüm doğruluğu anlamına gelmez.

## Proje düzeni

| Dosya | Sorumluluk |
| --- | --- |
| settings.gradle.kts, build.gradle.kts, gradle/ | Depolar, eklentiler ve Gradle 8.14.3 |
| app/build.gradle.kts, app/src/main/AndroidManifest.xml | SDK, bağımlılıklar, izinler ve hizmet |
| app/src/main/java/tr/akub/field/Geo.kt | DD, DMS, Krüger UTM, MGRS, GeographicLib jeodezikleri, alan, jeoit |
| Store.kt, app/schemas/ | Room tabloları, DAO, görev deposu ve şema geçmişi |
| Telemetry.kt | GNSS, birleşik konum, sensörler, ön plan hizmeti |
| FieldModel.kt | ViewModel, akışlar ve dosya işlemleri |
| Exchange.kt, Gis.kt | Ekip ileti biçimi ve GIS dönüşümleri |
| MainActivity.kt, FieldMap.kt, Lists.kt | Compose paneli, hedef göstergesi, harita ve kayıtlar |
| app/src/test, app/src/androidTest | JVM testleri ve Android bütünleşme testleri |

## Dağıtım öncesi doğrulama

- Bilinen kontrol noktalarında DD, UTM, MGRS ve her iki yükseklik değerini bağımsız cihazla karşılaştırın. Metal ve araç yakınında pusula sapmasını sınayın.
- Gerçek görev arşivini iki cihazda, ağsız soğuk açılışta, sınır bölgelerinde ve farklı ölçeklerde doğrulayın. Yeterli alan ve yedek güç sağlayın.
- Ekran kilitli uzun iz kaydı, güç tasarrufu, izin iptali, sensör kaybı, düşük depolama, uygulama kapanması ve yeniden başlatmayı sınayın.
- İki telefon arasında SMS ve QR aktarımını sınayın. Dışa aktarılan katmanları QGIS veya Google Earth ile karşılaştırın.
- Cihaz kilidi, kayıt saklama süresi, yetki ve silme prosedürlerini kurumla belirleyin. Veritabanı uygulama alanındadır, ek veritabanı şifrelemesi yoktur. Otomatik yedekleme kapalıdır.
- OSMDroid ve diğer bağımlılıkların bakım, lisans ve güvenlik durumunu dağıtım öncesi inceleyin. Harita atıflarını yerel arşiv sağlayıcısına göre doğrulayın.

EGM96 dosyası SHA-256 `c02a6eb70a7a78efebe5adf3ade626eb75390e170bb8b3f36136a2c28f5326a0`. Çevrimiçi harita © [OpenStreetMap katkıcıları](https://www.openstreetmap.org/copyright).


# meb-akub-gps
