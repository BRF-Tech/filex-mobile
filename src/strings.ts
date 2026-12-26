import { OWN_LANGUAGES, ownTexts } from './own-texts';

/**
 * The app's own sentences (connect, waiting, settings, share bar). Everything
 * inside the file view is the explorer's.
 *
 * English and Turkish are here. Any other language comes from the server's
 * language pack, as the file view's does (src/locale.ts), under the same key
 * after "mobile."; a text the pack lacks is said in English. The ones no pack
 * may change (src/own-words.ts) are the app's own in every language
 * (src/own-texts.ts), else English. A `{name}` is
 * filled in, and a key with a number has one text per plural form of its
 * language: `<key>_one`, `<key>_few` and so on, the plain key for the rest.
 * The last number of the text picks the form.
 *
 * filex's catalogue takes these tables as they are (scripts/i18n-source.mjs):
 * the `i18n` comments are for the people who translate them.
 */
export const en = {
  // i18n: The heading of the first screen
  title: 'Connect to your filex',
  scan: 'Scan a code',
  scanWhere: 'On a computer, open your filex and go to Settings, Devices, Connect a phone. Then point the camera at the code there.',
  scanOther: 'That is not a code for connecting a phone to filex.',
  scanDenied: 'filex may not use the camera. Allow the camera for filex in the phone’s settings, or type the server’s address instead.',
  scanNoCamera: 'The camera could not be opened. Type the server’s address instead.',
  consentTitle: 'Connect to {name}?',
  consentBody: 'This phone will be signed in to this account. Go on only if this is your server and your account.',
  consentAccount: 'Account:',
  consentNoAccount: 'the server gave no valid account name',
  consentName: 'The name this server gives itself:',
  consentOther: 'Not the account on this phone ({accounts}). Go on only if this one is yours too: its owner sees everything you put there.',
  consentCheck: 'The browser asks which number this phone shows. Choose this one there.',
  consentWaiting: 'Waiting for your choice…',
  consentInsecure: 'This server’s address is http://: the connection is not encrypted.',
  consentYes: 'Connect',
  connectFromLink: 'A link asks this phone to connect to {server}. Go on only if you scanned the code of your own filex.',
  continueLink: 'Continue',
  connectOld: 'This server cannot connect a phone with a code: its filex is too old. Type the server’s address instead, or ask its administrator to update it.',
  connectUsed: 'This code was already used by a phone. Show a new one in the browser and scan it.',
  connectExpired: 'This code is no longer valid. Show a new one in the browser and scan it.',
  connectRefused: 'The browser did not let this phone in: it was cancelled there, another number was chosen, or that browser was signed out. Show a new code to try again.',
  connectMoved: '{server} answers, but not as a filex does. It may send the phone on to another address, where the app does not take your code. In the browser, open filex at the address it ends up at and show the code there.',
  connectSlow: '{server} took too long to answer. Show a new code in the browser and scan it.',
  connectUnsure: 'The connection was lost at the last step. If the browser says that this phone is connected, press Disconnect there. Then scan a new code.',
  connectBusy: 'Too many attempts. Wait a minute and try again.',
  connectUnreachable: 'This phone cannot reach {server}. If the server is on a home or office network, connect the phone to that network.',
  serverLabel: 'Server address',
  serverPlaceholder: 'files.example.com',
  // i18n: Button: opens the server's own web page inside the app
  live: 'Open server interface',
  liveHint: 'Your server’s own interface, in a separate session that ends when you close it.',
  savedAccounts: 'Saved accounts',
  unavailable: 'Server interface unavailable. Check the address and the connection, or add the account to this phone. If the server has no certificate, try typing the address with http://; the connection will not be encrypted.',
  continue: 'Add the account to this phone',
  // i18n: Stands between two ways to go on
  or: 'or',
  hint: 'You sign in on your server’s own page in the browser; the app never sees your password. The account stays on this phone: lock, offline files and sharing from other apps.',
  waitingTitle: 'Finish signing in in the browser',
  waitingBody: 'When the browser has signed you in, it brings you back here. If it does not, type the code it shows.',
  codeLabel: 'Code from the browser',
  useCode: 'Use this code',
  openAgain: 'Open the browser again',
  cancel: 'Cancel',
  cancelStep: 'Cancel',
  signingIn: 'Signing in…',
  failed: 'Sign-in failed',
  memoryOnly: 'This phone has no usable keystore, so the sign-in lasts until the app closes.',
  signedOutTitle: 'Signed out',
  signedOut: 'The server no longer accepts this phone’s sign-in.',
  signInAgain: 'Sign in again',
  signOut: 'Sign out',
  menuSignOut: 'Sign out',
  shareTitle: '{n} files to upload',
  shareTitle_one: '{n} file to upload',
  // i18n: Upload here is the button "uploadHere"
  shareBody: 'Open the folder it should go to, then tap Upload here.',
  shareSkipped: '{n} items could not be read.',
  shareSkipped_one: '{n} item could not be read.',
  // i18n: Button: uploads the shared files into the folder on the screen
  uploadHere: 'Upload here',
  dismiss: 'Dismiss',
  uploadBackground: 'Upload in the background',
  // i18n: {of} files in all, {n} is the one going up now; {of} picks the plural form
  uploading: 'Uploading file {n} of {of}…',
  uploading_one: 'Uploading {of} file…',
  uploaded: 'Uploaded {n} files',
  uploaded_one: 'Uploaded {n} file',
  uploadsFailed: '{n} files could not be uploaded.',
  uploadsFailed_one: '{n} file could not be uploaded.',
  uploadsWaitForKey: '{n} files are still on this phone: the server no longer accepts their key. Open their account, or sign in again, and they go on.',
  uploadsWaitForKey_one: '{n} file is still on this phone: the server no longer accepts its key. Open its account, or sign in again, and it goes on.',
  uploadEncrypted: 'This folder is encrypted: upload with the file view’s own Upload.',
  uploadNoFolder: 'Open the folder the files should go to first.',
  uploadForbidden: 'You cannot upload to this folder.',
  privacy: 'Privacy policy',
  switchAccount: 'Switch or add account',
  menu: 'Menu',
  close: 'Close',
  confirmSignOut: 'Sign out of this account on this phone? Where the server allows it, the phone’s key there is revoked too.',
  signedOutDone: 'Signed out. The server no longer accepts this phone’s key.',
  revokeUnsupported: 'Signed out on this phone. This server cannot revoke the phone’s key itself: remove it under API keys on the server.',
  revokeFailed: 'Signed out on this phone, but the server could not be reached to revoke its key: remove it under API keys on the server.',
  revokeSkipped: 'Signed out on this phone. Its key on the server stays valid until you remove it under API keys on the server.',
  // i18n: Question before the file view is left
  confirmSwitch: 'Leave the file view? Active transfers may stop.',
  // i18n: The answer that leaves the file view
  continueAnyway: 'Leave',
  biometric: 'Lock this account with fingerprint, face or the screen lock',
  noBiometrics: 'This phone has no screen lock. Set one up first (a fingerprint or face can come with it), or sign in without the lock.',
  biometricChanged: 'This phone’s fingerprints, face or screen lock changed, so the saved sign-in can no longer be opened. Sign in again.',
  lockedTitle: 'filex is locked',
  unlock: 'Unlock',
  unlockReason: 'Unlock to go on using this account',
  unlockFailed: 'Not unlocked. Try again.',
  lockTurnedAway: 'The lock was not opened, so nothing changed.',
  // i18n: {why} is the system's own sentence
  lockRefused: 'The lock could not be opened: {why}',
  removeWithoutUnlock: 'The lock was not opened. Remove the account from this phone anyway? Its offline files go with it. Its key on the server stays valid until you remove it under API keys on the server.',
  removeAnyway: 'Remove anyway',
  lockNotSaved: 'The account was not added, as the lock was not opened. Try again, or add it without the lock.',
  otherAccount: 'Use another account',
  offline: 'Offline files',
  emptyPins: 'No files or folders kept on this device.',
  // i18n: Save offline and Keep on phone are the buttons "pin" and "keepFolder"; Files is the phone's own app
  emptyPinsHint: 'Select a file and tap Save offline: it stays here, readable without a connection. Select a folder and tap Keep on phone: it syncs both ways and shows in the Files app.',
  unreachableTitle: 'Cannot connect',
  unreachable: 'Only offline files are available until the server can be reached.',
  // i18n: Button
  retry: 'Try again',
  localNetworkWhy: '{server} is on your local network. Android asks you before an app may connect to devices there. filex uses it only to reach your server.',
  localNetworkGoOn: 'Continue',
  // i18n: “Nearby devices” is the name of Android's permission: write it as Android does in this language
  localNetworkRefused: 'Your server is on the local network, and filex may not use it. Allow “Nearby devices” for filex in the phone’s settings, then try again.',
  localNetworkSettings: 'Open settings',
  openIn: 'Open in…',
  // i18n: Button: keeps a copy of one file on the phone
  pin: 'Save offline',
  pinned: 'Saved {name} for offline use',
  unpin: 'Remove from device',
  saveWaiting: 'Not on the server yet. filex keeps trying.',
  saveRefused: 'The server did not take it. It is only on this phone.',
  saveUnfinished: 'An app stopped before it had finished saving. It goes to the server beside the file.',
  saveRetrying: 'Sending it again…',
  saveCopy: 'Save a copy…',
  saveCopied: 'Copy saved',
  saveDrop: 'Delete',
  saveDropConfirm: 'Delete {name} from this phone? The server does not have it.',
  filesLeft_one: '1 file is only on this phone and not on the server yet. It goes there when you sign in to this account again, and to no other account.',
  filesLeft: '{n} files are only on this phone and not on the server yet. They go there when you sign in to this account again, and to no other account.',
  filesLeftUnknown: 'filex could not tell whether files that are not on the server yet are still on this phone. If there are any, they go there when you sign in to this account again.',
  filesNotDeleted: 'What was waiting on this phone could not be deleted. It may still be here: delete it from this screen.',
  leftDelete: 'Delete anyway',
  leftDeleteConfirm: 'Delete what is only on this phone of {account}? The server does not have it.',
  setWifiSaves: 'So do files other apps save through the Files app.',
  // i18n: Button: keeps a folder on the phone, synced both ways
  keepFolder: 'Keep on phone',
  folderKept: '{name} is kept on this phone and syncs both ways. It also shows in the Files app.',
  folderAlready: '{name} is already kept on this phone.',
  folderCovered: 'It already syncs with {parent}, kept on this phone.',
  folderForbidden: 'The server gave this phone no key for that folder: it may need you to have write access there.',
  folderUnreachable: 'The server could not be reached. Try again when connected.',
  folderFailed: 'The folder could not be kept on this phone.',
  folderSynced: 'Last synced {when}',
  folderNever: 'Waiting for its first sync',
  folderQueued: 'Waiting to sync',
  folderSyncing: 'Syncing…',
  folderError: 'The last sync failed; filex tries again.',
  // i18n: “Nearby devices”: as Android names the permission in this language
  folderLocalNetwork: 'Not syncing: filex may not use the local network your server is on. Allow “Nearby devices” for filex in the phone’s settings.',
  folderKeyGone: 'The server no longer accepts this folder’s key.',
  folderGone: 'The folder is no longer on the server.',
  folderLocalGone: 'The copy on this phone is missing; nothing was changed on the server.',
  // i18n: Asked before files deleted on the phone are deleted on the server
  folderHeldDeletes: '{n} files were removed on this phone. Delete them on the server too?',
  folderHeldDeletes_one: '{n} file was removed on this phone. Delete it on the server too?',
  folderHeldUploads: '{n} files are only on this phone.',
  folderHeldUploads_one: '{n} file is only on this phone.',
  folderDeleteThere: 'Delete on server',
  folderBringBack: 'Bring back',
  folderUpload: 'Upload',
  folderResume: 'Resume',
  folderSyncNow: 'Sync now',
  folderRemove: 'Remove',
  folderRemoveConfirm: 'Stop keeping {name} on this phone? Its copy here is deleted; the server keeps the folder.',
  folderPending: '{n} changes made on this phone are not on the server yet. Remove anyway? They are lost.',
  folderPending_one: '{n} change made on this phone is not on the server yet. Remove anyway? It is lost.',
  folderPendingUnknown: 'filex could not tell whether every change made on this phone is on the server. Remove anyway? Any that is not is lost.',
  folderKeyLeft: 'Removed from this phone. The folder’s key could not be revoked on the server: remove it under API keys there.',
  keysLeft: 'Some keys for kept folders, the camera backup or uploads could not be revoked on the server: remove them under API keys there.',
  settings: 'Backup, sync and notifications',
  settingsNoBackup: 'Sync and notifications',
  setBackup: 'Camera backup',
  setBackupOn: 'Back up the camera roll',
  setBackupHint: 'The photos in the phone’s camera folder, and every new one, go to a folder on your server, also with the app closed. Nothing is deleted there.',
  // i18n: The same as setBackupHint, on an iPhone
  setBackupHintIos: 'The photos in this iPhone’s library, and every new one, go to a folder on your server, also with the app closed. Nothing is deleted there.',
  setFolder: 'Folder on the server',
  setFolderHere: 'Use the open folder',
  setFolderNone: 'Open the folder in the file view first.',
  setBackupWifi: 'Back up only on Wi-Fi',
  setCharging: 'Back up only while charging',
  setVideos: 'Videos too',
  setBackupNow: 'Back up now',
  backupRunning: 'Backing up, {n} left…',
  backupRunning_one: 'Backing up, {n} left…',
  backupWaiting: '{n} are waiting for Wi-Fi or the charger.',
  backupWaiting_one: '{n} is waiting for Wi-Fi or the charger.',
  backupDone: 'Everything is backed up. Last backup: {when}',
  backupNever: 'Waiting for the first backup',
  backupError: 'The last backup failed; filex tries again.',
  // i18n: “Nearby devices”: as Android names the permission in this language
  backupLocalNetwork: 'The backup stopped: filex may not use the local network your server is on. Allow “Nearby devices” for filex in the phone’s settings.',
  backupFailed: '{n} could not be uploaded.',
  backupFailed_one: '{n} could not be uploaded.',
  backupKeyLeft: 'The server could not be reached to remove the backup’s old key, so it is still valid there. filex tries again when you open the app or these settings; you can also remove it under API keys on the server.',
  backupSome: 'filex sees only the photos you allowed. To back up all of them, allow all photos in the phone’s settings.',
  backupNoAccess: 'filex may not see the photos. Allow photos for filex in the phone’s settings.',
  backupEncrypted: 'That folder is encrypted: only the file view can write there. Choose another folder.',
  setPush: 'Notifications',
  setPushOn: 'Notify when the app is closed',
  setPushHint: 'Encrypted for this phone. A locked account’s notifications do not say what they are about.',
  // i18n: {app} is the name of another app on the phone
  pushThrough: 'Through {app}',
  pushServer: 'This server does not offer notifications to the app: its filex is too old, or they are turned off there.',
  pushNoDistributor: 'filex uses no Google service for this: a UnifiedPush app on the phone brings the notifications, and there is none. Install one (ntfy or Sunup, for example), then turn this on again.',
  pushPermission: 'Notifications are off for filex. Allow them in the phone’s settings, then turn this on again.',
  pushLeft: 'Turned off here, but the server could not be told and may still send some to this phone. When it can be reached, turn them on once and then off again.',
  pushFailed: 'This phone could not be registered for notifications. Turn it off and on to try again.',
  setSync: 'Sync',
  setFiles: 'Files app',
  setFilesOn: 'Show this server in the Files app',
  setFilesHint: 'Every file of this account can be opened and saved from other apps without keeping it on the phone. A file is fetched when you open it.',
  setFilesLocked: 'Not for an account behind the lock: the Files app would show it to anyone who can unlock this phone.',
  setWifi: 'Only on Wi-Fi',
  // i18n: Sync now and Back up now are the buttons "folderSyncNow" and "setBackupNow"
  setWifiHint: 'Kept folders, background uploads and the camera backup of every account wait for Wi-Fi. Sync now and Back up now do not wait.',
  // i18n: Sync now is the button "folderSyncNow"
  setWifiHintNoBackup: 'Kept folders and background uploads of every account wait for Wi-Fi. Sync now does not wait.',
  setFailed: 'The setting could not be changed.',
  fileFailed: 'The file operation could not be completed.',
  downloading: 'Downloading {name}…',
  saved: 'Saved {name}',
  expired: 'This code has expired. Open the browser again.',
  loading: 'Connecting…',
  liveStopped: 'The server interface stopped unexpectedly and was closed. You can add the account to this phone instead.',
  serverTooOld: 'This server runs filex {release}. The app needs filex {minimum} or later: ask the server administrator to update it.',
  serverUnknown: 'This address did not say which filex it runs: it is older than filex {minimum} or not a filex server. Check the address.',
  serverUnreachable: 'Cannot reach the server. Check the address and the connection. If the server has no certificate, try typing the address with http://; the connection will not be encrypted.',
  insecure: 'Connection not encrypted',
  insecureNote: 'Connection not encrypted (http): your password and files cross the network in the clear. Use it only on a network you trust.',
} as const;

