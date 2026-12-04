package ch.epfl.biop.formats.in.golden;

import ch.epfl.biop.formats.in.ZeissQuickStartCZIReader;
import loci.common.services.ServiceFactory;
import loci.formats.FormatTools;
import loci.formats.ome.OMEXMLMetadata;
import loci.formats.services.OMEXMLService;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Hashtable;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Opens a CZI file with {@link ZeissQuickStartCZIReader} and describes everything a user of the
 * reader can observe, as deterministic, diff-friendly text:
 * <ul>
 *     <li>series and resolution levels, with their sizes, pixel type and flags;</li>
 *     <li>CZI-specific API used by bigdataviewer-image-loaders (dimensions, labels, lattice flag);</li>
 *     <li>checksums of the pixels of a few planes, whole or as tiles;</li>
 *     <li>pixel consistency when reading into a caller's buffer and through {@code copy()};</li>
 *     <li>a fingerprint of the original metadata;</li>
 *     <li>the OME-XML metadata, one element per line.</li>
 * </ul>
 * Errors are written into the snapshot rather than thrown, so a file the reader cannot open
 * is part of the snapshot too.
 */
public final class ReaderSnapshot {

    /** Planes up to this size are checksummed whole; bigger planes are checksummed by tiles. */
    static final long MAX_FULL_PLANE_BYTES = 16L * 1024 * 1024;
    static final int TILE_SIZE = 512;
    /** Numbers in OME-XML are rounded to this many significant digits. */
    static final MathContext PRECISION = new MathContext(10);
    static final Pattern DECIMAL = Pattern.compile("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?");

    /** Durations measured while taking a snapshot; not part of the snapshot. */
    public static final class Timing {
        public long initMs = -1;
        public long pixelsMs = -1;
    }

    private final StringBuilder out = new StringBuilder();
    private final OMEXMLService service;

    private ReaderSnapshot() throws Exception {
        service = new ServiceFactory().getInstance(OMEXMLService.class);
    }

    public static String take(File file, GoldenConfig config, Timing timing) throws Exception {
        ReaderSnapshot snapshot = new ReaderSnapshot();
        snapshot.run(file, config, timing);
        return snapshot.out.toString();
    }

    private void line(String s) {
        out.append(s).append('\n');
    }

    private void run(File file, GoldenConfig config, Timing timing) throws Exception {
        line("# Golden snapshot of ZeissQuickStartCZIReader, see src/test/golden/README.md");
        line("file: " + file.getName());
        line("config: " + config);

        OMEXMLMetadata meta = service.createOMEXMLMetadata();
        ZeissQuickStartCZIReader reader = config.newReader();
        reader.setMetadataStore(meta);
        try {
            long start = System.nanoTime();
            try {
                reader.setId(file.getAbsolutePath());
            } catch (Exception | LinkageError e) {
                line("ERROR in setId: " + describe(e));
                return;
            }
            timing.initMs = millisSince(start);

            describeReader(reader);
            start = System.nanoTime();
            for (int series = 0; series < reader.getSeriesCount(); series++) {
                reader.setSeries(series);
                int resolutionCount = reader.getResolutionCount();
                for (int resolution = 0; resolution < resolutionCount; resolution++) {
                    reader.setResolution(resolution);
                    describeCore(reader, series, resolution, resolutionCount);
                }
            }
            timing.pixelsMs = millisSince(start);
            describeOriginalMetadata(reader);
            describeOmeXml(meta);
        } finally {
            try {
                reader.close();
            } catch (IOException e) {
                // the snapshot is complete, a failing close does not change it
            }
        }
    }

    // -- Reader level

    private void describeReader(ZeissQuickStartCZIReader reader) {
        line("seriesCount: " + reader.getSeriesCount());
        List<String> usedFiles = new ArrayList<>();
        for (String used : reader.getUsedFiles()) usedFiles.add(new File(used).getName());
        line("usedFiles: " + usedFiles);
        line("latticeLightSheet: " + reader.isLatticeLightSheet());
        line("labels.rotation: " + Arrays.toString(reader.rotationLabels));
        line("labels.illumination: " + Arrays.toString(reader.illuminationLabels));
        line("labels.phase: " + Arrays.toString(reader.phaseLabels));
    }

