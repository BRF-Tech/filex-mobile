package sh.brf.filex.device

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.TextView

/**
 * A stand-in for the system browser on a test emulator: it shows the address
 * the app opened and nothing else. scripts/device-test.mjs reads it from the
 * screen, signs in on the server over the API (the server's own sign-in page
 * is the server's to test) and hands the app its `filex://auth` link, which
 * is what the real browser does after the person signs in.
 */
class TestBrowserActivity : Activity() {
    private lateinit var view: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = TextView(this).apply { setPadding(32, 96, 32, 32) }
        setContentView(view)
        show(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent)
    }

    private fun show(intent: Intent?) {
        view.text = PREFIX + (intent?.dataString ?: "")
    }

    companion object {
        /** What the driver looks for on the screen, before the address. */
        const val PREFIX = "FILEX_TEST_BROWSER "
    }
}
