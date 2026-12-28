# Firebase eşitlemesi • Android 2.4.1 / Komuta 1.3.1

Bu sürümde LAN eşitlemesi durduruldu. Önce Komuta uygulamasını aynı Windows hesabında güncelleyin. Android uygulamasını mevcut kurulumun üzerine yükleyin. Uygulamaları kaldırmayın ve verilerini temizlemeyin. Komuta merkezinde odayı açıp Firebase bağlantısını kontrol edin. Telefonun odaya ilk katılımı internet gerektirir. GPS ve Yerel Room kuyruğu çevrimdışı çalışır. LoRa, Firestore kayıtlarını teslim edilmiş olarak işaretlemez.

## Yetkilendirme

Yönetici tarafından desktop_devices/{uid} belgesinde enabled=true ile kaydedilen bilgisayar yalnızca sahibi olduğu odada desktop_grants/{uid}/rooms/{hash} iznini oluşturabilir. Başkasının odası için yönetici ayrı izin vermelidir. Bir izni iptal etmek için enabled=false yapın. Cihaz kaydını devre dışı bırakmak daha önce verilen oda izinlerini kaldırmaz. Mevcut oda izinlerini de devre dışı bırakın. Kimlik bilgilerini değiştirmek farklı bir UID oluşmasına yol açabilir.

## Silme

Silme Denetimi ekranından etkin odayı ve eski oda kuyruklarını kontrol edin. PERMISSION_DENIED (403) durumunda bilgisayar UID ve oda iznini kontrol edin. İzin sorunu giderildikten sonra Bekleyenleri Tekrar Dene ve Şimdi Doğrula kullanılabilir. Telefonlar sunucudan doğrulanmış eksik belgeleri kontrol eder. Bekleyen yazımlar sırf bir sorgu boş döndüğü için silinmez. Komuta silme işareti ise bekleyen yazımları da geçersiz kılar. Firestore sahipliği doğrulanamayan eski LAN kayıtları yalnızca bulutta bulunmadıkları gerekçesiyle silinmez.

## Test

Canlı test sadece yeni ve boş bir QA odası içindir. build/check-firebase.json dosyasına code (AKUB-QA ve 20 büyük onaltılık karakter), hash (kodun küçük harfli SHA-256 özeti) ve uid (kayıtlı masaüstü kimliği) alanlarını sağlayın. Rust testini desktop/src-tauri içinden cargo test --lib firebase_android_drill -- --ignored --nocapture ile başlatın. Otomatik oda izni doğrulandıktan sonra test emülatöründe AndroidJUnitRunner ile DeviceTest#liveCloudRoundTrip testine qaRoom parametresini verin. Test sonunda yönetici QA oda iznini kaldırmalıdır. Kaynak paketine google-services.json ve anahtarlar dahil edilmemiştir.