    // -- One series at one resolution level

    private void describeCore(ZeissQuickStartCZIReader reader, int series, int resolution, int resolutionCount) {
        int coreIndex = reader.getCoreIndex();
        line("");
        line("== series " + series + " resolution " + resolution + "/" + resolutionCount
                + " (core index " + coreIndex + ")");
        line("  size: X=" + reader.getSizeX() + " Y=" + reader.getSizeY() + " Z=" + reader.getSizeZ()
                + " C=" + reader.getSizeC() + " T=" + reader.getSizeT()
                + " effectiveSizeC=" + reader.getEffectiveSizeC()
                + " rgbChannelCount=" + reader.getRGBChannelCount()
                + " imageCount=" + reader.getImageCount());
        line("  pixelType=" + FormatTools.getPixelTypeString(reader.getPixelType())
                + " bitsPerPixel=" + reader.getBitsPerPixel()
                + " rgb=" + reader.isRGB() + " interleaved=" + reader.isInterleaved()
                + " littleEndian=" + reader.isLittleEndian() + " indexed=" + reader.isIndexed()
                + " falseColor=" + reader.isFalseColor());
        line("  dimensionOrder=" + reader.getDimensionOrder() + " orderCertain=" + reader.isOrderCertain()
                + " thumbnail=" + reader.isThumbnailSeries());
        line("  optimalTile=" + reader.getOptimalTileWidth() + "x" + reader.getOptimalTileHeight()
                + " fillColor=" + reader.getFillColor());
        String dimensions;
        try {
            dimensions = new TreeMap<>(reader.getDimensions(coreIndex)).toString();
        } catch (Exception e) {
            dimensions = "ERROR " + describe(e);
        }
        line("  czi.dimensions: " + dimensions);
        describePixels(reader, series, resolution);
    }

    private void describePixels(ZeissQuickStartCZIReader reader, int series, int resolution) {
        int sizeX = reader.getSizeX();
        int sizeY = reader.getSizeY();
        int imageCount = reader.getImageCount();
        long planeBytes = (long) sizeX * sizeY * reader.getRGBChannelCount()
                * FormatTools.getBytesPerPixel(reader.getPixelType());
        boolean fullPlanes = planeBytes <= MAX_FULL_PLANE_BYTES;

        List<int[]> regions = new ArrayList<>();
        if (fullPlanes) {
            regions.add(new int[]{0, 0, sizeX, sizeY});
        } else {
            int w = Math.min(TILE_SIZE, sizeX), h = Math.min(TILE_SIZE, sizeY);
            regions.add(new int[]{0, 0, w, h});
            regions.add(new int[]{(sizeX - w) / 2, (sizeY - h) / 2, w, h});
            regions.add(new int[]{sizeX - w, sizeY - h, w, h});
        }
        // An off-grid region of odd size, to exercise cropping across sub-blocks
        int x = sizeX / 3, y = sizeY / 3;
        regions.add(new int[]{x, y, Math.max(1, Math.min(301, sizeX - x)), Math.max(1, Math.min(203, sizeY - y))});

        TreeSet<Integer> planes = new TreeSet<>(Arrays.asList(0, imageCount / 2, imageCount - 1));
        Map<Integer, String> firstRegionHashes = new HashMap<>();
        for (int plane : planes) {
            StringBuilder sb = new StringBuilder("  plane " + plane);
            try {
                int[] zct = reader.getZCTCoords(plane);
                sb.append(" (z=").append(zct[0]).append(" c=").append(zct[1]).append(" t=").append(zct[2]).append(')');
                for (int[] r : regions) {
                    String hash = hash(reader.openBytes(plane, r[0], r[1], r[2], r[3]));
                    if (r == regions.get(0)) firstRegionHashes.put(plane, hash);
                    sb.append(" [").append(r[0]).append(',').append(r[1]).append(' ')
                            .append(r[2]).append('x').append(r[3]).append("]=").append(hash);
                }
                // The lookup tables depend on the last plane read
                sb.append(" lut8=").append(hashLut(reader.get8BitLookupTable()));
                sb.append(" lut16=").append(hashLut(reader.get16BitLookupTable()));
            } catch (Exception e) {
                sb.append(" ERROR ").append(describe(e));
            }
            line(sb.toString());
        }

        if (fullPlanes && firstRegionHashes.size() == planes.size()) {
            line("  callerBuffer: " + checkCallerBuffer(reader, planes.first(), planes.last(), firstRegionHashes,
                    (int) planeBytes, sizeX, sizeY));
        }
        // As in bigdataviewer-image-loaders: copies are made from a reader left at series 0
        reader.setSeries(0);
        String fromFirstSeries = checkCopy(reader, series, resolution, regions.get(0), firstRegionHashes.get(0));
        reader.setSeries(series);
        reader.setResolution(resolution);
        line("  copy from series 0: " + fromFirstSeries);
        line("  copy from here: " + checkCopy(reader, series, resolution, regions.get(0), firstRegionHashes.get(0)));
    }

