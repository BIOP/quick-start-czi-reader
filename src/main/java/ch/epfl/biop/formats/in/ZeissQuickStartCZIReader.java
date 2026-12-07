/*
 * #%L
 * OME Bio-Formats package for reading and converting biological file formats.
 * %%
 * Copyright (C) 2005 - 2017 Open Microscopy Environment:
 *   - Board of Regents of the University of Wisconsin-Madison
 *   - Glencoe Software, Inc.
 *   - University of Dundee
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 2 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-2.0.html>.
 * #L%
 */
package ch.epfl.biop.formats.in;

/*
 * #%L
 * OME Bio-Formats package for reading and converting biological file formats.
 * %%
 * Copyright (C) 2005 - 2017 Open Microscopy Environment:
 *   - Board of Regents of the University of Wisconsin-Madison
 *   - Glencoe Software, Inc.
 *   - University of Dundee
 * %%
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 2 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public
 * License along with this program.  If not, see
 * <http://www.gnu.org/licenses/gpl-2.0.html>.
 * #L%
 */

import loci.common.ByteArrayHandle;
import loci.common.Constants;
import loci.common.DataTools;
import loci.common.DateTools;
import loci.common.Location;
import loci.common.RandomAccessInputStream;
import loci.common.Region;
import loci.common.xml.XMLTools;
import loci.formats.CoreMetadata;
import loci.formats.FormatException;
import loci.formats.FormatReader;
import loci.formats.FormatTools;
import loci.formats.MetadataTools;
import loci.formats.codec.CodecOptions;
import loci.formats.codec.JPEGCodec;
import loci.formats.codec.JPEGXRCodec;
import loci.formats.codec.LZWCodec;
import loci.formats.codec.ZstdCodec;
import loci.formats.in.DynamicMetadataOptions;
import loci.formats.in.MetadataOptions;
import ch.epfl.biop.formats.in.libczi.LibCZI;
import loci.formats.meta.DummyMetadata;
import loci.formats.meta.MetadataStore;
import loci.formats.tiff.IFD;
import loci.formats.tiff.TiffParser;
import ome.units.UNITS;
import ome.units.quantity.Length;
import ome.units.quantity.Power;
import ome.units.quantity.Pressure;
import ome.units.quantity.Temperature;
import ome.units.quantity.Time;
import ome.units.unit.Unit;
import ome.xml.model.enums.AcquisitionMode;
import ome.xml.model.enums.Binning;
import ome.xml.model.enums.IlluminationType;
import ome.xml.model.primitives.Color;
import ome.xml.model.primitives.NonNegativeInteger;
import ome.xml.model.primitives.PercentFraction;
import ome.xml.model.primitives.PositiveFloat;
import ome.xml.model.primitives.PositiveInteger;
import ome.xml.model.primitives.Timestamp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.UUID;

import static ch.epfl.biop.formats.in.libczi.LibCZI.JPEG;
import static ch.epfl.biop.formats.in.libczi.LibCZI.JPEGXR;
import static ch.epfl.biop.formats.in.libczi.LibCZI.LZW;
import static ch.epfl.biop.formats.in.libczi.LibCZI.UNCOMPRESSED;
import static ch.epfl.biop.formats.in.libczi.LibCZI.ZSTD_0;
import static ch.epfl.biop.formats.in.libczi.LibCZI.ZSTD_1;

/**
 * ZeissCZIReader is the file format reader for Zeiss .czi files.
 * See  @see <a href="https://zeiss.github.io/">CZI reference documentation</a>
 * <p>
 * Essentially, all data is stored into subblocks where each subblock location is specified by its dimension indices.
 * There are standard spatial and time dimensions, as well as extra ones necessary to describe channel, scenes,
 * acquisition modalities, etc:
 * <p>
 *  X,Y,Z, // 3 spaces dimension
 *         T, Time
 *         M, Mosaic but why is there no trace of it in libczi documentation ???
 *         C, Channel
 *         R, Rotation
 *         I, Illumination
 *         H, Phase
 *         V, View
 *         B, Block = deprecated
 *         S  Scene
 * <p>
 *
 * A subblock may represent a lower resolution level. How to know this ? Because its stored size (x or y) is lower
 * than its size (x or y). Its downscaling factor can thus be computed the ratio between stored size and size.
 * For convenience, this reader adds the downscaling factor as an extra dimension named 'PY'
 * <p>
 * A CZI file consists of several segments. The majority of segments are data subblocks, as described before. But other
 * segments are present. Essentially this reader reads the {@link LibCZI.FileHeader} that
 * contains some metadata as well as the location of the sub-block directory ({@link LibCZI#readSubBlockDirectory})
 *
 * The sub-block directory is a critical segment because it contains the dimension indices and file location of all
 * data subblocks. Thus, by reading this segment only, there is no need to go through all file segments while
 * initializing the reader.
 * <p>
 * Using this initial reading of the directory segment, all dimensions and all dimension ranges are known in advance.
 * This is used to compute the number of core series of the reader, as well as the resolution levels. This is done
 * by creating a core series key {@link SeriesKey} from the indices of each sub-block along the dimensions that split
 * series, in a fixed order. If autostitching is true, all mosaics belong to the same core
 * series. If autostitching is false, each mosaic is split into different core series.
 * <p>
 * (core series (or core index) = series + resolution level)
 * <p>
 * Notes:
 * 1. It is assumed that all subblocks from a single core index
 * have the same compression type {@link ZeissQuickStartCZIReader#coreIndexToCompression}
 *
 * 2. This reader is not thread safe, you can use memoization or {@link ZeissQuickStartCZIReader#copy()}
 * to get a new reader and perform parallel reading.
 * <p>
 * 3. This reader is optimized for low memory footprint. It has been tested to work on Tb
 * czi size files. To save memory, the data structures used for reading are trimmed to the minimal amount of data
 * necessary for the reading after the reader has been initialized To illustrate this point, for a 6Tb dataset, each 'int'
 * saved per block saves 7Mb (in RAM and in memo file). Trimming down libczi dimension entries
 * to {@link SubBlock} leads to a memo file of around 100Mb for a 4Tb czi file. Its initialisation
 * takes below a minute, with memo building. Then a few seconds to generate a new reader from a memo file is sufficient.
 * <p>
 * 4. Even with memoization, at runtime, a reader for a multi Tb file will take around 300Mb on the heap. While this
 * is reasonable for a single reader, it becomes an issue to create multiple readers for parallel reading: 10 readers
 * will take 3 Gb. Thus the method {@link ZeissQuickStartCZIReader#copy()} exist in order to create a new reader from an
 * existing one, which saves memory because it reuses all fields from the previous reader. Using this method, 10
 * readers can be created to read in parallel en single czi file, but it will use only the memory of one reader.
 * WARNING: calling {@link ZeissQuickStartCZIReader#close()} on one of these readers will prevent the use
 * of all the other readers created with the copy method!
 * <p>
 * 5. This reader has an optimisation for lattice-light sheet fast reader initialisation: the metadata for each subblock
 * is not read for each plane, but only for the first plane of each time point, and then the timestamp of each plane is
 * linearly interpolated. This prevents a lot of random accesses to the file when it is initialized (up to a factor 1000
 * if there are 1000 planes). This a small cost associated to this choice: the linear interpolation is not alway exact,
 * and timestamps shift up to 10 ms may exist.
 * <p>
 * The annotation {@link CopyByRef} is used to annotate the fields that should be initialized in the duplicated reader
 * using the reference of the model one, see the constructor with the reader in argument.
 * <p>
 * 5. This reader uses the class {@link LibCZI} which contains the czi data structure translated to Java and which
 * contains very no logic related to the reader itself.
 * <p>
 * TODO:
 *  - get optimal tile size should vary depending on compression: on raw data it's easy to partially read planes,
 *  but for compressed data that's much harder so it would be better to read the whole block rather that decompressing
 *  it multiple times the same block to extract a partial region.
 *  Missing features:
 *  - add two methods that map forth and back czi dimension indices to bio-formats series
 *  - add a method that returns a 3D matrix per series (for lattice skewed dataset?) take care with version
 *  Issues:
 *  - some absolute path are stored in the reader, thus the memo fails if the file is moved
 *  - improve: slide preview and label image are stored directly in the reader as a byte array. That does not look optimal
 *  but loading these bytes on demand is quite tedious: hard to explain, but a reader is created inside the reader and
 *  maps the file 'temporarily' to a fake file. That's pretty clever and convenient, but prevents (most probably)
 *  lazy loading AND memoization functionality.
 * <p>
 *  TODO: ask how to get rid of absolute file path in memo that do not crash the reader when the file is moved
 *
 */

public class ZeissQuickStartCZIReader extends FormatReader {

    final static Logger logger = LoggerFactory.getLogger(ZeissQuickStartCZIReader.class);

    // -- Constants --
    public static final String ALLOW_AUTOSTITCHING_KEY = "zeissczi.autostitch";
    public static final boolean ALLOW_AUTOSTITCHING_DEFAULT = true;
    public static final String STITCHSCENES_KEY = "zeissczi.stitchscenes";
    public static final boolean STITCHSCENES_DEFAULT = false;
    public static final String INCLUDE_ATTACHMENTS_KEY = "zeissczi.attachments";
    public static final boolean INCLUDE_ATTACHMENTS_DEFAULT = true;
    public static final String TRIM_DIMENSIONS_KEY = "zeissczi.trim_dimensions";
    public static final boolean TRIM_DIMENSIONS_DEFAULT = false;
    public static final String RELATIVE_POSITIONS_KEY = "zeissczi.relative_positions";
    public static final boolean RELATIVE_POSITIONS_DEFAULT = false;
    private static final String CZI_MAGIC_STRING = "ZISRAWFILE";
    private static final int BUFFER_SIZE = 512;

    // A string identifier for an extra dimension: the resolution level. It's not directly part of the CZI format,
    // at least not written as a dimension entry
    private static final String RESOLUTION_LEVEL_DIMENSION = "PY";


    // -- Fields --

    // bio-formats core index to x origin, in the Zeiss 2D coordinates system, common to all planes. Unit: pixel (highest resolution level)
    @CopyByRef
    private List<Integer> coreIndexToOx = new ArrayList<>();

    // bio-formats core index to y origin, in the Zeiss 2D coordinates system, common to all planes. Unit: pixel (highest resolution level)
    @CopyByRef
    private List<Integer> coreIndexToOy = new ArrayList<>();

    // bio-formats core index the compression factor of the series.
    @CopyByRef
    private List<Integer> coreIndexToCompression = new ArrayList<>();

    // bio-formats core index the compression factor of the series.
    @CopyByRef
    private List<SeriesKey> coreIndexToSignature = new ArrayList<>();

    // bio-formats core index the downscaling factor of the series.
    @CopyByRef
    private List<Integer> coreIndexToDownscaleFactor = new ArrayList<>();

    // Maps file part to the filename, in case of multipart file
    @CopyByRef
    private List<String> filePartToFileName = new ArrayList<>(); // TODO: Find a way to not store the absolutepath

    @CopyByRef
    private Map<Integer, Integer> coreIndexToSeries = new HashMap<>();

    // This array has to be taken out of the metadata initializer because of the way IFormatReader#get8BitLookupTable
    // and IFormatReader#get16BitLookupTable work
    @CopyByRef
    ArrayList<MetadataInitializer.Channel> channels = new ArrayList<>();

    @CopyByRef
    public String[] rotationLabels, phaseLabels, illuminationLabels;

    @CopyByRef
    private boolean isLatticeLightSheet = false;

    // streamCurrentSeries is a temp field that should maybe be changed when setSeries is called
    transient int streamCurrentPart = -1;

    // previous channel has a value set by the last bytes being called, this is a weird behaviour IMO
    // but it behaves as expected to make the methods IFormatReader#get8BitLookupTable and
    // IFormatReader#get16BitLookupTable work
    transient int previousChannel = 0;

    // Core map structure for fast access to blocks:
    // - first key: bio-formats core index
    // - second key: czt index
    @CopyByRef
    private List< // CoreIndex
            HashMap<CZTKey, // CZT
                    List<SubBlock>>>
            coreIndexToTZCToMinimalBlocks = new ArrayList<>();

    @CopyByRef
    boolean hasPyramid = false;

    // ------------------------ METADATA FIELDS
    @CopyByRef
    private MetadataStore store;

    @CopyByRef
    private ArrayList<byte[]> extraImages = new ArrayList<>();

    @CopyByRef
    int maxBlockSizeX = -1;
    @CopyByRef
    int maxBlockSizeY = -1;

    //----------------- CACHE
    /**
     * While the reader is not thread safe, the cache should be, because
     * it is shared between multiple readers which can coexist in different threads
     * if using the {@link ZeissQuickStartCZIReader#copy()} method to duplicate the reader
     */
    @CopyByRef
    transient SubBlockLRUCache subBlockLRUCache = new SubBlockLRUCache(10 * 1024 * 1024, 400 * 1024 * 1024 );

    /**
     * Sub-blocks being decoded, with the result they will have. A reader that needs a block another reader
     * is decoding waits for this result instead of decoding the block a second time.
     */
    @CopyByRef
    transient ConcurrentHashMap<SubBlock, CompletableFuture<byte[]>> subBlocksCurrentlyLoading = new ConcurrentHashMap<>();

    @CopyByRef
    transient boolean useCache = true;

    // -- Constructor --

    final static String FORMAT = "Zeiss CZI (Quick Start)";
    final static String SUFFIX = "czi";

    /** Constructs a new Zeiss .czi reader. */
    public ZeissQuickStartCZIReader() {
        super(FORMAT, SUFFIX);
        domains = new String[] {FormatTools.LM_DOMAIN, FormatTools.HISTOLOGY_DOMAIN};
        suffixSufficient = false;
        suffixNecessary = false;
    }

    public Map<String, Integer> getDimensions(int coreIndex) {
        if (coreIndex >= coreIndexToSignature.size() && coreIndex < core.size()) {
            // Label or preview image, stored as an attachment: no sub-block dimension
            return new HashMap<>();
        }
        return this.coreIndexToSignature.get(coreIndex).getDimensions();
    }

