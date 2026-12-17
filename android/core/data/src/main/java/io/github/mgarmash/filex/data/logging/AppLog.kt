package io.github.mgarmash.filex.data.logging

import android.util.Log
import io.github.mgarmash.filex.data.db.LogEventDao
import io.github.mgarmash.filex.data.db.LogEventRow
import io.github.mgarmash.filex.data.db.LogLevel
import io.github.mgarmash.filex.data.diagnostics.Redactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Application logger. Logcat exists only in debug builds; release builds persist
 * warnings and errors to the bounded log_events table. Every message is redacted
 * before either sink sees it.
 */
class AppLog(
    private val logEventDaoProvider: () -> LogEventDao,
    private val scope: CoroutineScope,
    private val debugBuild: Boolean,
    private val redactor: Redactor = Redactor,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val logcatSink: (LogLevel, String, String, Throwable?) -> Unit = ::defaultLogcatSink,
) {
    fun d(tag: String, msg: String, throwable: Throwable? = null): Job = log(LogLevel.DEBUG, tag, msg, throwable)

    fun i(tag: String, msg: String, throwable: Throwable? = null): Job = log(LogLevel.INFO, tag, msg, throwable)

    fun w(tag: String, msg: String, throwable: Throwable? = null): Job = log(LogLevel.WARN, tag, msg, throwable)

    fun e(tag: String, msg: String, throwable: Throwable? = null): Job = log(LogLevel.ERROR, tag, msg, throwable)

    private fun log(level: LogLevel, tag: String, msg: String, throwable: Throwable?): Job {
        val withThrowable = if (throwable == null) {
            msg
        } else {
            msg + "\n" + throwable.stackTraceToString()
        }
        val redacted = redactor.redact(withThrowable).replace("\r", "\\r").replace("\n", "\\n")
        if (debugBuild) {
            logcatSink(level, tag, redacted, null)
        }
        return scope.launch {
            if (debugBuild || level >= LogLevel.WARN) {
                runCatching {
                    logEventDaoProvider().append(
                        LogEventRow(
                            at = nowMillis(),
                            level = level,
                            tag = tag,
                            message = redacted,
                        ),
                    )
                }
            }
        }
    }

    private companion object {
        fun defaultLogcatSink(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
            when (level) {
                LogLevel.VERBOSE -> Log.v(tag, message, throwable)
                LogLevel.DEBUG -> Log.d(tag, message, throwable)
                LogLevel.INFO -> Log.i(tag, message, throwable)
                LogLevel.WARN -> Log.w(tag, message, throwable)
                LogLevel.ERROR -> Log.e(tag, message, throwable)
            }
        }
    }
}
