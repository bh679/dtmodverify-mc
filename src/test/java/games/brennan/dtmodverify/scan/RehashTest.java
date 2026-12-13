package games.brennan.dtmodverify.scan;

import games.brennan.dtmodverify.api.FileFingerprint;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Re-reading files the host could not verify, and the uncached read it uses. No live {@code ModList}. */
class RehashTest {

    @AfterEach
    void reset() {
        InstalledFileScanner.resetForTest();
    }

    private static byte[] data(int n, int salt) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + salt);
        return b;
    }

    private static FileFingerprint byName(List<FileFingerprint> fs, String name) {
        return fs.stream().filter(f -> f.fileName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("The uncached read gives the same hashes as the ordinary one, whichever path ran")
    void uncachedMatchesCached(@TempDir Path dir) throws Exception {
        Path jar = dir.resolve("big.jar");
        Files.write(jar, data(3 * UncachedRead.CHUNK + 4093, 5)); // several chunks plus an odd tail
        assertEquals(InstalledFileScanner.hashes(jar, false), InstalledFileScanner.hashes(jar, true));
    }

    @Test
    @DisplayName("Where direct I/O works, the stream returns the file byte for byte")
    void directStreamReadsWholeFile(@TempDir Path dir) throws Exception {
        byte[] bytes = data(UncachedRead.CHUNK + 777, 9);
        Path jar = dir.resolve("a.jar");
        Files.write(jar, bytes);
        InputStream in;
        try {
            in = UncachedRead.open(jar);
        } catch (Exception e) {
            assumeTrue(false, "no direct I/O here: " + e);
            return;
        }
        try (in) {
            assertArrayEquals(bytes, in.readAllBytes());
        }
    }

    @Test
    @DisplayName("A rehash swaps in the fresh fingerprint of the named file only")
    void swapsOnlyNamed(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.jar");
        Path b = dir.resolve("b.jar");
        Files.write(a, data(70_000, 1));
        Files.write(b, data(50_000, 2));
        Map<Path, List<String>> files = new LinkedHashMap<>();
        files.put(a, List.of("a"));
        files.put(b, List.of("b"));
        List<FileFingerprint> first = InstalledFileScanner.seedForTest(files);

        Files.write(a, data(70_000, 3)); // same size, other bytes: the "read wrong once" case
        List<FileFingerprint> after = InstalledFileScanner.rehash(List.of("a.jar")).get(10, TimeUnit.SECONDS);

        assertNotEquals(byName(first, "a.jar").sha1(), byName(after, "a.jar").sha1());
        assertEquals(byName(first, "b.jar"), byName(after, "b.jar"));
        assertEquals(after, InstalledFileScanner.current(0));
        assertEquals(List.of("a.jar", "b.jar"), after.stream().map(FileFingerprint::fileName).toList());
    }

    @Test
    @DisplayName("Names the scan never found are ignored: a rehash cannot be pointed at a new file")
    void ignoresUnknownNames(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.jar");
        Files.write(a, data(1000, 1));
        List<FileFingerprint> first = InstalledFileScanner.seedForTest(Map.of(a, List.of("a")));
        Files.write(dir.resolve("other.jar"), data(1000, 2));

        assertEquals(first, InstalledFileScanner.rehash(List.of("other.jar")).get(10, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Past the per-launch round budget, a rehash answers the current result unchanged")
    void roundBudget(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.jar");
        Files.write(a, data(1000, 1));
        InstalledFileScanner.seedForTest(Map.of(a, List.of("a")));
        for (int i = 0; i < Rehash.MAX_ROUNDS; i++) {
            InstalledFileScanner.rehash(List.of("a.jar")).get(10, TimeUnit.SECONDS);
        }
        String sha = byName(InstalledFileScanner.current(0), "a.jar").sha1();
        Files.write(a, data(1000, 7));

        List<FileFingerprint> third = InstalledFileScanner.rehash(List.of("a.jar")).get(10, TimeUnit.SECONDS);
        assertEquals(sha, byName(third, "a.jar").sha1());
    }

    @Test
    @DisplayName("Without a finished scan there is nothing to re-read")
    void noScanNoRehash() throws Exception {
        assertEquals(List.of(), InstalledFileScanner.rehash(List.of("a.jar")).get(1, TimeUnit.SECONDS));
    }
}
