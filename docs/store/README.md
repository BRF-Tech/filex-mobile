# filex — Play açık test ve TestFlight harici beta

Hazırlık listesi · Resmî sayfalar 14 Aralık 2026'da kontrol edildi. Kutular yapılacak işleri gösterir; hesap, onay veya çalışan sürüm kanıtı değildir. [Açıklama taslakları](copy.md) ayrı. [Önceki plan](../PLAN.md) Play kapalı testi de ele alır; buradaki hedef **açık** testtir.

## 1. Kuruluş ve D‑U‑N‑S

- [ ] Yayıncı tüzel kişiyi ve imza yetkilisini belirle. Ticaret sicilindeki tam unvan, merkez adresi, posta adresi, telefon ve kuruluş alan adını karşılaştır. Marka adıyla yasal unvanı karıştırma.
- [ ] Yetkili, önce mevcut dokuz haneli D‑U‑N‑S kaydını kontrol etsin. Aynı tüzel kişi için iki mağazada aynı doğru kaydı kullan. Uyuşmazlık varsa yeni numara yerine D&B kaydını düzelt; eşitleme sonrası tekrar kontrol et. Yoksa ücretsiz başvuru yolunu planla. Belgeleri, numarayı ve kişisel bilgileri bu depoya koyma.
- [ ] Takvim: [Google](https://support.google.com/googleplay/android-developer/answer/13628312?hl=en) doğrudan D&B yolunda 30 güne kadar süre öngörür. [Apple](https://developer.apple.com/support/D-U-N-S/) kendi yolunda düzenleme için en çok 5 iş günü, Apple'a aktarım için 2 iş günü daha belirtir. Bunlar farklı yollar; üyelik ve uygulama incelemesi dahil değil.
- [ ] **Play — Organization:** ödeme profili ile D&B unvan/adres eşleşmesi, kuruluş ve yetkili kimlik belgeleri, web sitesi ve sahiplik doğrulaması, kuruluş telefonu, doğrulanabilir özel iletişim ve herkese açık geliştirici e-posta/telefonu, ücret ve varsa tacir beyanı hazır mı? Yayın öncesi herkese görünecek yasal bilgileri yetkili kontrol etsin.
- [ ] **Apple — Organization:** [üyelik şartları](https://developer.apple.com/programs/enroll/) uyarınca şube veya marka değil tüzel kişi; kuruluşu bağlayabilen Account Holder, gerçek adla iki faktörlü Apple Account, kurumsal e-posta ve çalışan herkese açık kuruluş sitesi gerekli. Yetki teyidi, sözleşme ve yıllık ücret için sorumluyu belirle.

## 2. Dağıtımı durduran teknik koşullar

**Güncel karar:** Uyumlu HTTPS sunucusunun `/drive/` sitesi ayrı, köprüsüz bir görünümde önceliklidir. Kullanıcı doğrudan sitede oturum açar. Paketli Vue yalnız yedektir; cihaz paylaşımı, çevrimdışı dosyalar ve sistem tarayıcısında ayrı hesap eşleştirmesi buradadır. [Teknik sınırlar](../PLAN.md#which-explorer-the-app-runs). Bu değişiklik mağaza onayı değildir.

| Resmî kural | Bu beta için karar |
| --- | --- |
| [Google Play — Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/16559646?hl=en): Play dışından kendini güncelleme ve DEX/JAR/.so gibi çalıştırılabilir kod indirme yasak. Android API'lerine dolaylı erişen yorumlanmış WebView JavaScript'i için istisna var; dinamik kod da politikalara tabi. JS arayüzü ekli WebView'da güvenilmeyen içerik veya doğrulanmamış URL yükleme ihlal örneği. | Vue adı tek başına yasak veya izin ölçütü değil. Kullanıcının belirttiği HTTPS sunucusu yerel köprüye erişebilecek güvenilir kod kaynağı sayılmaz. Sunucudan eklenti, güncelleme ya da `/embed/filex.js` çalıştırma. |
| [Apple 2.2, 2.5.2 ve 4.2](https://developer.apple.com/app-store/review/guidelines/#software-requirements): TestFlight da kurallara tabi. İşlev ekleyen/değiştiren kod indirilemez; basit web sitesi sarmalayıcısı yeterli değil. | Değişen siteyi açıkça beyan et; 2.5.2 ve 4.2 uygunluk değerlendirmesi tamamlanmadan dağıtma. İncelemeye paketteki gerçek cihaz işlevlerini göster. Yalnızca köprüyü kaldırmak 2.5.2 sorununu çözmez. |
| [Apple 4.7–4.7.5](https://developer.apple.com/app-store/review/guidelines/#mini-apps-mini-games-streaming-games-chatbots-plug-ins-and-game-emulators): belirli gömülü olmayan yazılımlara koşullu izin. 4.7.2 kapsamında bunlara Apple'ın önceden izni olmadan yerel API veya teknolojiler açılamaz. | Paketteki kendi kodunun kendi yerel eklentisini çağırması ile indirilen yazılıma API sunmak farklıdır. 4.7 genel bir uzaktan güncelleme izni değildir. Bu model düşünülürse ayrıca içerik denetimi, ödeme, her veri/izin paylaşımında açık rıza, dizin ve universal link'ler ile yaş denetimi değerlendirilmeden açma. |

- [ ] Her iki aday pakette başlangıç, giriş dönüşü, önizleme ve sunucu eklentilerinin yüklediği betikleri kontrol et. Uzak kodun köprüye ulaşmadığını, web görünümünün ayrı veri deposu kullandığını, uygulama kimliği almadığını ve paketli köprüde uzak kod çalışmadığını doğrula. Belirsizlik varsa dağıtımı durdur.
- [ ] Her platform için sürüm/yapı, cihaz, işletim sistemi, sunucu uyumluluğu ve sonuçları kaydet. Giriş, klasör gezinme, örnek yükleme, cihaz paylaşımı, oturum kapatma ve bağlantı kaybını dene. Çalışmayan özelliği metinden çıkar; temel akış bozuksa testi açma.
- [ ] İnceleme için sürekli erişilebilir, üretimden ayrı, örnek dosyalı ve yazılabilir sunucu ile süresi dolmayan sınırlı demo erişimi hazırla. Kişisel MFA, özel ağ veya insan müdahalesi gerekmesin. Bilgiler yalnız mağazanın özel inceleme alanlarına; herkese açık testte ayrı erişim kullan.
- [ ] Hesap, sunucu, dosya aktarımı, yerel saklama, SDK ve tanılama veri akışlarını çıkar. Gizlilik politikası, uygulama içi bağlantı, izin gerekçeleri, Play Data safety ve Apple App Privacy metinlerini gerçek paketle karşılaştır. Kendi sunucusuna bağlanıyor diye otomatik olarak “veri toplanmaz” seçme.

## 3. Google Play — açık test

- [ ] Kuruluş doğrulamasını ve kanal uygunluğunu kontrol et. [12 testçi / kesintisiz 14 gün](https://support.google.com/googleplay/android-developer/answer/14151465?hl=en) şartı 13 Kasım 2023'ten sonra açılmış **kişisel** hesapların kapalı testten üretim erişimi başvurusuna geçişi içindir. Bu hesaplarda açık test de üretim erişimini bekler; bunu kuruluş hesabına genelleme.
- [ ] Kalıcı paket kimliği, artan `versionCode`, güncel hedef API, Play App Signing ve imzalı AAB'yi doğrula. Herkese görünür liste için simge, özellik grafiği, gerçek ekran görüntüleri, destek, açıklama, ülkeler ve ücret durumunu hazırla.
- [ ] App content: App access, reklamlar, içerik derecesi, hedef kitle, ilgili izin beyanları ve [Data safety + gizlilik URL'si](https://support.google.com/googleplay/android-developer/answer/10787469?hl=en) hazır olsun. Son ikisi veri toplanmasa dahi açık test için gerekir.
- [ ] [Open testing](https://support.google.com/googleplay/android-developer/answer/9845334?hl=en): tek açık kanal; sınırsız veya en az 1.000 kişilik üst sınır (katılım hedefi değil). Geri bildirim adresi/URL'si ve sürüm notlarını belirle. Yetkili onayı sonrası inceleme ve yayılım tamamlanınca katılım bağlantısını harici Google hesabıyla doğrula. İç testçiler önce iç testten ayrılmalı.

## 4. TestFlight — harici beta

- [ ] Bundle ID, artan build numarası, dağıtım imzası, varsa paylaşım uzantısı ve yetkiler, gizlilik manifestleri, dışa aktarma/şifreleme soruları ve fiziksel cihaz sonucunu kontrol et. `TestFlight Internal Only` yapısı harici gruba uygun değil.
- [ ] [Önce iç grup, sonra harici grup](https://developer.apple.com/help/app-store-connect/test-a-beta-version/invite-external-testers/). Beta App Description, Feedback Email, inceleme iletişimi, demo erişimi, notlar ve yapıya özgü What to Test hazır mı?
- [ ] Yetkili onayından sonra ilk harici yapı için TestFlight App Review gerekir. Sonraki yapılar da incelemeye girebilir; önemli değişiklikleri yeniden incelet. Onaydan sonra e-posta veya herkese açık bağlantı, grup sınırı ve bildirim yöntemini doğrula.
- [ ] Uygulama başına en çok 10.000 harici testçi; [yapı başına en çok 90 gün](https://developer.apple.com/help/app-store-connect/test-a-beta-version/testflight-overview/). Yenileme sorumlusunu belirle. Sorunda bağlantıyı kapatmak mevcut yüklemeleri durdurmaz; gerekirse yapıyı erken sonlandır. Beta onayı App Store yayını değildir.
