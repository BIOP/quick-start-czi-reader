package ch.epfl.biop.formats.in.golden;

import ch.epfl.biop.formats.in.ZeissQuickStartCZIReader;
import loci.common.DebugTools;
import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Readers obtained with {@code copy()} share the dataset of the reader they were copied from. Closing one of them,
 * or opening another file with it, must not change what the others read.
 * <p>
 * Uses Intestine_3color_RAC.czi (compressed, pyramidal). Skipped if the file is not in the sample cache
 * (see {@link GoldenCorpus}).
 */
public class CopyCloseTest {

    static {
        DebugTools.setRootLevel("OFF");
    }

    @Test(timeout = 300_000)
    public void closingTheOriginalDoesNotAffectACopy() throws Exception {
        File file = GoldenCorpus.localFile(SharedCacheConcurrencyTest.LOCATION);
        Assume.assumeTrue("Not in the sample cache: " + file, file.exists());

        ZeissQuickStartCZIReader original = new GoldenConfig("stitch_true.flat_false", true, false, false).newReader();
        original.setId(file.getAbsolutePath());
        original.setSeries(original.getSeriesCount() - 1);
        int seriesCount = original.getSeriesCount();
        int sizeX = original.getSizeX();
        int last = original.getImageCount() - 1;
        byte[] expected = original.openBytes(last, 0, 0, Math.min(512, sizeX), Math.min(512, original.getSizeY()));

        ZeissQuickStartCZIReader copy = original.copy();
        original.close();

        assertEquals(seriesCount, copy.getSeriesCount());
        assertEquals(sizeX, copy.getSizeX());
        byte[] actual = copy.openBytes(last, 0, 0, Math.min(512, sizeX), Math.min(512, copy.getSizeY()));
        assertArrayEquals("Pixels read by the copy after closing the original", expected, actual);
        // The original can be used again, for the same file
        original.setId(file.getAbsolutePath());
        original.setSeries(seriesCount - 1);
        assertEquals(Arrays.hashCode(expected),
                Arrays.hashCode(original.openBytes(last, 0, 0, Math.min(512, sizeX), Math.min(512, original.getSizeY()))));
        copy.close();
        original.close();
    }
}
