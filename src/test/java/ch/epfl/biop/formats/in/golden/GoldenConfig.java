package ch.epfl.biop.formats.in.golden;

import ch.epfl.biop.formats.in.ZeissQuickStartCZIReader;
import loci.formats.in.DynamicMetadataOptions;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * One way of opening a CZI file: the reader options that change what the reader returns.
 * Every corpus file gets one golden snapshot per configuration.
 */
public final class GoldenConfig {

    /**
     * The configurations every corpus file is snapshotted with.
     * <ul>
     *     <li>stitch_true.flat_false: the default, and how bigdataviewer-image-loaders opens files</li>
     *     <li>stitch_false.flat_false: one series per mosaic tile</li>
     *     <li>stitch_true.flat_true: resolution levels as separate series (Bio-Formats default)</li>
     *     <li>scenes_true.flat_false: all scenes fused into a single series</li>
     * </ul>
     */
    public static final List<GoldenConfig> ALL = Collections.unmodifiableList(Arrays.asList(
            new GoldenConfig("stitch_true.flat_false", true, false, false),
            new GoldenConfig("stitch_false.flat_false", false, false, false),
            new GoldenConfig("stitch_true.flat_true", true, false, true),
            new GoldenConfig("scenes_true.flat_false", true, true, false)
    ));

    public final String name;
    public final boolean autostitch;
    public final boolean stitchScenes;
    public final boolean flattenResolutions;

    GoldenConfig(String name, boolean autostitch, boolean stitchScenes, boolean flattenResolutions) {
        this.name = name;
        this.autostitch = autostitch;
        this.stitchScenes = stitchScenes;
        this.flattenResolutions = flattenResolutions;
    }

    /** @return a new, not yet initialized, reader set up with this configuration */
    public ZeissQuickStartCZIReader newReader() {
        ZeissQuickStartCZIReader reader = new ZeissQuickStartCZIReader();
        DynamicMetadataOptions options = new DynamicMetadataOptions();
        options.setBoolean(ZeissQuickStartCZIReader.ALLOW_AUTOSTITCHING_KEY, autostitch);
        options.setBoolean(ZeissQuickStartCZIReader.STITCHSCENES_KEY, stitchScenes);
        reader.setMetadataOptions(options);
        reader.setFlattenedResolutions(flattenResolutions);
        return reader;
    }

    @Override
    public String toString() {
        return "autostitch=" + autostitch + " stitchscenes=" + stitchScenes
                + " flattenResolutions=" + flattenResolutions;
    }
}
