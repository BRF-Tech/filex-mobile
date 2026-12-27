# Privacy

filex for Android sends nothing to BRF Tech or to any third party. What it
sends goes to the filex server you connect to, and nowhere else.

- No analytics and no usage statistics.
- No crash reports, no crash or error SDK.
- No Firebase, no Google Play Services, no advertising ID.

## What stays on the phone

- The address of each server you add and the account's name, so the app can
  list your accounts.
- The language each account speaks and, from your server's language pack, the
  app's own texts in it. They go when you remove the account.
- The account's key (an API key the server issues to this phone). It is kept
  in the Android Keystore, locked behind your fingerprint, face or screen lock
  when you tick the lock box, and never in web storage.
- Files you save offline, and folders you keep on the phone, in the app's
  own storage.
- For each kept folder, a key of its own that the server issues to this
  phone and that opens that folder only. It is kept in the Android Keystore
  without the lock, so the folder can sync while the account is locked. The
  server lists it with the account's API keys, where you can revoke it.

- The camera backup, when you turn it on, has a key of its own as well: it
  opens the backup's folder only and cannot delete there. Turning the backup
  off ends that key on your server; if the server cannot be reached, the app
  says so, keeps the key and tries again when you open it. The app keeps a
  list of which photos were sent (their number on the phone, date and size),
  not copies of them.
- Files you upload in the background: a copy until the server has it, and a
  key for that folder, which is revoked when they are through (on an older
  server, the next time you open the account) and ends by itself after 30 days.
  When the server ends that key first (you changed your password and signed
  your devices out, say), the copy stays until you open the account again and
  the upload goes on, or until you cancel it.
- A file another app saves to your server through the Files app: a copy until
  the server has it, also while the account is locked. The app does not encrypt
  it itself. Offline files lists the ones that wait.
- When you turn notifications on, the keys that decrypt them. The private one
  is sealed with the Android Keystore and never leaves the phone.

Removing an account from the app deletes its key, its offline files and its
kept folders from the phone, stops its backup and notifications, and revokes
those keys on servers that offer it. What is only on this phone is not deleted
then: uploads and saves that wait, and kept folders with changes that did not
reach the server. The app says so when you sign out, and can delete them then.
On iOS it does not ask about a rename or a deletion in the Files app that has
not reached the server yet.
The Connect screen names them, with the account's address shortened, and lets
you delete them; they go to your server when you sign in to the same account
again, and to no other account. On an iPhone such a folder stays in the Files
app until then. Photos already backed up stay on your server. Uninstalling the
app deletes everything it kept.

## What leaves the phone

- Requests to your filex server: signing in, listing, uploads and downloads.
  Over https, except when you typed the address with `http://`, or typed an
  address on your local network without `https://` and the server there does
  not answer over https. The app then says "Connection not encrypted".
- When you sign in through the browser, your phone's browser shows your
  server's own sign-in page; that page is your server's, not ours.
- Kept folders sync with your server in the background, about once an hour
  and soon after a change.
- The camera backup, only when you turn it on: the photos in the phone's
  camera folder (on an iPhone, its photo library), those already there and
  every new one (and videos, if you choose), go to the folder you picked on your server, as they are, with the
  place they were taken when the photo carries it.
- Notifications while the app is closed, only when you turn them on. They come
  through a UnifiedPush app that you install and choose (ntfy or Sunup, for
  example), not through Google. The app gives your filex server the address
  that app made for it. Your server encrypts each message for this phone, so
  the UnifiedPush app and its server see when a message comes and how large it
  is, not what it says. Which server carries them is that app's choice, and
  its own privacy policy applies to it.
- When you share or open a file in another app, that file goes to the app you
  picked. Your server's folders are in the Files app: another app reads one of
  their files only when you pick it there. A locked account's folders are there
  only while the account is open in the app (on iPhone, only the folders you
  kept). A file fetched that way stays in the app's cache until room is needed
  or the account locks; you can turn this off in the app's settings. Signing
  out takes back what other apps were given.
- What a document or your server points at. Pictures a Markdown file or a book
  takes from the web load only when you say so. Office files and diagrams open
  with the ONLYOFFICE or draw.io address your server's administrator set.
- Your server's own web interface, when you open it in the app, is a page of
  your server's, as it is in a browser: what it loads is up to that server.
  filex's own, 0.73.2 and older, takes the decoder for a compressed 3D model
  from `www.gstatic.com` when you look at such a model there. The account's
  file view in the app does not show 3D models and asks no other address about
  one.

**0.2.0-beta.1 and 0.2.0-beta.2 do not keep to this.** On a page that draws a
PDF inside the app, as the one for signing does, they fetch a piece of pdf.js
(its worker) from a public CDN, `cdn.jsdelivr.net`. The request carries your
IP address and the piece's version, not the file or its name. 0.2.0-beta.3 and later carry that piece themselves.

## Permissions

- **Biometrics**, only to unlock an account you chose to lock.
- **Internet**, to reach your server.
- **Local network** (`ACCESS_LOCAL_NETWORK`, Android 17 and later; "Nearby
  devices" in the phone's settings), asked right before the app connects to a
  server on your local network, never for a server on the internet. The app
  connects to that server and does not look for other devices.
- **Notifications**, asked the first time you keep a folder or turn
  notifications on: a long sync's or upload's progress, what a folder, an
  upload or the backup needs from you, and your server's own notifications.
  Each kind can be turned off on its own in the phone's settings.
- **Photos and videos** (`READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`,
  `READ_MEDIA_VISUAL_USER_SELECTED`; `READ_EXTERNAL_STORAGE` on Android 12 and
  older), asked only when you turn on the camera backup, videos only when you
  add them. The backup has to find new photos by itself, which Android's
  photo picker cannot do. When you allow only some photos, only those are
  backed up.
- **The place in a photo** (`ACCESS_MEDIA_LOCATION`), with the photos: without
  it Android removes the place from the copy, and the backup would not be the
  photo you took. The app does not read or use it, and it never asks where the
  phone is.
- Granted by Android at install without asking, for background sync, backup and
  uploads: whether there is a network (`ACCESS_NETWORK_STATE`), keeping the
  phone awake while one runs (`WAKE_LOCK`), scheduling them again after a
  restart (`RECEIVE_BOOT_COMPLETED`), and finishing an upload you started after
  you leave the app (`RUN_USER_INITIATED_JOBS`).

- **Camera** (`CAMERA`), asked only when you press **Scan a code** to connect
  the phone to your filex, or when you take pictures in the file view's camera
  window. When you scan a code, the camera's picture is looked at on the phone, by
  code the app carries, and is not kept or sent. Without the camera you type
  the server's address. On an iPhone you can also take a photo or video when
  you choose files to upload; it goes to your own filex server.
- **Microphone**, on an iPhone only: asked when the camera opens for a photo or
  video to upload. Sound is recorded only in a video you take, and goes with it
  only to your own filex server. The app's pages never get the microphone. On
  Android the app does not ask for it.
- The **camera window** opens when an app your server's administrator installed
  asks for pictures (a document scanner, say) and you agree. Only the pictures
  you take and keep there go to that app, which runs in the file view and
  saves to your own filex server.

The app asks for nothing else: no contacts, no location of the phone.

Questions: open an [issue](https://github.com/BRF-Tech/filex-mobile/issues) or
email **security@brf.sh**.
