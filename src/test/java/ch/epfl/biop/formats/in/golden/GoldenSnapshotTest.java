package ch.epfl.biop.formats.in.golden;

import loci.common.DebugTools;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Compares what the reader returns for each corpus file and configuration with a stored
 * "golden" snapshot (see {@link ReaderSnapshot} and src/test/golden/README.md).
 * <p>
 * Disabled unless a tier is given, because the corpus has to be downloaded:
 * <pre>
 * mvn test -Dtest=GoldenSnapshotTest -Dgolden.tier=small                       compare
 * mvn test -Dtest=GoldenSnapshotTest -Dgolden.tier=small -Dgolden.update=true  write the golden files
 * </pre>
 * Other properties: golden.download (default true), golden.corpus, golden.dir, golden.cache,
 * golden.filter (only files whose name contains this text).
 */
@RunWith(Parameterized.class)
public class GoldenSnapshotTest {

    public static final String DEFAULT_CORPUS = "src/test/golden/corpus.txt";
    public static final String DEFAULT_GOLDEN_DIR = "src/test/golden/snapshots";
    /** Snapshots that do not match are written here, mirroring the golden folder. */
    public static final String ACTUAL_DIR = "target/golden/actual";
    public static final String TIMINGS_FILE = "target/golden/timings.tsv";

    static {
        // Dates and numbers must not depend on the machine running the test
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Locale.setDefault(Locale.US);
        DebugTools.setRootLevel("OFF");
    }

    private static final String TIER = System.getProperty("golden.tier");
    private static final boolean UPDATE = Boolean.getBoolean("golden.update");
    private static final boolean DOWNLOAD = Boolean.parseBoolean(System.getProperty("golden.download", "true"));

    @Parameterized.Parameters(name = "{0} [{1}]")
    public static Collection<Object[]> cases() throws IOException {
        if (TIER == null) {
            return Collections.singletonList(new Object[]{null, null});
        }
        File corpus = new File(System.getProperty("golden.corpus", DEFAULT_CORPUS));
        String filter = System.getProperty("golden.filter", "");
        List<Object[]> cases = new ArrayList<>();
        for (GoldenCorpus.Entry entry : GoldenCorpus.read(corpus, GoldenCorpus.Tier.parse(TIER))) {
            if (!entry.fileName().contains(filter)) continue;
            for (GoldenConfig config : GoldenConfig.ALL) {
                cases.add(new Object[]{entry, config});
            }
        }
        return cases;
    }

    private final GoldenCorpus.Entry entry;
    private final GoldenConfig config;

    public GoldenSnapshotTest(GoldenCorpus.Entry entry, GoldenConfig config) {
        this.entry = entry;
        this.config = config;
    }

    @Test
    public void snapshotMatchesGolden() throws Exception {
        Assume.assumeTrue("Golden snapshot tests are disabled: run with -Dgolden.tier=small|medium|full", entry != null);
        File file = GoldenCorpus.fetch(entry, DOWNLOAD);
        Assume.assumeTrue("Not available locally: " + entry.location, file != null);

        ReaderSnapshot.Timing timing = new ReaderSnapshot.Timing();
        String actual = ReaderSnapshot.take(file, config, timing);
        recordTiming(timing);

        String relativePath = goldenRelativePath(entry, config);
        File golden = new File(System.getProperty("golden.dir", DEFAULT_GOLDEN_DIR), relativePath);
        if (UPDATE) {
            write(golden, actual);
            return;
        }
        File actualFile = new File(ACTUAL_DIR, relativePath);
        if (!golden.exists()) {
            write(actualFile, actual);
            Assert.fail("No golden snapshot " + golden + ". Snapshot written to " + actualFile
                    + "; run with -Dgolden.update=true to accept it.");
        }
        // Tolerates a checkout with Windows line endings
        String expected = new String(Files.readAllBytes(golden.toPath()), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        if (expected.equals(actual)) {
            if (actualFile.exists()) Files.delete(actualFile.toPath());
            return;
        }
        write(actualFile, actual);
        Assert.fail("Snapshot differs from " + golden + "\n" + firstDifference(expected, actual)
                + "\nFull snapshot: " + actualFile
                + "\nCompare all: git diff --no-index " + DEFAULT_GOLDEN_DIR + " " + ACTUAL_DIR);
    }

    /** One folder per corpus file, one snapshot per configuration. */
    static String goldenRelativePath(GoldenCorpus.Entry entry, GoldenConfig config) {
        String name = entry.fileName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base + File.separator + config.name + ".txt";
    }

    /** The first differing line, with a few lines of context. */
    static String firstDifference(String expected, String actual) {
        String[] e = expected.split("\n", -1);
        String[] a = actual.split("\n", -1);
        int i = 0;
        while (i < e.length && i < a.length && e[i].equals(a[i])) i++;
        StringBuilder sb = new StringBuilder("First difference at line " + (i + 1)
                + " (expected " + e.length + " lines, got " + a.length + "):\n");
        for (int j = Math.max(0, i - 2); j < i; j++) sb.append("    ").append(e[j]).append('\n');
        for (int j = i; j < Math.min(e.length, i + 3); j++) sb.append("  - ").append(e[j]).append('\n');
        for (int j = i; j < Math.min(a.length, i + 3); j++) sb.append("  + ").append(a[j]).append('\n');
        return sb.toString();
    }

    private void recordTiming(ReaderSnapshot.Timing timing) throws IOException {
        File timings = new File(TIMINGS_FILE);
        boolean header = !timings.exists();
        timings.getParentFile().mkdirs();
        String line = (header ? "file\tconfig\tinit_ms\tpixels_ms\n" : "")
                + entry.fileName() + "\t" + config.name + "\t" + timing.initMs + "\t" + timing.pixelsMs + "\n";
        Files.write(timings.toPath(), line.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static void write(File file, String content) throws IOException {
        File parent = file.getParentFile();
        if (!parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }
}
