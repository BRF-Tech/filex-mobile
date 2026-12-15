package sh.brf.filex;

import java.net.URI;
import org.junit.Test;
import static org.junit.Assert.*;

public class LiveSiteTest {
    @Test public void restrictsNavigationToSelectedHttpsOrigin() {
        URI entry = URI.create("https://files.example.org:8443/team/drive/");
        assertTrue(LiveSite.allows(entry, "https://files.example.org:8443/team/admin/login"));
        for (String url : new String[]{"https://files.example.org/team/drive/", "https://other.example.org:8443/",
                "http://files.example.org:8443/", "https://user@files.example.org:8443/", "file:///tmp/site",
                "content://files.example.org/", "filex://auth", "javascript:void(0)", "not a URL"}) {
            assertFalse(url, LiveSite.allows(entry, url));
        }
    }
}
