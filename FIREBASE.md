# MEB AKUB 2.2 • Oda ve kayıt yetkileri

## Oda oluşturma ve üyelik

- Tatbikat veya Gerçek Operasyon seçildikten sonra uygulama her oda oluşturma isteğinde şifre sorar. Kod ve QR ile katılma için şifre gerekmez. Şifre cihazdaki kullanıcı arayüzünü sınırlar. APK incelenebilir ve değiştirilmiş bir istemci doğrudan Firestore isteği yapabilir. Firestore kuralları şifre ekranının gösterildiğini doğrulayamaz. Kurumsal erişim için oda oluşturmayı yetkili sunucuya taşıyın veya sunucunun atadığı bir Firebase Auth özel talebini zorunlu kılın.
- Üyelik ilk kez çevrimiçi doğrulanır. Aynı kullanıcı, oda süresi boyunca çevrimdışı çalışabilir. Süre dolduğunda, oda değiştiğinde, üyelik beklerken veya oturum kimliği eşleşmediğinde sektör çizimi, çalışma alanı ekleme ve düzenleme kapalıdır. Sektör içeren GPX/KML dosyası aynı denetimden geçer. Konum, koordinat dönüşümleri, iz ve nokta kaydı oda dışında da kullanılabilir.
- DRILL odasında yalnızca kaydı oluşturan UID silebilir. Odayı kurmak veya profilde Lider seçmek başkasının kaydını silme yetkisi vermez. Sektörün bağlı kayıtları onaydan sonra yeniden okunur. Başka birine ait veya yazarı bilinmeyen bağlı çalışma alanı varsa işlem iptal edilir. Yerel silme ve eşitleme kuyruğu tek Room işlemindedir. Firestore işlemleri ayrı ayrı yeniden denenir. 72 saatlik oda süresi dolmadan eşitleyin.
- REAL ve türü doğrulanamayan odalarda kalıcı silme kapalıdır. Üyelik ve profil pasif olarak işaretlenir. Paylaşım durduğunda canlı konum belgesi pasif hale gelir ve güncel koordinat gövdesi boşaltılır. Yeni REAL kayıtları için entries.expires null olur. Önceki sürümün TTL alanlarını ve yönetici temizleme işlerini ayrıca denetleyin. Kurallar belgenin silinmesini engeller. Düzenleme geçmişini saklamak için ayrıca arşivleme gerekir.
- Room 3 → 4 geçişi yalnızca boş bırakılabilen sütunlar ekler. İlk açılışta üyeliğin doğrulanması için ağa bağlanın. Mevcut kayıtların sahibi tahmin edilmez. Yazarı belirsiz, oda dışındaki ve eski kayıtlar silmeye kapalıdır. Önceki sürümün doğrulanmamış silme talepleri buluta gönderilmez. Eski sürümde çevrimdışı oluşturulup henüz doğrulanmayan yeni odalar için şifreyle tekrar oda oluşturun.

## GitHub güncellemesi

ReleaseUpdates.kt içindeki RELEASE_REPO değerini kullanır. GitHub sürüm etiketi v2.2.0 gibi sayı içermelidir. Sürüm adına veya APK dosya adına göre sıralama yapılmaz. Tek bir APK varsa tarayıcıya güvenli GitHub bağlantısı gönderilir. Birden fazla seçenek olduğunda sürüm sayfası açılır. Otomatik kurulum yoktur. Güncellemeleri aynı paket kimliği, daha yüksek versionCode ve uyumlu imzayla yayımlayın. Uygulama saha çalışmasını bölmemek için etkin odada veya iz kaydı sırasında pencere göstermez. Ağ ve kota hataları sessizce geçilir.

## Devreye alma

