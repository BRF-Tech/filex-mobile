package sh.brf.filex;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;
import static org.junit.Assert.*;

/** The version rule of README.md -> Versions, which app/build.gradle applies to package.json. */
public class VersionTest {
    private static final Pattern VERSION =
        Pattern.compile("^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-(alpha|beta|rc)\\.([1-9]\\d?))?$");

    static int code(String version) { return code(version, true); }

    static int code(String version, boolean cameraBackup) {
        Matcher m = VERSION.matcher(version);
        if (!m.matches()) throw new IllegalArgumentException(version);
        int stage = 999;
        if (m.group(4) != null) {
            int base = switch (m.group(4)) {
                case "alpha" -> 100;
                case "beta" -> 200;
                default -> 300;
            };
            stage = base + Integer.parseInt(m.group(5));
        }
        int core = (Integer.parseInt(m.group(1)) * 100 + Integer.parseInt(m.group(2))) * 100 + Integer.parseInt(m.group(3));
        return (core * 1000 + stage) * 2 + (cameraBackup ? 0 : 1);
    }

    @Test public void theBuildTakesPackageJsonsVersion() throws Exception {
        // Unit tests run in the module directory (android/app).
        Path pkg = Paths.get(System.getProperty("user.dir")).resolve("../../package.json").normalize();
        Matcher m = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(new String(Files.readAllBytes(pkg), StandardCharsets.UTF_8));
        assertTrue("no version in " + pkg, m.find());
        assertEquals(m.group(1), BuildConfig.VERSION_NAME);
        assertEquals(code(m.group(1), BuildConfig.CAMERA_BACKUP), BuildConfig.VERSION_CODE);
    }

    @Test public void documentedExamples() {
        assertEquals(400406, code("0.2.0-beta.3"));
        assertEquals(401998, code("0.2.0"));
        assertEquals(20805998, code("1.4.2"));
        assertEquals(20000604, code("1.0.0-rc.2"));
    }

    @Test public void everyLaterVersionGetsAHigherCode() {
        String[] order = {"0.1.0", "0.2.0-alpha.1", "0.2.0-alpha.99", "0.2.0-beta.1", "0.2.0-beta.2", "0.2.0-beta.10",
            "0.2.0-rc.1", "0.2.0", "0.2.1-beta.1", "0.2.1", "0.2.99", "0.3.0-beta.1", "0.99.99", "1.0.0-alpha.1",
            "1.0.0", "1.99.99", "2.0.0", "104.99.99"};
        for (int i = 1; i < order.length; i++) {
            assertTrue(order[i - 1] + " < " + order[i], code(order[i - 1]) < code(order[i]));
            // Refused with the backup, sent again without it, then the next version with it.
            assertTrue(order[i - 1] + " without the backup", code(order[i - 1]) < code(order[i - 1], false));
            assertTrue(order[i - 1] + " without the backup < " + order[i], code(order[i - 1], false) < code(order[i]));
        }
        assertTrue("Play's ceiling is 2100000000", code("104.99.99", false) <= 2_100_000_000);
    }

    /** The betas already out had codes from before the doubling. */
    @Test public void everyBuildReplacesThePublishedBetas() {
        assertTrue(200202 < code("0.2.0-beta.2"));
    }

    @Test public void otherFormsAreRefused() {
        for (String bad : new String[]{"0.2", "0.2.0-beta", "0.2.0-beta.0", "0.2.0-beta.100", "0.2.0-preview.1", "v0.2.0", "0.2.0+1", "01.2.0"}) {
            try { code(bad); fail(bad); } catch (IllegalArgumentException expected) { }
        }
    }
}
