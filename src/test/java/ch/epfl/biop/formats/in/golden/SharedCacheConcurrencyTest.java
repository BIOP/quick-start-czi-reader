package ch.epfl.biop.formats.in.golden;

import ch.epfl.biop.formats.in.ZeissQuickStartCZIReader;
import loci.common.DebugTools;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Readers obtained with {@code copy()} share the cache of decoded sub-blocks. This test reads the same
 * compressed planes from several copies in parallel threads, each reusing one buffer, and checks that
 * every read gives the pixels of a single-threaded read, without hanging.
 * <p>
 * Uses Intestine_3color_RAC.czi without autostitching: each tile is a series whose planes are single
 * JPEG-XR compressed sub-blocks. Skipped if the file is not in the sample cache (see {@link GoldenCorpus}).
 */
public class SharedCacheConcurrencyTest {

    static final String LOCATION = "https://zenodo.org/records/10577621/files/Intestine_3color_RAC.czi";
    static final int THREADS = 8;
    static final int ROUNDS = 3;
    static final int MAX_SERIES = 24;

    static {
        DebugTools.setRootLevel("OFF");
    }

    @Test(timeout = 300_000)
    public void copiesReadTheSamePixelsInParallel() throws Exception {
        File file = GoldenCorpus.localFile(LOCATION);
        Assume.assumeTrue("Not in the sample cache: " + file, file.exists());

        GoldenConfig config = new GoldenConfig("stitch_false.flat_false", false, false, false);
        ZeissQuickStartCZIReader model = config.newReader();
        model.setId(file.getAbsolutePath());
        try {
            List<int[]> planes = new ArrayList<>(); // {series, plane}
            Map<String, String> expected = new HashMap<>();
            int nSeries = Math.min(MAX_SERIES, model.getSeriesCount());
            int bufferSize = 0;
            for (int s = 0; s < nSeries; s++) {
                model.setSeries(s);
                if (model.isThumbnailSeries()) continue;
                for (int p = 0; p < model.getImageCount(); p++) {
                    planes.add(new int[]{s, p});
                    // Fresh buffer: the reference does not depend on buffer reuse
                    expected.put(s + "/" + p, hash(model.openBytes(p)));
                }
                bufferSize = Math.max(bufferSize, model.getSizeX() * model.getSizeY()
                        * model.getRGBChannelCount() * loci.formats.FormatTools.getBytesPerPixel(model.getPixelType()));
            }
            Assume.assumeTrue(planes.size() > 1);
            model.setSeries(0);

            final int size = bufferSize;
            ExecutorService executor = Executors.newFixedThreadPool(THREADS);
            List<Future<List<String>>> results = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                final ZeissQuickStartCZIReader reader = model.copy();
                final List<int[]> order = new ArrayList<>(planes);
                final Random random = new Random(t);
                results.add(executor.submit(() -> {
                    List<String> errors = new ArrayList<>();
                    byte[] buffer = new byte[size]; // reused for every plane, as viewers do
                    try {
                        for (int round = 0; round < ROUNDS; round++) {
                            Collections.shuffle(order, random);
                            for (int[] sp : order) {
                                reader.setSeries(sp[0]);
                                int planeSize = reader.getSizeX() * reader.getSizeY() * reader.getRGBChannelCount()
                                        * loci.formats.FormatTools.getBytesPerPixel(reader.getPixelType());
                                byte[] b = buffer.length == planeSize ? buffer : new byte[planeSize];
                                reader.openBytes(sp[1], b);
                                String h = hash(b);
                                String key = sp[0] + "/" + sp[1];
                                if (!h.equals(expected.get(key))) errors.add(key);
                            }
                        }
                    } finally {
                        reader.close(true);
                    }
                    return errors;
                }));
            }
            executor.shutdown();
            List<String> errors = new ArrayList<>();
            for (Future<List<String>> result : results) {
                try {
                    errors.addAll(result.get(240, TimeUnit.SECONDS));
                } catch (TimeoutException e) {
                    executor.shutdownNow();
                    fail("A reader is still waiting after 240 s: probably a lost wake-up in the shared cache");
                }
            }
            assertEquals("Planes read with wrong pixels (series/plane)", Collections.emptyList(), errors);
        } finally {
            model.close();
        }
    }

    static String hash(byte[] bytes) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-1").digest(bytes);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
        return sb.toString();
    }
}