1. Kuruma ait Firebase projesinde Android uygulamasını `tr.akub.field` paket adıyla kaydedin. Firestore'u yerleşik kipte oluşturun. [Anonymous Authentication](https://firebase.google.com/docs/auth/android/anonymous-auth) sağlayıcısını etkinleştirin. İstemci, kullanıcının oda işlemine kadar oturum açmaz.
2. Projeye ait Android yapılandırmasını `app/google-services.json` olarak ekleyin. Derleme dosyası eşleşen istemci için kaynakları üretir. Hizmet hesabı anahtarı veya yönetici yetkisi uygulamaya eklenmemelidir. Bu dosya yokken uygulama yerel kipte derlenir. Ekip verisi o cihazda kalır, canlı konum anahtarı kullanılamaz.
3. Kuralları ayrı bir test projesinde inceleyin. Firebase CLI ile `firebase deploy --only firestore:rules --project PROJE_KIMLIGI` komutunu yalnızca seçilen ortamın mevcut kurallarını gözden geçirdikten sonra çalıştırın. Bu işlem o veritabanının kurallarını değiştirir. Sağlanan projede dağıtım yapılmadı.
4. İstemciyi yeniden derleyin. İki ayrı Android cihazında farklı çağrı kodları kullanın. Liderin oluşturduğu davet kodunu ikinci cihaza girin veya QR görselini seçin. Üyelik oluşunca her iki cihazın durumlarını karşılaştırın. Konum varsayılan olarak kapalı kalmalıdır.
5. Konum paylaşımını bir cihazda başlatın. Diğerinde gösterilen zaman, doğruluk, yön ve batarya seviyesini kontrol edin. Uçak moduna geçip iki dakikayı aşan sessizlikte etiketin solduğunu doğrulayın. Bir sohbet mesajı ve bir işaret kaydedin. Yeniden bağlandığınızda ikisinin de tek kez göründüğünü kontrol edin. Bağlantı yokken paylaşımı durdurun, bağlantı geri geldiğinde konumun kaldırıldığını doğrulayın.
6. Üretimde kurumsal kimlik, davetlerin güvenli dağıtımı, üyelik iptali, cihaz kaybı, bölge seçimi, saklama ve bütçe politikalarını belirleyin. Firebase App Check ve yönetilen kimlik sağlayıcısını kurumun tehdit modeline göre değerlendirin.

## Yetki sınırı

Oda anahtarı, büyük harfe dönüştürülmüş davet kodunun UTF-8 baytlarının SHA-256 özetidir. Yeni davetlerde AKUB- önekinden sonra güvenli rastgele üretilen 12 karakter kullanılır. Dört haneli eski biçim girişte kabul edilir. Kısa kodlar kolay tahmin edilebilir. Kodu veya özetini bilen, oturum açmış bir istemci kendi üyeliğini oluşturabilir. Bu nedenle kodu ve oda yolunu gizli tutun. Ekran görüntüsü, QR veya pano paylaşımı erişim verebilir.

