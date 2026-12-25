<!--
The mobile privacy page, ready to publish (English, then Turkish).

Where: BRF-Tech/filex, docs/MOBILE-PRIVACY.md, which docs.filex.sh serves as
https://docs.filex.sh/MOBILE-PRIVACY. The app opens that address and both
stores name it, so it never moves. In the same change: an entry "Phone app
privacy" in the "Apps" group of docs-site/.vitepress/config.mts, a line in
docs/README.md, and a link from site/privacy/index.html, which speaks of the
desktop app only.

When: before the release that has the "Privacy policy" link. Copy the text
below this comment up to the line "Not published yet", and set the date to
that day. The part after that line joins the page with the iPhone app.
Keep it in step with PRIVACY.md.
-->

# Privacy: filex for Android

Last changed: [date]

The filex app is published by BRF Tech (BRF TEKNOLOJİ LİMİTED ŞİRKETİ). It
connects to a filex server that you, or an organization you belong to, runs. We
do not run that server and cannot see it.

**We do not collect any data through the app.** It has no analytics, no
advertising, no advertising ID, no tracking and no crash reporting service.

## What the app sends, and to whom

- **To your filex server:** your sign-in, the folders you open, and the files
  you upload, download or keep on the phone. The connection uses https, except
  in two cases: you typed the address with `http://`, or you typed an address on
  your local network without `https://` and the server there does not answer
  over https. The app then says "Connection not encrypted". Ask whoever runs the
  server how it keeps your data.
- **To addresses a document or your server names:** pictures a Markdown file or
  a book takes from the web load only when you say so. Office files and diagrams
  open with the ONLYOFFICE or draw.io address your server's administrator set.
  Your server's own web interface, when you open it in the app, loads what that
  server tells it to, as in a browser.
- **To apps you choose:** a file you share with or open in another app goes to
  that app. Your server's folders are in the phone's Files app: another app
  reads one of their files only when you pick it there. You can turn this off in
  the app's settings, and signing out takes back what apps were given.
- **To your browser:** signing in opens your server's own page in your phone's
  browser.

## What stays on the phone

- The address of each server you add and the account's name.
- The language each account speaks and, from your server's language pack, the
  app's texts in it.
- The account's key, in the Android Keystore. You can lock it behind your
  fingerprint, face or screen lock.
- Files you save offline and folders you keep on the phone.
- For each kept folder, for the camera backup and for uploads in the
  background, a key of its own that opens that folder only. These work while
  the account is locked, so they are kept without the lock.
- A copy of a file you upload in the background, until the server has it.
- A file you open through the Files app, until room is needed or the account
  locks. A file another app saves there, until the server has it, also while the
  account is locked; the app does not encrypt that copy itself.

They stay until you remove them. Removing an account deletes them from the
phone and revokes its keys on servers that support this. Files that did not
reach your server yet are kept for the same account; the Connect screen names
them and lets you delete them. Uninstalling the app
deletes them all.

## Photos

The camera backup may be missing from the version on Google Play; that version
does not ask for your photos. Where it exists, it is off until you turn it on. The app then reads your photos
and, if you choose, your videos, and copies them, including the place stored in
a photo, to the folder you picked on your server. They go nowhere else. If you
allow only some photos, only those are copied. The app keeps a list of what it
sent, not copies. Photos already on your server stay there when you turn the
backup off or remove the account.

## Notifications

Notifications are off until you turn them on.

They come through UnifiedPush: a distributor app you install and choose yourself,
not Google. The app gives your server the address that distributor made for this
phone. Your server encrypts each message. The distributor and its server see
when a message comes and how large it is, not what it says; their own privacy
policy applies.
## Permissions

- **Biometrics:** only to unlock an account you chose to lock.
- **Notifications:** progress of a long sync or upload, what a kept folder, an
  upload or the backup needs from you, and your server's notifications.
- **Local network** (Android 17 and later; "Nearby devices" in the phone's
  settings): only when your server is on your local network, asked before the
  app connects to it. The app connects to your server and does not look for
  other devices.
- **Camera:** only when you tap Scan a code to connect the phone to your filex.
  The picture is looked at on the phone and is neither kept nor sent. You can
  type the server's address instead. Also when an app on your server, such as a
  document scanner, asks for pictures and you take them: those you keep go to
  your server. On an iPhone also when you take a photo or video to upload; the
  microphone is asked for then. Sound is recorded only in a video you take, and
  goes only to your server. On Android the app asks for no microphone.
- **Photos and videos**, and the place stored in a photo: only for the camera
  backup, asked when you turn it on.
- Granted at install: internet and network state, and what background work needs
  (staying awake while it runs, starting again after a restart, finishing an
  upload you started).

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

# Gizlilik: Android için filex

Son değişiklik: [tarih]

filex uygulamasını BRF Tech (BRF TEKNOLOJİ LİMİTED ŞİRKETİ) yayımlar. Uygulama
sizin ya da bağlı olduğunuz bir kurumun çalıştırdığı filex sunucusuna bağlanır.
O sunucuyu biz çalıştırmayız ve göremeyiz.

