# MEB AKUB 2.0 • Oda kurulumu ve veri sözleşmesi

## Devreye alma

1. Kuruma ait Firebase projesinde Android uygulamasını `tr.akub.field` paket adıyla kaydedin. Firestore'u yerleşik kipte oluşturun. [Anonymous Authentication](https://firebase.google.com/docs/auth/android/anonymous-auth) sağlayıcısını etkinleştirin. İstemci, kullanıcının oda işlemine kadar oturum açmaz.
2. Projeye ait Android yapılandırmasını `app/google-services.json` olarak ekleyin. Derleme dosyası eşleşen istemci için kaynakları üretir. Hizmet hesabı anahtarı veya yönetici yetkisi uygulamaya eklenmemelidir. Bu dosya yokken uygulama yerel kipte derlenir. Ekip verisi o cihazda kalır, canlı konum anahtarı kullanılamaz.
3. Kuralları ayrı bir test projesinde inceleyin. Firebase CLI ile `firebase deploy --only firestore:rules --project PROJE_KIMLIGI` komutunu yalnızca seçilen ortamın mevcut kurallarını gözden geçirdikten sonra çalıştırın. Bu işlem o veritabanının kurallarını değiştirir. Sağlanan projede dağıtım yapılmadı.
4. İstemciyi yeniden derleyin. İki ayrı Android cihazında farklı çağrı kodları kullanın. Liderin oluşturduğu davet kodunu ikinci cihaza girin veya QR görselini seçin. Üyelik oluşunca her iki cihazın durumlarını karşılaştırın. Konum varsayılan olarak kapalı kalmalıdır.
5. Konum paylaşımını bir cihazda başlatın. Diğerinde gösterilen zaman, doğruluk, yön ve batarya seviyesini kontrol edin. Uçak moduna geçip iki dakikayı aşan sessizlikte etiketin solduğunu doğrulayın. Bir sohbet mesajı ve bir işaret kaydedin. Yeniden bağlandığınızda ikisinin de tek kez göründüğünü kontrol edin. Bağlantı yokken paylaşımı durdurun, bağlantı geri geldiğinde konumun kaldırıldığını doğrulayın.
6. Üretimde kurumsal kimlik, davetlerin güvenli dağıtımı, üyelik iptali, cihaz kaybı, bölge seçimi, saklama ve bütçe politikalarını belirleyin. Firebase App Check ve yönetilen kimlik sağlayıcısını kurumun tehdit modeline göre değerlendirin.

## Yetki sınırı

Oda anahtarı, büyük harfe dönüştürülmüş davet kodunun UTF-8 baytlarının SHA-256 özetidir. Yeni davetlerde AKUB- önekinden sonra güvenli rastgele üretilen 12 karakter kullanılır. Dört haneli eski biçim girişte kabul edilir. Kısa kodlar kolay tahmin edilebilir. Kodu veya özetini bilen, oturum açmış bir istemci kendi üyeliğini oluşturabilir. Bu nedenle kodu ve oda yolunu gizli tutun. Ekran görüntüsü, QR veya pano paylaşımı erişim verebilir.

