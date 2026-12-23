package sh.brf.filex.device;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

import java.io.InputStream;

/** A stand-in PDF app: it reads the file it was given and shows its start and size, for scripts/device-test.mjs (PDF). */
public class TestPdfActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setPadding(32, 96, 32, 32);
        StringBuilder start = new StringBuilder();
        int size = 0;
        try (InputStream in = getContentResolver().openInputStream(getIntent().getData())) {
            for (int b; (b = in.read()) >= 0; size++) if (size < 5) start.append((char) b);
        } catch (Exception e) {
            start.append(e);
        }
        view.setText("FILEX_TEST_PDF " + start + " " + size);
        setContentView(view);
    }
}
