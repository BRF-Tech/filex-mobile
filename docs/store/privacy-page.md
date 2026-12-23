<!--
Draft of the mobile privacy page for docs.filex.sh (English, then Turkish).
Publish the text below this comment as it is, after:
1. a release carries its own pdf.js worker (forms.md, "Needed in the build");
2. every part marked "When released" matches a release, or is taken out;
3. the date is set to the day it goes live.
Keep it in step with PRIVACY.md.
-->

# Privacy: filex for Android and iOS

Last changed: [date]

The filex app is published by BRF Tech (BRF TEKNOLOJİ LİMİTED ŞİRKETİ). It
connects to a filex server that you, or an organization you belong to, runs. We
do not run that server and cannot see it.

**We do not collect any data through the app.** It has no analytics, no
advertising, no advertising ID, no tracking and no crash reporting service.

## What the app sends, and to whom

- **To your filex server:** your sign-in, the folders you open, and the files
  you upload, download or keep on the phone. The connection uses https unless
  you chose plain http, and the app then says "Connection not encrypted". Ask
  whoever runs the server how it keeps your data.
- **To apps you choose:** a file you share with or open in another app goes to
  that app.
- **To your browser:** signing in opens your server's own page in your phone's
  browser.

## What stays on the phone

- The address of each server you add and the account's name.
- The account's key, in the Android Keystore or the iOS Keychain. You can lock
  it behind your fingerprint, face or screen lock.
- Files you save offline and folders you keep on the phone.

Removing an account deletes these from the phone. Uninstalling the app deletes
them on Android; on iOS remove the account first, because iOS can keep a
Keychain entry after an app is deleted.

## Photos *(When released)*

The camera backup may be missing from the version on Google Play; that version
does not ask for your photos. Where it exists, it is off until you turn it on. The app then reads your photos
and, if you choose, your videos, and copies them, including the place stored in
a photo, to the folder you picked on your server. They go nowhere else. If you
allow only some photos, only those are copied. The app keeps a list of what it
sent, not copies. Photos already on your server stay there when you turn the
backup off or remove the account.

## Notifications *(When released)*

Notifications are off until you turn them on.

- **Android** uses UnifiedPush: messages reach you through a distributor app you
  install and choose yourself. Your server encrypts them. The distributor and
  its server see when a message comes and how large it is, not what it says;
  their own privacy policy applies.
- **iPhone and iPad:** Apple delivers notifications only from the app's
  publisher, so your server sends them through a relay we run. Your server
  encrypts each message for your phone first. The relay receives your phone's
  notification token, your server's internet address and the encrypted message,
  passes the message and the token to Apple and forgets them. It cannot read
  the message. It has no database and writes no token, address or message to
  any log. For up to a few minutes it keeps a scrambled counter in memory to
  limit abuse. Apple handles the delivery under its own privacy policy.

## Permissions

- **Biometrics / Face ID:** only to unlock an account you chose to lock.
- **Notifications:** progress of a long sync, and what a kept folder needs from
  you.
- **Photos and videos** *(When released)*: only for the camera backup.
- **Camera** *(iOS, when released)*: only when you take a photo to upload.

## Your data and your rights

We hold no data about you from the app, so there is nothing for us to show,
correct or delete. For data on your filex server, contact whoever runs it.
Accounts are created and deleted on that server, not in the app.

The app is not directed at children.

## Contact

