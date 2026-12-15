# filex: listing and release text drafts

Do not use before the [checklist](README.md) is done. On each platform keep
only the features that were verified. Square brackets are not listing text;
never write real access details here. Listings are written in English first;
the Turkish lines are the Turkish listing's text.

## GitHub Releases: beta release notes

**Title:** filex `<version>` (beta)

> Beta of filex for Android. Connect to your own filex server (filex 0.54.0
> or later): the app opens the server's own web interface in an isolated
> view, and a built-in backup explorer handles sharing from other apps and
> offline files.
>
> Install `filex-<version>.apk`, or add this repository to Obtainium with
> "Include prereleases" on. Every release is signed with the same key:
>
> - Certificate SHA-256: `[fingerprint from README.md → Signing certificate]`
> - APK SHA-256: `[sha256 of this APK]`
>
> Please test with sample files, not personal documents. Report problems as
> GitHub issues with the device model, Android version, app version, steps,
> expected and actual result; remove addresses, file names and personal
> details from screenshots.

## Google Play

**Name:** filex

**Short description**

- EN: Connect to your filex server to browse, preview and upload files.
- TR: Kendi filex sunucunuza bağlanın, dosyaları görüntüleyin ve yükleyin.

**Full description (EN)**

Browse folders on your filex server, preview supported files and upload to a
folder you choose. To send a file from another app, select filex in the share
menu.

Sign in directly in the isolated site view. Pair separately in the backup
explorer for device sharing.

You need the address of a reachable filex server and an account on it. Enter
the address and sign in on your server's login page. Your account permissions
determine which folders you can see and what you can do. The app does not
provide storage hosting.

**Full description (TR)**

Telefonunuzdan filex sunucunuzdaki klasörleri açın, desteklenen dosyaları
önizleyin ve seçtiğiniz klasöre dosya yükleyin. Başka bir uygulamadan dosya
göndermek için paylaşım menüsünde filex'i seçin.

Canlı görünümde doğrudan sitede oturum açın. Cihaz paylaşımı için yedek
gezginde ayrı hesap eşleştirin.

Başlamak için erişebildiğiniz bir filex sunucusunun adresi ve bu sunucuda bir
hesap gerekir. Adresi girin ve sunucunuzun giriş sayfasında oturum açın.
Görebildiğiniz klasörler ve yapabildiğiniz işlemler hesap izinlerinize
bağlıdır. Uygulama depolama hizmeti sağlamaz.

**Release notes (internal and closed testing)**

- EN: Try signing in, previewing a file and uploading from the share menu.
  Please use sample files only.
- TR: Sunucuya giriş, dosya önizleme ve paylaşım menüsünden yüklemeyi
  deneyebilirsiniz. Lütfen yalnızca örnek dosyalar kullanın.

## TestFlight: external group

**Beta App Description**

- EN: Use filex to access files on your own filex server from your iPhone.
  You'll need a server address and an account on that server. Please test
  with sample files rather than personal documents.
- TR: filex, kendi filex sunucunuzdaki dosyalara iPhone'dan erişmenizi
  sağlar. Test için bir sunucu adresine ve o sunucuda bir hesaba ihtiyacınız
  var. Lütfen gerçek belgeler yerine örnek dosyalar kullanın.

**What to Test (EN)**

1. Enter your server address and sign in directly on the site. Close and
   reopen. Is a fresh web login required?
2. Pair separately in the backup explorer. Preview a sample image. Share a
   small file to filex from another app. Does it appear exactly once in the
   folder you chose?
3. Sign out and reopen the app. Do you see the sign-in screen?
4. Send feedback through TestFlight with your device model, iOS version,
   build, steps, expected result and actual result. Remove addresses,
   filenames and personal details from screenshots.

**What to Test (TR)**

1. Sunucu adresini girin. Sunucu arayüzünde giriş yapın. Kapatıp yeniden
   açınca yeni bir web oturumu gerekiyor mu?
2. Yedek gezginde ayrıca giriş yapın. Bir örnek görseli önizleyin. Başka bir
   uygulamadan küçük bir dosyayı filex ile paylaşın. Seçtiğiniz klasörde tek
   kopya görünüyor mu?
3. Oturumu kapatıp uygulamayı yeniden açın. Giriş ekranına döndünüz mü?
4. TestFlight üzerinden cihaz modeli, iOS ve yapı sürümü, adımlar, beklenen
   ve gerçekleşen sonucu bildirin. Adresleri, dosya adlarını ve kişisel
   bilgileri ekran görüntülerinden çıkarın.

## Both stores: private review note

Only for App access / Beta App Review Information. Adapt it after the package
and the access are verified. Name a separately monitored [support address]
for Play's and TestFlight's feedback fields.

> Enter [review server URL] on the connection screen. Choose Open server
> interface and sign in directly on the site with the demo credentials
> provided in the private access fields. Close the site, pair separately in
> Backup explorer via the system browser, open [sample folder] and preview
> [sample image]. From another app, share a small sample document to filex,
> select [writable folder] and confirm the upload. Reopen the folder to verify
> the result.
>
> The primary view displays the selected server's current website in an
> isolated web view without native bridge access or app credentials. The
> backup file browser and native integrations are packaged with the build.
> The native integration receives files from the system share menu.
> [Describe any build-specific limitations and how to reproduce them.]