[Firestore kuralları](https://firebase.google.com/docs/firestore/security/rules-conditions) oda listesini kapatır, yalnızca kendi üyelik belgesine yazmayı ve etkin oda üyelerinin içerik okumasını sağlar. İçerik, yazan UID ile sınırlıdır. Profildeki Lider ve benzeri roller kullanıcının beyanıdır. Yönetici kimliği, resmî görev yetkisi veya kurtarma yeterliliği doğrulanmaz. Üye tarafından gönderilen bilgileri komuta kanalıyla doğrulayın. Gövde JSON biçiminde metindir. Kurallar zarfı ve boyutu denetler, istemci alanların geçerliliğini ayrıca denetler. Uçtan uca şifreleme yoktur.

## Firestore şeması

| Yol | Alanlar ve anlamları |
| --- | --- |
| `rooms/{sha256}` | `owner` oluşturucu UID, `expires` Firestore Timestamp. Süre istemcide oluşturma anından itibaren 72 saat. Oda üst belgesi değiştirilemez. |
| `rooms/{sha256}/members/{uid}` | `uid` üyenin Firebase Auth kimliği. Kullanıcı kendi üyeliğini ekleyebilir ve kaldırabilir. |
| `rooms/{sha256}/entries/{uid}_{key}` | `owner`, `kind`, `body`, `time` (Unix ms), `updated` (sunucu zamanı), `expires` (oda süresi). En fazla 20.000 karakter. |

`key` değerleri `profile`, `live`, `chat_UUID`, `pin_sayı` ve `site_UUID` biçimindedir. `body`, Coordination.kt içindeki Packet nesnesidir. Profilde ad, rol, durum ve pil yüzdesi bulunur. Canlı iletide `location.point` içindeki `lat`, `lon`, `h` (WGS84 metre), `time` ile `bearing` (hareket yönü), `accuracy` ve `battery` bulunur. Bilinmeyen ölçümler boş bırakılır. Sohbet konumu yalnızca kullanıcı ilgili kutuyu işaretlediğinde eklenir. Paylaşılan çalışma alanı kodu, nokta ve değerlendirme bilgileri gönderilir. Ana sektör poligonu için GPX/KML aktarımı kullanılır.

## Çevrimdışı davranış ve kapasite

- Room Entry tablosu yerel görünümü, Pending tablosu gönderim sırasını saklar. Kimlik ve sürüm eşleşmeden kuyruk satırı kaldırılmaz. Durum ve işaret için son değişiklik korunur, ayrı sohbet iletilerinin her birine yeni kimlik verilir. Doğrulanmış ağ geri geldiğinde NetworkCallback ve ağ kısıtlı WorkManager işi kuyruğu işler.
- Canlı konum akışı yalnızca kullanıcı tarafından başlatılan ön plan hizmetinde açılır. Her 15 saniyede veya son başarılı gönderimden 10 metreden fazla uzaklaşıldığında yeni ölçüm gönderilebilir. Bağlantı kesilince geçmiş koordinatlar kuyruğa alınmaz. Paylaşım durdurulduğunda son konum silme isteği sıraya alınır. Cihaz kapanır veya uygulama zorla durdurulursa son nokta yeniden açılışa, geri çekmeye veya süre sonuna kadar sunucuda kalabilir. Başka cihazların çevrimdışı kopyaları anında silinemez.
- Ayrılma yerel oda içeriğini ve gönderilmemiş işlemleri kaldırır. Daha önce gönderilen kalıcı işaretleri gerekiyorsa ayrılmadan önce geri çekin. Sohbet geçmişi oda süresince kalır. Süre dolunca kurallar bulut erişimini engeller. Saklanan veriler ayrıca temizlenmelidir.
- [TTL yapılandırması](https://firebase.google.com/docs/firestore/ttl) için `entries` koleksiyon grubunda `expires` alanını kullanın veya yetkili sunucuda temizleme işi çalıştırın. Üyelik alt koleksiyonlarını ayrıca temizleyin. Eski oda kodlarını yeniden açmamak için süresi dolan üst belgeyi koruyun. TTL alt koleksiyonları kendiliğinden silmez. TTL ve diğer işlemler ücret doğurabilir.
- [Firestore kotalarını](https://firebase.google.com/docs/firestore/quotas) takip edin. Sabit konumda kesintisiz 15 saniye aralıkla tek kişi günde yaklaşık 5.760 yazma üretir. Dört kişinin bu hızda bir günlük kullanımı 23.040 yazmadır. Bu sayı günlük 20.000 ücretsiz yazmayı aşar. Hareket, dinleyici sayısı ve kuralların okuma maliyeti kullanımı artırabilir. Ücretsiz kotada kalma garantisi yoktur.

## Yerel test

Node.js 22.13 veya üzeri, JDK 21 ve Firebase CLI ile proje kökünde çalıştırın.

```powershell
npm.cmd ci --prefix rules-tests
firebase emulators:exec --only firestore --project demo-akub "node rules-tests/room.test.mjs"
.\gradlew.bat :app:kspDebugKotlin
node rules-tests/migration.test.mjs
```

Kural testleri yalnızca 127.0.0.1 üzerindeki 8787 portunda, demo-akub emülatör veritabanını temizleyerek çalışır. Geçiş testi derlenmiş Room geçiş SQL'ini boş bir bellek veritabanında örnek 1. sürüm kayıtlarıyla sınar. Canlı sunucuda işlem yapmaz.
