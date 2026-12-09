/**
 * The shell's own sentences (connect, waiting, share bar). Everything inside
 * the file view is the explorer's, in the account's language.
 */
const en = {
  title: 'Connect to your filex',
  serverLabel: 'Server address',
  serverPlaceholder: 'files.example.com',
  continue: 'Continue in the browser',
  hint: 'You sign in on your server’s own page, in your browser. The app never sees your password.',
  waitingTitle: 'Finish signing in in the browser',
  waitingBody: 'When the browser has signed you in, it brings you back here. If it does not, type the code it shows.',
  codeLabel: 'Code from the browser',
  useCode: 'Use this code',
  openAgain: 'Open the browser again',
  cancel: 'Cancel',
  signingIn: 'Signing in…',
  failed: 'Sign-in failed',
  memoryOnly: 'This phone has no usable keystore, so the sign-in lasts until the app closes.',
  signedOut: 'The server no longer accepts this phone’s sign-in.',
  signInAgain: 'Sign in again',
  signOut: 'Sign out',
  shareTitle: (n: number) => (n === 1 ? '1 file to upload' : `${n} files to upload`),
  shareBody: 'Open the folder it should go to, then tap Upload here.',
  shareSkipped: (n: number) => (n === 1 ? '1 item could not be read.' : `${n} items could not be read.`),
  uploadHere: 'Upload here',
  dismiss: 'Dismiss',
  advanced: 'Advanced',
  serverUi: 'Load the file view from the server (experiment)',
};

type Strings = typeof en;

const tr: Strings = {
  title: 'filex sunucuna bağlan',
  serverLabel: 'Sunucu adresi',
  serverPlaceholder: 'dosyalar.ornek.com',
  continue: 'Tarayıcıda devam et',
  hint: 'Girişi sunucunun kendi sayfasında, tarayıcında yaparsın. Uygulama parolanı hiç görmez.',
  waitingTitle: 'Girişi tarayıcıda tamamla',
  waitingBody: 'Tarayıcı girişi bitirince seni buraya geri getirir. Getirmezse tarayıcının gösterdiği kodu yaz.',
  codeLabel: 'Tarayıcıdaki kod',
  useCode: 'Bu kodu kullan',
  openAgain: 'Tarayıcıyı yeniden aç',
  cancel: 'Vazgeç',
  signingIn: 'Giriş yapılıyor…',
  failed: 'Giriş olmadı',
  memoryOnly: 'Bu telefonda kullanılabilir bir anahtar deposu yok; giriş uygulama kapanana kadar geçerli.',
  signedOut: 'Sunucu bu telefonun girişini artık kabul etmiyor.',
  signInAgain: 'Yeniden giriş yap',
  signOut: 'Çıkış yap',
  shareTitle: (n: number) => (n === 1 ? 'Yüklenecek 1 dosya' : `Yüklenecek ${n} dosya`),
  shareBody: 'Gideceği klasörü aç, sonra Buraya yükle’ye dokun.',
  shareSkipped: (n: number) => `${n} öğe okunamadı.`,
  uploadHere: 'Buraya yükle',
  dismiss: 'Kapat',
  advanced: 'Gelişmiş',
  serverUi: 'Dosya görünümünü sunucudan yükle (deneme)',
};

export const s: Strings = (navigator.language || 'en').toLowerCase().startsWith('tr') ? tr : en;