type Key = keyof typeof en;
export const tr: Record<Exclude<Key, `${string}_one`>, string> & Partial<Record<Key, string>> = {
  title: 'filex sunucuna bağlan',
  scan: 'Kod okut',
  scanWhere: 'Bilgisayarda filex’i aç, Ayarlar, Cihazlar, Telefonu bağla yolunu izle. Sonra kamerayı oradaki koda tut.',
  scanOther: 'Bu, filex’e telefon bağlamak için bir kod değil.',
  scanDenied: 'filex kamerayı kullanamıyor. Telefonun ayarlarında filex için kameraya izin ver ya da sunucunun adresini yaz.',
  scanNoCamera: 'Kamera açılamadı. Bunun yerine sunucunun adresini yaz.',
  consentTitle: '{name} sunucusuna bağlanılsın mı?',
  consentBody: 'Bu telefonda bu hesaba giriş yapılacak. Yalnız bu senin sunucun ve senin hesabınsa devam et.',
  consentAccount: 'Hesap:',
  consentNoAccount: 'sunucu geçerli bir hesap adı vermedi',
  consentName: 'Bu sunucunun kendine verdiği ad:',
  consentOther: 'Bu, telefondaki hesaptan ({accounts}) başka bir hesap. Yalnız bu da seninse devam et: buraya koyduğun her şeyi hesabın sahibi görür.',
  consentCheck: 'Tarayıcı bu telefonda hangi sayının göründüğünü soruyor. Orada bunu seç.',
  consentWaiting: 'Seçmen bekleniyor…',
  consentInsecure: 'Bu sunucunun adresi http://: bağlantı şifresiz.',
  consentYes: 'Bağlan',
  connectFromLink: 'Bir bağlantı bu telefonun {server} sunucusuna bağlanmasını istiyor. Yalnız kendi filex’inin kodunu okuttuysan devam et.',
  continueLink: 'Devam et',
  connectOld: 'Bu sunucu kodla telefon bağlayamıyor: filex sürümü eski. Bunun yerine sunucunun adresini yaz ya da yöneticisinden güncellemesini iste.',
  connectUsed: 'Bu kod daha önce bir telefonda kullanıldı. Tarayıcıda yeni bir kod gösterip onu okut.',
  connectExpired: 'Bu kod artık geçerli değil. Tarayıcıda yeni bir kod gösterip onu okut.',
  connectRefused: 'Tarayıcı bu telefona izin vermedi: orada iptal edildi, başka bir sayı seçildi ya da o tarayıcıda oturum kapatıldı. Yeniden denemek için yeni bir kod göster.',
  connectMoved: '{server} cevap veriyor ama filex gibi değil. Telefonu başka bir adrese yönlendiriyor olabilir; uygulama kodunu oraya götürmez. Tarayıcıda filex’i yönlendirdiği adreste açıp kodu orada göster.',
  connectSlow: '{server} zamanında cevap vermedi. Tarayıcıda yeni bir kod gösterip onu okut.',
  connectUnsure: 'Bağlantı son adımda koptu. Tarayıcı bu telefonun bağlandığını söylüyorsa orada Bağlantıyı kes’e bas. Sonra yeni bir kod okut.',
  connectBusy: 'Çok fazla deneme yapıldı. Bir dakika bekleyip yeniden dene.',
  connectUnreachable: 'Bu telefon {server} sunucusuna ulaşamıyor. Sunucu ev ya da ofis ağındaysa telefonu o ağa bağla.',
  serverLabel: 'Sunucu adresi',
  serverPlaceholder: 'dosyalar.ornek.com',
  live: 'Sunucu arayüzünü aç',
  liveHint: 'Sunucunun kendi arayüzü; ayrı bir oturumda açılır, kapatınca oturum biter.',
  savedAccounts: 'Kayıtlı hesaplar',
  unavailable: 'Sunucu arayüzü açılamadı. Adresi ve bağlantını kontrol et ya da hesabı bu telefona ekle. Sunucunun sertifikası yoksa adresi http:// ile yazmayı dene; bağlantı şifresiz olur.',
  continue: 'Hesabı bu telefona ekle',
  or: 'ya da',
  hint: 'Girişi tarayıcıda, sunucunun kendi sayfasında yaparsın; uygulama parolanı görmez. Hesap bu telefonda kalır: kilit, çevrimdışı dosyalar ve başka uygulamalardan paylaşım.',
  waitingTitle: 'Girişi tarayıcıda tamamla',
  waitingBody: 'Tarayıcı girişi bitirince seni buraya geri getirir. Getirmezse tarayıcının gösterdiği kodu yaz.',
  codeLabel: 'Tarayıcıdaki kod',
  useCode: 'Bu kodu kullan',
  openAgain: 'Tarayıcıyı yeniden aç',
  cancel: 'Vazgeç',
  cancelStep: 'Vazgeç',
  signingIn: 'Giriş yapılıyor…',
  failed: 'Giriş olmadı',
  memoryOnly: 'Bu telefonda kullanılabilir bir anahtar deposu yok; giriş uygulama kapanana kadar geçerli.',
  signedOutTitle: 'Oturum kapandı',
  signedOut: 'Sunucu bu telefonun girişini artık kabul etmiyor.',
  signInAgain: 'Yeniden giriş yap',
  signOut: 'Çıkış yap',
  menuSignOut: 'Çıkış yap',
  shareTitle: 'Yüklenecek {n} dosya',
  shareBody: 'Gideceği klasörü aç, sonra Buraya yükle’ye dokun.',
  shareSkipped: '{n} öğe okunamadı.',
  uploadHere: 'Buraya yükle',
  dismiss: 'Kapat',
  uploadBackground: 'Arka planda yükle',
  uploading_one: '{of} dosya yükleniyor…',
  uploading: '{of} dosyadan {n}. yükleniyor…',
  uploaded: '{n} dosya yüklendi',
  uploadsFailed: '{n} dosya yüklenemedi.',
  uploadsWaitForKey: '{n} dosya hâlâ bu telefonda: sunucu anahtarını artık kabul etmiyor. Hesabını aç ya da yeniden giriş yap, yükleme sürer.',
  uploadEncrypted: 'Bu klasör şifreli: dosya görünümünün kendi Yükle’siyle yükle.',
  uploadNoFolder: 'Önce dosyaların gideceği klasörü aç.',
  uploadForbidden: 'Bu klasöre yükleyemezsin.',
  privacy: 'Gizlilik politikası',
  switchAccount: 'Hesap değiştir veya ekle',
  menu: 'Menü',
  close: 'Kapat',
  confirmSignOut: 'Bu hesaptan bu telefonda çıkılsın mı? Sunucu izin veriyorsa telefonun oradaki anahtarı da iptal edilir.',
  signedOutDone: 'Çıkış yapıldı. Sunucu bu telefonun anahtarını artık kabul etmiyor.',
  revokeUnsupported: 'Bu telefonda çıkış yapıldı. Bu sunucu telefonun anahtarını kendisi iptal edemiyor: sunucuda API anahtarları sayfasından sil.',
  revokeFailed: 'Bu telefonda çıkış yapıldı ama anahtarı iptal etmek için sunucuya ulaşılamadı: sunucuda API anahtarları sayfasından sil.',
  revokeSkipped: 'Bu telefonda çıkış yapıldı. Sunucudaki anahtarı, sunucuda API anahtarları sayfasından silene kadar geçerli kalır.',
  confirmSwitch: 'Dosya görünümünden çıkılsın mı? Devam eden aktarımlar durabilir.',
  continueAnyway: 'Çık',
  biometric: 'Bu hesabı parmak izi, yüz ya da ekran kilidiyle kilitle',
  noBiometrics: 'Bu telefonda ekran kilidi yok. Önce bir ekran kilidi kur (parmak izi ya da yüz de eklenebilir) veya kilit olmadan giriş yap.',
  biometricChanged: 'Bu telefonun parmak izi, yüz ya da ekran kilidi ayarları değişti; kayıtlı giriş artık açılamıyor. Yeniden giriş yap.',
  lockedTitle: 'filex kilitli',
  unlock: 'Kilidi aç',
  unlockReason: 'Bu hesabı kullanmaya devam etmek için kilidi aç',
  unlockFailed: 'Kilit açılmadı. Yeniden dene.',
  lockTurnedAway: 'Kilit açılmadı; hiçbir şey değişmedi.',
  lockRefused: 'Kilit açılamadı: {why}',
  removeWithoutUnlock: 'Kilit açılmadı. Hesap yine de bu telefondan kaldırılsın mı? Çevrimdışı dosyaları da silinir. Sunucudaki anahtarı, sunucuda API anahtarları sayfasından silene kadar geçerli kalır.',
  removeAnyway: 'Yine de kaldır',
  lockNotSaved: 'Kilit açılmadığı için hesap eklenmedi. Yeniden dene ya da kilitsiz ekle.',
  otherAccount: 'Başka bir hesap kullan',
  offline: 'Çevrimdışı dosyalar',
  emptyPins: 'Bu cihazda tutulan dosya ya da klasör yok.',
  emptyPinsHint: 'Bir dosya seçip Çevrimdışı kaydet’e dokun: burada durur, bağlantı olmadan da açılır. Bir klasör seçip Telefonda tut’a dokun: iki yönlü eşitlenir ve Dosyalar uygulamasında görünür.',
  unreachableTitle: 'Bağlantı kurulamadı',
  unreachable: 'Sunucuya ulaşılana kadar yalnızca çevrimdışı dosyalar kullanılabilir.',
  retry: 'Yeniden dene',
  localNetworkWhy: '{server} yerel ağında. Android, bir uygulama oradaki cihazlara bağlanmadan önce sana sorar. filex bu izni yalnız sunucuna ulaşmak için kullanır.',
  localNetworkGoOn: 'Devam et',
  localNetworkRefused: 'Sunucun yerel ağda ve filex’in bu ağı kullanma izni yok. Telefonun ayarlarında filex için “Yakındaki cihazlar” iznini ver, sonra yeniden dene.',
  localNetworkSettings: 'Ayarları aç',
  openIn: 'Birlikte aç…',
  pin: 'Çevrimdışı kaydet',
  pinned: '{name} çevrimdışı kaydedildi',
  unpin: 'Cihazdan kaldır',
  saveWaiting: 'Henüz sunucuda değil. filex denemeyi sürdürüyor.',
  saveRefused: 'Sunucu almadı. Yalnız bu telefonda duruyor.',
  saveUnfinished: 'Bir uygulama kaydetmeyi bitirmeden durdu. Sunucuya, dosyanın yanına ayrı adla gider.',
  saveRetrying: 'Yeniden gönderiliyor…',
  saveCopy: 'Kopyasını kaydet…',
  saveCopied: 'Kopya kaydedildi',
  saveDrop: 'Sil',
  saveDropConfirm: '{name} bu telefondan silinsin mi? Sunucuda yok.',
  filesLeft: '{n} dosya yalnız bu telefonda, henüz sunucuda değil. Bu hesaba yeniden giriş yapınca sunucuya gider, başka bir hesaba gönderilmez.',
  filesLeftUnknown: 'Sunucuya gitmemiş dosyaların hâlâ bu telefonda olup olmadığı bilinmiyor. Varsa bu hesaba yeniden giriş yapınca gönderilir.',
  filesNotDeleted: 'Bu telefonda bekleyenler silinemedi. Hâlâ burada olabilirler: bu ekrandan sil.',
  leftDelete: 'Yine de sil',
  leftDeleteConfirm: '{account} hesabının yalnız bu telefonda duran dosyaları silinsin mi? Sunucuda yoklar.',
  setWifiSaves: 'Başka uygulamaların Dosyalar üzerinden kaydettiği dosyalar da bekler.',
  keepFolder: 'Telefonda tut',
  folderKept: '{name} bu telefonda tutuluyor ve iki yönlü eşitleniyor. Dosyalar uygulamasında da görünür.',
  folderAlready: '{name} zaten bu telefonda tutuluyor.',
  folderCovered: 'Bu telefonda tutulan {parent} ile birlikte zaten eşitleniyor.',
  folderForbidden: 'Sunucu bu klasör için telefona anahtar vermedi: klasörde yazma iznin olması gerekebilir.',
  folderUnreachable: 'Sunucuya ulaşılamadı. Bağlantı varken yeniden dene.',
  folderFailed: 'Klasör bu telefonda tutulamadı.',
  folderSynced: 'Son eşitleme: {when}',
  folderNever: 'İlk eşitleme bekleniyor',
  folderQueued: 'Eşitleme sırada',
  folderSyncing: 'Eşitleniyor…',
  folderError: 'Son eşitleme başarısız oldu; filex yeniden deneyecek.',
  folderLocalNetwork: 'Eşitlenmiyor: filex’in, sunucunun bulunduğu yerel ağı kullanma izni yok. Telefonun ayarlarında filex için “Yakındaki cihazlar” iznini ver.',
  folderKeyGone: 'Sunucu bu klasörün anahtarını artık kabul etmiyor.',
  folderGone: 'Klasör artık sunucuda yok.',
  folderLocalGone: 'Bu telefondaki kopya kayıp; sunucuda hiçbir şey değiştirilmedi.',
  folderHeldDeletes: 'Bu telefonda {n} dosya silindi. Sunucuda da silinsin mi?',
  folderHeldUploads: '{n} dosya yalnız bu telefonda.',
  folderDeleteThere: 'Sunucuda sil',
  folderBringBack: 'Geri getir',
  folderUpload: 'Yükle',
  folderResume: 'Sürdür',
  folderSyncNow: 'Şimdi eşitle',
  folderRemove: 'Kaldır',
  folderRemoveConfirm: '{name} artık bu telefonda tutulmasın mı? Buradaki kopyası silinir; klasör sunucuda kalır.',
  folderPending: 'Bu telefonda yapılan {n} değişiklik henüz sunucuda değil. Yine de kaldırılsın mı? Bu değişiklikler kaybolur.',
  folderPendingUnknown: 'Bu telefonda yapılan her değişikliğin sunucuda olup olmadığı bilinmiyor. Yine de kaldırılsın mı? Sunucuda olmayanlar kaybolur.',
  folderKeyLeft: 'Bu telefondan kaldırıldı. Klasörün anahtarı sunucuda iptal edilemedi: sunucuda API anahtarları sayfasından sil.',
  keysLeft: 'Tutulan klasörlerin, kamera yedeğinin ya da yüklemelerin bazı anahtarları sunucuda iptal edilemedi: sunucuda API anahtarları sayfasından sil.',
  settings: 'Yedek, eşitleme ve bildirimler',
  settingsNoBackup: 'Eşitleme ve bildirimler',
  setBackup: 'Kamera yedeği',
  setBackupOn: 'Kamera fotoğraflarını yedekle',
  setBackupHint: 'Telefonun kamera klasöründeki fotoğraflar ve her yeni fotoğraf, uygulama kapalıyken de sunucundaki bir klasöre gider. Orada hiçbir şey silinmez.',
  setBackupHintIos: 'Bu iPhone’un fotoğraf arşivindeki fotoğraflar ve her yeni fotoğraf, uygulama kapalıyken de sunucundaki bir klasöre gider. Orada hiçbir şey silinmez.',
  setFolder: 'Sunucudaki klasör',
  setFolderHere: 'Açık klasörü kullan',
  setFolderNone: 'Önce dosya görünümünde klasörü aç.',
  setBackupWifi: 'Yalnız Wi-Fi’da yedekle',
  setCharging: 'Yalnız şarj olurken yedekle',
  setVideos: 'Videolar da',
  setBackupNow: 'Şimdi yedekle',
  backupRunning: 'Yedekleniyor, {n} kaldı…',
  backupWaiting: '{n} öğe Wi-Fi ya da şarj bekliyor.',
  backupDone: 'Hepsi yedeklendi. Son yedek: {when}',
  backupNever: 'İlk yedek bekleniyor',
  backupError: 'Son yedek başarısız oldu; filex yeniden deneyecek.',
  backupLocalNetwork: 'Yedek durdu: filex’in, sunucunun bulunduğu yerel ağı kullanma izni yok. Telefonun ayarlarında filex için “Yakındaki cihazlar” iznini ver.',
  backupFailed: '{n} öğe yüklenemedi.',
  backupKeyLeft: 'Yedeğin eski anahtarını kaldırmak için sunucuya ulaşılamadı; anahtar orada hâlâ geçerli. filex, uygulamayı ya da bu ayarları açtığında yeniden dener; sunucuda API anahtarları sayfasından kendin de silebilirsin.',
  backupSome: 'filex yalnız izin verdiğin fotoğrafları görüyor. Hepsinin yedeklenmesi için telefonun ayarlarından tüm fotoğraflara izin ver.',
  backupNoAccess: 'filex fotoğrafları göremiyor. Telefonun ayarlarından filex için fotoğraf iznini ver.',
  backupEncrypted: 'Bu klasör şifreli: oraya yalnız dosya görünümü yazabilir. Başka bir klasör seç.',
  setPush: 'Bildirimler',
  setPushOn: 'Uygulama kapalıyken bildir',
  setPushHint: 'Bu telefon için şifrelenir. Kilitli hesabın bildirimleri neyle ilgili olduklarını söylemez.',
  pushThrough: '{app} üzerinden',
  pushServer: 'Bu sunucu uygulamaya bildirim sunmuyor: filex sürümü eski ya da bildirimler orada kapalı.',
  pushNoDistributor: 'filex bunun için Google hizmeti kullanmaz: bildirimleri telefondaki bir UnifiedPush uygulaması getirir ve bu telefonda yok. Birini kur (örneğin ntfy ya da Sunup), sonra burayı yeniden aç.',
  pushPermission: 'filex için bildirimler kapalı. Telefonun ayarlarından izin ver, sonra burayı yeniden aç.',
  pushLeft: 'Burada kapatıldı ama sunucuya haber verilemedi; bu telefona yine de bildirim gönderebilir. Sunucuya ulaşılınca bildirimleri bir kez açıp kapat.',
  pushFailed: 'Bu telefon bildirimlere kaydedilemedi. Yeniden denemek için kapatıp aç.',
  setSync: 'Eşitleme',
  setFiles: 'Dosyalar uygulaması',
  setFilesOn: 'Bu sunucuyu Dosyalar uygulamasında göster',
  setFilesHint: 'Bu hesabın bütün dosyaları, telefonda tutulmadan başka uygulamalardan açılıp kaydedilebilir. Dosya, açtığında alınır.',
  setFilesLocked: 'Kilitli hesapta kullanılamaz: Dosyalar uygulaması onu telefonun kilidini açabilen herkese gösterirdi.',
  setWifi: 'Yalnız Wi-Fi’da',
  setWifiHint: 'Tüm hesapların telefonda tutulan klasörleri, arka plan yüklemeleri ve kamera yedeği Wi-Fi bekler. Şimdi eşitle ve Şimdi yedekle beklemez.',
  setWifiHintNoBackup: 'Tüm hesapların telefonda tutulan klasörleri ve arka plan yüklemeleri Wi-Fi bekler. Şimdi eşitle beklemez.',
  setFailed: 'Ayar değiştirilemedi.',
  fileFailed: 'Dosya işlemi tamamlanamadı.',
  downloading: '{name} indiriliyor…',
  saved: '{name} kaydedildi',
  expired: 'Kodun süresi doldu. Tarayıcıyı yeniden aç.',
  loading: 'Bağlanıyor…',
  liveStopped: 'Sunucu arayüzü beklenmedik biçimde durdu ve kapatıldı. Bunun yerine hesabı bu telefona ekleyebilirsin.',
  serverTooOld: 'Bu sunucuda filex {release} çalışıyor. Uygulama en az filex {minimum} istiyor: sunucu yöneticisinden güncellemesini iste.',
  serverUnknown: 'Bu adres hangi filex sürümünü çalıştırdığını bildirmedi: filex {minimum} sürümünden eski ya da bir filex sunucusu değil. Adresi kontrol et.',
  serverUnreachable: 'Sunucuya ulaşılamadı. Adresi ve bağlantını kontrol et. Sunucunun sertifikası yoksa adresi http:// ile yazmayı dene; bağlantı şifresiz olur.',
  insecure: 'Bağlantı şifresiz',
  insecureNote: 'Bağlantı şifresiz (http): parolan ve dosyaların ağda açık gider. Yalnız güvendiğin bir ağda kullan.',
};

