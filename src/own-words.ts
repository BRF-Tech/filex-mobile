/**
 * The texts a language pack never changes: what a person agrees to (a new
 * server, a connection without encryption, signing out, deleting), the
 * buttons under it, and the question of the lock. A pack comes from a server,
 * and is spoken over the other accounts too: it must not be able to say "No"
 * on the button that connects. The app has them in some languages itself
 * (src/own-texts.ts); in any other they are in English.
 *
 * What leads to a question is a pack's: `menuSignOut` opens the one of signing
 * out, `cancelStep` leaves a step where nothing was agreed to yet.
 *
 * The keys as in src/strings.ts; `android.` and `ios.` are the native sides'.
 * The one list: src/pack-texts.ts leaves these out of every pack, and
 * scripts/i18n-source.mjs out of the catalogue. tests/language.test.mjs asks
 * for a decision when a text that looks like a question is new.
 */
export const OWN_WORDS: ReadonlySet<string> = new Set([
  // The answers under every question.
  'cancel', 'ios.cancel',
  // Connecting with a code or a link.
  'consentTitle', 'consentBody', 'consentAccount', 'consentNoAccount', 'consentName', 'consentOther',
  'consentCheck', 'consentWaiting', 'consentInsecure', 'consentYes', 'connectFromLink', 'continueLink', 'biometric',
  // The local network's.
  'localNetworkWhy', 'localNetworkGoOn',
  // A connection without encryption.
  'insecure', 'insecureNote', 'android.live_insecure', 'ios.live_insecure',
  // Signing out, removing, deleting.
  'signOut', 'confirmSignOut', 'filesLeft', 'filesLeftUnknown', 'filesNotDeleted', 'leftDelete', 'leftDeleteConfirm', 'removeWithoutUnlock', 'removeAnyway',
  // A key that is still valid on the server.
  'keysLeft',
  'saveDrop', 'saveDropConfirm', 'folderRemove', 'folderRemoveConfirm', 'folderPending', 'folderPendingUnknown',
  'folderHeldDeletes', 'folderDeleteThere', 'folderBringBack',
  // The lock.
  'lockedTitle', 'unlock', 'unlockReason', 'android.unlock', 'android.unlock_detail', 'ios.unlock', 'ios.lock_account',
  'ios.lock_folders_title', 'ios.lock_folders_text', 'ios.keep_folder', 'ios.lock_place_title', 'ios.lock_place_text', 'ios.lock_place_yes',
]);
