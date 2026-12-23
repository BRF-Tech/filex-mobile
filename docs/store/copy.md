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

The listing is in [listing/android](listing/android). It describes the released
app only.

**Add when released** (sections of the full description, after "KEEP FILES WITH
YOU"). "BACK UP YOUR PHOTOS" belongs to the full build only: leave it out when
Play carries [the other one](forms.md#two-builds).

> BACK UP YOUR PHOTOS
> • Copy new photos and videos to a folder on your own server, in the
> background.
> • Choose Wi-Fi only, charging only, and whether videos are included.
>
> NOTIFICATIONS
> • Hear about what happens to your files, through UnifiedPush and without
> Google Play Services.

> FOTOĞRAFLARINIZI YEDEKLEYİN
> • Yeni fotoğraf ve videoları arka planda kendi sunucunuzdaki bir klasöre
> kopyalayın.
> • Yalnız Wi-Fi'da, yalnız şarjda ve videolar dahil seçenekleri sizde.
>
> BİLDİRİMLER
> • Dosyalarınızla ilgili olaylardan UnifiedPush ile, Google Play Hizmetleri
> olmadan haberdar olun.

**Release notes (internal and closed testing)**

- EN: Try signing in, previewing a file and uploading from the share menu.
  Please use sample files only.
- TR: Sunucuya giriş, dosya önizleme ve paylaşım menüsünden yüklemeyi
  deneyebilirsiniz. Lütfen yalnızca örnek dosyalar kullanın.

## TestFlight: external group

The App Store listing is in [listing/ios](listing/ios); all of it waits for the
iOS release.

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

In [forms.md → Review access](forms.md#review-access).