type English = typeof en;
/** What a text names, in order: the order its function takes them in. */
type Names<T extends string> = T extends `${string}{${infer Name}}${infer Rest}` ? [Name, ...Names<Rest>] : [];
type Values<T extends string[]> = { [I in keyof T]: string | number };
/** What the app says: a text, or a function of what the text names, in the English order. */
export type Strings = {
  [K in Exclude<keyof English, `${string}_one`>]: Names<English[K]> extends []
    ? string
    : (...values: Values<Names<English[K]>>) => string;
};

/** A language as the app speaks it: its code, and what the server's pack has for it. */
export interface Language {
  /** "de"; "" is the phone's own. */
  code: string;
  rtl: boolean;
  /** The language of the app's own questions, where the server has no pack of the one wanted (src/own-texts.ts); `code` without it. */
  own?: string;
  /** The pack's texts for the app (mobile.*). */
  strings: Record<string, string>;
}

const PREFIX = 'mobile.';
const TURNS = /[\u0590-\u08ff\u202a-\u202e\u2066-\u2069\ufb1d-\ufdff\ufe70-\ufefc]/;

/** A name inside a text that reads the other way, or the other way round: kept in one piece, so neither turns the other. */
function apart(value: string, text: string): string {
  return TURNS.test(value) || TURNS.test(text) ? `\u2068${value.replace(/[\u202a-\u202e\u2066-\u2069]/g, '')}\u2069` : value;
}
const BUILT_IN: Record<string, Record<string, string | undefined>> = { en, tr };

