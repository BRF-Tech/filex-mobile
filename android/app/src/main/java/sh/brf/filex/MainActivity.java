package sh.brf.filex;

import android.os.Bundle;
import androidx.activity.EdgeToEdge;
import androidx.core.splashscreen.SplashScreen;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // The launch theme's splash (the icon on the app's background, light
        // or dark with the system) until the first frame. Android 12 and later
        // draw it themselves; the library gives older ones the same.
        SplashScreen.installSplashScreen(this);
        // A local plugin is registered before the bridge starts.
        registerPlugin(FilexNativePlugin.class);
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
    }
}