[Firestore kuralları](https://firebase.google.com/docs/firestore/security/rules-conditions) oda listesini kapatır, yalnızca kendi üyelik belgesine yazmayı ve etkin oda üyelerinin içerik okumasını sağlar. Kayıt oluşturma ve güncelleme yazan UID ile sınırlıdır. Silme yalnızca tatbikatta kaydın kendi yazarına açıktır. Profildeki Lider ve benzeri roller kullanıcının beyanıdır. Yönetici kimliği, resmî görev yetkisi veya kurtarma yeterliliği doğrulanmaz. Üye tarafından gönderilen bilgileri komuta kanalıyla doğrulayın. Gövde JSON biçiminde metindir. Kurallar zarfı ve boyutu denetler, istemci alanların geçerliliğini ayrıca denetler. Uçtan uca şifreleme yoktur.

## Firestore şeması

| Yol | Alanlar ve anlamları |
| --- | --- |
| `rooms/{sha256}` | `owner` oluşturucu UID, `mode` DRILL veya REAL, `expires` Firestore Timestamp. Süre istemcide oluşturma anından itibaren 72 saat. Oda üst belgesi değiştirilemez. |
| `rooms/{sha256}/members/{uid}` | `uid` üyenin Firebase Auth kimliği. Kullanıcı kendi üyeliğini etkinleştirebilir veya pasif hale getirebilir (active). |
| `rooms/{sha256}/entries/{uid}_{key}` | `owner`, `kind`, `body`, `time` (Unix ms), `updated` (sunucu zamanı), `active`, `expires` (DRILL için oda bitiş zamanı, diğerlerinde null). En fazla 20.000 karakter. |

`key` değerleri `profile`, `live`, `chat_UUID`, `pin_sayı`, `sector_UUID` ve `site_UUID` biçimindedir. `body`, Coordination.kt içindeki Packet nesnesidir. Profilde ad, rol, durum ve pil yüzdesi bulunur. Canlı iletide `location.point` içindeki `lat`, `lon`, `h` (WGS84 metre), `time` ile `bearing` (hareket yönü), `accuracy` ve `battery` bulunur. Bilinmeyen ölçümler boş bırakılır. Sohbet konumu yalnızca kullanıcı ilgili kutuyu işaretlediğinde eklenir. Paylaşılan çalışma alanı kodu, nokta ve değerlendirme bilgileri gönderilir. Sektör poligonu ayrıca paylaşılabilir.

## Eski deneme odalarının elle temizlenmesi

Firebase Console içinde doğru projeyi ve veritabanını seçin. Firestore → Data → rooms bölümünde yalnızca doğrulanmış deneme odalarını seçin. Önce yedek alın. Belge ayrıntıları menüsündeki Delete document işlemi members ve entries dahil tüm alt verileri kaldırır. Tür belirtilmemiş eski bir belgenin deneme kaydı olduğunu varsaymayın. Delete collection komutunu yalnızca koleksiyonun tamamı gözden çıkarılabilir test verisiyse kullanın. Bu işlem cihazlardaki Room verilerini temizlemez.

## Çevrimdışı davranış ve kapasite

- Room Entry tablosu yerel görünümü, Pending tablosu gönderim sırasını saklar. Kimlik ve sürüm eşleşmeden kuyruk satırı kaldırılmaz. Durum ve işaret için son değişiklik korunur, ayrı sohbet iletilerinin her birine yeni kimlik verilir. Doğrulanmış ağ geri geldiğinde NetworkCallback ve ağ kısıtlı WorkManager işi kuyruğu işler.
- Canlı konum akışı yalnızca kullanıcı tarafından başlatılan ön plan hizmetinde açılır. Her 15 saniyede veya son başarılı gönderimden 10 metreden fazla uzaklaşıldığında yeni ölçüm gönderilebilir. Bağlantı kesilince geçmiş koordinatlar kuyruğa alınmaz. Paylaşım durdurulduğunda canlı konumu pasifleştirme isteği sıraya alınır. Cihaz kapanır veya uygulama zorla durdurulursa son nokta yeniden açılışa, geri çekmeye veya süre sonuna kadar sunucuda kalabilir. Başka cihazların çevrimdışı kopyaları anında silinemez.
- Ayrılma doğrulanmış odanın saklanan kayıtlarını korur. Sıradaki işlemler üyelik pasifleştirilmeden önce gönderilir. Süre dolunca kurallar bulut erişimini engeller.
- [TTL yapılandırmasını](https://firebase.google.com/docs/firestore/ttl) eski verileri ve saklama gereksinimlerini incelemeden etkinleştirmeyin. Üst oda belgesini koruyun ve davet kodlarını tekrar kullanmayın.
- [Firestore kotalarını](https://firebase.google.com/docs/firestore/quotas) takip edin. Sabit konumda kesintisiz 15 saniye aralıkla tek kişi günde yaklaşık 5.760 yazma üretir. Dört kişinin bu hızda bir günlük kullanımı 23.040 yazmadır. Bu sayı günlük 20.000 ücretsiz yazmayı aşar. Hareket, dinleyici sayısı ve kuralların okuma maliyeti kullanımı artırabilir. Ücretsiz kotada kalma garantisi yoktur.

## Yerel test

Node.js 22.13 veya üzeri, JDK 21 ve Firebase CLI ile proje kökünde çalıştırın.

```powershell
npm.cmd ci --prefix rules-tests
firebase emulators:exec --only firestore --project demo-akub "node rules-tests/room.test.mjs"
.\gradlew.bat :app:kspDebugKotlin
node rules-tests/migration.test.mjs
```

Kural testleri yalnızca 127.0.0.1 üzerindeki 8787 portunda, demo-akub emülatör veritabanını temizleyerek çalışır. Geçiş testi derlenmiş Room geçiş SQL'ini boş bir bellek veritabanında örnek 1. ve 2. sürüm kayıtlarıyla sınar. Canlı sunucuda işlem yapmaz.
