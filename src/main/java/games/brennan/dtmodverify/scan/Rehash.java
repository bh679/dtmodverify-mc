package games.brennan.dtmodverify.scan;

import com.mojang.logging.LogUtils;
import games.brennan.dtmodverify.DtModVerify;
import games.brennan.dtmodverify.api.FileFingerprint;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;

/**
 * Re-reads files the host could not verify, without a restart.
 *
 * <p><b>Why.</b> A jar hashes once per launch. On a machine with flaky memory the bytes read that
 * once can be wrong — same size as the published file, different SHA-1 — and the player sits in
 * Free Play until they restart, though the file on disk is fine (2026-12: 8 such reports, the bigger
 * the jar the likelier). A later read past the file cache ({@link UncachedRead}) is what a restart
 * would have given them.</p>
 *
 * <p><b>Bounds.</b> Only files the scan itself found can be re-read: names are looked up in what
 * {@link InstalledFileScanner#fingerprintAll} remembered, so no caller can point this at a new path.
 * At most {@link #MAX_ROUNDS} rounds per JVM. A re-read never approves anything — it only replaces a
 * fingerprint, which the host then judges against the same approved hashes as before.</p>
 */
final class Rehash {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final String P = DtModVerify.LOG_PREFIX;

    /** Re-hash rounds allowed per JVM: a runaway guard (each round reads only the flagged jars). */
    static final int MAX_ROUNDS = 6;

    private static volatile Map<String, InstalledFileScanner.Source> sources = Map.of();
    private static volatile Path modsDir;
    private static int rounds;
    private static final Object LOCK = new Object();

    private Rehash() {}

    /** Called once per scan with where every fingerprinted file came from. */
    static void remember(Map<String, InstalledFileScanner.Source> found, Path mods) {
        sources = Map.copyOf(found);
        modsDir = mods;
    }

    /** See {@link InstalledFileScanner#rehash}. Never throws; never completes exceptionally. */
    static CompletableFuture<List<FileFingerprint>> start(Collection<String> fileNames) {
        List<FileFingerprint> now = InstalledFileScanner.current(0);
        if (!InstalledFileScanner.isDone() || fileNames == null) return CompletableFuture.completedFuture(now);
        Map<String, InstalledFileScanner.Source> known = sources;
        List<String> names = new ArrayList<>();
        for (String n : new TreeSet<>(fileNames)) {
            if (n != null && known.containsKey(n)) names.add(n);
        }
        if (names.isEmpty()) return CompletableFuture.completedFuture(now);
        synchronized (LOCK) {
            if (rounds >= MAX_ROUNDS) {
                LOGGER.info("{} rehash: skipped, {} round(s) already used this launch", P, rounds);
                return CompletableFuture.completedFuture(now);
            }
            rounds++;
        }
        CompletableFuture<List<FileFingerprint>> f = new CompletableFuture<>();
        Thread t = new Thread(() -> f.complete(run(names, known)), "DtModVerify-Rehash");
        t.setDaemon(true);
        t.start();
        return f;
    }

    /** The re-read itself, on its own thread. A file that fails to hash keeps its old fingerprint. */
    private static List<FileFingerprint> run(List<String> names, Map<String, InstalledFileScanner.Source> known) {
        synchronized (LOCK) {
            try {
                long t0 = System.nanoTime();
                Map<String, FileFingerprint> fresh = new LinkedHashMap<>();
                for (String name : names) {
                    try {
                        fresh.put(name, InstalledFileScanner.fingerprintOne(known.get(name), modsDir, true));
                    } catch (Exception e) {
                        LOGGER.warn("{} rehash: could not hash {}: {}", P, name, e.toString());
                    }
                }
                List<FileFingerprint> before = InstalledFileScanner.current(0);
                List<FileFingerprint> after = new ArrayList<>(before.size());
                for (FileFingerprint old : before) {
                    FileFingerprint now = fresh.get(old.fileName());
                    if (now == null) {
                        after.add(old);
                        continue;
                    }
                    LOGGER.info("{} rehash: {} sha1 {} -> {} ({} read{})", P, old.fileName(), old.sha1().substring(0, 8),
                        now.sha1().substring(0, 8), InstalledFileScanner.lastReadUncached ? "uncached" : "cached",
                        old.sha1().equals(now.sha1()) ? ", unchanged" : "");
                    after.add(now);
                }
                InstalledFileScanner.replaceResult(after);
                LOGGER.info("{} rehash: {} file(s) re-read in {} ms", P, fresh.size(), (System.nanoTime() - t0) / 1_000_000);
                return List.copyOf(after);
            } catch (Throwable t) {
                LOGGER.warn("{} rehash failed — keeping the earlier fingerprints: {}", P, t.toString());
                return InstalledFileScanner.current(0);
            }
        }
    }

    static void resetForTest() {
        synchronized (LOCK) {
            rounds = 0;
            sources = Map.of();
            modsDir = null;
        }
    }
}
