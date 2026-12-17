# Privacy

filex for Android sends nothing to BRF Tech or to any third party. What it
sends goes to the filex server you connect to, and nowhere else.

- No analytics and no usage statistics.
- No crash reports, no crash or error SDK.
- No Firebase, no Google Play Services, no advertising ID.

## What stays on the phone

- The address of each server you add and the account's name, so the app can
  list your accounts.
- The account's key (an API key the server issues to this phone). It is kept
  in the Android Keystore, locked behind your fingerprint, face or screen lock
  when you tick the lock box, and never in web storage.
- Files you save offline, and folders you keep on the phone, in the app's
  own storage.
- For each kept folder, a key of its own that the server issues to this
  phone and that opens that folder only. It is kept in the Android Keystore
  without the lock, so the folder can sync while the account is locked. The
  server lists it with the account's API keys, where you can revoke it.

Removing an account from the app deletes its key, its offline files and its
kept folders from the phone, and revokes the folders' keys on servers that
offer it. Uninstalling the app deletes everything it kept.

## What leaves the phone

- Requests to your filex server: signing in, listing, uploads and downloads.
  Over https unless you chose plain http (the app then says "Connection not
  encrypted").
- When you sign in through the browser, your phone's browser shows your
  server's own sign-in page; that page is your server's, not ours.
- Kept folders sync with your server in the background, about once an hour
  and soon after a change.
- When you share or open a file in another app, that file goes to the app you
  picked. Kept folders are in the Files app: another app reads one of their
  files only when you pick it there. A locked account's folders are there only
  while the account is open in the app.

## Permissions

- **Biometrics**, only to unlock an account you chose to lock.
- **Internet**, to reach your server.
- **Notifications**, asked the first time you keep a folder: a long sync's
  progress and what a folder needs from you. Both kinds can be turned off on
  their own in the phone's settings.
- For kept folders' background sync, three that Android grants at install
  without asking: whether there is a network, keeping the phone awake while a
  sync runs, and scheduling the sync again after a restart.

The app asks for nothing else: no contacts, no location, no camera or
microphone.

Questions: open an [issue](https://github.com/BRF-Tech/filex-mobile/issues) or
email **security@brf.sh**.