    /**
     * Reads two planes, one after the other, into the same caller-owned buffer, then the first one
     * again into a new array: the contents must match the checksums taken before.
     */
    private static String checkCallerBuffer(ZeissQuickStartCZIReader reader, int first, int last,
                                            Map<Integer, String> expected, int planeBytes, int sizeX, int sizeY) {
        try {
            byte[] buffer = new byte[planeBytes];
            reader.openBytes(first, buffer, 0, 0, sizeX, sizeY);
            boolean firstOk = hash(buffer).equals(expected.get(first));
            reader.openBytes(last, buffer, 0, 0, sizeX, sizeY);
            boolean lastOk = hash(buffer).equals(expected.get(last));
            boolean firstAgainOk = hash(reader.openBytes(first, 0, 0, sizeX, sizeY)).equals(expected.get(first));
            if (firstOk && lastOk && firstAgainOk) return "consistent";
            return "INCONSISTENT (plane " + first + " into buffer: " + okOrWrong(firstOk)
                    + ", plane " + last + " into same buffer: " + okOrWrong(lastOk)
                    + ", plane " + first + " read again: " + okOrWrong(firstAgainOk) + ")";
        } catch (Exception e) {
            return "ERROR " + describe(e);
        }
    }

    /**
     * Reads the first region of plane 0 of a series and resolution with a reader obtained by
     * {@code copy()} from the reader in its current position.
     */
    private static String checkCopy(ZeissQuickStartCZIReader reader, int series, int resolution,
                                    int[] region, String expected) {
        if (expected == null) return "not checked (plane 0 could not be read)";
        ZeissQuickStartCZIReader copy = null;
        try {
            copy = reader.copy();
            copy.setSeries(series);
            copy.setResolution(resolution);
            String hash = hash(copy.openBytes(0, region[0], region[1], region[2], region[3]));
            return hash.equals(expected) ? "same pixels" : "DIFFERENT pixels " + hash;
        } catch (Exception e) {
            return "ERROR " + describe(e);
        } finally {
            if (copy != null) {
                try {
                    // fileOnly: a full close would clear the structures shared with the original reader
                    copy.close(true);
                } catch (IOException e) {
                    // nothing to describe
                }
            }
        }
    }

    // -- Original metadata: a fingerprint only, the full content is too large to keep

    private void describeOriginalMetadata(ZeissQuickStartCZIReader reader) {
        line("");
        line("== original metadata");
        line("  global: " + fingerprint(reader.getGlobalMetadata()));
        for (int series = 0; series < reader.getSeriesCount(); series++) {
            reader.setSeries(series);
            Hashtable<String, Object> seriesMetadata = reader.getSeriesMetadata();
            if (!seriesMetadata.isEmpty()) line("  series " + series + ": " + fingerprint(seriesMetadata));
        }
    }

    private static String fingerprint(Map<String, Object> metadata) {
        StringBuilder sorted = new StringBuilder();
        for (Map.Entry<String, Object> e : new TreeMap<>(metadata).entrySet()) {
            sorted.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return metadata.size() + " entries, hash " + hash(sorted.toString().getBytes(StandardCharsets.UTF_8));
    }

    // -- OME-XML, one element per line, attributes sorted, numbers rounded

    private void describeOmeXml(OMEXMLMetadata meta) throws Exception {
        line("");
        line("== OME-XML");
        String xml = service.getOMEXML(meta);
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new InputSource(new StringReader(xml)));
        writeElement(document.getDocumentElement(), 1, true);
    }

