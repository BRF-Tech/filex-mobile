import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.ZipFile;

/**
 * Android with 16 KB memory pages loads a 64-bit library only when every LOAD
 * segment in it is aligned for them, wherever the library sits in the package
 * (that is zipalign's part). Reads the ELF headers of each library in the
 * APKs and bundles given, as `readelf -l` shows them: one NATIVE line per
 * library with its smallest alignment, exit code 1 when one is below 0x4000.
 *
 *   java scripts/PageSize.java FILE...
 */
class PageSize {
    static final long PAGE = 0x4000;

    public static void main(String[] files) throws Exception {
        boolean ok = files.length > 0;
        for (String file : files) {
            try (ZipFile zip = new ZipFile(file)) {
                for (var entry : (Iterable<? extends java.util.zip.ZipEntry>) zip.stream()::iterator) {
                    if (!entry.getName().matches("(.*/)?lib/[^/]+/[^/]+\\.so")) continue;
                    byte[] bytes = zip.getInputStream(entry).readAllBytes();
                    long align = smallest(bytes);
                    boolean wide = bytes[4] == 2;
                    boolean fits = !wide || align >= PAGE;
                    ok &= fits;
                    System.out.printf("NATIVE %s %s LOAD=0x%x %s%n", file, entry.getName(), align, fits ? wide ? "ok" : "32-bit" : "BELOW 0x4000");
                }
            }
        }
        System.exit(ok ? 0 : 1);
    }

    static long smallest(byte[] bytes) {
        ByteBuffer elf = ByteBuffer.wrap(bytes);
        if (elf.getInt(0) != 0x7f454c46) throw new IllegalArgumentException("not an ELF file");
        elf.order(bytes[5] == 1 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        boolean wide = bytes[4] == 2;
        long table = wide ? elf.getLong(32) : elf.getInt(28);
        int size = elf.getShort(wide ? 54 : 42);
        int count = elf.getShort(wide ? 56 : 44);
        long least = Long.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int at = Math.toIntExact(table + (long) i * size);
            if (elf.getInt(at) != 1) continue; // PT_LOAD
            least = Math.min(least, wide ? elf.getLong(at + 48) : elf.getInt(at + 28));
        }
        if (least == Long.MAX_VALUE) throw new IllegalArgumentException("no LOAD segment");
        return least;
    }
}
