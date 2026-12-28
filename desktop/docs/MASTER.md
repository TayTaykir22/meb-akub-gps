# Komuta bilgisayarı ve silme yetkisi · 1.2.0

## Devreye alma

1. Oda başına tek bir komuta bilgisayarı belirleyin. Uygulamayı kapatıp mevcut veri klasörünü güvenli bir ortama kopyalayın. Masaüstü şeması ilk açılışta sürüm 4'e geçer. Eski sürümün onaysız silme istekleri gönderilmez.
2. Yeni Android ve masaüstü istemcilerini birlikte dağıtın. Yeni kurallar, sektör ve çalışma alanı yazımlarında **entityKey** ister. Eski istemciler bu yazımları yapamaz. Geçişi etkin bir operasyon sırasında yapmayın. İstemcilerin anahtar kısıtlarını ve anonim oturum açmayı denetleyin.
3. Aşağıdaki komutları proje kökünde çalıştırın. İlk iki komut yerel doğrulama içindir. Son komut canlı kuralları değiştirir. Önce ayrı bir test projesinde deneyin.

```powershell
npm.cmd ci --prefix rules-tests
npx.cmd --yes firebase-tools@13.35.1 emulators:exec --only firestore --project demo-akub "node rules-tests/room.test.mjs"
firebase deploy --only firestore:rules --project meb-akub-gps
```

4. Komuta bilgisayarında ilgili odayı açın ve **Firebase** seçeneğini etkinleştirin. **Silme Kuyruğu** penceresindeki UID'yi ve 64 karakterlik oda özetini doğrudan güvenilir bilgisayardan okuyun. Firebase Authentication üzerinden UID'yi doğrulayın. Kuyrukta bekleyen silmeler varsa yetki verilince otomatik işlenecektir. Önceden yetkilendirilen başka cihazları kontrol edin.
5. Güvenilir proje yöneticisi Firestore konsolunda **desktop_grants/{masaüstü UID}/rooms/{oda özeti}** belgesine **enabled** alanını boolean **true** olarak ekler. Her oda için ayrı yetki gerekir. Telefonlara yetki vermeyin. Yetkiyi kaldırmak için değeri false yapın. İstemciler bu belgeleri değiştiremez. Komuta bilgisayarının kayıtlı oturumunu koruyun. Yeni UID alınırsa eski yetkiyi iptal edin.
6. Test odasında bağlantıyı kesin. Bir çalışma alanını silin ve yedeği inceleyin. Yeniden başlatıp bağlantıyı açın. Kuyruğun boşaldığını, beklenen belgenin kaldırıldığını ve silme işaretinin kaldığını doğrulayın. Telefonda eski kaydı yeniden paylaşma isteği reddedilmelidir. Otomatik TTL ve yönetici temizleme işlemlerini ayrıca denetleyin.

**2494** ve onay kutusu her iki modda da masaüstü işlem denetimidir. Firebase kuralları yetkili UID ve oda üzerinden denetim yapar. Fiziksel bilgisayarı, kullanıcı onayını veya yerel yedeğin varlığını doğrulayamaz. Ayrıcalıklı erişim anahtarlarını uygulamaya koymayın.

## Silme Denetimi

