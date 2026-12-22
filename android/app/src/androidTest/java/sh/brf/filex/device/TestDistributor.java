package sh.brf.filex.device;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Base64;

/**
 * A stand-in UnifiedPush distributor in the tests' own APK (as ntfy or Sunup
 * is on a phone): a registration is answered with an address that carries its
 * token. PushTest sends to the app itself; scripts/device-test.mjs (PUSH) asks
 * this one to, with DELIVER, as `am` cannot send bytes.
 *
 * Java, not Kotlin: it runs in the test APK's own process, and that APK
 * leaves out the Kotlin library the app already carries.
 */
public class TestDistributor extends BroadcastReceiver {
    public static final String ENDPOINT = "https://push.example.org/up/";
    static final String DELIVER = "sh.brf.filex.device.DELIVER";
    private static final String APP = "sh.brf.filex";
    private static final String CONNECTOR = "org.unifiedpush.android.connector.";

    @Override
    public void onReceive(Context context, Intent intent) {
        String token = intent.getStringExtra("token");
        String action = intent.getAction();
        if (token == null || action == null) return;
        Intent answer = new Intent().setPackage(APP).putExtra("token", token);
        switch (action) {
            case "org.unifiedpush.android.distributor.REGISTER":
                answer.setAction(CONNECTOR + "NEW_ENDPOINT").putExtra("endpoint", ENDPOINT + token);
                break;
            case "org.unifiedpush.android.distributor.UNREGISTER":
                answer.setAction(CONNECTOR + "UNREGISTERED");
                break;
            case DELIVER:
                answer.setAction(CONNECTOR + "MESSAGE").putExtra("id", "m")
                    .putExtra("bytesMessage", Base64.decode(intent.getStringExtra("bytes"), Base64.URL_SAFE));
                break;
            default:
                return;
        }
        context.sendBroadcast(answer);
    }
}