    /** Duplicates 'that' reader for parallel reading.
     * Creating another reader using this constructor allows to keep a very low memory footprint
     * because all immutable objects are re-used by reference.
     * WARNING: calling {@link ZeissQuickStartCZIReader#close()} on this or that reader will prevent the use
     * of the other reader created with this constructor
     * WARNING: 'that' reader should have been initialized with setId before creating another reader
     * */
    public ZeissQuickStartCZIReader(ZeissQuickStartCZIReader that) {
        super(FORMAT, SUFFIX);
        domains = new String[] {FormatTools.LM_DOMAIN, FormatTools.HISTOLOGY_DOMAIN};
        suffixSufficient = false;
        suffixNecessary = false;
        if ((that.currentId == null)||(that.currentId.isEmpty())) {
            throw new RuntimeException("Do not duplicate this reader from a model if the model has not been initialized");
        }

        this.streamCurrentPart = -1;

        // Copy all annotated fields from this class (does not do anything with the inherited ones)
        Field[] fields = ZeissQuickStartCZIReader.class.getDeclaredFields();
        for (Field field:fields) {
            if (field.isAnnotationPresent(CopyByRef.class)) {
                try {
                    field.set(this,field.get(that));
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }

        // Fields of the super class
        this.flattenedResolutions = that.flattenedResolutions;
        this.metadataOptions = that.metadataOptions;
        this.currentId = that.currentId;
        this.core = that.core;
        this.metadataStore = that.metadataStore;
        this.filterMetadata = that.filterMetadata;
        this.datasetDescription = that.datasetDescription;
        this.group = that.group;
        this.hasCompanionFiles = that.hasCompanionFiles;
        this.indexedAsRGB = that.indexedAsRGB;
        this.normalizeData = that.normalizeData;

        // Same position as the original. Not with setCoreIndex: FormatReader computes the resolution level
        // from the current (series, resolution) pair, which is (0, 0) here, and the copy would end up at
        // the right core index but with resolution 0, unable to change resolution level
        this.series = that.series;
        this.resolution = that.resolution;
        this.coreIndex = that.coreIndex;
    }

    /* @see loci.formats.IFormatReader#close(boolean) */
    @Override
    public void close(boolean fileOnly) throws IOException {
        super.close(fileOnly);
        if (!fileOnly) {
            coreIndexToTZCToMinimalBlocks.clear(); // ZE big one! Hum, problem if another reader uses it... But ok
            store = null;
            // getStream().close(); done in the super method call
            coreIndexToOx.clear();
            coreIndexToOy.clear();
            coreIndexToCompression.clear();
            coreIndexToSignature.clear();
            coreIndexToDownscaleFactor.clear();
            filePartToFileName.clear();
            coreIndexToSeries.clear();
            coreIndexToTZCToMinimalBlocks.clear(); // The big one!
            extraImages.clear(); // Can be big as well
            subBlockLRUCache.clear();
            subBlocksCurrentlyLoading.clear();
        }
    }

    /* @see loci.formats.FormatReader#initFile(String) */
    @Override
    protected ArrayList<String> getAvailableOptions() {
        ArrayList<String> optionsList = super.getAvailableOptions();
        optionsList.add(ALLOW_AUTOSTITCHING_KEY);
        optionsList.add(STITCHSCENES_KEY);
        optionsList.add(INCLUDE_ATTACHMENTS_KEY);
        optionsList.add(TRIM_DIMENSIONS_KEY);
        optionsList.add(RELATIVE_POSITIONS_KEY);
        return optionsList;
    }

    // -- ZeissCZI-specific methods --

    public boolean allowAutostitching() {
        MetadataOptions options = getMetadataOptions();
        if (options instanceof DynamicMetadataOptions) {
            return ((DynamicMetadataOptions) options).getBoolean(
                    ALLOW_AUTOSTITCHING_KEY, ALLOW_AUTOSTITCHING_DEFAULT);
        }
        return ALLOW_AUTOSTITCHING_DEFAULT;
    }

    public static boolean STITCH_SCENES_HACK = false;

    public boolean stitchScenes() {
        if (!allowAutostitching()) return false; // we can't stitch scenes if autostitch is disabled
        if (STITCH_SCENES_HACK) return true;
        MetadataOptions options = getMetadataOptions();
        if (options instanceof DynamicMetadataOptions) {
            return ((DynamicMetadataOptions) options).getBoolean(
                    STITCHSCENES_KEY, STITCHSCENES_DEFAULT);
        }
        return STITCHSCENES_DEFAULT;
    }

    public boolean canReadAttachments() {
        MetadataOptions options = getMetadataOptions();
        if (options instanceof DynamicMetadataOptions) {
            return ((DynamicMetadataOptions) options).getBoolean(
                    INCLUDE_ATTACHMENTS_KEY, INCLUDE_ATTACHMENTS_DEFAULT);
        }
        return INCLUDE_ATTACHMENTS_DEFAULT;
    }

    // -- IFormatReader API methods --

    /** @see loci.formats.IFormatReader#isThisType(RandomAccessInputStream) */
    @Override
    public boolean isThisType(RandomAccessInputStream stream) throws IOException {
        final int blockLen = 10;
        if (!FormatTools.validStream(stream, blockLen, true)) return false;
        String check = stream.readString(blockLen);
        return check.equals(CZI_MAGIC_STRING);
    }

    /** @see loci.formats.IFormatReader#get8BitLookupTable() */
    @Override
    public byte[][] get8BitLookupTable() {
        if ((getPixelType() != FormatTools.INT8 &&
                getPixelType() != FormatTools.UINT8) || previousChannel == -1 ||
                previousChannel >= channels.size())
        {
            return null;
        }

        byte[][] lut = new byte[3][256];

        String color = channels.get(previousChannel).color;
        if (color != null) {
            color = normalizeColor(color);
            try {
                int colorValue = Integer.parseInt(color, 16);

                int redMax = (colorValue & 0xff0000) >> 16;
                int greenMax = (colorValue & 0xff00) >> 8;
                int blueMax = colorValue & 0xff;

                for (int i=0; i<lut[0].length; i++) {
                    lut[0][i] = (byte) (redMax * (i / 255.0));
                    lut[1][i] = (byte) (greenMax * (i / 255.0));
                    lut[2][i] = (byte) (blueMax * (i / 255.0));
                }

                return lut;
            }
            catch (NumberFormatException e) {
                return null;
            }
        } else return null;
    }

    /** @see loci.formats.IFormatReader#get16BitLookupTable() */
    @Override
    public short[][] get16BitLookupTable() {
        if ((getPixelType() != FormatTools.INT16 &&
                getPixelType() != FormatTools.UINT16) || previousChannel == -1 ||
                previousChannel >= channels.size())
        {
            return null;
        }

        short[][] lut = new short[3][65536];

        String color = channels.get(previousChannel).color;
        if (color != null) {
            color = normalizeColor(color);
            try {
                int colorValue = Integer.parseInt(color, 16);

                int redMax = (colorValue & 0xff0000) >> 16;
                int greenMax = (colorValue & 0xff00) >> 8;
                int blueMax = colorValue & 0xff;

                redMax = (int) (65535 * (redMax / 255.0));
                greenMax = (int) (65535 * (greenMax / 255.0));
                blueMax = (int) (65535 * (blueMax / 255.0));

                for (int i=0; i<lut[0].length; i++) {
                    lut[0][i] = (short) ((int) (redMax * (i / 65535.0)) & 0xffff);
                    lut[1][i] = (short) ((int) (greenMax * (i / 65535.0)) & 0xffff);
                    lut[2][i] = (short) ((int) (blueMax * (i / 65535.0)) & 0xffff);
                }

                return lut;
            }
            catch (NumberFormatException e) {
                return null;
            }
        }
        else return null;
    }

    static private String normalizeColor(String color) {
        String c = color.replaceAll("#", "");
        if (c.length() > 6) {
            c = c.substring(2, Math.min(8, c.length()));
            LOGGER.debug("Replaced color {} with {}", color, c);
        }
        return c;
    }

    private void swapRGBIfnecessary(byte[] buf, int compression, int bpp, int pixel) {
        if (isRGB() && compression != JPEGXR) {
            // channels are stored in BGR order; red and blue channels need switching
            // JPEG-XR data has already been reversed during decompression
            int redOffset = bpp * 2;
            int index = 0;
            int nloops=buf.length/pixel;
            for (int i=0; i<nloops; i++) {
                for (int b=0; b<bpp; b++) {
                    int blueIndex = index + b;
                    int redIndex = index + redOffset + b;
                    byte red = buf[redIndex];
                    buf[redIndex] = buf[blueIndex];
                    buf[blueIndex] = red;
                }
                index+=pixel;
            }
        }
    }

    /**
     * Reads the pixels of a sub-block.
     * <ul>
     *     <li>Uncompressed sub-block: reads the region {@code tile} of the block (the whole block if null)
     *     into {@code buf}, allocated if null, and returns it.</li>
     *     <li>Compressed sub-block: returns the whole decoded block, which can come from the cache shared
     *     with copies of this reader. {@code tile} and {@code buf} are ignored: the returned array must
     *     not be modified, and it is never the caller's buffer.</li>
     * </ul>
     */
    private byte[] readRawPixelData(
                                    CZTKey key,
                                    SubBlock block,
                                    int compression,
                                    int storedSizeX,
                                    int storedSizeY,
                                    RandomAccessInputStream s, Region tile, byte[] buf,
                                    int bpp, int totalBpp) throws FormatException, IOException {
        //s.order(isLittleEndian()); -> unnecessary because it is already set when calling the method

        if (compression == UNCOMPRESSED) {
            return readUncompressedPixelData(key, block, storedSizeX, storedSizeY, s, tile, buf, bpp, totalBpp);
        }
        if (!useCache) {
            return decodeSubBlock(key, block, compression, storedSizeX, storedSizeY, s, bpp, totalBpp);
        }

        byte[] cached = subBlockLRUCache.getBlock(block);
        if (cached != null) return cached;

        CompletableFuture<byte[]> decoding = new CompletableFuture<>();
        CompletableFuture<byte[]> decodedElsewhere = subBlocksCurrentlyLoading.putIfAbsent(block, decoding);
        if (decodedElsewhere != null) {
            // Another reader sharing this cache is decoding the block: wait for its result
            try {
                return decodedElsewhere.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while waiting for a sub-block to be decoded");
            } catch (ExecutionException e) {
                // It failed, maybe because that reader was closed: decode the block here, without sharing
                return decodeSubBlock(key, block, compression, storedSizeX, storedSizeY, s, bpp, totalBpp);
            }
        }

        try {
            // The block may have been decoded and cached between the first check and putIfAbsent
            byte[] data = subBlockLRUCache.getBlock(block);
            if (data == null) {
                data = decodeSubBlock(key, block, compression, storedSizeX, storedSizeY, s, bpp, totalBpp);
                subBlockLRUCache.touch(block, data);
            }
            decoding.complete(data);
            return data;
        } catch (Throwable t) {
            decoding.completeExceptionally(t); // never leave other readers waiting
            throw t;
        } finally {
            subBlocksCurrentlyLoading.remove(block, decoding);
        }
    }

    private byte[] readUncompressedPixelData(CZTKey key, SubBlock block,
                                             int storedSizeX, int storedSizeY,
                                             RandomAccessInputStream s, Region tile, byte[] buf,
                                             int bpp, int totalBpp) throws FormatException, IOException {
        LibCZI.SubBlockHeader subBlock = LibCZI.readSubBlockHeader(s, block.filePosition());
        long blockDataOffset = subBlock.dataOffset();
        long blockDataSize = subBlock.dataSize();

        if ((key.t()!=block.startT())||(key.z()!=block.startZ())) { // Line scan with multiple T or Z per subblock
            blockDataOffset+= (long) ((key.t() - block.startT()) + (key.z() - block.startZ())) *totalBpp*Math.max(storedSizeX,storedSizeY);
        }

        s.seek(blockDataOffset);

        if (buf == null) {
            buf = new byte[(int) blockDataSize];
        }
        if (tile != null) {
            readRegion(s, tile, storedSizeX, storedSizeY, totalBpp, buf);
        }
        else {
            s.readFully(buf);
        }
        swapRGBIfnecessary(buf, UNCOMPRESSED, bpp, totalBpp);
        return buf;
    }

    /**
     * Extra bytes per row worth reading to save one read call: reading a few KB more costs less than a call,
     * and much less than a network round trip.
     */
    private static final int MAX_SKIPPED_BYTES_PER_ROW = 32 * 1024;

    /**
     * Reads a region of an uncompressed sub-block whose pixel data starts at the position of the stream.
     * The rows of the region are read in a single call when their unused part is small; otherwise row by row.
     */
    private void readRegion(RandomAccessInputStream s, Region tile, int storedSizeX, int storedSizeY,
                            int totalBpp, byte[] buf) throws IOException {
        long rowBytes = (long) storedSizeX * totalBpp;
        int tileRowBytes = tile.width * totalBpp;
        if (tile.width == storedSizeX || rowBytes - tileRowBytes > MAX_SKIPPED_BYTES_PER_ROW
                || rowBytes * tile.height > Integer.MAX_VALUE) {
            readPlane(s, tile.x, tile.y, tile.width, tile.height, 0, storedSizeX, storedSizeY, buf);
            return;
        }
        byte[] rows = new byte[(int) (rowBytes * tile.height)];
        s.skipBytes(tile.y * rowBytes);
        s.readFully(rows);
        int offset = tile.x * totalBpp;
        for (int row = 0; row < tile.height; row++) {
            System.arraycopy(rows, (int) (row * rowBytes) + offset, buf, row * tileRowBytes, tileRowBytes);
        }
    }

    /** Reads and decompresses a whole compressed sub-block into a new array. */
    private byte[] decodeSubBlock(CZTKey key, SubBlock block, int compression,
                                  int storedSizeX, int storedSizeY,
                                  RandomAccessInputStream s,
                                  int bpp, int totalBpp) throws FormatException, IOException {
        LibCZI.SubBlockHeader subBlock = LibCZI.readSubBlockHeader(s, block.filePosition());
        long blockDataOffset = subBlock.dataOffset();
        long blockDataSize = subBlock.dataSize();

        if ((key.t()!=block.startT())||(key.z()!=block.startZ())) { // Line scan with multiple T or Z per subblock
            throw new FormatException("Compression is not supported with line scans.");
        }

        s.seek(blockDataOffset);

        byte[] data = new byte[(int) blockDataSize];
        s.read(data);

        int bytesPerPixel = FormatTools.getBytesPerPixel(getPixelType());
        CodecOptions options = new CodecOptions();
        options.interleaved = isInterleaved();
        options.littleEndian = isLittleEndian();
        options.bitsPerSample = bytesPerPixel * 8;
        options.maxBytes = block.storedSizeX() * block.storedSizeY() * getRGBChannelCount() * bytesPerPixel; // The maximal size is the one of the subblock

        switch (compression) {
            case JPEG:
                data = new JPEGCodec().decompress(data, options);
                break;
            case LZW:
                data = new LZWCodec().decompress(data, options);
                break;
            case JPEGXR:
                options.width = storedSizeX;
                options.height = storedSizeY;
                options.maxBytes = options.width * options.height * getRGBChannelCount() * bytesPerPixel;
                try {
                    byte[] decompressed = new JPEGXRCodec().decompress(data, options);
                    data = fixUnexpectedJPEGXRDimensions(data, decompressed,
                            block.storedSizeX(),
                            block.storedSizeY(),
                            totalBpp, getFillColor());
                }
                catch (FormatException e) {
                    if (data.length == options.maxBytes) {
                        logger.debug("Invalid JPEG-XR compression flag");
                    }
                    else {
                        logger.warn("Could not decompress block; some pixels may be 0", e);
                        data = new byte[options.maxBytes];
                    }
                }
                break;
            case ZSTD_0:
                data = new ZstdCodec().decompress(data);
                break;
            case ZSTD_1:
                boolean highLowUnpacking = false;
                int pointer;
                try (RandomAccessInputStream stream = new RandomAccessInputStream(data)) {
                    int sizeOfHeader = readVarint(stream);
                    while (stream.getFilePointer() < sizeOfHeader) {
                        int chunkID = readVarint(stream);
                        // only one chunk ID defined so far
                        if (chunkID == 1) {
                            int payload = stream.read();
                            highLowUnpacking = (payload & 1) == 1;
                        } else {
                            throw new FormatException("Invalid chunk ID: " + chunkID);
                        }
                    }
                    // safe cast because stream wraps a byte array
                    pointer = (int) stream.getFilePointer();
                }

                byte[] decoded =  new ZstdCodec().decompress(data, pointer, data.length - pointer);
                // ZSTD_1 implies high/low byte unpacking, so it would be weird
                // if this flag were unset
                if (highLowUnpacking) {
                    data = new byte[decoded.length];
                    int secondHalf = decoded.length / 2;
                    for (int i=0; i<decoded.length; i++) {
                        boolean even = i % 2 == 0;
                        int offset = i / 2;
                        data[i] = even ? decoded[offset] : decoded[secondHalf + offset];
                    }
                }
                else {
                    logger.warn("ZSTD-1 compression used, but no high/low byte unpacking");
                    data = decoded;
                }

                break;
            case 104: // camera-specific packed pixels
                data = decode12BitCamera(data, options.maxBytes);
                // reverse column ordering
                for (int row=0; row<getSizeY(); row++) {
                    for (int col=0; col<getSizeX()/2; col++) {
                        int left = row * getSizeX() * 2 + col * 2;
                        int right = row * getSizeX() * 2 + (getSizeX() - col - 1) * 2;
                        byte left1 = data[left];
                        byte left2 = data[left + 1];
                        data[left] = data[right];
                        data[left + 1] = data[right + 1];
                        data[right] = left1;
                        data[right + 1] = left2;
                    }
                }
                break;
            case 504: // camera-specific packed pixels
                data = decode12BitCamera(data, options.maxBytes);
                break;
            case 121: // See https://zenodo.org/records/10708864 40_Dual.czi
                int nBytesExpected = storedSizeX*storedSizeY*bpp;
                if (data.length > nBytesExpected) {
                    byte[] r = new byte[nBytesExpected];
                    System.arraycopy(data, 0, r, 0, nBytesExpected);
                    data = r;
                }
                break;
        }

        swapRGBIfnecessary(data, compression, bpp, totalBpp);
        return data;
    }

    private static byte[] fixUnexpectedJPEGXRDimensions(byte[] compressed, byte[] uncompressed,
                                                        int storedSizeX, int storedSizeY,
                                                        int totalBpp, Byte fillColor) {
        // Sometimes (see post https://forum.image.sc/t/would-anyone-have-a-palm-czi-example-file/85900/12),
        // decompressed subblock does not return the number of pixels expected from subblock field storedSizeX or storedSizeY
        // to find an example that will use this correction, execute the code below
        // on the Young-Mouse czi image from  - resolution level 6 https://zenodo.org/records/10577621:
        /* ZeissQuickStartCZIReader r = new ZeissQuickStartCZIReader();
            r.setId("image path to \\Young_mouse.czi");
            r.setSeries(5);
            r.openPlane(0,0,0,5947,2168); */
        int expectedRawDataSize = storedSizeX*storedSizeY*totalBpp;
        if (uncompressed.length!=expectedRawDataSize) {
            // We got an issue
            try {
                int[] result = getWidthAndHeightFromJPEGXRBytes(compressed); // It is possible to get the dimension of the decompressed subblock
                // thanks to a header present in the compressed bytes (check JPEGXR specs in the getWidthAndHeight method)
                int w = result[0];
                int h = result[1];
                if ((w>storedSizeX)||(h>storedSizeY)) { // No handling of a decompressed subblock bigger than expected. Only smaller.
                    throw new RuntimeException("Too many pixels found in a CZI JPEGXR compressed subblock.");
                }
                assert uncompressed.length == (w * h * totalBpp);
                byte[] corrected = new byte[expectedRawDataSize];
                Arrays.fill(corrected, fillColor);
                // The strategy is to copy one line after another, leaving empty columns or line depending on
                // the case. The color of the empty pixels is set by the fillColor argument
                for (int y = 0; y < h; y++) {
                    System.arraycopy(uncompressed, w*totalBpp*y, corrected, storedSizeX*totalBpp*y, w*totalBpp);
                }
                return corrected;
            } catch (FormatException | IOException e) {
                throw new RuntimeException(e);
            }
        } else {
            return uncompressed;
        }
    }

    // see table A.4 in ITU-T T.832 https://www.itu.int/rec/T-REC-T.832/en version 2009
    private static final int IMAGE_WIDTH_TAG = 0xBC80;
    private static final int IMAGE_HEIGHT_TAG = 0xBC81;

    private static int[] getWidthAndHeightFromJPEGXRBytes(byte[] stream) throws FormatException, IOException {
        try (RandomAccessInputStream s = new RandomAccessInputStream(stream)) {
            s.order(true);
            s.seek(4);
            long ifdPointer = s.readInt();
            TiffParser p = new TiffParser(s);
            IFD ifd = p.getIFD(ifdPointer);
            return new int[]{ifd.getIFDIntValue(IMAGE_WIDTH_TAG), ifd.getIFDIntValue(IMAGE_HEIGHT_TAG)};
        }
    }

    private static int readVarint(RandomAccessInputStream stream) throws IOException {
        byte a = stream.readByte();
        // if high bit set, read next byte
        // at most 3 bytes read
        if ((a & 0x80) == 0x80) {
            byte b = stream.readByte();
            if ((b & 0x80) == 0x80) {
                byte c = stream.readByte();
                return (c << 14) | ((b & 0x7f) << 7) | (a & 0x7f);
            }
            return (b << 7) | (a & 0x7f);
        }
        return a & 0xff;
    }

    private static byte[] decode12BitCamera(byte[] data, int maxBytes) throws IOException {
        byte[] decoded = new byte[maxBytes];

        RandomAccessInputStream bb = new RandomAccessInputStream(
                new ByteArrayHandle(data));
        byte[] fourBits = new byte[(maxBytes / 2) * 3];
        int pt = 0;
        while (pt < fourBits.length) {
            fourBits[pt++] = (byte) bb.readBits(4);
        }
        bb.close();
        for (int index=0; index<fourBits.length-1; index++) {
            if ((index - 3) % 6 == 0) {
                byte middle = fourBits[index];
                byte last = fourBits[index + 1];
                byte first = fourBits[index - 1];
                fourBits[index + 1] = middle;
                fourBits[index] = first;
                fourBits[index - 1] = last;
            }
        }

        int currentByte = 0;
        for (int index=0; index<fourBits.length;) {
            if (index % 3 == 0) {
                decoded[currentByte++] = fourBits[index++];
            }
            else {
                decoded[currentByte++] =
                        (byte) (fourBits[index++] << 4 | fourBits[index++]);
            }
        }

        return decoded;
    }

    @Override
    public void reopenFile() {
        streamCurrentPart = -1;
    }

    private synchronized RandomAccessInputStream getStream(int filePart) throws IOException { // TODO : remove synchronized which is useless, a single reader is not multithreaded
        if ((in != null)&&(streamCurrentPart == filePart)) {
            return in;
        }
        if (in!=null) in.close();
        streamCurrentPart = filePart;
        RandomAccessInputStream ris = new RandomAccessInputStream(filePartToFileName.get(filePart), BUFFER_SIZE);
        in = ris;
        ris.order(isLittleEndian());
        return ris;
    }

    @Override
    public int getOptimalTileWidth() {
        if (maxBlockSizeX>0) {
            return Math.min(2048, maxBlockSizeX);
        } else {
            return Math.min(2048, getSizeX());
        }
    }

    @Override
    public int getOptimalTileHeight() {
        if (maxBlockSizeY>0) {
            return Math.min(2048, maxBlockSizeY);
        } else {
            return Math.min(2048, getSizeY());
        }
    }

    /**
     * @see loci.formats.FormatReader#getFillColor()
     *
     * If the fill value was set explicitly, use that.
     * Otherwise, return 255 (white) for RGB data with a pyramid,
     * and 0 in all other cases. RGB data with a pyramid can
     * reasonably be assumed to be a brightfield slide.
     */
    @Override
    public Byte getFillColor() {
        if (fillColor != null) {
            return fillColor;
        }
        byte fill = (byte) 0;
        if (isRGB() && (hasPyramid)) {
            fill = (byte) 255;
        }
        return fill;
    }

    @Override
    public byte[] openBytes(int no, byte[] buf, int x, int y, int w, int h) throws FormatException, IOException {

        FormatTools.checkPlaneParameters(this, no, buf.length, x, y, w, h);

        if (isThumbnailSeries()) {
            // thumbnail, label, or preview image stored as an attachment
            int index = getCoreIndex() - (core.size() - extraImages.size());
            byte[] fullPlane = extraImages.get(index);
            try (RandomAccessInputStream s = new RandomAccessInputStream(fullPlane)) {
                readPlane(s, x, y, w, h, buf);
            }
            return buf;
        }

        int currentIndex = getCoreIndex();
        int bpp = FormatTools.getBytesPerPixel(getPixelType());
        int nCh = getRGBChannelCount();
        int bytesPerPixel = (isRGB()?nCh:1) * bpp;
        int baseResolution = currentIndex;

        Region image = new Region(x, y, w, h);

        // Because series are sorted along their resolution level, that's a way to find which
        // resolution level is the lowest one - but that looks very brittle - what if you have a very
        // while the downscaling is decreasing, let's decrement baseresolution
        // what this assumes is that the resolution level whereby downscaling = 1 is always present

        int[] czt = this.getZCTCoords(no);
        previousChannel = czt[1];

        CZTKey key = new CZTKey(czt[1], czt[0], czt[2]);

        while (baseResolution > 0 &&
                coreIndexToDownscaleFactor.get(baseResolution) >
                        coreIndexToDownscaleFactor.get(baseResolution-1)) {
            baseResolution--;
        }

        Arrays.fill(buf, getFillColor());

        // The data is somewhere in these blocks
        List<SubBlock> blocks = coreIndexToTZCToMinimalBlocks.get(currentIndex).get(key);

        if (blocks == null) return buf; // No block found -> empty image. TODO : black or white ?

        for (SubBlock block : blocks) {
            Region blockRegion = new Region(
                    block.startX()/ coreIndexToDownscaleFactor.get(coreIndex) - coreIndexToOx.get(coreIndex),
                    block.startY()/ coreIndexToDownscaleFactor.get(coreIndex) - coreIndexToOy.get(coreIndex),
                    block.storedSizeX(),
                    block.storedSizeY()
            );

            if (image.intersects(blockRegion)) {
                RandomAccessInputStream stream = getStream(block.filePart());

                if (image.equals(blockRegion) && blocks.size()==1) { // THE SECOND TEST IS NECESSARY BECAUSE OTHER BLOCKS CAN INTERSECT!
                    // Best case scenario: reads and returns full subblock
                    byte[] blockData = readRawPixelData(
                            key,
                            block,
                            coreIndexToCompression.get(coreIndex),
                            block.storedSizeX(),
                            block.storedSizeY(),
                            stream,null,buf, bpp, bytesPerPixel);
                    if (blockData != buf) {
                        // Decoded block, possibly shared through the cache: the caller's buffer is filled with a copy
                        System.arraycopy(blockData, 0, buf, 0, Math.min(blockData.length, buf.length));
                    }
                    return buf;
                } else {
                    // We need to copy, taking in consideration the size taken by the image
                    // We can potentially crop what's read

                    int compression = coreIndexToCompression.get(coreIndex);

                    Region regionRead;
                    // If the data is uncompressed, we can skip reading some data
                    if (compression == UNCOMPRESSED) {
                        regionRead = image.intersection(blockRegion);
                    } else {
                        regionRead = blockRegion;
                    }

                    Region tileInBlock = new Region(regionRead.x-blockRegion.x, regionRead.y-blockRegion.y, regionRead.width, regionRead.height);

                    byte[] rawData = readRawPixelData(
                            key,
                            block,
                            compression,
                            block.storedSizeX(),
                            block.storedSizeY(),
                            stream, compression==UNCOMPRESSED? tileInBlock: null, // can't really optimize with compressed block
                            compression==UNCOMPRESSED? DataTools.allocate(tileInBlock.width, tileInBlock.height, nCh, bpp): null,
                            bpp, bytesPerPixel);

                    // We need to crop a rectangle with another rectangle, of potentially different sizes
                    // Let's find out the position of the block in the image referential
                    int blockOriX = regionRead.x-image.x;
                    int skipBytesStartX = 0;
                    int skipBytesBufStartX = 0;
                    if (blockOriX<0) {
                        skipBytesStartX = -blockOriX*bytesPerPixel;
                    } else {
                        skipBytesBufStartX = blockOriX*bytesPerPixel;
                    }
                    int blockEndX = (regionRead.x+regionRead.width)-(image.x+image.width);
                    int skipBytesEndX = 0;
                    if (blockEndX>0) {
                        skipBytesEndX = blockEndX*bytesPerPixel;
                    }
                    int nBytesToCopyPerLine = (regionRead.width * bytesPerPixel - skipBytesStartX - skipBytesEndX);
                    int blockOriY = regionRead.y-image.y;
                    int skipLinesRawDataStart = 0;
                    int skipLinesBufStart = 0;
                    if (blockOriY<0) {
                        skipLinesRawDataStart = -blockOriY;
                    } else {
                        skipLinesBufStart = blockOriY;
                    }
                    int blockEndY = (regionRead.y+regionRead.height)-(image.y+image.height);
                    int skipLinesEnd = Math.max(blockEndY, 0);
                    int totalLines = regionRead.height-skipLinesRawDataStart-skipLinesEnd;
                    int nBytesPerLineRawData = regionRead.width*bytesPerPixel;
                    int nBytesPerLineBuf = image.width*bytesPerPixel;
                    int offsetRawData = skipLinesRawDataStart*nBytesPerLineRawData+skipBytesStartX;
                    int offsetBuf = skipLinesBufStart*nBytesPerLineBuf+skipBytesBufStartX;

                    for (int i=0; i<totalLines;i++) {
                        System.arraycopy(rawData,offsetRawData,buf,offsetBuf,nBytesToCopyPerLine);
                        offsetRawData=offsetRawData+nBytesPerLineRawData;
                        offsetBuf=offsetBuf+nBytesPerLineBuf;
                    }

                }
            }
        }
        return buf;
    }

    /* @see loci.formats.FormatReader#initFile(String) */
    @Override
    protected void initFile(String id) throws FormatException, IOException {
        super.initFile(id);

        // Switch to the master file if this is part of a multi-file dataset
        int lastDot = id.lastIndexOf(".");
        String base = lastDot < 0 ? id : id.substring(0, lastDot);
        if (base.endsWith(")") && isGroupFiles()) {
            LOGGER.info("Checking for master file");
            int lastFileSeparator = base.lastIndexOf(File.separator);
            int end = base.lastIndexOf(" (");
            if (end < 0 || end < lastFileSeparator) {
                end = base.lastIndexOf("(");
            }
            if (end > 0 && end > lastFileSeparator) {
                base = base.substring(0, end) + ".czi";
                if (new Location(base).exists()) {
                    LOGGER.info("Initializing master file {}", base);
                    initFile(base);
                    return;
                }
            }
        }

        // At this point of the initFile method, it's guaranteed that id is the id of the master file
        store = makeFilterMetadata(); // For metadata
        core.get(0).littleEndian = true; // We assume that CZI files are always little endian. Setting the value at this point in the method ensures that isLittleEndian() calls return true

        // Multiple czi files may exist
        // file names are not stored in the files; we have to rely on a
        // specific naming convention:
        //
        //  master_file.czi
        //  master_file (1).czi
        //  master_file (2).czi
        //  ...
        //
        // the number of files is also not stored, so we have to manually check
        // for all files with a matching name

        Location file = new Location(id).getAbsoluteFile();
        base = file.getName();
        lastDot = base.lastIndexOf(".");
        if (lastDot >= 0) {
            base = base.substring(0, lastDot);
        }

        // Reads the segments needed for the initialisation, for each file part (sorted)
        Map<Integer, CziPart> cziParts = new TreeMap<>();
        cziParts.put(0, CziPart.read(id));
        filePartToFileName.add(id);
        // And the additional parts.
        Location parent = file.getParentFile();
        String[] list = parent.list(true);
        for (String f : list) {
            if (f.startsWith(base + "(") || f.startsWith(base + " (")) {
                String part = f.substring(f.lastIndexOf("(") + 1, f.lastIndexOf(")"));
                try {
                    String filePartPath = new Location(parent, f).getAbsolutePath();
                    cziParts.put(Integer.parseInt(part), CziPart.read(filePartPath));
                    filePartToFileName.add(filePartPath);
                } catch (NumberFormatException e) {
                    LOGGER.debug("{} not included in multi-file dataset", f);
                }
            }
        }

        // Sub-blocks are grouped into core series (one series at one resolution level) according to their
        // SeriesKey: their indices along the dimensions that split series (rotation, illumination, phase, view,
        // block, scene unless scenes are stitched, mosaic unless tiles are autostitched), then their downscaling
        // factor. Core series are ordered by their key. See SeriesKey.

        final boolean allowAutostitch = allowAutostitching();
        final boolean stitchScenes = stitchScenes();

        // To fuse all scenes into a single image, all scenes must exist at all resolution levels: levels beyond the
        // smallest of the maximal downscaling factors of the scenes are dropped.
        Map<Integer, Integer> maxDownScalingPerScene = new HashMap<>();
        for (CziPart part : cziParts.values()) {
            for (LibCZI.SubBlockEntry entry : part.subBlocks()) {
                if (entry.has('S')) {
                    maxDownScalingPerScene.merge(entry.start('S'), (int) Math.round(downscaling(entry)), Math::max);
                }
            }
        }
        int maxAllowedDownscalingFactorWhenFusingAllScenes =
                maxDownScalingPerScene.values().stream().min(Integer::compareTo).orElse(1);

        Map<SeriesKey, CoreBlocks> seriesKeyToBlocks = new HashMap<>();
        for (Map.Entry<Integer, CziPart> part : cziParts.entrySet()) {
            for (LibCZI.SubBlockEntry entry : part.getValue().subBlocks()) {
                double doubleDownscalingFactor = downscaling(entry);
                // PALM sub-blocks are stored larger than their size: a factor of 0 puts them in their own series
                int downscalingFactor = doubleDownscalingFactor < 1 ? 0 : (int) Math.round(doubleDownscalingFactor);
                hasPyramid = hasPyramid || (downscalingFactor > 1);
                // Without autostitching, lower resolution levels are dropped
                if ((downscalingFactor > 1) && (!allowAutostitch)) continue;
                // When all scenes are fused, levels that not all scenes have are dropped
                if ((stitchScenes) && (downscalingFactor > maxAllowedDownscalingFactorWhenFusingAllScenes)) continue;
                SeriesKey key = SeriesKey.of(entry, downscalingFactor, allowAutostitch, stitchScenes);
                seriesKeyToBlocks.computeIfAbsent(key, k -> new CoreBlocks(entry)).add(entry, part.getKey());
            }
        }
        cziParts.values().forEach(CziPart::releaseSubBlocks); // Not needed anymore, and can be large

        List<SeriesKey> orderedSeriesKeys = seriesKeyToBlocks.keySet().stream().sorted().toList();
        // We now know how many core index are present in the image... except for extra images!

        core = new ArrayList<>();
        int idxCoreResolutionLevelStart = -1;
        int idxSeries = -1;
        // These variables (idxCoreResolutionLevelStart and idxSeries) roles are to keep track of the previous highest
        // resolution level, and thus to abide by the rule nPixres0 = nPixres_i * downsampling_i
        int previousMinX_maxRes = -1, previousMinY_maxRes = -1, previousPixX_maxRes = -1, previousPixY_maxRes = -1;
        for (int iCore = 0; iCore<orderedSeriesKeys.size(); iCore++) {
            CoreMetadata core_i = new CoreMetadata();

            core.add(core_i);
            core_i.orderCertain = true;
            core_i.dimensionOrder = "XYCZT";
            core_i.littleEndian = true;
            SeriesKey seriesKey = orderedSeriesKeys.get(iCore);
            CoreBlocks blocks = seriesKeyToBlocks.get(seriesKey);
            int[] coordsOrigin = blocks.setOriginAndSize(core_i, allowAutostitch,
                    previousMinX_maxRes,
                    previousMinY_maxRes,
                    previousPixX_maxRes,
                    previousPixY_maxRes);
            if (blocks.downSampling == 1) {
                previousMinX_maxRes = coordsOrigin[0];
                previousMinY_maxRes = coordsOrigin[1];
                previousPixX_maxRes = core_i.sizeX;
                previousPixY_maxRes = core_i.sizeY;
            }
            maxBlockSizeX = Math.max(maxBlockSizeX, blocks.maxBlockSizeX);
            maxBlockSizeY = Math.max(maxBlockSizeY, blocks.maxBlockSizeY);
            convertPixelType(core_i, blocks.pixelType);
            coreIndexToCompression.add(blocks.compression);
            coreIndex = iCore;
            coreIndexToDownscaleFactor.add(blocks.downSampling);

            coreIndexToOx.add(coordsOrigin[0]);
            coreIndexToOy.add(coordsOrigin[1]);
            core_i.imageCount = (core_i.rgb ? core_i.sizeC/3 : core_i.sizeC)*core_i.sizeT*core_i.sizeZ;
            // Full depth of the pixel type, refined from the metadata (ComponentBitCount) if present
            core_i.bitsPerPixel = FormatTools.getBytesPerPixel(core_i.pixelType) * 8;

            // We assert that all sub blocks do have the same size pixel type
            // Series are ordered by dimension changes, and the (non-ignored) dimension
            // with the highest priority is the resolution level
            // So the downsampling will go : 1, 2, 4, 8, 1 (change!), 2, 4, 8, 1 (change), 2, 4, 1 (change), 1 (change)
            // When a change is noticed, all previous core indices belong to the same series (unless flat resolution == false.
            // see FormatReader#getSeriesToCoreIndex

            if (blocks.downSampling==1) {
                if (idxCoreResolutionLevelStart==-1) {
                    idxCoreResolutionLevelStart = iCore;
                    if (!hasFlattenedResolutions()) idxSeries++;
                } else {
                    for (int j = idxCoreResolutionLevelStart; j<iCore; j++) {
                        core.get(j).resolutionCount = iCore-j;
                    }
                    idxCoreResolutionLevelStart = iCore;
                    if (!hasFlattenedResolutions()) idxSeries++;
                }
            } else {
                // Let's close the loop
                if (iCore==orderedSeriesKeys.size()-1) {
                    // Let's finish
                    for (int j = idxCoreResolutionLevelStart; j<orderedSeriesKeys.size(); j++) {
                        core.get(j).resolutionCount = orderedSeriesKeys.size()-j;
                    }
                }
            }

            if (hasFlattenedResolutions()) {
                coreIndexToSeries.put(iCore, iCore);
            } else {
                coreIndexToSeries.put(iCore, idxSeries);
            }

            coreIndexToSignature.add(seriesKey);
            // The sub-blocks of each plane: blocks.get(coreIndex).get(key(c,z,t)) -> blocks which differ only by X and Y
            coreIndexToTZCToMinimalBlocks.add(blocks.blocksPerPlane);
        }

        if (canReadAttachments()) { // Add extra images: Label & SlidePreview
            addAttachmentImages(cziParts);
        }

        if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("#CoreSeries = {}", core.size());
            for (int i = 0; i < core.size(); i++) { // Logs all series info
                setCoreIndex(i);
                LOGGER.trace("Series = {}", getSeries());
                LOGGER.trace("\tSize X = {}", getSizeX());
                LOGGER.trace("\tSize Y = {}", getSizeY());
                LOGGER.trace("\tSize Z = {}", getSizeZ());
                LOGGER.trace("\tSize C = {}", getSizeC());
                LOGGER.trace("\tSize T = {}", getSizeT());
                LOGGER.trace("\tis RGB = {}", isRGB());
                LOGGER.trace("\tcalculated image count = {}", getCurrentCore().imageCount);
                if (!core.get(i).thumbnail) {
                    SeriesKey key = orderedSeriesKeys.get(i);
                    LOGGER.trace("Core Series key = {}", key);
                    LOGGER.trace("\tnBlocks in CZI File = {}", seriesKeyToBlocks.get(key).nBlocks);
                } else {
                    LOGGER.trace("Thumbnail");
                }
            }
        }

        setCoreIndex(0); // Fresh start

        // Initialize the reader store, and basically all metadata
        MetadataInitializer mi = new MetadataInitializer(this);
        mi.initializeMetadata(cziParts, coreIndexToTZCToMinimalBlocks);
        channels.addAll(mi.channels);
        this.rotationLabels = mi.rotationLabels;
        this.illuminationLabels = mi.illuminationLabels;
        this.phaseLabels = mi.phaseLabels;
        this.isLatticeLightSheet = mi.isLatticeLightSheet;
    }

    /**
     * Adds the label and the slide preview images, stored as CZI attachments, as extra series
     * (label series first). Each file part is read from its own file.
     */
    private void addAttachmentImages(Map<Integer, CziPart> cziParts) throws IOException, FormatException {
        // cziParts is sorted by file part
        for (CziPart part : cziParts.values()) {
            addAttachmentImage(part.readEmbeddedCzi("Label"));
        }
        for (CziPart part : cziParts.values()) {
            addAttachmentImage(part.readEmbeddedCzi("SlidePreview"));
        }
    }

    /** Opens an embedded CZI file and adds its first plane as an extra series, if it is a single 2D plane. */
    private void addAttachmentImage(byte[] bytes) throws IOException, FormatException {
        if (bytes == null) return;
        // Unique name: Location's file map is global, and several files may be opened at the same time
        String placeHolderName = "attachment-" + UUID.randomUUID() + ".czi";
        Location.mapFile(placeHolderName, new ByteArrayHandle(bytes));
        try (ZeissQuickStartCZIReader attachmentReader = new ZeissQuickStartCZIReader()) {
            attachmentReader.setMetadataOptions(getMetadataOptions());
            attachmentReader.setMetadataStore(new DummyMetadata());
            attachmentReader.setId(placeHolderName);
            CoreMetadata c = attachmentReader.getCoreMetadataList().get(0);
            if (c.sizeZ > 1 || c.sizeT > 1) return;
            int nSeries = getSeriesCount();
            core.add(new CoreMetadata(c));
            core.get(core.size() - 1).thumbnail = true;
            extraImages.add(attachmentReader.openBytes(0));
            coreIndexToSeries.put(core.size() - 1, nSeries);
        } finally {
            Location.mapFile(placeHolderName, null);
        }
    }

    // The parent method does not work well
    @Override
    public int coreIndexToSeries(int index){
        return coreIndexToSeries.get(index);
    }


    private static void convertPixelType(CoreMetadata ms0, int pixelType) throws FormatException {
        ms0.rgb = false;
        switch (pixelType) {
            case LibCZI.GRAY8:
                ms0.pixelType = FormatTools.UINT8;
                break;
            case LibCZI.GRAY16:
                ms0.pixelType = FormatTools.UINT16;
                break;
            case LibCZI.GRAY32:
                ms0.pixelType = FormatTools.UINT32;
                break;
            case LibCZI.GRAY_FLOAT:
                ms0.pixelType = FormatTools.FLOAT;
                break;
            case LibCZI.GRAY_DOUBLE:
                ms0.pixelType = FormatTools.DOUBLE;
                break;
            case LibCZI.BGR_24:
                ms0.pixelType = FormatTools.UINT8;
                ms0.sizeC *= 3;
                ms0.rgb = true;
                break;
            case LibCZI.BGR_48:
                ms0.pixelType = FormatTools.UINT16;
                ms0.sizeC *= 3;
                ms0.rgb = true;
                break;
            case LibCZI.BGRA_8:
                ms0.pixelType = FormatTools.UINT8;
                ms0.sizeC *= 4;
                ms0.rgb = true;
                break;
            case LibCZI.BGR_FLOAT:
                ms0.pixelType = FormatTools.FLOAT;
                ms0.sizeC *= 3;
                ms0.rgb = true;
                break;
            case LibCZI.COMPLEX:
            case LibCZI.COMPLEX_FLOAT:
                throw new FormatException("Sorry, complex pixel data not supported.");
            default:
                throw new FormatException("Unknown pixel type: " + pixelType);
        }
        ms0.interleaved = ms0.rgb;
    }

    // ------------- Extra classes

    /** @return the ratio between the size and the stored size of a sub-block along X: its downscaling factor */
    private static double downscaling(LibCZI.SubBlockEntry entry) {
        return (double) entry.size('X') / (double) entry.storedSize('X');
    }

    /**
     * Identifies the core series (one series at one resolution level) a sub-block belongs to.
     * <p>
     * The key holds the indices of the sub-block along the dimensions that split series, in this order:
     * R (rotation), I (illumination), H (phase), V (view), B (block), S (scene, unless all scenes are
     * stitched) and M (mosaic tile, unless tiles are autostitched); then its downscaling factor, written PY.
     * X, Y, Z, C and T never split series: they are positions within a series.
     * <p>
     * Core series are sorted by key, dimension after dimension, as in the original Bio-Formats reader:
     * the resolution levels of a series follow each other.
     */
    record SeriesKey(String dimensions, int[] values, int downscaling) implements Comparable<SeriesKey> {

        /** The dimensions that can split series, in the order in which they sort series */
        private static final String SPLITTING_DIMENSIONS = "RIHVBSM";
        /** All the dimensions a sub-block can have */
        private static final String KNOWN_DIMENSIONS = "XYZCT" + SPLITTING_DIMENSIONS;

        static SeriesKey of(LibCZI.SubBlockEntry entry, int downscaling, boolean autostitch, boolean stitchScenes)
                throws FormatException {
            for (int i = 0; i < entry.dimensionCount(); i++) {
                if (KNOWN_DIMENSIONS.indexOf(entry.dimension(i)) < 0) {
                    throw new FormatException("Unknown dimension " + entry.dimension(i));
                }
            }
            StringBuilder dimensions = new StringBuilder(SPLITTING_DIMENSIONS.length());
            int[] values = new int[SPLITTING_DIMENSIONS.length()];
            for (int i = 0; i < SPLITTING_DIMENSIONS.length(); i++) {
                char d = SPLITTING_DIMENSIONS.charAt(i);
                if (!entry.has(d) || (d == 'S' && stitchScenes) || (d == 'M' && autostitch)) continue;
                values[dimensions.length()] = entry.start(d);
                dimensions.append(d);
            }
            return new SeriesKey(dimensions.toString(), Arrays.copyOf(values, dimensions.length()), downscaling);
        }

        /** @return the index of the series along each splitting dimension, and its downscaling factor as PY */
        public Map<String, Integer> getDimensions() {
            Map<String, Integer> dimensionToIndex = new HashMap<>();
            for (int i = 0; i < dimensions.length(); i++) {
                dimensionToIndex.put(String.valueOf(dimensions.charAt(i)), values[i]);
            }
            dimensionToIndex.put(RESOLUTION_LEVEL_DIMENSION, downscaling);
            return dimensionToIndex;
        }

        @Override
        public int compareTo(SeriesKey o) {
            int n = Math.min(dimensions.length(), o.dimensions.length());
            for (int i = 0; i < n; i++) {
                int c = Character.compare(dimensions.charAt(i), o.dimensions.charAt(i));
                if (c != 0) return c;
                c = Integer.compare(values[i], o.values[i]);
                if (c != 0) return c;
            }
            if (dimensions.length() != o.dimensions.length()) {
                // One key has more dimensions: compare its next dimension with the 'P' of PY in the other
                char a = n < dimensions.length() ? dimensions.charAt(n) : 'P';
                char b = n < o.dimensions.length() ? o.dimensions.charAt(n) : 'P';
                return Character.compare(a, b);
            }
            return Integer.compare(downscaling, o.downscaling);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof SeriesKey k && downscaling == k.downscaling
                    && dimensions.equals(k.dimensions) && Arrays.equals(values, k.values);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * dimensions.hashCode() + Arrays.hashCode(values)) + downscaling;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < dimensions.length(); i++) sb.append(dimensions.charAt(i)).append(values[i]);
            return sb.append(RESOLUTION_LEVEL_DIMENSION).append(downscaling).toString();
        }
    }

    /**
     * The sub-blocks of one core series, and their bounds, collected while reading the sub-block directory.
     */
    private static final class CoreBlocks {
        final int pixelType, compression;
        /** Downscaling factor of the resolution level, at least 1 */
        final int downSampling;
        int nBlocks;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE,
                minC = Integer.MAX_VALUE, minT = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE,
                maxC = Integer.MIN_VALUE, maxT = Integer.MIN_VALUE;
        int maxBlockSizeX = -1, maxBlockSizeY = -1;
        /** The sub-blocks of each plane: they differ only by X and Y */
        final HashMap<CZTKey, List<SubBlock>> blocksPerPlane = new HashMap<>();

        /** @param first the first sub-block of the core series, which gives its pixel type and compression */
        CoreBlocks(LibCZI.SubBlockEntry first) {
            pixelType = first.pixelType();
            compression = first.compression();
            // Can be below 1 for PALM data, but the stored pixels are not downscaled: only the pixel size changes
            downSampling = Math.max((int) Math.round(downscaling(first)), 1);
        }

        void add(LibCZI.SubBlockEntry entry, int filePart) {
            nBlocks++;
            int sizeX = entry.storedSize('X'), sizeY = entry.storedSize('Y');
            maxBlockSizeX = Math.max(maxBlockSizeX, sizeX);
            maxBlockSizeY = Math.max(maxBlockSizeY, sizeY);
            int x = entry.start('X') / downSampling, y = entry.start('Y') / downSampling;
            int z = entry.start('Z'), c = entry.start('C'), t = entry.start('T');
            int sizeZ = entry.storedSize('Z'), sizeT = entry.storedSize('T');
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x + sizeX);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y + sizeY);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z + sizeZ);
            minC = Math.min(minC, c);
            maxC = Math.max(maxC, c + entry.storedSize('C'));
            minT = Math.min(minT, t);
            maxT = Math.max(maxT, t + sizeT);

            SubBlock block = new SubBlock(filePart, entry.filePosition(),
                    entry.start('X'), entry.start('Y'), z, t, sizeX, sizeY);
            addToPlane(new CZTKey(c, z, t), block);
            // Line scans: a sub-block can hold several Z or T. It is listed in each plane it holds, and the
            // offset of the plane in the sub-block is the difference with the sub-block start (see readRawPixelData)
            for (int zi = z + 1; zi < z + sizeZ; zi++) addToPlane(new CZTKey(c, zi, t), block);
            for (int ti = t + 1; ti < t + sizeT; ti++) addToPlane(new CZTKey(c, z, ti), block);
        }

        private void addToPlane(CZTKey key, SubBlock block) {
            blocksPerPlane.computeIfAbsent(key, k -> new ArrayList<>()).add(block);
        }

        /**
         * Sets the size of the core series from the bounds of its sub-blocks. Lower resolution levels of an
         * autostitched image take the size and origin of the full resolution level, divided by their downscaling.
         *
         * @return the origin (x, y) of the core series in the coordinates of its sub-blocks
         */
        int[] setOriginAndSize(CoreMetadata ms0, boolean autostitch,
                               int minX_maxRes, int minY_maxRes, int nPixX_maxRes, int nPixY_maxRes) {
            if (minZ != 0) logger.warn("No block found with Z = 0, first Z block found at Z = " + minZ);
            if (minC != 0) logger.warn("No block found with C = 0, first C block found at C = " + minC);
            if (minT != 0) logger.warn("No block found with T = 0, first T block found at T = " + minT);

            ms0.sizeZ = maxZ;
            ms0.sizeC = maxC;
            ms0.sizeT = maxT;

            if ((downSampling != 1) && autostitch) {
                ms0.sizeX = nPixX_maxRes / downSampling;
                ms0.sizeY = nPixY_maxRes / downSampling;
                return new int[]{minX_maxRes / downSampling, minY_maxRes / downSampling};
            } else {
                ms0.sizeX = maxX - minX;
                ms0.sizeY = maxY - minY;
                return new int[]{minX, minY};
            }
        }
    }

    /** Index of a plane: channel, z and time point */
    record CZTKey(int c, int z, int t) {}

    /**
     * A sub-block, as kept by the reader to read pixels. There is one per sub-block of the file, so it must stay
     * small. Starts are in the pixels of the full resolution level, sizes in the stored pixels.
     */
    record SubBlock(int filePart, long filePosition, int startX, int startY, int startZ, int startT,
                    int storedSizeX, int storedSizeY) {}

    /** Duplicates this reader for parallel reading.
     * Creating a reader with this method allows to keep a very low memory footprint
     * because all immutable objects are re-used by reference.
     * WARNING: calling {@link ZeissQuickStartCZIReader#close()} on one of these readers will prevent the use
     * of all the other readers created with this method */
    public ZeissQuickStartCZIReader copy() {
        return new ZeissQuickStartCZIReader(this);
    }

    // An annotation that's helpful to re-initialize all fields in the new reader copied
    // from a model one (with the copy method or with the constructor with the reader
    // in argument)
    @Retention(RetentionPolicy.RUNTIME)
    @interface CopyByRef {

    }

    /**
     * The segments of one file of a CZI dataset that the initialisation needs, read with a single stream.
     */
    private static final class CziPart {
        final String fileName;
        final LibCZI.AttachmentEntry[] attachments;
        final LibCZI.MetadataSegment metadata;
        final double[] timeStamps; // in seconds, empty if there are none
        private LibCZI.SubBlockEntry[] subBlocks; // empty if this part has no sub-block directory

        private CziPart(String fileName, LibCZI.SubBlockEntry[] subBlocks, LibCZI.AttachmentEntry[] attachments,
                        LibCZI.MetadataSegment metadata, double[] timeStamps) {
            this.fileName = fileName;
            this.subBlocks = subBlocks;
            this.attachments = attachments;
            this.metadata = metadata;
            this.timeStamps = timeStamps;
        }

        static CziPart read(String fileName) throws IOException {
            try (RandomAccessInputStream in = new RandomAccessInputStream(fileName, BUFFER_SIZE)) {
                LibCZI.FileHeader header = LibCZI.readFileHeader(in);
                LibCZI.SubBlockEntry[] subBlocks = LibCZI.readSubBlockDirectory(in, header.subBlockDirectoryPosition());
                // Where to search for the metadata segment, in case it was deleted and rewritten after the sub-blocks
                long lastBlockPosition = 0;
                if (subBlocks == null) {
                    subBlocks = new LibCZI.SubBlockEntry[0]; // Some parts of multi-part files have no directory
                } else {
                    lastBlockPosition = -1;
                    for (LibCZI.SubBlockEntry entry : subBlocks) {
                        lastBlockPosition = Math.max(lastBlockPosition, entry.filePosition());
                    }
                }
                LibCZI.AttachmentEntry[] attachments = LibCZI.readAttachmentDirectory(in, header.attachmentDirectoryPosition());
                LibCZI.MetadataSegment metadata = LibCZI.readMetadata(in, header.metadataPosition(), lastBlockPosition);
                double[] timeStamps = LibCZI.readTimeStamps(in, attachments);
                return new CziPart(fileName, subBlocks, attachments, metadata, timeStamps);
            }
        }

        LibCZI.SubBlockEntry[] subBlocks() {
            return subBlocks;
        }

        /** The directory entries are only needed to build the core series, and there can be millions */
        void releaseSubBlocks() {
            subBlocks = null;
        }

        /** @return the bytes of a CZI file embedded as an attachment ("Label", "SlidePreview"), or null */
        byte[] readEmbeddedCzi(String name) throws IOException {
            if (attachments.length == 0) return null;
            try (RandomAccessInputStream in = new RandomAccessInputStream(fileName, BUFFER_SIZE)) {
                return LibCZI.readEmbeddedCzi(in, attachments, name);
            }
        }
    }

    /**
     * A least recently used cache for CZI subblocks. Its goal is to prevent multiple decompression of the same subblock
     * when only subregions are requested.
     */
    static class SubBlockLRUCache extends
            LinkedHashMap<SubBlock, SoftReference<byte[]>>
    {

        private static final long serialVersionUID = 1L;

        private long maxCost;

        AtomicLong totalWeight = new AtomicLong();

        HashMap<SubBlock, Long> cost = new HashMap<>();

        public SubBlockLRUCache(final int iniSize, final long maxCost) {
            super(iniSize, 0.75f, true);
            this.maxCost = maxCost;
        }

        public void setMaxCost(long maxCost) {
            this.maxCost = maxCost;
        }

        public long getCost() {
            return totalWeight.get();
        }

        public long getMaxCost() {
            return maxCost;
        }

        @Override
        protected boolean removeEldestEntry(
                final Map.Entry<SubBlock, SoftReference<byte[]>> eldest)
        {
            if (totalWeight.get() > maxCost) {
                totalWeight.addAndGet(-cost.get(eldest.getKey()));
                cost.remove(eldest.getKey());
                eldest.getValue().clear();
                return true;
            }
            else return false;
        }

        /**
         * @return the cached block, or null if it is not in the cache or was garbage collected.
         * Synchronized because a get in an access-ordered LinkedHashMap modifies it.
         */
        synchronized byte[] getBlock(final SubBlock key) {
            final SoftReference<byte[]> ref = get(key);
            return ref == null ? null : ref.get();
        }

        synchronized public void touch(final SubBlock key,
                                       final byte[] value)
        {
            final SoftReference<byte[]> ref = get(key);
            if (ref == null) {
                long costValue = value.length;
                totalWeight.addAndGet(costValue);
                cost.put(key, costValue);
                put(key, new SoftReference<>(value));
            }
            else if (ref.get() == null) {
                put(key, new SoftReference<>(value));
            }
        }

        @Override
        public synchronized void clear() {
            for (final SoftReference<byte[]> ref : values()) {
                ref.clear();
            }
            totalWeight.set(0);
            cost.clear();
            super.clear();
        }
    }

    /**
     * Translates the metadata of a CZI file into the OME metadata store of the reader: the XML metadata segment,
     * and the metadata of a few sub-blocks (stage positions, time stamps).
     * <p>
     * Only used by {@link #initFile(String)}: its fields are only needed during the initialisation, and the few
     * results the reader keeps (channels, labels, lattice light sheet flag) are copied to the reader at the end.
     * <p>
     * The XML sections are translated in a fixed order, because later sections overwrite what earlier sections wrote
     * in the store: experiment, information, scaling, display settings, layers (ROIs), hardware settings.
     */
    private static class MetadataInitializer {

        final ZeissQuickStartCZIReader reader;
        final MetadataStore store;

        MetadataInitializer(ZeissQuickStartCZIReader reader) {
            this.reader = reader;
            this.store = reader.store;
        }

        void initializeMetadata(Map<Integer, CziPart> cziParts,
                                List<HashMap<CZTKey, List<SubBlock>>> blocksPerCoreAndPlane) throws FormatException, IOException {
            DocumentBuilder parser = XMLTools.createBuilder();

            // The XML metadata of the first file part describes the whole dataset
            translateMetadata(cziParts.get(0).metadata.xml(), parser);

            MetadataTools.populatePixels(store, reader, true);

            // A single instrument per czi file (or fileset for multi-part files)
            store.setInstrumentID(MetadataTools.createLSID("Instrument", 0), 0);

            setExperimenterInformation();
            setSpaceAndTimeInformation(blocksPerCoreAndPlane, parser, cziParts.get(0));
            setImageNames();
            setAdditionalImageMetadata();
            setChannelMetadata();
            setPlateInformation();
        }

        // -- Values read from the XML, written to the store once the images are known

        private String userName, userFirstName, userLastName, userMiddleName, userEmail, userInstitution;
        private String temperature, airPressure, humidity, co2Percent;
        private String imageName, acquiredDate, description;
        private String correctionCollar, medium, refractiveIndex, objectiveSettingsID;
        private Time timeIncrement;
        private Length zStep;
        private int plateRows, plateColumns;
        private final List<String> platePositions = new ArrayList<>();
        private final List<String> fieldNames = new ArrayList<>();
        private final List<String> imageNames = new ArrayList<>();
        /** Detector voltages of the multi-track setup, used as detector gains */
        private final List<String> gains = new ArrayList<>();
        private final List<String> binnings = new ArrayList<>();
        private final List<String> detectorRefs = new ArrayList<>();
        private boolean hasDetectorSettings = false;
        private final List<Scene> scenes = new ArrayList<>();

        // Physical size of the pixels of each core series, at its resolution level
        private final Map<Integer, Length> coreToPixSizeX = new HashMap<>();
        private final Map<Integer, Length> coreToPixSizeY = new HashMap<>();
        private final Map<Integer, Length> coreToPixSizeZ = new HashMap<>();

        // -- Results kept by the reader

        final List<Channel> channels = new ArrayList<>();
        String[] rotationLabels, phaseLabels, illuminationLabels;
        boolean isLatticeLightSheet = false;

        /** @return the channel of this index, created if needed */
        private Channel channel(int index) {
            while (channels.size() <= index) channels.add(new Channel());
            return channels.get(index);
        }

        /** @return the number of image series, label and preview images excluded */
        private int imageSeriesCount() {
            return reader.getSeriesCount() - reader.extraImages.size();
        }

        private void setExperimenterInformation() {
            String experimenterID = MetadataTools.createLSID("Experimenter", 0);
            store.setExperimenterID(experimenterID, 0);
            store.setExperimenterEmail(userEmail, 0);
            store.setExperimenterFirstName(userFirstName, 0);
            store.setExperimenterInstitution(userInstitution, 0);
            store.setExperimenterLastName(userLastName, 0);
            store.setExperimenterMiddleName(userMiddleName, 0);
            store.setExperimenterUserName(userName, 0);
            for (int iSeries = 0; iSeries < reader.getSeriesCount(); iSeries++) {
                store.setImageExperimenterRef(experimenterID, iSeries);
            }
        }

        private void setPlateInformation() {
            if (plateRows <= 0 || plateColumns <= 0 || platePositions.isEmpty()) return;

            store.setPlateID(MetadataTools.createLSID("Plate", 0), 0);
            store.setPlateRows(new PositiveInteger(plateRows), 0);
            store.setPlateColumns(new PositiveInteger(plateColumns), 0);

            int fieldsPerWell = fieldNames.isEmpty() ? 1 : fieldNames.size() / platePositions.size();
            int nextWell = 0;
            int nextField = 0;
            // i: series index, img: core index of its full resolution level
            for (int i = 0, img = 0; img < reader.core.size(); i++, img += reader.core.get(img).resolutionCount) {
                if (nextWell >= platePositions.size() || platePositions.get(nextWell) == null) continue;
                String[] index = platePositions.get(nextWell).split("-");
                if (index.length != 2) continue;
                int row = -1;
                int column = -1;
                try {
                    row = Integer.parseInt(index[0]) - 1;
                    column = Integer.parseInt(index[1]) - 1;
                } catch (NumberFormatException e) {
                    LOGGER.trace("Could not parse well position", e);
                }
                if (row < 0 || column < 0) continue;

                int imageIndex = reader.coreIndexToSeries(img);
                store.setWellID(MetadataTools.createLSID("Well", 0, nextWell), 0, nextWell);
                store.setWellRow(new NonNegativeInteger(row), 0, nextWell);
                store.setWellColumn(new NonNegativeInteger(column), 0, nextWell);
                store.setWellSampleID(MetadataTools.createLSID("WellSample", 0, nextWell, nextField), 0, nextWell, nextField);
                store.setWellSampleImageRef(MetadataTools.createLSID("Image", imageIndex), 0, nextWell, nextField);
                store.setWellSampleIndex(new NonNegativeInteger(imageIndex), 0, nextWell, nextField);

                nextField++;
                if (nextField == fieldsPerWell) {
                    nextField = 0;
                    nextWell++;
                }
            }
        }

        private void translateMetadata(String xml, DocumentBuilder parser) throws FormatException, IOException {
            Element root;
            try (ByteArrayInputStream s = new ByteArrayInputStream(XMLTools.sanitizeXML(xml).getBytes(Constants.ENCODING))) {
                root = parser.parse(s).getDocumentElement();
            } catch (SAXException e) {
                throw new FormatException(e);
            }
            if (root == null) {
                throw new FormatException("Could not parse the XML metadata.");
            }
            Element realRoot = null;
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength() && realRoot == null; i++) {
                if (children.item(i) instanceof Element element) realRoot = element;
            }
            if (realRoot == null) {
                throw new FormatException("The CZI XML metadata has no root element");
            }

            translateExperiment(realRoot);
            translateInformation(realRoot);
            translateScaling(realRoot);
            translateDisplaySettings(realRoot);
            translateLayers(realRoot);
            translateHardwareSettings(realRoot);
            populateOriginalMetadata(realRoot, new ArrayDeque<>());
        }

        private void translateExperiment(Element root) throws FormatException {
            Element experiment = first(root, "Experiment");
            if (experiment == null) return;

            Element acquisition = first(first(experiment, "ExperimentBlocks"), "AcquisitionBlock");
            readPositions(acquisition);

            // Detectors: binning of the selected camera
            String cameraModel = text(first(acquisition, "AcquisitionModeSetup"), "SelectedCamera");
            List<Element> detectors = grandchildren(acquisition, "Detector");
            for (int i = 0; i < detectors.size(); i++) {
                Element detector = detectors.get(i);
                String id = MetadataTools.createLSID("Detector", 0, i);
                String model = detector.getAttribute("Id");
                store.setDetectorID(id, 0, i);
                store.setDetectorModel(model, 0, i);

                String bin = text(detector, "Binning");
                if (bin == null) continue;
                Binning binning = MetadataTools.getBinning(bin.replaceAll(",", "x"));
                if (model.equals(cameraModel)) {
                    for (int image = 0; image < reader.getSeriesCount(); image++) {
                        for (int c = 0; c < reader.getEffectiveSizeC(); c++) {
                            store.setDetectorSettingsID(id, image, c);
                            store.setDetectorSettingsBinning(binning, image, c);
                        }
                    }
                    hasDetectorSettings = true;
                }
            }

            Element multiTrack = first(acquisition, "MultiTrackSetup");
            if (multiTrack == null) return;

            for (Element detectorGroup : all(multiTrack, "Detectors")) {
                for (Element detector : all(detectorGroup, "Detector")) {
                    gains.add(text(detector, "Voltage"));
                }
            }

            // Exposure time and gain of each channel, one track per channel
            List<Element> tracks = all(multiTrack, "Track");
            for (int i = 0; i < tracks.size(); i++) {
                Element channelNode = first(tracks.get(i), "Channel");
                Channel channel = channel(i);
                Double exposure = parseDouble(text(channelNode, "ExposureTime"), "exposure time");
                if (exposure != null) channel.exposure = exposure;
                Double gain = parseDouble(text(channelNode, "EMGain"), "gain");
                if (gain != null) channel.gain = gain;
            }
        }

        private void translateInformation(Element root) throws FormatException {
            Element information = first(root, "Information");
            if (information == null) return;

            Element image = first(information, "Image");
            if (image != null) translateImageInformation(image);

            Element user = first(information, "User");
            if (user != null) {
                userFirstName = text(user, "FirstName");
                userLastName = text(user, "LastName");
                userMiddleName = text(user, "MiddleName");
                userEmail = text(user, "Email");
                userInstitution = text(user, "Institution");
                userName = text(user, "UserName");
            }

            Element environment = first(information, "Environment");
            if (environment != null) {
                temperature = text(environment, "Temperature");
                airPressure = text(environment, "AirPressure");
                humidity = text(environment, "Humidity");
                co2Percent = text(environment, "CO2Percent");
            }

            Element instrument = first(information, "Instrument");
            if (instrument != null) translateInstrument(instrument);

            Element document = first(information, "Document");
            if (document != null) {
                description = text(document, "Description");
                if (userName == null) userName = text(document, "UserName");
                imageName = text(document, "Name");
            }
        }

        private void translateImageInformation(Element image) throws FormatException {
            String bitCount = text(image, "ComponentBitCount");
            if (bitCount != null) {
                // Significant bits of the acquisition: same for all image series and resolution levels
                // (label and preview series are added later and keep their own value)
                int bits = Integer.parseInt(bitCount.trim());
                for (CoreMetadata c : reader.core) {
                    if (bits > 0 && bits <= FormatTools.getBytesPerPixel(c.pixelType) * 8) {
                        c.bitsPerPixel = bits;
                    }
                }
            }

            acquiredDate = text(image, "AcquisitionDateAndTime");

            Element objectiveSettings = first(image, "ObjectiveSettings");
            correctionCollar = text(objectiveSettings, "CorrectionCollar");
            medium = text(objectiveSettings, "Medium");
            refractiveIndex = text(objectiveSettings, "RefractiveIndex");

            Element dimensions = first(image, "Dimensions");

            Element increment = first(first(first(first(dimensions, "T"), "Positions"), "Interval"), "Increment");
            if (increment != null) {
                timeIncrement = new Time(DataTools.parseDouble(increment.getTextContent()), UNITS.SECOND);
            }

            for (Element sceneNode : all(first(dimensions, "S"), "Scene")) {
                List<Element> positionNodes = all(sceneNode, "Position");
                List<Scene.Position> positions = new ArrayList<>();
                for (Element position : positionNodes) {
                    positions.add(new Scene.Position(DataTools.parseDouble(position.getAttribute("X")),
                            DataTools.parseDouble(position.getAttribute("Y")),
                            DataTools.parseDouble(position.getAttribute("Z"))));
                }
                if (positionNodes.isEmpty()) {
                    Element center = first(sceneNode, "CenterPosition");
                    if (center != null) {
                        String[] xy = center.getTextContent().split(",");
                        positions.add(new Scene.Position(DataTools.parseDouble(xy[0]), DataTools.parseDouble(xy[1]), null));
                    }
                }
                scenes.add(new Scene(sceneNode.getAttribute("Name"), positions));
            }

            Element channelsNode = first(dimensions, "Channels");
            List<Element> channelNodes = channelsNode != null ? all(channelsNode, "Channel") : all(image, "Channel");
            for (int i = 0; i < channelNodes.size(); i++) {
                Element channelNode = channelNodes.get(i);
                Channel channel = channel(i);
                channel.emission = text(channelNode, "EmissionWavelength");
                channel.excitation = text(channelNode, "ExcitationWavelength");
                channel.pinhole = text(channelNode, "PinholeSize");
                channel.name = channelNode.getAttribute("Name");

                String illumination = text(channelNode, "IlluminationType");
                if (illumination != null) {
                    channel.illumination = MetadataTools.getIlluminationType(illumination);
                }
                String acquisitionMode = text(channelNode, "AcquisitionMode");
                if (acquisitionMode != null) {
                    if (acquisitionMode.equals("LatticeLightsheet")) isLatticeLightSheet = true;
                    channel.acquisitionMode = MetadataTools.getAcquisitionMode(acquisitionMode);
                }

                Element detectorSettings = first(channelNode, "DetectorSettings");
                String binning = text(detectorSettings, "Binning");
                if (binning != null) binnings.add(binning.replaceAll(",", "x"));

                Element detector = first(detectorSettings, "Detector");
                if (detector != null) detectorRefs.add(detectorID(detector));

                Element filterSet = first(channelNode, "FilterSetRef");
                if (filterSet != null) channel.filterSetRef = filterSet.getAttribute("Id");
            }
        }

        private void translateInstrument(Element instrument) throws FormatException {
            store.setInstrumentID(MetadataTools.createLSID("Instrument", 0), 0);

            Element microscopes = first(instrument, "Microscopes");
            if (microscopes != null) {
                Element microscope = first(microscopes, "Microscope");
                Manufacturer m = Manufacturer.of(microscope);
                store.setMicroscopeManufacturer(m.manufacturer(), 0);
                store.setMicroscopeModel(m.model(), 0);
                store.setMicroscopeSerialNumber(m.serialNumber(), 0);
                store.setMicroscopeLotNumber(m.lotNumber(), 0);
                String microscopeType = text(microscope, "Type");
                if (microscopeType != null) {
                    store.setMicroscopeType(MetadataTools.getMicroscopeType(microscopeType), 0);
                }
            }

            List<Element> lightSources = grandchildren(instrument, "LightSource");
            for (int i = 0; i < lightSources.size(); i++) {
                Element lightSource = lightSources.get(i);
                Manufacturer m = Manufacturer.of(lightSource);
                String power = text(lightSource, "Power");
                String type = text(lightSource, "LightSourceType");
                switch (type == null ? "" : type) {
                    case "Laser" -> {
                        if (power != null) store.setLaserPower(milliwatts(power), 0, i);
                        store.setLaserLotNumber(m.lotNumber(), 0, i);
                        store.setLaserManufacturer(m.manufacturer(), 0, i);
                        store.setLaserModel(m.model(), 0, i);
                        store.setLaserSerialNumber(m.serialNumber(), 0, i);
                    }
                    case "Arc" -> {
                        if (power != null) store.setArcPower(milliwatts(power), 0, i);
                        store.setArcLotNumber(m.lotNumber(), 0, i);
                        store.setArcManufacturer(m.manufacturer(), 0, i);
                        store.setArcModel(m.model(), 0, i);
                        store.setArcSerialNumber(m.serialNumber(), 0, i);
                    }
                    case "LightEmittingDiode" -> {
                        if (power != null) store.setLightEmittingDiodePower(milliwatts(power), 0, i);
                        store.setLightEmittingDiodeLotNumber(m.lotNumber(), 0, i);
                        store.setLightEmittingDiodeManufacturer(m.manufacturer(), 0, i);
                        store.setLightEmittingDiodeModel(m.model(), 0, i);
                        store.setLightEmittingDiodeSerialNumber(m.serialNumber(), 0, i);
                    }
                    case "Filament" -> {
                        if (power != null) store.setFilamentPower(milliwatts(power), 0, i);
                        store.setFilamentLotNumber(m.lotNumber(), 0, i);
                        store.setFilamentManufacturer(m.manufacturer(), 0, i);
                        store.setFilamentModel(m.model(), 0, i);
                        store.setFilamentSerialNumber(m.serialNumber(), 0, i);
                    }
                    default -> { }
                }
            }

            Set<String> uniqueDetectors = new HashSet<>();
            for (Element detector : grandchildren(instrument, "Detector")) {
                String detectorID = detectorID(detector);
                if (!uniqueDetectors.add(detectorID)) continue;
                int detectorIndex = uniqueDetectors.size() - 1;

                Manufacturer m = Manufacturer.of(detector);
                store.setDetectorID(detectorID, 0, detectorIndex);
                store.setDetectorManufacturer(m.manufacturer(), 0, detectorIndex);
                store.setDetectorModel(m.model(), 0, detectorIndex);
                store.setDetectorSerialNumber(m.serialNumber(), 0, detectorIndex);
                store.setDetectorLotNumber(m.lotNumber(), 0, detectorIndex);

                String gain = text(detector, "Gain");
                if (gain != null && !gain.isEmpty()) {
                    // The voltages of the multi-track setup, when there are some, replace the gains of all detectors but the first
                    String value = (detectorIndex == 0 || detectorIndex >= gains.size()) ? gain : gains.get(detectorIndex);
                    store.setDetectorGain(DataTools.parseDouble(value), 0, detectorIndex);
                }
                String offset = text(detector, "Offset");
                if (offset != null && !offset.isEmpty()) {
                    store.setDetectorOffset(Double.parseDouble(offset), 0, detectorIndex);
                }
                String zoom = text(detector, "Zoom");
                if (zoom != null && !zoom.isEmpty()) {
                    if (zoom.indexOf(',') != -1) zoom = zoom.substring(0, zoom.indexOf(','));
                    store.setDetectorZoom(DataTools.parseDouble(zoom), 0, detectorIndex);
                }
                String ampGain = text(detector, "AmplificationGain");
                if (ampGain != null && !ampGain.isEmpty()) {
                    store.setDetectorAmplificationGain(Double.parseDouble(ampGain), 0, detectorIndex);
                }
                String detectorType = text(detector, "Type");
                if (detectorType != null && !detectorType.isEmpty()) {
                    store.setDetectorType(MetadataTools.getDetectorType(detectorType), 0, detectorIndex);
                }
            }

            parseObjectives(grandchildren(instrument, "Objective"));

            List<Element> filterSets = grandchildren(instrument, "FilterSet");
            for (int i = 0; i < filterSets.size(); i++) {
                Element filterSet = filterSets.get(i);
                Manufacturer m = Manufacturer.of(filterSet);
                store.setFilterSetID(filterSet.getAttribute("Id"), 0, i);
                store.setFilterSetManufacturer(m.manufacturer(), 0, i);
                store.setFilterSetModel(m.model(), 0, i);
                store.setFilterSetSerialNumber(m.serialNumber(), 0, i);
                store.setFilterSetLotNumber(m.lotNumber(), 0, i);

                String dichroicRef = text(filterSet, "DichroicRef");
                if (dichroicRef == null || dichroicRef.isEmpty()) {
                    Element ref = first(filterSet, "DichroicRef");
                    if (ref != null) dichroicRef = ref.getAttribute("Id");
                }
                if (dichroicRef != null && !dichroicRef.isEmpty()) {
                    store.setFilterSetDichroicRef(dichroicRef, 0, i);
                }

                List<Element> excitations = grandchildrenOrDescendants(filterSet, "ExcitationFilters", "ExcitationFilterRef");
                for (int ex = 0; ex < excitations.size(); ex++) {
                    String ref = textOrId(excitations.get(ex));
                    if (!ref.isEmpty()) store.setFilterSetExcitationFilterRef(ref, 0, i, ex);
                }
                List<Element> emissions = grandchildrenOrDescendants(filterSet, "EmissionFilters", "EmissionFilterRef");
                for (int em = 0; em < emissions.size(); em++) {
                    String ref = textOrId(emissions.get(em));
                    if (!ref.isEmpty()) store.setFilterSetEmissionFilterRef(ref, 0, i, em);
                }
            }

            List<Element> filters = grandchildren(instrument, "Filter");
            for (int i = 0; i < filters.size(); i++) {
                Element filter = filters.get(i);
                Manufacturer m = Manufacturer.of(filter);
                store.setFilterID(filter.getAttribute("Id"), 0, i);
                store.setFilterManufacturer(m.manufacturer(), 0, i);
                store.setFilterModel(m.model(), 0, i);
                store.setFilterSerialNumber(m.serialNumber(), 0, i);
                store.setFilterLotNumber(m.lotNumber(), 0, i);

                String filterType = text(filter, "Type");
                if (filterType != null) {
                    store.setFilterType(MetadataTools.getFilterType(filterType), 0, i);
                }
                store.setFilterFilterWheel(text(filter, "FilterWheel"), 0, i);

                Element transmittance = first(filter, "TransmittanceRange");
                String cutIn = text(transmittance, "CutIn");
                String cutOut = text(transmittance, "CutOut");
                Length in = FormatTools.getCutIn(cutIn == null ? 0 : Double.parseDouble(cutIn));
                Length out = FormatTools.getCutOut(cutOut == null ? 0 : Double.parseDouble(cutOut));
                if (in != null) store.setTransmittanceRangeCutIn(in, 0, i);
                if (out != null) store.setTransmittanceRangeCutOut(out, 0, i);

                String inTolerance = text(transmittance, "CutInTolerance");
                if (inTolerance != null) {
                    store.setTransmittanceRangeCutInTolerance(new Length(Double.parseDouble(inTolerance), UNITS.NANOMETER), 0, i);
                }
                String outTolerance = text(transmittance, "CutOutTolerance");
                if (outTolerance != null) {
                    store.setTransmittanceRangeCutOutTolerance(new Length(Double.parseDouble(outTolerance), UNITS.NANOMETER), 0, i);
                }
                String transmittancePercent = text(transmittance, "Transmittance");
                if (transmittancePercent != null) {
                    store.setTransmittanceRangeTransmittance(PercentFraction.valueOf(transmittancePercent), 0, i);
                }
            }

            List<Element> dichroics = grandchildren(instrument, "Dichroic");
            for (int i = 0; i < dichroics.size(); i++) {
                Element dichroic = dichroics.get(i);
                Manufacturer m = Manufacturer.of(dichroic);
                store.setDichroicID(dichroic.getAttribute("Id"), 0, i);
                store.setDichroicManufacturer(m.manufacturer(), 0, i);
                store.setDichroicModel(m.model(), 0, i);
                store.setDichroicSerialNumber(m.serialNumber(), 0, i);
                store.setDichroicLotNumber(m.lotNumber(), 0, i);
            }
        }

        // -- XML helpers. Like the original reader, they search all descendants, not only children.

        /** @return the first descendant element with this name, or null (also if root is null) */
        private static Element first(Element root, String name) {
            if (root == null) return null;
            NodeList nodes = root.getElementsByTagName(name);
            return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
        }

        /** @return the text of the first descendant element with this name, or null */
        private static String text(Element root, String name) {
            Element element = first(root, name);
            return element == null ? null : element.getTextContent();
        }

        /** @return all descendant elements with this name, in document order; empty if root is null */
        private static List<Element> all(Element root, String name) {
            if (root == null) return List.of();
            NodeList nodes = root.getElementsByTagName(name);
            List<Element> elements = new ArrayList<>(nodes.getLength());
            for (int i = 0; i < nodes.getLength(); i++) elements.add((Element) nodes.item(i));
            return elements;
        }

        /** @return the elements 'name' below the first element 'names' ("Detectors" then "Detector"); empty if none */
        private static List<Element> grandchildren(Element root, String name) {
            return all(first(root, name + "s"), name);
        }

        /** @return the elements 'name' below the first element 'child', or below root if there is no 'child' */
        private static List<Element> grandchildrenOrDescendants(Element root, String child, String name) {
            Element childNode = first(root, child);
            return all(childNode != null ? childNode : root, name);
        }

        private static String textOrId(Element element) {
            String text = element.getTextContent();
            return (text == null || text.isEmpty()) ? element.getAttribute("Id") : text;
        }

        /** @return the id of a detector as written in the OME metadata: "Detector:" then its Id without spaces */
        private static String detectorID(Element detector) {
            String id = detector.getAttribute("Id");
            if (id.indexOf(' ') != -1) id = id.replaceAll("\\s", "");
            return id.startsWith("Detector:") ? id : "Detector:" + id;
        }

        private static Power milliwatts(String power) {
            return new Power(Double.valueOf(power), UNITS.MILLIWATT);
        }

        /** @return the parsed value, or null if absent or invalid */
        private static Double parseDouble(String value, String what) {
            if (value == null) return null;
            try {
                return Double.valueOf(value);
            } catch (NumberFormatException e) {
                LOGGER.debug("Could not parse {}", what, e);
                return null;
            }
        }

        /** Manufacturer fields, read from the Manufacturer element below a hardware element */
        private record Manufacturer(String manufacturer, String model, String serialNumber, String lotNumber) {
            static Manufacturer of(Element hardware) {
                Element m = first(hardware, "Manufacturer");
                return new Manufacturer(text(m, "Manufacturer"), text(m, "Model"),
                        text(m, "SerialNumber"), text(m, "LotNumber"));
            }
        }

        private void setAdditionalImageMetadata() throws FormatException {
            // Acquisition settings do not apply to the label and preview images
            for (int iSeries = 0; iSeries < imageSeriesCount(); iSeries++) {
                if (description != null && !description.isEmpty()) {
                    store.setImageDescription(description, iSeries);
                }
                if (airPressure != null) {
                    store.setImagingEnvironmentAirPressure(new Pressure(Double.parseDouble(airPressure), UNITS.MILLIBAR), iSeries);
                }
                if (co2Percent != null) {
                    store.setImagingEnvironmentCO2Percent(PercentFraction.valueOf(co2Percent), iSeries);
                }
                if (humidity != null) {
                    store.setImagingEnvironmentHumidity(PercentFraction.valueOf(humidity), iSeries);
                }
                if (temperature != null) {
                    store.setImagingEnvironmentTemperature(new Temperature(Double.valueOf(temperature), UNITS.CELSIUS), iSeries);
                }
                if (objectiveSettingsID != null) {
                    store.setObjectiveSettingsID(objectiveSettingsID, iSeries);
                    if (correctionCollar != null) {
                        store.setObjectiveSettingsCorrectionCollar(Double.parseDouble(correctionCollar), iSeries);
                    }
                    if (medium != null) {
                        store.setObjectiveSettingsMedium(MetadataTools.getMedium(medium), iSeries);
                    }
                    if (refractiveIndex != null) {
                        store.setObjectiveSettingsRefractiveIndex(Double.parseDouble(refractiveIndex), iSeries);
                    }
                }
            }
        }

        /**
         * Names the images: with flattened resolutions, the document name (or file name) and the image index;
         * otherwise the name of the plate region or "Scene #n". Label and preview images have fixed names.
         */
        private void setImageNames() {
            int nSeries = reader.getSeriesCount();
            String name = new Location(reader.getCurrentFile()).getName();
            if (imageName != null && !imageName.trim().isEmpty()) name = imageName;
            String indexFormat = "%0" + String.valueOf(nSeries).length() + "d";

            for (int iSeries = 0; iSeries < nSeries; iSeries++) {
                String imageIndex = String.format(indexFormat, iSeries + 1);
                int extraIndex = iSeries - imageSeriesCount();
                String seriesName;
                if (extraIndex == 0) {
                    seriesName = "label image";
                } else if (extraIndex == 1) {
                    seriesName = "macro image";
                } else if (extraIndex > 1) {
                    seriesName = "thumbnail image";
                } else if (reader.hasFlattenedResolutions()) {
                    seriesName = name + " #" + imageIndex;
                } else if (iSeries < imageNames.size()) {
                    seriesName = imageNames.get(iSeries);
                    if (iSeries < fieldNames.size()) seriesName += " " + fieldNames.get(iSeries);
                } else {
                    seriesName = "Scene #" + imageIndex;
                }
                store.setImageName(seriesName, iSeries);
            }
        }

        private LibCZI.SubBlockMeta getSubBlockMeta(int c, int z, int t, int coreIdx,
                                                    List< // CoreIndex
                                                            HashMap<CZTKey, // CZT
                                                                    List<SubBlock>>>
                                                            mapCoreCZTToBlocks,
                                                    DocumentBuilder parser) throws IOException {
            CZTKey czt = new CZTKey(c,z,t);
            List<SubBlock> blocks = mapCoreCZTToBlocks.get(coreIdx).get(czt);
            if ((blocks==null) || (blocks.isEmpty())) return null;
            LibCZI.SubBlockHeader block = LibCZI.readSubBlockHeader(reader.getStream(blocks.get(0).filePart()), blocks.get(0).filePosition());
            return LibCZI.readSubBlockMeta(reader.getStream(blocks.get(0).filePart()), block, parser);
        }

        private class Corner {
            Length x, y, z;

            Corner fromSubBlockMeta(Collection<SubBlock> blocks, Unit<Length> unitLength, DocumentBuilder parser) {

                for (SubBlock iBlock : blocks) {
                    try {
                        LibCZI.SubBlockHeader block = LibCZI.readSubBlockHeader(reader.getStream(iBlock.filePart()), iBlock.filePosition());
                        LibCZI.SubBlockMeta sbm = LibCZI.readSubBlockMeta(reader.getStream(iBlock.filePart()), block, parser);

                        if (sbm.stageX != null) {
                            //  if true, the unit is micrometer
                            unitLength = UNITS.MICROMETER;
                            if ((x == null) || (x.value(unitLength).doubleValue() > sbm.stageX.value(unitLength).doubleValue())) {
                                x = new Length(sbm.stageX.value(unitLength).doubleValue(), unitLength);
                            }
                        }

                        if (sbm.stageY != null) {
                            //  if true, the unit is micrometer
                            unitLength = UNITS.MICROMETER;
                            if ((y == null) || (y.value(unitLength).doubleValue() > sbm.stageY.value(unitLength).doubleValue())) {
                                y = new Length(sbm.stageY.value(unitLength).doubleValue(), unitLength);
                            }
                        }
                        if ((z == null) || (z.value(unitLength).doubleValue() > sbm.stageZ.value(unitLength).doubleValue())) {
                            z = sbm.stageZ;
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                        return this;
                    }
                }
                return this;
            }

            Corner fromBlocks(Collection<SubBlock> blocks, int iCoreIndex, Unit<Length> unitLength) {
                for (SubBlock iBlock : blocks) {
                    Length posX = new Length((double) iBlock.startX()/(double) reader.coreIndexToDownscaleFactor.get(iCoreIndex)
                            *coreToPixSizeX.get(iCoreIndex).value(unitLength).doubleValue(), unitLength);
                    if ((x == null)||(x.value().doubleValue()>posX.value(unitLength).doubleValue())) {
                        x = posX;
                    }

                    // UnitLength in Y may be Reference Frames for Line scans
                    Length posY = new Length((double) iBlock.startY()/(double) reader.coreIndexToDownscaleFactor.get(iCoreIndex)
                            *coreToPixSizeY.get(iCoreIndex).value(coreToPixSizeY.get(iCoreIndex).unit()).doubleValue(), coreToPixSizeY.get(iCoreIndex).unit());
                    if ((y == null)||(y.value().doubleValue()>posY.value(unitLength).doubleValue())) {
                        y = posY;
                    }
                    if (!coreToPixSizeZ.isEmpty()) {
                        if (coreToPixSizeZ.get(iCoreIndex).unit().equals(unitLength)) { // Sometimes, x and y are in um while z is undef
                            Length posZ = new Length((double) iBlock.startZ()
                                    * coreToPixSizeZ.get(iCoreIndex).value(unitLength).doubleValue(), unitLength);
                            if ((z == null) || (z.value().doubleValue() > posZ.value(unitLength).doubleValue())) {
                                z = posZ;
                            }
                        }
                    }
                }
                return this;
            }

        }

        private void setSpaceAndTimeInformation( // of series and of planes
                                                 List< // CoreIndex
                                                         HashMap<CZTKey, // CZT
                                                                 List<SubBlock>>>
                                                         mapCoreCZTToBlocks,
                                                 DocumentBuilder parser, CziPart cziSegments) throws IOException {

            // Time : timestamp storing when each series was acquired
            Timestamp[] coreIndexTimeStamp = new Timestamp[reader.core.size()];

            // SPACE : according to czi specs, all subblocks are located within a common 2D virtual plane
            // However, there's no easy way to know the physical coordinates of the origin of this virtual plane.
            // See thread https://forum.image.sc/t/czi-plane-position-what-to-pick/85484
            // This reading:
            // - uses the subblock coordinates to position each sub-block relative ot one another
            // - attempts to find the physical coordinate of the virtual plane by several ways:
            //      - Strategy 1: computing the physical coordinate from a single sub-block which contain the stage position in the subblock metadata
            //      - OR Strategy 2: getting the physical coordinate from the main document metadata (first xml segment)
            // - this offset is stored in the two variables below. If both methods fails, the corner pos is NaN
            // and is subsequently ignored
            double cornerXAllScenesMicrons = Double.NaN;
            double cornerYAllScenesMicrons = Double.NaN;

            // Attempt strategy 1:
            // - Let's pick the first subblock of the first core index, of the lowest czt key
            // - We do not take CZTKey(0,0,0) because some files do not have this block (Zenodo repo 10577621 file Intestine_3color_RAC.czi)

            int coreUsedForXYOffset = 0;

            final Comparator<CZTKey> keyComparator = Comparator.comparingInt((CZTKey p) -> p.t())
                    .thenComparingInt(p -> p.c())
                    .thenComparingInt(p -> p.z());

            HashMap<CZTKey, List<SubBlock>> blocksForXYOffset = mapCoreCZTToBlocks.get(coreUsedForXYOffset);
            CZTKey cztKeyForXYOffset = blocksForXYOffset.keySet().stream().min(keyComparator).get();

            SubBlock firstSubBlock = blocksForXYOffset
                    .get(cztKeyForXYOffset).get(0);

            LibCZI.SubBlockHeader block = LibCZI.readSubBlockHeader(reader.getStream(firstSubBlock.filePart()), firstSubBlock.filePosition());
            LibCZI.SubBlockMeta sbm = LibCZI.readSubBlockMeta(reader.getStream(firstSubBlock.filePart()), block, parser);
            // Here we assume the first core is not a special weird image like label or overview
            // - Is there any valid metadata tags for the stage position ?
            if (((sbm.stageX!=null)&&(sbm.stageX.unit().equals(UNITS.MICROMETER)))&&
                    ((sbm.stageY!=null)&&(sbm.stageY.unit().equals(UNITS.MICROMETER)))&&
                    (coreToPixSizeX.get(coreUsedForXYOffset).unit().equals(UNITS.MICROMETER))&&
                    (coreToPixSizeY.get(coreUsedForXYOffset).unit().equals(UNITS.MICROMETER))) {
                // Yes! Let's apply Strategy 1
                // What is the block coordinates in pixel?
                int coordX = firstSubBlock.startX();
                int coordY = firstSubBlock.startY();
                // Let's compute this block coordinates in micrometer
                double pixSizeXMicrometer = coreToPixSizeX.get(coreUsedForXYOffset).value(UNITS.MICROMETER).doubleValue();
                double pixSizeYMicrometer = coreToPixSizeY.get(coreUsedForXYOffset).value(UNITS.MICROMETER).doubleValue();
                double coordXBlockMicrometer = coordX*pixSizeXMicrometer;
                double coordYBlockMicrometer = coordY*pixSizeYMicrometer;
                // Ok, now we have the correspondence between block dimension entry coordinates in micrometer:
                // (coordXMiddleBlockMicrometer, coordYMiddleBlockMicrometer)
                // and the subblock coordinates from the stage metadata:
                double metaStageCoordX = sbm.stageX.value(UNITS.MICROMETER).doubleValue();
                double metaStageCoordY = sbm.stageY.value(UNITS.MICROMETER).doubleValue();
                // We can thus deduce the physical coordinates at the origin of the 2D virtual plane
                cornerXAllScenesMicrons = metaStageCoordX-coordXBlockMicrometer;
                cornerYAllScenesMicrons = metaStageCoordY-coordYBlockMicrometer;
                LOGGER.debug("Global image origin X acquired from sub-block meta (micrometer) {}", cornerXAllScenesMicrons);
                LOGGER.debug("Global image origin Y acquired from sub-block meta (micrometer) {}", cornerYAllScenesMicrons);
            } else {
                // Let's attempt Strategy 2
                if ((!scenes.isEmpty())&&(!coreToPixSizeX.get(0).unit().equals(UNITS.REFERENCEFRAME))) {
                    // Get the coordinate of the most top left corner of all scenes
                    Length minX = null, minY = null;
                    for (Scene scene : scenes) {
                        Length scenePosX = scene.minX();
                        Length scenePosY = scene.minY();
                        if ((scenePosX!=null)&&(scenePosX.unit().equals(UNITS.MICROMETER))) {
                            if ((minX==null)||(minX.value(UNITS.MICROMETER).doubleValue()>scenePosX.value(UNITS.MICROMETER).doubleValue())) {
                                minX = scenePosX;
                            }
                        }
                        if ((scenePosY!=null)&&(scenePosY.unit().equals(UNITS.MICROMETER))) {
                            if ((minY==null)||(minY.value(UNITS.MICROMETER).doubleValue()>scenePosY.value(UNITS.MICROMETER).doubleValue())) {
                                minY = scenePosY;
                            }
                        }
                    }
                    if ((minX!=null)&&(minY!=null)) {
                        // Applies strategy 2
                        cornerXAllScenesMicrons = minX.value(UNITS.MICROMETER).doubleValue();
                        cornerYAllScenesMicrons = minY.value(UNITS.MICROMETER).doubleValue();
                        LOGGER.debug("Global image origin X acquired from global meta (micrometer) {}", cornerXAllScenesMicrons);
                        LOGGER.debug("Global image origin Y acquired from global meta (micrometer) {}", cornerYAllScenesMicrons);
                    }
                }
            }

            Map<Integer, double[]> timeStampsResolutionLevel0 = new HashMap<>();
            Length planePosXResolutionLevel0 = null;
            Length planePosYResolutionLevel0 = null;
            Length planePosZResolutionLevel0 = null;

            //  Set the space and time information for all core indices
            for (int iCoreIndex = 0; iCoreIndex<reader.core.size(); iCoreIndex++) {

                // Skips metadata for thumbnails and labels - it's been fetched, if it exists, in another reader
                int extraIndex = iCoreIndex - (reader.core.size() - reader.extraImages.size());
                if (extraIndex >= 0) {
                    continue;
                }

                // Set properly series and corresponding core index
                // (the setCoreIndex methods behaves weirdly in the super class, that's why it is set as shown below)
                reader.coreIndex = iCoreIndex;
                reader.series = reader.coreIndexToSeries.get(reader.coreIndex);

                // A flag that's useful to know if the current core corresponds to a lower resolution level
                // useful because the metadata for lower resolution levels will be copied from the highest one
                boolean resolutionLevel0 = reader.coreIndexToDownscaleFactor.get(reader.coreIndex)==1;

                // This unit will be either ReferenceFrame for some czi images (for instance artificial dataset
                // not generated from a microscope) or, micrometers in the other cases
                Unit<Length> unitLength = coreToPixSizeX.get(iCoreIndex).unit();

                SeriesKey signature = reader.coreIndexToSignature.get(iCoreIndex);

                // Set stage name
                String sceneName;
                Length scenePosZ = null;
                if (signature.getDimensions().containsKey("S")) {
                    int sceneIndex = signature.getDimensions().get("S");
                    if (scenes.size()>sceneIndex) {
                        sceneName = scenes.get(sceneIndex).name();
                        if ((sceneName == null)||(sceneName.trim().isEmpty())) sceneName = "Scene position #"+sceneIndex;
                        scenePosZ = scenes.get(sceneIndex).minZ();
                    } else {
                        sceneName = "Scene position #"+sceneIndex;
                    }
                } else {
                    // default name
                    sceneName = "Scene position #"+0;
                    if (scenes.size()==1) {
                        scenePosZ = scenes.get(0).minZ();
                    }
                }
                reader.store.setStageLabelName(sceneName, reader.series);

                // TIME: Let's set the acquisition date of this series : it's the same
                // for all series, but there will be an offset on the first plane

                Timestamp seriesT0 = null;
                if (acquiredDate!=null) {
                    seriesT0 = new Timestamp(acquiredDate);
                    reader.store.setImageAcquisitionDate(seriesT0, reader.series);
                }

                int nChannels = reader.getSizeC();
                List<SubBlock> blocks;

                Length planePosX, planePosY, planePosZ = null; // plane position of the current coreindex - do not vary over z and t, but that could happen

                CZTKey cztKeySeriesForXYOffset = mapCoreCZTToBlocks.get(iCoreIndex).keySet().stream().min(keyComparator).get();
                blocks = mapCoreCZTToBlocks.get(iCoreIndex).get(cztKeySeriesForXYOffset);

                if (!resolutionLevel0) {
                    // Use the same position as the higher resolution level
                    // Keeping the last highest resolution works because bio-formats forces the resolution
                    // level series to be sorted according to the core series index:
                    // res 0 series i / res 1 series i / res 2 series i / res 0 series i+1 / res 1 series i+1 etc.
                    planePosX = planePosXResolutionLevel0;
                    planePosY = planePosYResolutionLevel0;
                    planePosZ = planePosZResolutionLevel0;
                } else {
                    // The most complicated logic
                    // ------ Here's the available data:

                    // XYZ - Plane position according to the block position (should not be null - compulsory in czi file)
                    Corner blocksCorner = new Corner().fromBlocks(blocks, iCoreIndex, unitLength);
                    // XYZ - Plane position according to the subblock xml metadata (could be null)
                    Corner subBlockMetaCorner = new Corner().fromSubBlockMeta(blocks, unitLength, parser);
                    // XY - (offsetXInMicrons, offsetYInMicrons) : the top left corner, according to the xml czi header (could be NaN)
                    // Z - scenePosZ : the z location of the current scene, according to the xml czi header (could be Null)

                    // XY : keep blocks only
                    planePosX = blocksCorner.x;
                    planePosY = blocksCorner.y;

                    if (planePosX.unit().equals(UNITS.MICROMETER) && (planePosY.unit().equals(UNITS.MICROMETER))) {
                        // Let's add a global stage offset, if possible
                        if ((!Double.isNaN(cornerXAllScenesMicrons))&&(!Double.isNaN(cornerYAllScenesMicrons))) {
                            planePosX = new Length(planePosX.value(UNITS.MICROMETER).doubleValue()+cornerXAllScenesMicrons, UNITS.MICROMETER);
                            planePosY = new Length(planePosY.value(UNITS.MICROMETER).doubleValue()+cornerYAllScenesMicrons, UNITS.MICROMETER);
                        }
                    }

                    if ((blocksCorner.z!=null)&&(subBlockMetaCorner.z!=null)&&(blocksCorner.z.unit().equals(subBlockMetaCorner.z.unit()))) {
                        Unit<Length> u = blocksCorner.z.unit();
                        planePosZ = new Length(blocksCorner.z.value(u).doubleValue()+subBlockMetaCorner.z.value(u).doubleValue(), u);
                    } else if ((blocksCorner.z!=null)&&(scenePosZ!=null)&&(scenePosZ.unit().equals(blocksCorner.z.unit()))) {
                        Unit<Length> u = blocksCorner.z.unit();
                        planePosZ = new Length(blocksCorner.z.value(u).doubleValue()+scenePosZ.value(u).doubleValue(), u);
                    } else if (blocksCorner.z!=null) {
                        planePosZ = blocksCorner.z;
                    } else if (subBlockMetaCorner.z!=null) {
                        planePosZ = subBlockMetaCorner.z;
                    } else if (scenePosZ!=null) {
                        planePosZ = scenePosZ;
                    }

                }

                if (resolutionLevel0) {
                    planePosXResolutionLevel0 = planePosX;
                    planePosYResolutionLevel0 = planePosY;
                    planePosZResolutionLevel0 = planePosZ;
                }

                loopChannel:
                for (int iChannel = 0; iChannel<nChannels; iChannel++) {

                    LibCZI.SubBlockMeta sbmziti = getSubBlockMeta(
                            iChannel,
                            0,
                            0,
                            iCoreIndex, mapCoreCZTToBlocks, parser);
                    LibCZI.SubBlockMeta sbmzfti = getSubBlockMeta(
                            iChannel,
                            reader.getSizeZ()-1,
                            0,
                            iCoreIndex, mapCoreCZTToBlocks, parser);
                    LibCZI.SubBlockMeta sbmzitf = getSubBlockMeta(
                            iChannel,
                            0,
                            reader.getSizeT()-1,
                            iCoreIndex, mapCoreCZTToBlocks, parser);

                    if ((sbmziti==null)||(sbmzfti==null)||(sbmzitf==null)) break loopChannel;

                    if (iChannel==0) {
                        if (sbmziti.timestamp!=0) { // The image was not taken on Jan 1st 1970...
                            long timestamp = (long) (sbmziti.timestamp * 1000);
                            String date =
                                    DateTools.convertDate(timestamp, DateTools.UNIX);
                            coreIndexTimeStamp[iCoreIndex] = new Timestamp(date);
                        }
                    }

                    double incrementTimeOverZ = 0;
                    if (reader.getSizeZ()>1) {
                        incrementTimeOverZ = (sbmzfti.timestamp - sbmziti.timestamp) / (double) ((reader.getSizeZ()-1));
                    }
                    double incrementTimeOverT = 0;
                    if (reader.getSizeT()>1) {
                        incrementTimeOverT = (sbmzitf.timestamp - sbmziti.timestamp) / (double) ((reader.getSizeT()-1));
                    }
                    Time exposure = null;
                    if (!Double.isNaN(sbmziti.exposureTime)) {
                        exposure = new Time(sbmziti.exposureTime*1000, UNITS.SECOND);
                    } else {
                        if (channels.size()>iChannel) { // Could be an issue with illumination TODO check
                            Double exposureFromChannel = channels.get(iChannel).exposure;
                            if (exposureFromChannel != null) {
                                // Track channel exposure is in ms (e.g. 10, with 10000000 ns in Information/Image)
                                exposure = new Time(exposureFromChannel, UNITS.MILLISECOND);
                            }
                        }
                    }

                    double offsetT0;
                    double realT0 = 0;
                    if (!Double.isNaN(sbmziti.timestamp)) {
                        if (seriesT0 == null) {
                            offsetT0 = sbmziti.timestamp;
                        } else {
                            realT0 = seriesT0.asInstant().getMillis() / 1000.0;
                            offsetT0 = sbmziti.timestamp - realT0;
                        }
                    } else {
                        if (cziSegments.timeStamps.length>0) {
                            offsetT0 = cziSegments.timeStamps[0]; // In seconds
                            realT0 = offsetT0;
                        } else {
                            offsetT0 = 0;
                        }
                    }
                    double offsetZ0;
                    if (planePosZ==null) {
                        offsetZ0 = Double.NaN;
                    } else {
                        if (planePosZ.value(unitLength) == null) {
                            offsetZ0 = Double.NaN;
                        } else {
                            offsetZ0 = planePosZ.value(unitLength).doubleValue();
                        }
                    }
                    double stepZ = (zStep==null)?0:zStep.value().doubleValue();

                    if (resolutionLevel0) timeStampsResolutionLevel0.put(iChannel, new double[reader.getSizeT()*reader.getSizeZ()]); // Store the timestamps to be copied over resolution levels
                    double[] currentTimeStamps = timeStampsResolutionLevel0.get(iChannel);
                    int planeCounter = 0;
                    if ((reader.flattenedResolutions)||(resolutionLevel0)) { // Avoid setting the metadata not for lower resolution levels, because this override proper metadata if flattenresolution = false
                        for (int iT = 0; iT < reader.getSizeT(); iT++) {
                            // Time stamp of the first plane of the time point; other planes are interpolated over Z
                            double timeStartCurrentFrame = 0;
                            LibCZI.SubBlockMeta sbmzt = getSubBlockMeta(iChannel, 0, iT, iCoreIndex, mapCoreCZTToBlocks, parser);
                            if (!Double.isNaN(sbmzt.timestamp)) {
                                timeStartCurrentFrame = sbmzt.timestamp - realT0;
                            } else if (cziSegments.timeStamps.length > iT) {
                                timeStartCurrentFrame = cziSegments.timeStamps[iT];
                            }

                            for (int iZ = 0; iZ < reader.getSizeZ(); iZ++) {
                                int planeIndex = reader.getIndex(iZ, iChannel, iT);

                                reader.store.setPlanePositionX(planePosX, reader.series, planeIndex);
                                reader.store.setPlanePositionY(planePosY, reader.series, planeIndex);

                                if ((exposure != null)&&(!Double.isNaN(exposure.value().doubleValue()))) {
                                    reader.store.setPlaneExposureTime(exposure, reader.series, planeIndex); // 0 exposure do not make sense
                                }

                                Time dT = null;
                                if ((incrementTimeOverZ >= 0) || (incrementTimeOverT >= 0)) {
                                    dT = new Time(timeStartCurrentFrame + incrementTimeOverZ * iZ, UNITS.SECOND);
                                }
                                Length pZ = new Length(offsetZ0 + iZ * stepZ, unitLength);

                                if (resolutionLevel0) {
                                    if ((dT != null) && (!Double.isNaN(dT.value().doubleValue()))) { // To fit the original reader. NaN -> Null
                                        reader.store.setPlaneDeltaT(dT, reader.series, planeIndex);
                                        currentTimeStamps[planeCounter] = dT.value().doubleValue();
                                    }
                                } else {
                                    if ((!Double.isNaN(currentTimeStamps[planeCounter]))) { // To fit the original reader. NaN -> Null
                                        reader.store.setPlaneDeltaT(new Time(currentTimeStamps[planeCounter], UNITS.SECOND), reader.series, planeIndex);
                                    }
                                }

                                if (!Double.isNaN(offsetZ0) && !pZ.unit().equals(UNITS.REFERENCEFRAME)) {
                                    reader.store.setPlanePositionZ(pZ, reader.series, planeIndex);
                                }

                                if (planeIndex==0) {
                                    reader.store.setStageLabelX(planePosX, reader.series);
                                    reader.store.setStageLabelY(planePosY, reader.series);
                                    if (!Double.isNaN(pZ.value().doubleValue()) && !pZ.unit().equals(UNITS.REFERENCEFRAME)) {
                                        reader.store.setStageLabelZ(pZ, reader.series);
                                    }
                                }
                                planeCounter++;
                            }
                        }
                    }
                }
            }

            for (int iCoreIndex = 0; iCoreIndex<reader.core.size(); iCoreIndex++) {
                int iSeries = reader.coreIndexToSeries.get(iCoreIndex);
                reader.store.setImageInstrumentRef(MetadataTools.createLSID("Instrument", 0), iSeries);
                if (timeIncrement != null) {
                    reader.store.setPixelsTimeIncrement(timeIncrement, iSeries);
                }
            }
        }

        private void translateScaling(Element root) {
            // Default values in case no metadata is found
            for (int iCoreIndex = 0; iCoreIndex < reader.core.size(); iCoreIndex++) {
                coreToPixSizeX.put(iCoreIndex, new Length(1, UNITS.REFERENCEFRAME));
                coreToPixSizeY.put(iCoreIndex, new Length(1, UNITS.REFERENCEFRAME));
                coreToPixSizeZ.put(iCoreIndex, new Length(1, UNITS.REFERENCEFRAME));
            }

            Element scaling = first(root, "Scaling");
            if (scaling == null) {
                LOGGER.debug("No Scaling element found in Image Document.");
                return;
            }

            for (Element distance : all(first(scaling, "Items"), "Distance")) {
                String id = distance.getAttribute("Id");
                String originalValue = text(distance, "Value");
                if (originalValue == null) continue;
                double value = Double.parseDouble(originalValue) * 1_000_000; // metres to micrometres
                if (!(value > 0)) {
                    LOGGER.debug("Expected positive value for PhysicalSize; got {}", value);
                    continue;
                }
                for (int iCoreIndex = 0; iCoreIndex < reader.core.size() - reader.extraImages.size(); iCoreIndex++) {
                    int series = reader.coreIndexToSeries(iCoreIndex);
                    int downscale = reader.coreIndexToDownscaleFactor.get(iCoreIndex);
                    // Without flattened resolutions, a series has the pixel size of its full resolution level
                    boolean writeToStore = (downscale == 1) || reader.flattenedResolutions;
                    switch (id) {
                        case "X" -> {
                            coreToPixSizeX.put(iCoreIndex, FormatTools.createLength(value * downscale, UNITS.MICROMETER));
                            if (writeToStore) store.setPixelsPhysicalSizeX(coreToPixSizeX.get(iCoreIndex), series);
                        }
                        case "Y" -> {
                            coreToPixSizeY.put(iCoreIndex, FormatTools.createLength(value * downscale, UNITS.MICROMETER));
                            if (writeToStore) store.setPixelsPhysicalSizeY(coreToPixSizeY.get(iCoreIndex), series);
                        }
                        case "Z" -> {
                            zStep = FormatTools.createLength(new PositiveFloat(value), UNITS.MICROMETER);
                            coreToPixSizeZ.put(iCoreIndex, zStep);
                            if (writeToStore) store.setPixelsPhysicalSizeZ(zStep, series);
                        }
                        default -> { }
                    }
                }
            }
        }

        private void translateDisplaySettings(Element root) throws FormatException {
            for (Element displaySetting : all(root, "DisplaySetting")) {
                List<Element> channelNodes = grandchildren(displaySetting, "Channel");
                for (int i = 0; i < channelNodes.size(); i++) {
                    Element channelNode = channelNodes.get(i);
                    Channel channel = channel(i);
                    String color = text(channelNode, "Color");
                    channel.color = color != null ? color : text(channelNode, "OriginalColor");
                    String fluor = text(channelNode, "DyeName");
                    if (fluor != null) channel.fluor = fluor;
                    channel.name = channelNode.getAttribute("Name");
                    String emission = text(channelNode, "DyeMaxEmission");
                    if (emission != null) channel.emission = emission;
                    String excitation = text(channelNode, "DyeMaxExcitation");
                    if (excitation != null) channel.excitation = excitation;
                    String illumination = text(channelNode, "IlluminationType");
                    if (illumination != null && (channel.illumination == null || channel.illumination == IlluminationType.OTHER)) {
                        channel.illumination = MetadataTools.getIlluminationType(illumination);
                    }
                }
            }
        }

        // -- ROIs: each layer with shapes becomes a ROI, referenced by all images

        private void translateLayers(Element root) {
            int roi = 0;
            for (Element layer : all(first(root, "Layers"), "Layer")) {
                Element elements = first(layer, "Elements");
                if (elements == null) continue;

                int shape = 0;
                shape = populateLines(all(elements, "Line"), roi, shape);
                shape = populateLines(all(elements, "OpenArrow"), roi, shape);
                shape = populateCrosses(all(elements, "Cross"), roi, shape);
                shape = populateRectangles(all(elements, "Rectangle"), roi, shape);
                shape = populateEllipses(all(elements, "Ellipse"), roi, shape);
                for (String circle : List.of("Circle", "InOutCircle", "OutInCircle", "PointsCircle")) {
                    shape = populateCircles(all(elements, circle), roi, shape);
                }
                shape = populatePolylines(all(elements, "Polygon"), roi, shape, true);
                shape = populatePolylines(all(elements, "Polyline"), roi, shape, false);
                shape = populatePolylines(all(elements, "OpenPolyline"), roi, shape, false);
                shape = populatePolylines(all(elements, "ClosedPolyline"), roi, shape, true);
                shape = populatePolylines(all(elements, "Bezier"), roi, shape, true);
                for (String rectangle : List.of("RectRoi", "TextBox", "Text")) {
                    shape = populateRectangles(all(elements, rectangle), roi, shape);
                }
                shape = populatePoints(all(elements, "Events"), roi, shape);

                if (shape > 0) {
                    String roiID = MetadataTools.createLSID("ROI", roi);
                    store.setROIID(roiID, roi);
                    store.setROIName(layer.getAttribute("Name"), roi);
                    store.setROIDescription(text(layer, "Usage"), roi);
                    for (int series = 0; series < reader.getSeriesCount(); series++) {
                        store.setImageROIRef(roiID, series, roi);
                    }
                    roi++;
                }
            }
        }

        private static String shapeID(int roi, int shape) {
            return MetadataTools.createLSID("Shape", roi, shape);
        }

        private static String shapeText(Element shape) {
            return text(first(shape, "TextElements"), "Text");
        }

        private int populateLines(List<Element> lines, int roi, int shape) {
            for (Element line : lines) {
                Element geometry = first(line, "Geometry");
                store.setLineID(shapeID(roi, shape), roi, shape);
                String x1 = text(geometry, "X1"), x2 = text(geometry, "X2");
                String y1 = text(geometry, "Y1"), y2 = text(geometry, "Y2");
                if (x1 != null) store.setLineX1(Double.valueOf(x1), roi, shape);
                if (x2 != null) store.setLineX2(Double.valueOf(x2), roi, shape);
                if (y1 != null) store.setLineY1(Double.valueOf(y1), roi, shape);
                if (y2 != null) store.setLineY2(Double.valueOf(y2), roi, shape);
                store.setLineText(shapeText(line), roi, shape);
                shape++;
            }
            return shape;
        }

        /** A cross is written as two lines: horizontal, then vertical */
        private int populateCrosses(List<Element> crosses, int roi, int shape) {
            for (Element cross : crosses) {
                Element geometry = first(cross, "Geometry");
                store.setLineID(shapeID(roi, shape), roi, shape);
                store.setLineID(shapeID(roi, shape + 1), roi, shape + 1);
                String length = text(geometry, "Length");
                String centerX = text(geometry, "CenterX");
                String centerY = text(geometry, "CenterY");
                if (length != null) {
                    double halfLength = Double.parseDouble(length) / 2.0;
                    if (centerX != null) {
                        double x = Double.parseDouble(centerX);
                        store.setLineX1(x - halfLength, roi, shape);
                        store.setLineX2(x + halfLength, roi, shape);
                        store.setLineX1(x, roi, shape + 1);
                        store.setLineX2(x, roi, shape + 1);
                    }
                    if (centerY != null) {
                        double y = Double.parseDouble(centerY);
                        store.setLineY1(y, roi, shape);
                        store.setLineY2(y, roi, shape);
                        store.setLineY1(y - halfLength, roi, shape + 1);
                        store.setLineY2(y + halfLength, roi, shape + 1);
                    }
                }
                store.setLineText(shapeText(cross), roi, shape);
                store.setLineText(shapeText(cross), roi, shape + 1);
                shape += 2;
            }
            return shape;
        }

        /** Only rectangles with a complete geometry are written */
        private int populateRectangles(List<Element> rectangles, int roi, int shape) {
            for (Element rectangle : rectangles) {
                Element geometry = first(rectangle, "Geometry");
                String left = text(geometry, "Left"), top = text(geometry, "Top");
                String width = text(geometry, "Width"), height = text(geometry, "Height");
                if (left == null || top == null || width == null || height == null) continue;
                store.setRectangleID(shapeID(roi, shape), roi, shape);
                store.setRectangleX(Double.valueOf(left), roi, shape);
                store.setRectangleY(Double.valueOf(top), roi, shape);
                store.setRectangleWidth(Double.valueOf(width), roi, shape);
                store.setRectangleHeight(Double.valueOf(height), roi, shape);
                String label = shapeText(rectangle);
                if (label != null) store.setRectangleText(label, roi, shape);
                shape++;
            }
            return shape;
        }

        private int populateEllipses(List<Element> ellipses, int roi, int shape) {
            for (Element ellipse : ellipses) {
                Element geometry = first(ellipse, "Geometry");
                store.setEllipseID(shapeID(roi, shape), roi, shape);
                String radiusX = text(geometry, "RadiusX"), radiusY = text(geometry, "RadiusY");
                String centerX = text(geometry, "CenterX"), centerY = text(geometry, "CenterY");
                if (radiusX != null) store.setEllipseRadiusX(Double.valueOf(radiusX), roi, shape);
                if (radiusY != null) store.setEllipseRadiusY(Double.valueOf(radiusY), roi, shape);
                if (centerX != null) store.setEllipseX(Double.valueOf(centerX), roi, shape);
                if (centerY != null) store.setEllipseY(Double.valueOf(centerY), roi, shape);
                store.setEllipseText(shapeText(ellipse), roi, shape);
                shape++;
            }
            return shape;
        }

        private int populateCircles(List<Element> circles, int roi, int shape) {
            for (Element circle : circles) {
                Element geometry = first(circle, "Geometry");
                store.setEllipseID(shapeID(roi, shape), roi, shape);
                String radius = text(geometry, "Radius");
                String centerX = text(geometry, "CenterX"), centerY = text(geometry, "CenterY");
                if (radius != null) {
                    store.setEllipseRadiusX(Double.valueOf(radius), roi, shape);
                    store.setEllipseRadiusY(Double.valueOf(radius), roi, shape);
                }
                if (centerX != null) store.setEllipseX(Double.valueOf(centerX), roi, shape);
                if (centerY != null) store.setEllipseY(Double.valueOf(centerY), roi, shape);
                store.setEllipseText(shapeText(circle), roi, shape);
                shape++;
            }
            return shape;
        }

        private int populatePolylines(List<Element> polylines, int roi, int shape, boolean closed) {
            for (Element polyline : polylines) {
                String points = text(first(polyline, "Geometry"), "Points");
                if (closed) {
                    store.setPolygonID(shapeID(roi, shape), roi, shape);
                    store.setPolygonPoints(points, roi, shape);
                    store.setPolygonText(shapeText(polyline), roi, shape);
                } else {
                    store.setPolylineID(shapeID(roi, shape), roi, shape);
                    store.setPolylinePoints(points, roi, shape);
                    store.setPolylineText(shapeText(polyline), roi, shape);
                }
                shape++;
            }
            return shape;
        }

        /** Each "x,y" pair of the points of an event becomes a point */
        private int populatePoints(List<Element> events, int roi, int shape) {
            for (Element event : events) {
                String points = text(first(event, "Geometry"), "Points");
                if (points == null) continue;
                for (String point : points.split(" ")) {
                    String[] xy = point.split(",");
                    if (xy.length != 2) continue;
                    store.setPointID(shapeID(roi, shape), roi, shape);
                    store.setPointX(DataTools.parseDouble(xy[0]), roi, shape);
                    store.setPointY(DataTools.parseDouble(xy[1]), roi, shape);
                    shape++;
                }
            }
            return shape;
        }

        private void translateHardwareSettings(Element root) throws FormatException {
            Element hardware = first(root, "HardwareSetting");
            if (hardware == null) return;

            store.setInstrumentID(MetadataTools.createLSID("Instrument", 0), 0);

            Element microscope = first(hardware, "Microscope");
            if (microscope != null) store.setMicroscopeModel(microscope.getAttribute("Name"), 0);

            Element objectiveChanger = first(hardware, "ObjectiveChanger");
            if (objectiveChanger == null) return;

            String position = text(objectiveChanger, "Position");
            int positionIndex = -1;
            if (position != null) {
                try {
                    positionIndex = Integer.parseInt(position) - 1;
                } catch (NumberFormatException e) {
                    LOGGER.debug("Could not parse ObjectiveSettings", e);
                }
            }

            List<Element> objectives = all(objectiveChanger, "Objective");
            for (int i = 0; i < objectives.size(); i++) {
                Element objective = objectives.get(i);
                String objectiveID = MetadataTools.createLSID("Objective", 0, i);
                if (i == positionIndex || (objectives.size() == 1 && objectiveSettingsID != null)) {
                    objectiveSettingsID = objectiveID;
                }
                store.setObjectiveID(objectiveID, 0, i);
                store.setObjectiveModel(objective.getAttribute("Model"), 0, i);
                store.setObjectiveSerialNumber(objective.getAttribute("UniqueName"), 0, i);
                store.setObjectiveImmersion(MetadataTools.getImmersion(text(objective, "Immersions")), 0, i);
                store.setObjectiveCorrection(MetadataTools.getCorrection("Other"), 0, i);

                Double magnification = parseDouble(text(objective, "Magnification"), "magnification");
                if (magnification != null) store.setObjectiveNominalMagnification(magnification, 0, i);
                Double na = parseDouble(text(objective, "NumericalAperture"), "numerical aperture");
                if (na != null) store.setObjectiveLensNA(na, 0, i);
                Double wd = parseDouble(text(objective, "WorkingDistance"), "working distance");
                if (wd != null) store.setObjectiveWorkingDistance(new Length(wd, UNITS.MICROMETER), 0, i);
            }
        }

        /**
         * Reads the plate layout and the names of its regions. Position groups (tiles) are not read: their
         * positions are not used.
         */
        private void readPositions(Element acquisition) {
            if (first(first(acquisition, "TilesSetup"), "PositionGroups") != null) return;
            Element sampleHolder = first(first(acquisition, "RegionsSetup"), "SampleHolder");
            if (sampleHolder == null) return;

            Element template = first(sampleHolder, "Template");
            if (template != null) {
                Element templateRows = first(template, "ShapeRows");
                Element templateColumns = first(template, "ShapeColumns");
                try {
                    if (templateRows != null) plateRows = Integer.parseInt(templateRows.getTextContent());
                    if (templateColumns != null) plateColumns = Integer.parseInt(templateColumns.getTextContent());
                } catch (NumberFormatException e) {
                    LOGGER.debug("Could not parse sample holder dimensions", e);
                }

                List<Element> wells = all(sampleHolder, "SingleTileRegionArray");
                if (wells.isEmpty()) wells = all(sampleHolder, "TileRegion");
                for (Element well : wells) {
                    String value = text(well, "TemplateShapeId");
                    if (value != null && !value.isEmpty()) platePositions.add(value);
                    int tileRegionCount = Math.max(1, all(well, "SingleTileRegion").size());
                    for (int f = 0; f < tileRegionCount; f++) imageNames.add(well.getAttribute("Name"));
                }
            }

            for (Element regionArray : all(sampleHolder, "SingleTileRegionArray")) {
                for (Element region : all(regionArray, "SingleTileRegion")) {
                    fieldNames.add(region.getAttribute("Name"));
                }
            }
        }

        /**
         * Selects a series of the reader. The current series is reset first: setSeries uses it to find the core
         * index, and this initializer sets the core index of the reader directly.
         */
        private void selectSeries(int series) {
            reader.series = -1;
            reader.setSeries(series);
        }

        private void setChannelMetadata() {
            // Acquisition settings do not apply to the label and preview images
            for (int iSeries = 0; iSeries < imageSeriesCount(); iSeries++) {
                selectSeries(iSeries);
                for (int c = 0; c < reader.getEffectiveSizeC(); c++) {
                    Channel channel = c < channels.size() ? channels.get(c) : null;
                    if (channel != null) writeChannel(channel, iSeries, c);

                    if (c < detectorRefs.size()) {
                        store.setDetectorSettingsID(detectorRefs.get(c), iSeries, c);
                        if (c < binnings.size()) {
                            try {
                                store.setDetectorSettingsBinning(MetadataTools.getBinning(binnings.get(c)), iSeries, c);
                            } catch (FormatException e) {
                                logger.error("Invalid binning", e);
                            }
                        }
                        if (channel != null) store.setDetectorSettingsGain(channel.gain, iSeries, c);
                    }
                    if (channel != null && hasDetectorSettings) {
                        store.setDetectorSettingsGain(channel.gain, iSeries, c);
                    }
                }
            }
        }

        private void writeChannel(Channel channel, int iSeries, int c) {
            store.setChannelName(channel.name, iSeries, c);
            store.setChannelFluor(channel.fluor, iSeries, c);
            if (channel.filterSetRef != null) store.setChannelFilterSetRef(channel.filterSetRef, iSeries, c);

            if (channel.color != null && !reader.isRGB()) {
                String color = normalizeColor(channel.color);
                if (color.length() > 6) color = color.substring(2); // ARGB: drops the alpha
                try {
                    // shift by 8 to allow alpha in the final byte
                    store.setChannelColor(new Color((Integer.parseInt(color, 16) << 8) | 0xff), iSeries, c);
                } catch (NumberFormatException e) {
                    LOGGER.warn("", e);
                }
            }
            if (channel.emission != null) {
                Length em = FormatTools.getEmissionWavelength(Double.parseDouble(channel.emission));
                if (em != null) store.setChannelEmissionWavelength(em, iSeries, c);
            }
            if (channel.excitation != null) {
                Length ex = FormatTools.getExcitationWavelength(Double.parseDouble(channel.excitation));
                if (ex != null) store.setChannelExcitationWavelength(ex, iSeries, c);
            }
            if (channel.illumination != null) store.setChannelIlluminationType(channel.illumination, iSeries, c);
            if (channel.pinhole != null) {
                store.setChannelPinholeSize(new Length(Double.valueOf(channel.pinhole), UNITS.MICROMETER), iSeries, c);
            }
            if (channel.acquisitionMode != null) store.setChannelAcquisitionMode(channel.acquisitionMode, iSeries, c);
        }

        private void parseObjectives(List<Element> objectives) throws FormatException {
            for (int i = 0; i < objectives.size(); i++) {
                Element objective = objectives.get(i);
                Manufacturer m = Manufacturer.of(objective);
                if (objectiveSettingsID == null) objectiveSettingsID = objective.getAttribute("Id");
                store.setObjectiveID(objective.getAttribute("Id"), 0, i);
                store.setObjectiveManufacturer(m.manufacturer(), 0, i);
                store.setObjectiveModel(m.model(), 0, i);
                store.setObjectiveSerialNumber(m.serialNumber(), 0, i);
                store.setObjectiveLotNumber(m.lotNumber(), 0, i);

                String correction = text(objective, "Correction");
                if (correction != null) store.setObjectiveCorrection(MetadataTools.getCorrection(correction), 0, i);
                store.setObjectiveImmersion(MetadataTools.getImmersion(text(objective, "Immersion")), 0, i);

                String lensNA = text(objective, "LensNA");
                if (lensNA != null) store.setObjectiveLensNA(Double.valueOf(lensNA), 0, i);
                String magnification = text(objective, "NominalMagnification");
                if (magnification == null) magnification = text(objective, "Magnification");
                if (magnification != null) store.setObjectiveNominalMagnification(Double.valueOf(magnification), 0, i);
                String calibratedMag = text(objective, "CalibratedMagnification");
                if (calibratedMag != null) store.setObjectiveCalibratedMagnification(Double.valueOf(calibratedMag), 0, i);
                String wd = text(objective, "WorkingDistance");
                if (wd != null) store.setObjectiveWorkingDistance(new Length(Double.valueOf(wd), UNITS.MICROMETER), 0, i);
                String iris = text(objective, "Iris");
                if (iris != null) store.setObjectiveIris(Boolean.parseBoolean(iris), 0, i);
            }
        }

        /**
         * Adds every value and attribute of the XML document to the original metadata. The key of a value is the
         * path of its element, without "Metadata" and without the names of the list elements ending with "s".
         */
        private void populateOriginalMetadata(Element element, Deque<String> nameStack) {
            String name = element.getNodeName();
            nameStack.push(name);

            StringBuilder keyBuilder = new StringBuilder();
            for (Iterator<String> names = nameStack.descendingIterator(); names.hasNext(); ) {
                String k = names.next();
                if (!k.equals("Metadata") && (!k.endsWith("s") || k.equals(name))) {
                    keyBuilder.append(k).append('|');
                }
            }
            String key = keyBuilder.toString();

            if (element.getChildNodes().getLength() == 1) {
                String value = element.getTextContent();
                if (value != null && !key.isEmpty()) {
                    addOriginalMetadata(key.substring(0, key.length() - 1), value);
                    if (key.endsWith("|Rotations|")) {
                        rotationLabels = value.split(" ");
                    } else if (key.endsWith("|Phases|")) {
                        phaseLabels = value.split(" ");
                    } else if (key.endsWith("|Illuminations|")) {
                        illuminationLabels = value.split(" ");
                    }
                }
            }

            NamedNodeMap attributes = element.getAttributes();
            for (int i = 0; i < attributes.getLength(); i++) {
                Node attribute = attributes.item(i);
                String attributeName = attribute.getNodeName();
                String attributeKey = key;
                if (attributeName.endsWith("|")) {
                    attributeName = attributeName.substring(0, attributeName.length() - 1);
                } else if (attributeName.isEmpty() && attributeKey.endsWith("|")) {
                    attributeKey = attributeKey.substring(0, attributeKey.length() - 1);
                }
                addOriginalMetadata(attributeKey + attributeName, attribute.getNodeValue());
            }

            NodeList children = element.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (children.item(i) instanceof Element child) populateOriginalMetadata(child, nameStack);
            }
            nameStack.pop();
        }

        /** Display settings are added once; other values are added to a list, as they can repeat */
        private void addOriginalMetadata(String key, String value) {
            if (key.startsWith("DisplaySetting")) {
                reader.addGlobalMeta(key, value);
            } else {
                reader.addGlobalMetaList(key, value);
            }
        }

        /** Channel settings read from the XML metadata. Kept by the reader for the lookup tables. */
        static class Channel {
            String name;
            String color;
            IlluminationType illumination;
            AcquisitionMode acquisitionMode;
            String emission;
            String excitation;
            String pinhole;
            Double exposure;
            Double gain;
            String fluor;
            String filterSetRef;
        }

        /** A scene of the image dimensions, and the positions of its tiles in micrometres (null if unknown) */
        private record Scene(String name, List<Position> positions) {
            record Position(Double x, Double y, Double z) {}

            Length minX() {
                return min(Position::x);
            }

            Length minY() {
                return min(Position::y);
            }

            Length minZ() {
                return min(Position::z);
            }

            /** @return the smallest coordinate, or null if there is no position or if a coordinate is unknown */
            private Length min(Function<Position, Double> coordinate) {
                if (positions.isEmpty()) return null;
                double min = Double.MAX_VALUE;
                for (Position position : positions) {
                    Double value = coordinate.apply(position);
                    if (value == null) return null;
                    if (value < min) min = value;
                }
                return new Length(min, UNITS.MICROMETER);
            }
        }
    }

    public boolean isLatticeLightSheet() {
        return isLatticeLightSheet;
    }

}
