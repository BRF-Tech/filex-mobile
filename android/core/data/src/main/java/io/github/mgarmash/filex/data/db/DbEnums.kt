package io.github.mgarmash.filex.data.db

enum class PinKind { FILE, DIR }

enum class PinStatus {
    IDLE,
    QUEUED,
    SYNCING,
    ERROR,
    REMOTE_MISSING,
    LOCAL_MISSING,
    HOLDING,
    AUTH_REQUIRED,
}

enum class TransferDirection { UP, DOWN }

enum class TransferState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

enum class TransferPurpose { USER, OPEN, SAVE_AS, SHARE, OPEN_EXTERNAL }

enum class ShareCacheState { ACTIVE, EXPIRED, EXHAUSTED, REVOKED, UNKNOWN }

enum class LogLevel { VERBOSE, DEBUG, INFO, WARN, ERROR }
