package ch.epfl.biop.formats.in.golden;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The list of CZI files the golden snapshots are taken from, read from a text file
 * (by default {@code src/test/golden/corpus.txt}), and the code that downloads them.
 * <p>
 * Corpus file format, one entry per line:
 * <pre>
 * # a comment
 * small  https://zenodo.org/record/.../files/master.czi
 *   part https://zenodo.org/record/.../files/master(1).czi    (another file of the same dataset)
 * full   C:/a/local/file.czi
 * </pre>
 * Files are downloaded into {@code ~/CachedSamples} (property {@code golden.cache}), at the
 * decoded path of their URL: the same convention as {@code DatasetHelper}, so files already
 * downloaded by {@code CompareReader} are reused.
 */
public final class GoldenCorpus {

    /** Tiers are cumulative: MEDIUM contains SMALL, FULL contains everything. */
    public enum Tier { SMALL, MEDIUM, FULL;

        static Tier parse(String s) {
            return valueOf(s.trim().toUpperCase(Locale.ROOT));
        }

        boolean includes(Tier other) {
            return other.ordinal() <= ordinal();
        }
    }

    public static final class Entry {
        public final Tier tier;
        /** A http(s) URL or a local path. */
        public final String location;
        /** Other files of a multi-part dataset, needed in the same folder. */
        public final List<String> parts = new ArrayList<>();

        Entry(Tier tier, String location) {
            this.tier = tier;
            this.location = location;
        }

        public File localFile() {
            return GoldenCorpus.localFile(location);
        }

        public String fileName() {
            return localFile().getName();
        }

        @Override
        public String toString() {
            return fileName();
        }
    }

    private GoldenCorpus() {
    }

    public static File cacheDir() {
        return new File(System.getProperty("golden.cache",
                new File(System.getProperty("user.home"), "CachedSamples").getPath()));
    }

    public static List<Entry> read(File corpusFile, Tier tier) throws IOException {
        List<Entry> entries = new ArrayList<>();
        Entry current = null;
        int lineNumber = 0;
        for (String line : Files.readAllLines(corpusFile.toPath(), StandardCharsets.UTF_8)) {
            lineNumber++;
            // A comment starts with '#' at the beginning of the line or after a space
            String trimmed = line.replaceFirst("(^|\\s)#.*$", "").trim();
            if (trimmed.isEmpty()) continue;
            String[] words = trimmed.split("\\s+", 2);
            if (words.length != 2) {
                throw new IOException(corpusFile + ":" + lineNumber + ": expected '<tier> <location>'");
            }
            if (words[0].equals("part")) {
                if (current == null) {
                    throw new IOException(corpusFile + ":" + lineNumber + ": 'part' before any entry");
                }
                current.parts.add(words[1].trim());
            } else {
                current = new Entry(Tier.parse(words[0]), words[1].trim());
                if (tier.includes(current.tier)) entries.add(current);
            }
        }
        return Collections.unmodifiableList(entries);
    }

    static boolean isRemote(String location) {
        return location.startsWith("https://") || location.startsWith("http://");
    }

    static File localFile(String location) {
        if (!isRemote(location)) return new File(location);
        try {
            // URLDecoder, like DatasetHelper, so that the cached file paths are the same
            return new File(cacheDir(), URLDecoder.decode(new URL(location).getPath(), "UTF-8"));
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid corpus location " + location, e);
        }
    }

    /**
     * @return the local file of this entry, downloading it and its parts first if needed and allowed,
     * or null if it is not available
     */
    public static File fetch(Entry entry, boolean download) throws IOException {
        List<String> all = new ArrayList<>();
        all.add(entry.location);
        all.addAll(entry.parts);
        for (String location : all) {
            File file = localFile(location);
            if (file.exists()) continue;
            if (!download || !isRemote(location)) return null;
            downloadFile(new URL(location), file);
        }
        return entry.localFile();
    }

    /**
     * Downloads into a temporary file renamed at the end, so that an interrupted download
     * is never taken for a complete file. Retries when the server rate-limits (Zenodo: HTTP 429).
     */
    static void downloadFile(URL url, File target) throws IOException {
        File parent = target.getParentFile();
        if (!parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        File part = new File(parent, target.getName() + ".part");
        int maxAttempts = 8;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(30_000);
            connection.setReadTimeout(120_000);
            connection.setRequestProperty("User-Agent", "quick-start-czi-reader-golden-tests");
            int code = connection.getResponseCode();
            if (code == 429 || code >= 500) {
                long waitSeconds = Math.max(5, connection.getHeaderFieldLong("Retry-After", 5L * attempt));
                connection.disconnect();
                System.out.println("HTTP " + code + " for " + url + ", retrying in " + waitSeconds + " s");
                sleep(waitSeconds * 1000);
                continue;
            }
            if (code != HttpURLConnection.HTTP_OK) {
                connection.disconnect();
                throw new IOException("HTTP " + code + " for " + url);
            }
            long expected = connection.getContentLengthLong();
            System.out.println("Downloading " + target.getName()
                    + (expected > 0 ? " (" + (expected >> 20) + " MB)" : "") + " from " + url);
            try (InputStream in = connection.getInputStream()) {
                Files.copy(in, part.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } finally {
                connection.disconnect();
            }
            if (expected > 0 && part.length() != expected) {
                throw new IOException("Incomplete download of " + url + ": " + part.length()
                        + " bytes instead of " + expected);
            }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        throw new IOException("Giving up downloading " + url + " after " + maxAttempts + " attempts");
    }

    private static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    /**
     * Downloads all files of a tier without taking snapshots, to fill the cache ahead of time.
     * Arguments: tier (small, medium or full), optionally the corpus file.
     */
    public static void main(String... args) throws IOException {
        Tier tier = Tier.parse(args.length > 0 ? args[0] : "small");
        File corpus = new File(args.length > 1 ? args[1] : GoldenSnapshotTest.DEFAULT_CORPUS);
        List<Entry> entries = read(corpus, tier);
        int missing = 0;
        for (Entry entry : entries) {
            try {
                if (fetch(entry, true) == null) missing++;
            } catch (IOException e) {
                missing++;
                System.out.println("FAILED " + entry.location + ": " + e.getMessage());
            }
        }
        System.out.println(entries.size() - missing + "/" + entries.size() + " files of tier " + tier
                + " available in " + cacheDir());
    }
}
