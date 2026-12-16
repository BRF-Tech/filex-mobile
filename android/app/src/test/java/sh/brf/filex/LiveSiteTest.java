package sh.brf.filex;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class LiveSiteTest {
    private static final URI ENTRY = URI.create("https://files.example.org:8443/team/drive/");
    private final List<String> outcomes = new ArrayList<>();
    /** No activity: these cases never reach a dialog or a WebView, only the visit's bookkeeping. */
    private final LiveSite site = new LiveSite(null, (shown, stopped) -> outcomes.add("shown=" + shown + " stopped=" + stopped));

    @Test public void restrictsNavigationToSelectedHttpsOrigin() {
        assertTrue(LiveSite.allows(ENTRY, "https://files.example.org:8443/team/admin/login"));
        for (String url : new String[]{"https://files.example.org/team/drive/", "https://other.example.org:8443/",
                "http://files.example.org:8443/", "https://user@files.example.org:8443/", "file:///tmp/site",
                "content://files.example.org/", "filex://auth", "javascript:void(0)", "not a URL"}) {
            assertFalse(url, LiveSite.allows(ENTRY, url));
        }
    }

    @Test public void plainHttpStaysOnItsOwnOrigin() {
        for (String entry : new String[]{"http://localhost:5212/drive/", "http://192.168.1.10:5212/drive/",
                "http://nas.local/drive/", "http://files.example.org/drive/"}) {
            assertTrue(entry, LiveSite.allows(URI.create(entry), entry));
        }
        URI lan = URI.create("http://192.168.1.10:5212/drive/");
        assertTrue(LiveSite.allows(lan, "http://192.168.1.10:5212/admin/login"));
        for (String url : new String[]{"https://192.168.1.10:5212/drive/", "http://192.168.1.10:5213/drive/",
                "http://192.168.1.11:5212/drive/", "http://user@192.168.1.10:5212/drive/"}) {
            assertFalse(url, LiveSite.allows(lan, url));
        }
        // The app's own origin is never a server.
        assertFalse(LiveSite.allows(URI.create("https://localhost/drive/"), "https://localhost/drive/"));
    }

    @Test public void lostRendererIsHandledAndSendsThePersonToTheBackup() {
        LiveSite.Guard guard = site.guard(ENTRY);
        guard.onPageCommitVisible(null, "https://files.example.org:8443/team/drive/");
        // true = handled: Android does not kill the app with the renderer.
        assertTrue(guard.onRenderProcessGone(null, null));
        assertEquals(List.of("shown=false stopped=true"), outcomes);
        // Every WebView sharing the renderer is told; the visit still ends once.
        assertTrue(guard.onRenderProcessGone(null, null));
        site.dispose();
        assertEquals(1, outcomes.size());
    }

    @Test public void rendererLostBeforeThePageShowedIsAlsoAStop() {
        assertTrue(site.guard(ENTRY).onRenderProcessGone(null, null));
        assertEquals(List.of("shown=false stopped=true"), outcomes);
    }

    @Test public void closingAShownSiteIsNotAStop() {
        LiveSite.Guard guard = site.guard(ENTRY);
        guard.onPageCommitVisible(null, "https://other.example.org/drive/");
        guard.onPageCommitVisible(null, "https://files.example.org:8443/team/drive/");
        site.dispose();
        assertTrue(guard.onRenderProcessGone(null, null));
        assertEquals(List.of("shown=true stopped=false"), outcomes);
    }

    @Test public void theBridgeSurvivesItsRendererAndRecoversOnce() {
        int[] recovered = {0};
        FilexNativePlugin.RendererWatch watch = new FilexNativePlugin.RendererWatch(() -> recovered[0]++);
        assertTrue(watch.onRenderProcessGone(null, null));
        assertEquals(1, recovered[0]);
    }

    @Test public void aForeignOriginNeverCountsAsShown() {
        site.guard(ENTRY).onPageCommitVisible(null, "https://other.example.org:8443/team/drive/");
        site.dispose();
        assertEquals(List.of("shown=false stopped=false"), outcomes);
    }
}
