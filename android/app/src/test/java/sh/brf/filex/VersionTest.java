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
        if (!cameraBackup) stage = stage == 999 ? 998 : stage + 400;
        int core = (Integer.parseInt(m.group(1)) * 100 + Integer.parseInt(m.group(2))) * 100 + Integer.parseInt(m.group(3));
        return core * 1000 + stage;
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
        assertEquals(200201, code("0.2.0-beta.1"));
        assertEquals(200999, code("0.2.0"));
        assertEquals(10402999, code("1.4.2"));
        assertEquals(10000302, code("1.0.0-rc.2"));
    }

    @Test public void everyLaterVersionGetsAHigherCode() {
        String[] order = {"0.1.0", "0.2.0-alpha.1", "0.2.0-alpha.99", "0.2.0-beta.1", "0.2.0-beta.2", "0.2.0-beta.10",
            "0.2.0-rc.1", "0.2.0", "0.2.1-beta.1", "0.2.1", "0.2.99", "0.3.0-beta.1", "0.99.99", "1.0.0-alpha.1",
            "1.0.0", "1.99.99", "2.0.0", "209.99.99"};
        for (int i = 1; i < order.length; i++) {
            assertTrue(order[i - 1] + " < " + order[i], code(order[i - 1]) < code(order[i]));
            assertTrue(order[i - 1] + " < " + order[i] + ", without the backup", code(order[i - 1], false) < code(order[i], false));
        }
        assertTrue("Play's ceiling is 2100000000", code("209.99.99") <= 2_100_000_000);
    }

    /** Google Play takes a version code once: the build without the camera backup never has one of the full build's. */
    @Test public void theBuildWithoutTheBackupHasCodesOfItsOwn() {
        assertEquals(200601, code("0.2.0-beta.1", false));
        assertEquals(200998, code("0.2.0", false));
        java.util.Set<Integer> full = new java.util.HashSet<>();
        java.util.List<String> versions = new java.util.ArrayList<>(java.util.List.of("0.2.0"));
        for (String stage : new String[]{"alpha", "beta", "rc"}) for (int n = 1; n < 100; n++) versions.add("0.2.0-" + stage + "." + n);
        for (String v : versions) full.add(code(v));
        for (String v : versions) assertFalse(v, full.contains(code(v, false)));
        assertTrue("a release with the backup replaces any build of that version without it", code("0.2.0") > code("0.2.0", false));
    }

    @Test public void otherFormsAreRefused() {
        for (String bad : new String[]{"0.2", "0.2.0-beta", "0.2.0-beta.0", "0.2.0-beta.100", "0.2.0-preview.1", "v0.2.0", "0.2.0+1", "01.2.0"}) {
            try { code(bad); fail(bad); } catch (IllegalArgumentException expected) { }
        }
    }
}