    private void writeElement(Element element, int depth, boolean root) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(localName(element.getNodeName()));

        NamedNodeMap attributes = element.getAttributes();
        TreeMap<String, String> sortedAttributes = new TreeMap<>();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            String name = attribute.getNodeName();
            if (name.startsWith("xmlns") || name.startsWith("xsi:")) continue;
            // The version of Bio-Formats and a random identifier change from run to run
            if (root && (name.equals("Creator") || name.equals("UUID"))) continue;
            sortedAttributes.put(name, attribute.getNodeValue());
        }
        for (Map.Entry<String, String> a : sortedAttributes.entrySet()) {
            sb.append(' ').append(a.getKey()).append("=\"").append(normalize(a.getValue())).append('"');
        }

        List<Element> children = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        NodeList nodes = element.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (node instanceof Element) {
                children.add((Element) node);
            } else if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
                text.append(node.getNodeValue());
            }
        }
        String trimmed = text.toString().trim();
        if (!trimmed.isEmpty()) {
            sb.append(" = ").append(normalize(trimmed).replace("\r", "\\r").replace("\n", "\\n"));
        }
        line(sb.toString());
        for (Element child : children) writeElement(child, depth + 1, false);
    }

    private static String localName(String name) {
        int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(colon + 1);
    }

    /** Rounds decimal numbers, so that a change in the last bits of a computation is not a difference. */
    static String normalize(String value) {
        if (value.length() > 40 || !DECIMAL.matcher(value).matches()) return value;
        if (value.indexOf('.') < 0 && value.indexOf('e') < 0 && value.indexOf('E') < 0) return value;
        BigDecimal rounded = new BigDecimal(value).round(PRECISION).stripTrailingZeros();
        if (rounded.signum() == 0) return "0";
        double magnitude = Math.abs(rounded.doubleValue());
        return (magnitude >= 1e-4 && magnitude < 1e15) ? rounded.toPlainString() : rounded.toString();
    }

    // -- Helpers

    static String hash(byte[] bytes) {
        boolean uniform = true;
        for (int i = 1; i < bytes.length && uniform; i++) uniform = bytes[i] == bytes[0];
        String hex = toHex(sha1(bytes));
        // A uniform region (often: no data, filled with the fill color) is worth spelling out
        return uniform && bytes.length > 0 ? hex + "(uniform " + (bytes[0] & 0xff) + ")" : hex;
    }

    private static String hashLut(byte[][] lut) {
        if (lut == null) return "null";
        int total = 0;
        for (byte[] channel : lut) total += channel.length;
        byte[] all = new byte[total];
        int offset = 0;
        for (byte[] channel : lut) {
            System.arraycopy(channel, 0, all, offset, channel.length);
            offset += channel.length;
        }
        return toHex(sha1(all));
    }

    private static String hashLut(short[][] lut) {
        if (lut == null) return "null";
        int total = 0;
        for (short[] channel : lut) total += channel.length;
        byte[] all = new byte[2 * total];
        int offset = 0;
        for (short[] channel : lut) {
            for (short s : channel) {
                all[offset++] = (byte) (s >> 8);
                all[offset++] = (byte) s;
            }
        }
        return toHex(sha1(all));
    }

    private static byte[] sha1(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** First 8 bytes only: enough to detect a change, short enough to keep lines readable. */
    private static String toHex(byte[] digest) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(String.format("%02x", digest[i] & 0xff));
        return sb.toString();
    }

    private static String okOrWrong(boolean ok) {
        return ok ? "ok" : "WRONG";
    }

    static String describe(Throwable e) {
        String message = e.getClass().getName() + ": " + e.getMessage();
        Throwable cause = e.getCause();
        return cause == null || cause == e ? message
                : message + " (caused by " + cause.getClass().getName() + ": " + cause.getMessage() + ")";
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