**Uygulama üzerinden hiçbir veri toplamayız.** Kullanım istatistiği, reklam,
reklam kimliği, izleme ve çökme raporu servisi yoktur.

## Uygulama neyi, kime gönderir

- **filex sunucunuza:** oturum açma bilgileriniz, açtığınız klasörler ve
  yüklediğiniz, indirdiğiniz ya da telefonda tuttuğunuz dosyalar. Bağlantı
  https'dir; iki durum dışında: adresi `http://` ile yazdıysanız ya da yerel
  ağınızdaki bir adresi `https://` olmadan yazdıysanız ve oradaki sunucu https ile
  yanıt vermiyorsa. O zaman uygulama "Bağlantı şifresiz" yazar.
  Verilerinizin nasıl saklandığını sunucuyu çalıştırana sorun.
- **Bir belgenin ya da sunucunuzun gösterdiği adreslere:** Markdown dosyasının ya
  da kitabın web'den aldığı resimler yalnız siz isterseniz yüklenir. Office
  dosyaları ve diyagramlar, sunucu yöneticinizin belirlediği ONLYOFFICE ya da
  draw.io adresiyle açılır. Sunucunuzun kendi web arayüzünü uygulamada açarsanız
  o arayüz, tarayıcıda olduğu gibi sunucunuzun belirlediği şeyleri yükler.
- **Seçtiğiniz uygulamalara:** başka bir uygulamayla paylaştığınız ya da orada
  açtığınız dosya o uygulamaya gider. Sunucunuzun klasörleri telefonun Dosyalar
  uygulamasında görünür: başka bir uygulama oradaki bir dosyayı yalnız siz
  seçince okur. Bunu uygulamanın ayarlarından kapatabilirsiniz; hesaptan çıkınca
  uygulamalara verilen izinler geri alınır.
- **Tarayıcınıza:** oturum açarken sunucunuzun kendi sayfası telefonunuzun
  tarayıcısında açılır.

## Telefonda kalanlar

- Eklediğiniz her sunucunun adresi ve hesabın adı.
- Her hesabın dili ve sunucunuzun dil paketinden uygulamanın o dildeki metinleri.
- Hesabın anahtarı, Android Keystore'da. İsterseniz parmak izi, yüz ya da ekran
  kilidiyle kilitlersiniz.
- Çevrimdışı sakladığınız dosyalar ve telefonda tuttuğunuz klasörler.
- Telefonda tutulan her klasör, kamera yedeği ve arka plandaki yüklemeler için
  yalnız o klasörü açan ayrı bir anahtar. Bunlar hesap kilitliyken de çalışır,
  bu yüzden kilitsiz saklanır.
- Arka planda yüklediğiniz dosyanın, sunucuya ulaşana kadar bir kopyası.
- Dosyalar uygulamasından açtığınız dosya, yer gerekene ya da hesap kilitlenene
  kadar. Başka bir uygulamanın oraya kaydettiği dosya, hesap kilitliyken de,
  sunucuya ulaşana kadar; uygulama bu kopyayı ayrıca şifrelemez.

Siz kaldırana kadar dururlar. Hesabı kaldırınca telefondan silinir, anahtarları
da bunu destekleyen sunucularda iptal edilir. Sunucunuza henüz ulaşmamış
dosyalar aynı hesap için saklanır; bağlanma ekranı onları gösterir ve oradan
silebilirsiniz. Uygulamayı silmek hepsini siler.

## Fotoğraflar

Kamera yedeği Google Play'deki sürümde olmayabilir; o sürüm fotoğraf izni
istemez. Olduğu sürümlerde siz açana kadar kapalıdır. Açınca uygulama fotoğraflarınızı,
seçerseniz videolarınızı da okur ve fotoğrafın içindeki konum bilgisiyle
birlikte sunucunuzda seçtiğiniz klasöre kopyalar. Başka hiçbir yere gitmezler.
Yalnız bazı fotoğraflara izin verirseniz yalnız onlar kopyalanır. Uygulama neyi
gönderdiğinin listesini tutar, kopyasını tutmaz. Yedeği kapatınca ya da hesabı
kaldırınca sunucunuza gitmiş fotoğraflar orada kalır.

## Bildirimler

Bildirimler siz açana kadar kapalıdır.

UnifiedPush ile gelirler: Google üzerinden değil, kendi kurup seçtiğiniz bir
dağıtıcı uygulama üzerinden. Uygulama, dağıtıcının bu telefon için ürettiği
adresi sunucunuza verir. Sunucunuz her bildirimi şifreler. Dağıtıcı ve sunucusu
bir bildirimin ne zaman geldiğini ve boyutunu görür, içeriğini göremez; onların
kendi gizlilik politikası geçerlidir.

## İzinler

