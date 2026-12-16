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
- Files you save offline, in the app's own storage.

Removing an account from the app deletes its key and its offline files from
the phone. Uninstalling the app deletes everything it kept.

## What leaves the phone

- Requests to your filex server: signing in, listing, uploads and downloads.
  Over https unless you chose plain http (the app then says "Connection not
  encrypted").
- When you sign in through the browser, your phone's browser shows your
  server's own sign-in page; that page is your server's, not ours.
- When you share or open a file in another app, that file goes to the app you
  picked.

## Permissions

- **Biometrics**, only to unlock an account you chose to lock.
- **Internet**, to reach your server.

The app asks for nothing else: no contacts, no location, no camera or
microphone.

Questions: open an [issue](https://github.com/BRF-Tech/filex-mobile/issues) or
email **security@brf.sh**.