- **Silme Kuyruğu** düğmesi denetim penceresini açar. Üst sayaç tüm odaları kapsar. Seçilen odanın güncel durumları, son hata ve en yeni 12 işlem aşağıda gösterilir. Silinmiş odalar özet kimliğiyle bulunabilir.
- **Şimdi Doğrula** Firestore verilerini okur. Hâlâ bulunan hedefleri ve işareti eksik kayıtları otomatik olarak yeniden sıraya alır. Bu işlem daha önce onaylanan silmeleri yeniden başlatabilir. Erişim hataları başarılı doğrulama sayılmaz.
- **Bekleyenleri Tekrar Dene** seçilen odanın bekleme süresini kaldırır. Hata geçmişi ve deneme sayısı korunur. Olağan yeniden deneme aralıkları 1, 2, 4, 8, 16, 32 ve 60 saniyedir. Ağ süresi ve diğer işler gecikmeyi artırabilir. Eksik yetkide önce UID ve oda yetkisini denetleyin.
- JSON ve CSV, seçilen odanın tüm silme olaylarını yerel dosyaya aktarır. Yeni bir dosya adı seçin. Yedek yolları ve personel kimlikleri hassas veridir. Günlük her durum geçişini ayrı saklar. Sürüm 3'ten taşınan tamamlanmış kayıtların eşitleme zamanı bilinmediğinden boş kalır.
- Yerel silme, kuyruk ve ilk günlük satırı tek bir SQLite yazma işleminde kaydedilir. Yazma kilidi altındayken ayrı bir bağlantı önceki kalıcı verilerden yedek oluşturur. Yedek dosyası bütünlük denetimi ve disk yazımı tamamlanmadan silme kalıcı hale gelmez. Hata halinde geçici dosya temizlenir. Güç kesilirse fazladan bir yedek kalabilir. Dosya sistemi ve Firestore, SQLite işleminin parçası değildir.
- Sunucu işaretleri eski **deletedAtMs** ve yeni **deleted_at_ms** alanlarını aynı değerle kullanır. Önce güncel kuralları yayımlayın. Eski işaretler okunabilir. Oda alt belgeleri 250 kayıtlık sayfalarla işlenir. Başarısız bir alt belge kardeşlerini durdurmaz. Ana belge, alt belgeler başarıyla temizlendikten sonra kaldırılır.

## Kapsam ve kurtarma

- **Yedek Al & Senkronla** tüm yerel veritabanını yedekler ve yeniden deneme zamanlarını sıfırlar. Olağan aktarım oda ayarlarına bağlıdır. Onaylı silmeler oda kapalıyken ve köprü kapalıyken de işlenir. Başarısız işler bekleyen sayısına dahildir. Ağ veya yetki hatalarında yeniden deneme aralığı 60 saniyeye kadar uzar.
- Yedek yalnızca bilgisayara ulaşmış kayıtları içerir. Bulutun eksiksiz arşivi değildir. Oda silme, henüz bilgisayara gelmemiş bulut kayıtlarını da kaldırır. Gerekiyorsa işlem öncesinde ayrıca sunucu dışa aktarımı alın.
- **Sektör** ekranında önce bağlı çalışma alanlarını ayrı ayrı silin. Kod, odadaki tüm sürümleri ve yazarları kapsar. Personel silme, ilişkilendirilmiş cihazları, konumları, profili ve doğrulanmış üyeliği kapsar. Mesajlar korunur. Yalnızca yerel oluşturulan personel kaydı Firebase hesabı oluşturmaz. Radyo kimliği tek başına bulut üyeliğini silme yetkisi vermez.
- **Kayıtlı odalar** üzerinden silmek için odadan çıkın. Önce oda yazımları kilitlenir. [Firestore alt koleksiyonları](https://firebase.google.com/docs/firestore/manage-data/delete-data) ayrı ayrı temizlendiği için işlem kesilirse yeniden denenir. İşçi entries, members ve son olarak oda belgesini kaldırır. Yeni alt koleksiyonlar eklenirse işçiyi de güncelleyin.
- **room_deletions/{özet}** ve altındaki **entries**, **members**, **codes** silme işaretlerini koruyun. Silinen oda ve nesne kodlarını yeniden kullanmayın. Yerel sync_deletions günlüğü hedefleri, yedeği ve sonucu saklar. Firebase'deki silme, telefonlardaki bağımsız yerel kopyaları veya başka bilgisayarların geçmişini uzaktan silmez.
- Windows'ta **%APPDATA%\tr.akub.command\backups**, macOS'ta **~/Library/Application Support/tr.akub.command/backups** altında UTC tarihli, bütünlüğü denetlenmiş SQLite kopyaları oluşturulur. Yedekler otomatik yüklenmez veya silinmez. Erişimi kısıtlayın ve boş disk alanını izleyin.
- İnceleme için yedeği çevrimdışı ve salt okunur açın. Kurtarma gerekiyorsa uygulamayı kapatın, mevcut klasörü WAL ve SHM dosyalarıyla ayrı saklayın. Temiz ve ağdan ayrılmış bir ortamda kopyaya **command.sqlite** adını verin. Eski WAL/SHM dosyalarını karıştırmayın. Kuyruğu ve yeni silme günlüğünü uzlaştırmadan ağı açmayın. Yerel kopya sunucudaki silmeyi geri almaz.