/** The built-in language among these, most wanted first; English when there is none. */
export function builtIn(wanted: readonly string[]): string {
  return wanted.map((tag) => tag.toLowerCase().split(/[-_]/)[0]).find((code) => code in BUILT_IN) ?? 'en';
}

const PHONE: Language = { code: '', rtl: false, strings: {} };

/** The language the app's own texts are in now, never empty. */
export function spokenCode(): string {
  return language.code || builtIn(phoneLanguages());
}

/** The languages the phone is set to, most wanted first. */
export function phoneLanguages(): readonly string[] {
  return navigator.languages?.length ? navigator.languages : [navigator.language || 'en'];
}

/**
 * The app's own answers and questions in the language it speaks, by the key
 * after "mobile.". With no account to ask, in the first of the phone's
 * languages the app has them in, also where the rest is English: a person
 * reads what they agree to.
 */
export function ownNow(): Readonly<Record<string, string>> {
  return ownTexts(ownCode());
}

function ownCode(): string {
  const known = ['en', 'tr', ...OWN_LANGUAGES];
  return language.own || language.code
    || (phoneLanguages().map((tag) => tag.toLowerCase().split(/[-_]/)[0]).find((code) => known.includes(code)) ?? '');
}

/** The language those are in, for a screen reader: it may be another one than the page's. */
export function ownLang(): string {
  if (Object.keys(ownNow()).length) return ownCode();
  return spokenCode() in BUILT_IN ? spokenCode() : 'en';
}