- **Biyometri:** yalnız kilitlemeyi seçtiğiniz hesabı açmak için.
- **Bildirimler:** uzun bir eşitlemenin ya da yüklemenin ilerlemesi, telefonda
  tutulan bir klasörün, yüklemenin ya da yedeğin sizden beklediği işler ve
  sunucunuzun bildirimleri.
- **Yerel ağ** (Android 17 ve sonrası; telefonun ayarlarında "Yakındaki
  cihazlar"): yalnız sunucunuz yerel ağınızdaysa, uygulama ona bağlanmadan önce
  sorulur. Uygulama sunucunuza bağlanır, başka cihaz aramaz.
- **Kamera:** yalnız telefonu filex'inize bağlamak için Kod okut'a dokunduğunuzda.
  Görüntü telefonda incelenir; saklanmaz, gönderilmez. Kod okutmak yerine
  sunucunun adresini yazabilirsiniz. Bir de sunucunuzdaki bir uygulama, örneğin
  bir belge tarayıcı, fotoğraf istediğinde ve siz çektiğinizde: sakladıklarınız
  sunucunuza gider. iPhone'da ayrıca yüklemek için fotoğraf ya da video
  çektiğinizde; o sırada mikrofon izni de sorulur. Ses yalnız çektiğiniz videoda
  kaydedilir ve yalnız sunucunuza gider. Android'de uygulama mikrofon istemez.
- **Fotoğraflar ve videolar** ile fotoğrafın içindeki konum: yalnız kamera yedeği
  için, siz yedeği açarken sorulur.
- Kurulumda verilenler: internet ve ağ durumu, bir de arka plan işlerinin
  gerektirdikleri (iş sürerken uyanık kalmak, yeniden başlatmadan sonra devam
  etmek, başlattığınız yüklemeyi bitirmek).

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

---

Not published yet: what joins the page with the iPhone app. Compare the relay's
part with the running relay's logs first.

- Title: "filex for Android and iOS", "Android ve iOS için filex".
- What stays on the phone: the key is in the iOS Keychain. On iOS remove the
  account before deleting the app, because iOS can keep a Keychain entry. / Anahtar
  iOS Anahtar Zinciri'nde durur. iOS'ta uygulamayı silmeden önce hesabı kaldırın:
  iOS, silinen bir uygulamanın Anahtar Zinciri kaydını tutabilir.
- Photos: to learn whether the internet can be reached, the camera backup on iOS
  asks for `https://www.apple.com`. No photo and nothing about you goes there. /
  iOS'ta kamera yedeği internete erişilip erişilmediğini anlamak için
  `https://www.apple.com` adresine sorar. Oraya fotoğraf ya da size ait bilgi gitmez.
- The Files app on iPhone: the whole server is there only after you turn it on in
  the app and in Files, and not for an account behind the lock; folders you keep
  are there also while the account is locked. / iPhone'da Dosyalar uygulaması:
  sunucunun tamamı yalnız siz hem uygulamada hem Dosyalar'da açınca görünür,
  kilitli hesapta görünmez; telefonda tuttuğunuz klasörler hesap kilitliyken de
  oradadır.
- Permissions: Face ID, only to unlock an account you chose to lock; camera, also
  when you take a photo or video to upload, which goes to your server; microphone,
  only for the sound of a video you take, which goes only to your server. / Face ID,
  yalnız kilitlemeyi seçtiğiniz hesabı açmak için; kamera, ayrıca yüklemek üzere
  fotoğraf veya video çekerken; çektiğiniz dosya sunucunuza gider; mikrofon,
  yalnız çektiğiniz videonun sesi için; o da yalnız sunucunuza gider.
- Notifications:

- **iPhone and iPad:** Apple delivers notifications only from the app's
  publisher, so your server sends them through a relay we run. Your server
  encrypts each message for your phone first. The relay receives your phone's
  notification token, your server's internet address and the encrypted message,
  passes the message and the token to Apple and forgets them. It cannot read
  the message. It has no database and writes no token, address or message to
  any log. For up to a few minutes it keeps a scrambled counter in memory to
  limit abuse. Apple handles the delivery under its own privacy policy.

- **iPhone ve iPad:** Apple bildirimi yalnız uygulamanın yayıncısından kabul
  eder, bu yüzden sunucunuz onu bizim çalıştırdığımız bir aktarıcı üzerinden
  gönderir. Sunucunuz her bildirimi önce telefonunuz için şifreler. Aktarıcı
  telefonunuzun bildirim jetonunu, sunucunuzun internet adresini ve şifreli
  bildirimi alır, bildirimi ve jetonu Apple'a iletir ve unutur. Bildirimi
  okuyamaz. Veritabanı yoktur; jetonu, adresi ya da bildirimi hiçbir günlüğe
  yazmaz. Kötüye kullanımı sınırlamak için bellekte en çok birkaç dakika
  karıştırılmış bir sayaç tutar. Teslimatı Apple kendi gizlilik politikasıyla
  yapar.