security@brf.sh, or an [issue](https://github.com/BRF-Tech/filex-mobile/issues)
for anything that is not private. If this page changes, the date above changes;
older versions are in the public source history.

---

# Gizlilik: Android ve iOS için filex

Son değişiklik: [tarih]

filex uygulamasını BRF Tech (BRF TEKNOLOJİ LİMİTED ŞİRKETİ) yayımlar. Uygulama
sizin ya da bağlı olduğunuz bir kurumun çalıştırdığı filex sunucusuna bağlanır.
O sunucuyu biz çalıştırmayız ve göremeyiz.

**Uygulama üzerinden hiçbir veri toplamayız.** Kullanım istatistiği, reklam,
reklam kimliği, izleme ve çökme raporu servisi yoktur.

## Uygulama neyi, kime gönderir

- **filex sunucunuza:** oturum açma bilgileriniz, açtığınız klasörler ve
  yüklediğiniz, indirdiğiniz ya da telefonda tuttuğunuz dosyalar. Siz http
  seçmedikçe bağlantı https'dir; http'de uygulama "Bağlantı şifresiz" yazar.
  Verilerinizin nasıl saklandığını sunucuyu çalıştırana sorun.
- **Seçtiğiniz uygulamalara:** başka bir uygulamayla paylaştığınız ya da orada
  açtığınız dosya o uygulamaya gider.
- **Tarayıcınıza:** oturum açarken sunucunuzun kendi sayfası telefonunuzun
  tarayıcısında açılır.

## Telefonda kalanlar

- Eklediğiniz her sunucunun adresi ve hesabın adı.
- Hesabın anahtarı, Android Keystore'da ya da iOS Anahtar Zinciri'nde. İsterseniz
  parmak izi, yüz ya da ekran kilidiyle kilitlersiniz.
- Çevrimdışı sakladığınız dosyalar ve telefonda tuttuğunuz klasörler.

Hesabı kaldırınca bunlar telefondan silinir. Android'de uygulamayı silmek de
bunları siler. iOS'ta önce hesabı kaldırın: iOS, silinen bir uygulamanın Anahtar
Zinciri kaydını tutabilir.

## Fotoğraflar *(Yayınlanınca)*

Kamera yedeği Google Play'deki sürümde olmayabilir; o sürüm fotoğraf izni
istemez. Olduğu sürümlerde siz açana kadar kapalıdır. Açınca uygulama fotoğraflarınızı,
seçerseniz videolarınızı da okur ve fotoğrafın içindeki konum bilgisiyle
birlikte sunucunuzda seçtiğiniz klasöre kopyalar. Başka hiçbir yere gitmezler.
Yalnız bazı fotoğraflara izin verirseniz yalnız onlar kopyalanır. Uygulama neyi
gönderdiğinin listesini tutar, kopyasını tutmaz. Yedeği kapatınca ya da hesabı
kaldırınca sunucunuza gitmiş fotoğraflar orada kalır.

## Bildirimler *(Yayınlanınca)*

Bildirimler siz açana kadar kapalıdır.

- **Android** UnifiedPush kullanır: bildirimler, kendi kurup seçtiğiniz bir
  dağıtıcı uygulama üzerinden gelir. Sunucunuz onları şifreler. Dağıtıcı ve
  sunucusu bir bildirimin ne zaman geldiğini ve boyutunu görür, içeriğini
  göremez; onların kendi gizlilik politikası geçerlidir.
- **iPhone ve iPad:** Apple bildirimi yalnız uygulamanın yayıncısından kabul
  eder, bu yüzden sunucunuz onu bizim çalıştırdığımız bir aktarıcı üzerinden
  gönderir. Sunucunuz her bildirimi önce telefonunuz için şifreler. Aktarıcı
  telefonunuzun bildirim jetonunu, sunucunuzun internet adresini ve şifreli
  bildirimi alır, bildirimi ve jetonu Apple'a iletir ve unutur. Bildirimi
  okuyamaz. Veritabanı yoktur; jetonu, adresi ya da bildirimi hiçbir günlüğe
  yazmaz. Kötüye kullanımı sınırlamak için bellekte en çok birkaç dakika
  karıştırılmış bir sayaç tutar. Teslimatı Apple kendi gizlilik politikasıyla
  yapar.

## İzinler

- **Biyometri / Face ID:** yalnız kilitlemeyi seçtiğiniz hesabı açmak için.
- **Bildirimler:** uzun bir eşitlemenin ilerlemesi ve telefonda tutulan bir
  klasörün sizden beklediği işler.
- **Fotoğraflar ve videolar** *(Yayınlanınca)*: yalnız kamera yedeği için.
- **Kamera** *(iOS, yayınlanınca)*: yalnız yüklemek üzere fotoğraf çekerken.

## Verileriniz ve haklarınız

Uygulamadan gelen, size ait hiçbir veri tutmayız; bu yüzden gösterecek,
düzeltecek ya da silecek bir şey yoktur. filex sunucunuzdaki veriler için
sunucuyu çalıştırana başvurun. Hesaplar uygulamada değil, o sunucuda açılır ve
silinir.

Uygulama çocuklara yönelik değildir.

## İletişim

security@brf.sh ya da özel olmayan konular için bir
[kayıt](https://github.com/BRF-Tech/filex-mobile/issues). Bu sayfa değişirse
yukarıdaki tarih de değişir; eski sürümler açık kaynak geçmişindedir.