function form(code: string, count: number): string {
  try {
    return new Intl.PluralRules(code).select(count);
  } catch {
    return count === 1 ? 'one' : 'other';
  }
}

function make(): Strings {
  const code = spokenCode();
  const mine = ownNow();
  const own = (key: string): string | undefined => mine[key] ?? language.strings[PREFIX + key] ?? BUILT_IN[code]?.[key];
  const say = (key: string, names: string[], values: (string | number)[]): string => {
    const count = values.filter((value) => typeof value === 'number').pop() as number | undefined;
    const pick = (table: (key: string) => string | undefined, lang: string) => (
      (count === undefined ? undefined : table(`${key}_${form(lang, count)}`)) ?? table(key));
    const text = pick(own, code) ?? pick((one) => BUILT_IN.en[one], 'en') ?? '';
    return text.replace(/\{(\w+)\}/g, (whole, name: string) => {
      const value = values[names.indexOf(name)];
      return value === undefined ? whole : typeof value === 'number' ? String(value) : apart(value, text);
    });
  };
  const out: Record<string, unknown> = {};
  for (const [key, text] of Object.entries(en)) {
    if (key.endsWith('_one')) continue;
    const names = [...text.matchAll(/\{(\w+)\}/g)].map((m) => m[1]);
    out[key] = names.length ? (...values: (string | number)[]) => say(key, names, values) : say(key, [], []);
  }
  return out as Strings;
}

let language: Language = PHONE;

/** The texts, in the language the app speaks now: read them where they are shown, never kept. */
export let s: Strings = make();

/** From now on the app speaks this language; without one, the phone's. */
export function speak(next: Language | null): void {
  language = next ?? PHONE;
  s = make();
}
