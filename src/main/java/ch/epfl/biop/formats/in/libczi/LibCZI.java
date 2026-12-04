package ch.epfl.biop.formats.in.libczi;

import ch.epfl.biop.formats.in.ZeissQuickStartCZIReader;
import loci.common.Constants;
import loci.common.RandomAccessInputStream;
import ome.units.UNITS;
import ome.units.quantity.Length;
import ome.xml.model.primitives.Timestamp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Reading of the CZI file segments, following the structures of libCZI (CziStructs.h).
 * <p>
 * CZI files are little endian. All segments start with a 32 bytes header: a 16 bytes id,
 * the allocated size and the used size of the segment (8 bytes each).
 * <p>
 * See <a href="https://zeiss.github.io/libczi">CZI reference documentation</a>.
 * Timestamps reading inspired by <a href="https://gist.github.com/mutterer/5fbddc293d6c969a9d02778f1551b73f">Jerome's macro</a>.
 * <p>
 * Used in {@link ZeissQuickStartCZIReader}
 *
 * @author Nicolas Chiaruttini, EPFL, 2023
 */
public final class LibCZI {

    private static final Logger logger = LoggerFactory.getLogger(LibCZI.class);

    private LibCZI() {}

    // --------------------------- CONSTANTS

    public static final String
            ZISRAWFILE = "ZISRAWFILE",
            ZISRAWDIRECTORY = "ZISRAWDIRECTORY",
            ZISRAWATTDIR = "ZISRAWATTDIR",
            ZISRAWMETADATA = "ZISRAWMETADATA",
            ZISRAWATTACH = "ZISRAWATTACH",
            DELETED = "DELETED";

    /** Pixel type constants. See CziUtils.cpp */
    public static final int GRAY8 = 0;
    public static final int GRAY16 = 1;
    public static final int GRAY_FLOAT = 2;
    public static final int BGR_24 = 3;
    public static final int BGR_48 = 4;
    public static final int BGR_FLOAT = 8;
    public static final int BGRA_8 = 9;
    public static final int COMPLEX = 10;
    public static final int COMPLEX_FLOAT = 11;
    public static final int GRAY32 = 12;
    public static final int GRAY_DOUBLE = 13;

    /** Compression constants. See CziUtils.cpp */
    public static final int UNCOMPRESSED = 0;
    public static final int JPEG = 1;
    public static final int LZW = 2;
    public static final int JPEGXR = 4;
    public static final int ZSTD_0 = 5;
    public static final int ZSTD_1 = 6;

    public static final int ALIGNMENT = 32; // all segments are aligned on 32 bytes increments
    public static final int HEADER_SIZE = 32; // segment header size: id (16 bytes), allocated size, used size

    /** Size of the data header of an attachment segment: data size, spare, attachment entry, spare */
    private static final int ATTACHMENT_DATA_HEADER_SIZE = 256;

    /** Size of the bulk reads of the sub-block directory */
    private static final int DIRECTORY_CHUNK_SIZE = 1 << 20;

    // --------------------------- SEGMENTS

    /** File header segment (ZISRAWFILE), at the start of each file part */
    public record FileHeader(int major, int minor, int filePart,
                             long subBlockDirectoryPosition, long metadataPosition, long attachmentDirectoryPosition) {}

    /**
     * Entry of the sub-block directory (DV schema): where a sub-block is and what it contains.
     * <p>
     * A sub-block has a start, a size and a stored size along each of its dimensions. Dimensions are
     * identified by a letter: X, Y, Z, C, T, R (rotation), S (scene), I (illumination), H (phase),
     * V (view), B (block, deprecated), M (mosaic). The size is in the pixels of the full resolution,
     * the stored size in the pixels actually stored: they differ for the lower levels of a pyramid.
     * <p>
     * A dimension absent from the entry has a start of 0 and a size and stored size of 1.
     */
    public record SubBlockEntry(int pixelType, long filePosition, int filePart, int compression,
                                byte[] dimensions, int[] start, int[] size, int[] storedSize) {

        public int dimensionCount() {
            return dimensions.length;
        }

        /** @return the letter of the i-th dimension of this entry, in file order */
        public char dimension(int i) {
            return (char) dimensions[i];
        }

        private int indexOf(char dimension) {
            for (int i = 0; i < dimensions.length; i++) {
                if (dimensions[i] == dimension) return i;
            }
            return -1;
        }

        public boolean has(char dimension) {
            return indexOf(dimension) >= 0;
        }

        public int start(char dimension) {
            int i = indexOf(dimension);
            return i < 0 ? 0 : start[i];
        }

        public int size(char dimension) {
            int i = indexOf(dimension);
            return i < 0 ? 1 : size[i];
        }

        public int storedSize(char dimension) {
            int i = indexOf(dimension);
            return i < 0 ? 1 : storedSize[i];
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder("SubBlockEntry[pixelType=").append(pixelType)
                    .append(", filePosition=").append(filePosition)
                    .append(", filePart=").append(filePart)
                    .append(", compression=").append(compression);
            for (int i = 0; i < dimensions.length; i++) {
                sb.append(", ").append(dimension(i)).append('=').append(start[i])
                        .append('+').append(size[i]).append('(').append(storedSize[i]).append(')');
            }
            return sb.append(']').toString();
        }
    }

    /** Entry of the attachment directory (A1 schema) */
    public record AttachmentEntry(long filePosition, int filePart, String contentFileType, String name) {}

    /** Metadata segment (ZISRAWMETADATA): the XML document, and an optional attachment */
    public record MetadataSegment(String xml, byte[] attachment) {}

    /**
     * Header of a sub-block segment, giving where its metadata and its pixel data are.
     */
    public record SubBlockHeader(int metadataSize, int attachmentSize, long dataSize,
                                 long metadataOffset, long dataOffset) {}

    /** Values read from the XML metadata of a sub-block. Missing values are NaN or null. */
    public static class SubBlockMeta {
        public double exposureTime = Double.NaN;
        public double timestamp = Double.NaN;
        public Length stageX, stageY, stageZ;
    }

    // --------------------------- READING

    /**
     * @param in stream over a czi file
     * @return the file header segment, at the start of the file
     * @throws IOException if the file does not start with a file header segment
     */
    public static FileHeader readFileHeader(RandomAccessInputStream in) throws IOException {
        in.order(true);
        in.seek(0);
        String segmentID = readSegmentId(in);
        if (!segmentID.equals(ZISRAWFILE)) {
            throw new IOException(ZISRAWFILE + " segment expected, found " + segmentID + " instead.");
        }
        ByteBuffer b = readBytes(in, HEADER_SIZE, 80);
        // major, minor, 2 reserved ints, primary file GUID, file GUID (16 bytes each), file part,
        // directory position, metadata position, update pending, attachment directory position
        return new FileHeader(b.getInt(0), b.getInt(4), b.getInt(48),
                b.getLong(52), b.getLong(60), b.getLong(72));
    }

    /**
     * Reads the whole sub-block directory, in large chunks.
     *
     * @param in stream over a czi file
     * @param position position of the sub-block directory segment
     * @return the entries of the directory, or null if there is no directory segment at this position
     * (some parts of multi-part files have none)
     * @throws IOException invalid file, or unsupported entry schema
     */
    public static SubBlockEntry[] readSubBlockDirectory(RandomAccessInputStream in, long position) throws IOException {
        in.order(true);
        in.seek(position);
        String segmentID = readSegmentId(in);
        if (!segmentID.equals(ZISRAWDIRECTORY)) {
            logger.warn(ZISRAWDIRECTORY + " segment expected, found " + segmentID + " instead.");
            return null;
        }
        // Segment data: entry count (4 bytes), 124 spare bytes, then the entries
        ChunkedReader r = new ChunkedReader(in, position + HEADER_SIZE, DIRECTORY_CHUNK_SIZE);
        r.need(128);
        int entryCount = r.buffer.getInt();
        r.skip(124);
        SubBlockEntry[] entries = new SubBlockEntry[entryCount];
        for (int i = 0; i < entryCount; i++) {
            entries[i] = readEntryDV(r);
        }
        return entries;
    }

    private static SubBlockEntry readEntryDV(ChunkedReader r) throws IOException {
        // Schema (2 bytes), pixel type, file position, file part, compression, pyramid type (1 byte),
        // 5 spare bytes, dimension count: 32 bytes; then 20 bytes per dimension
        r.need(32);
        ByteBuffer b = r.buffer;
        byte s0 = b.get(), s1 = b.get();
        if (s0 != 'D' || s1 != 'V') {
            String schema = new String(new byte[]{s0, s1}, StandardCharsets.US_ASCII);
            throw new IOException(schema.equals("DE")
                    ? "Unsupported schema type DE for directory entry."
                    : "Unrecognized directory entry schema type = " + schema);
        }
        int pixelType = b.getInt();
        long filePosition = b.getLong();
        int filePart = b.getInt();
        int compression = b.getInt();
        r.skip(6);
        int dimensionCount = b.getInt();
        r.need(20 * dimensionCount);
        byte[] dimensions = new byte[dimensionCount];
        int[] start = new int[dimensionCount], size = new int[dimensionCount], storedSize = new int[dimensionCount];
        for (int d = 0; d < dimensionCount; d++) {
            // Dimension name (4 bytes), start, size, start coordinate (float, unused), stored size
            byte name = b.get();
            for (int k = 1; k < 4; k++) {
                byte c = b.get();
                if (c != 0 && c != ' ') throw new IOException("Unsupported dimension name in sub-block directory");
            }
            dimensions[d] = name;
            start[d] = b.getInt();
            size[d] = b.getInt();
            b.getFloat();
            storedSize[d] = b.getInt();
        }
        return new SubBlockEntry(pixelType, filePosition, filePart, compression, dimensions, start, size, storedSize);
    }

    /**
     * @param in stream over a czi file
     * @param position position of the attachment directory segment
     * @return the attachment entries, empty if there is no attachment directory segment
     * @throws IOException invalid file
     */
    public static AttachmentEntry[] readAttachmentDirectory(RandomAccessInputStream in, long position) throws IOException {
        in.order(true);
        in.seek(position);
        String segmentID = readSegmentId(in);
        if (!segmentID.equals(ZISRAWATTDIR)) {
            logger.warn("No " + ZISRAWATTDIR + " segment found.");
            return new AttachmentEntry[0];
        }
        // Segment data: entry count (4 bytes), 252 spare bytes, then 128 bytes per entry
        int entryCount = readBytes(in, position + HEADER_SIZE, 4).getInt(0);
        ByteBuffer b = readBytes(in, position + HEADER_SIZE + 256, 128 * entryCount);
        AttachmentEntry[] entries = new AttachmentEntry[entryCount];
        for (int i = 0; i < entryCount; i++) {
            int e = 128 * i;
            String schema = ascii(b, e, 2);
            if (!schema.equals("A1")) {
                throw new IOException("Unrecognized attachment entry schema type = " + schema);
            }
            // Schema, 10 spare bytes, file position, file part, GUID (16 bytes), content file type (8), name (80)
            entries[i] = new AttachmentEntry(b.getLong(e + 12), b.getInt(e + 20),
                    ascii(b, e + 40, 8), ascii(b, e + 48, 80));
        }
        return entries;
    }

    /**
     * @param in stream over a czi file
     * @param position position of the metadata segment
     * @param lastBlockPosition position of the last sub-block of the file: if the metadata segment was
     *                          deleted, a new one is searched after it. -1 to not search.
     * @return the metadata segment
     * @throws IOException invalid file, or metadata segment not found
     */
    public static MetadataSegment readMetadata(RandomAccessInputStream in, long position, long lastBlockPosition) throws IOException {
        in.order(true);
        in.seek(position);
        String segmentID = readSegmentId(in);
        if (!segmentID.equals(ZISRAWMETADATA)) {
            if (segmentID.equals(DELETED) && lastBlockPosition >= 0) {
                // The metadata segment was deleted and rewritten after the last known segment
                long newPosition = findSegmentAfter(in, lastBlockPosition, ZISRAWMETADATA);
                if (newPosition != -1) {
                    return readMetadata(in, newPosition, -1);
                }
            }
            throw new IOException(ZISRAWMETADATA + " segment expected, found " + segmentID + " instead.");
        }
        // Segment data: XML size, attachment size, 248 spare bytes, XML, attachment
        ByteBuffer sizes = readBytes(in, position + HEADER_SIZE, 8);
        int xmlSize = sizes.getInt(0);
        int attachmentSize = sizes.getInt(4);
        in.seek(position + HEADER_SIZE + 256);
        String xml = in.readString(xmlSize);
        byte[] attachment = new byte[attachmentSize];
        in.read(attachment);
        return new MetadataSegment(xml, attachment);
    }

    /**
     * Segments that are deleted are rewritten at the end of the file. Walks the segments that follow
     * a known one, until the end of the file.
     *
     * @return the position of the first segment of the given type, -1 if none is found
     */
    static long findSegmentAfter(RandomAccessInputStream in, long knownSegmentPosition, String segmentType) throws IOException {
        long eof = in.length();
        long position = knownSegmentPosition;
        long allocatedSize = readBytes(in, position + 16, 8).getLong(0);
        while (position + allocatedSize + HEADER_SIZE < eof) {
            position += allocatedSize + HEADER_SIZE;
            in.seek(position);
            if (readSegmentId(in).equals(segmentType)) {
                return position;
            }
            allocatedSize = readBytes(in, position + 16, 8).getLong(0);
        }
        return -1;
    }

    /**
     * Reads a CZI file embedded as an attachment, such as the label ("Label") or the slide
     * preview ("SlidePreview").
     *
     * @param in stream over the czi file that contains the attachments
     * @param attachments attachment entries of this file
     * @param name name of the attachment
     * @return the bytes of the embedded czi file, null if there is none
     * @throws IOException invalid file
     */
    public static byte[] readEmbeddedCzi(RandomAccessInputStream in, AttachmentEntry[] attachments, String name) throws IOException {
        AttachmentEntry entry = null;
        for (AttachmentEntry e : attachments) {
            if (e.contentFileType().equals("CZI") && e.name().equals(name)) entry = e;
        }
        if (entry == null) return null;
        in.order(true);
        in.seek(entry.filePosition());
        String segmentID = readSegmentId(in);
        if (!segmentID.equals(ZISRAWATTACH)) {
            logger.warn(name + " not found, " + ZISRAWATTACH + " segment expected, " + segmentID + " found instead.");
            return null;
        }
        // Segment header: allocated size; data: data size (4 bytes) then the data header, then the data
        ByteBuffer b = readBytes(in, entry.filePosition() + 16, 20);
        long allocatedSize = b.getLong(0);
        int dataSize = b.getInt(16);
        long maxDataSize = allocatedSize - ATTACHMENT_DATA_HEADER_SIZE;
        long dataStart = entry.filePosition() + HEADER_SIZE + ATTACHMENT_DATA_HEADER_SIZE;
        long size = Math.min((dataSize > 0 && dataSize <= maxDataSize) ? dataSize : maxDataSize, in.length() - dataStart);
        in.seek(dataStart);
        byte[] bytes = new byte[(int) size];
        in.readFully(bytes);
        return bytes;
    }

    /**
     * @param in stream over a czi file
     * @param attachments attachment entries of this file
     * @return the timestamps of the time points (CZTIMS attachment), in seconds; empty if there are none
     * @throws IOException invalid file
     */
    public static double[] readTimeStamps(RandomAccessInputStream in, AttachmentEntry[] attachments) throws IOException {
        AttachmentEntry entry = null;
        for (AttachmentEntry e : attachments) {
            if (e.contentFileType().equals("CZTIMS")) entry = e;
        }
        if (entry == null) return new double[0];
        // Data: size, number of timestamps, then one double per timestamp
        long dataStart = entry.filePosition() + HEADER_SIZE + ATTACHMENT_DATA_HEADER_SIZE;
        int nTimeStamps = readBytes(in, dataStart + 4, 4).getInt(0);
        ByteBuffer b = readBytes(in, dataStart + 8, 8 * nTimeStamps);
        double[] timeStamps = new double[nTimeStamps];
        for (int i = 0; i < nTimeStamps; i++) {
            timeStamps[i] = b.getDouble(8 * i);
        }
        return timeStamps;
    }

    /**
     * Reads the header of a sub-block segment. No pixel data is read.
     *
     * @param in stream over a czi file
     * @param filePosition position of the sub-block segment
     * @return where the metadata and the pixel data of the sub-block are
     * @throws IOException io exception
     */
    public static SubBlockHeader readSubBlockHeader(RandomAccessInputStream in, long filePosition) throws IOException {
        // Segment data: metadata size, attachment size, data size, then the directory entry (DV: 32 bytes
        // then 20 bytes per dimension), padded to 256 bytes; then the metadata, the data and the attachment
        long dataStart = filePosition + HEADER_SIZE;
        ByteBuffer b = readBytes(in, dataStart, 48);
        int metadataSize = b.getInt(0);
        int attachmentSize = b.getInt(4);
        long dataSize = b.getLong(8);
        int dimensionCount = b.getInt(16 + 28);
        long metadataOffset = dataStart + Math.max(256, 16 + 32 + 20L * dimensionCount);
        return new SubBlockHeader(metadataSize, attachmentSize, dataSize, metadataOffset, metadataOffset + metadataSize);
    }

    /**
     * @param in stream over a czi file
     * @param subBlock header of the sub-block
     * @param parser an object that can read xml
     * @return the metadata of the sub-block; fields are left empty if it has none
     * @throws IOException io exception
     */
    public static SubBlockMeta readSubBlockMeta(RandomAccessInputStream in, SubBlockHeader subBlock, DocumentBuilder parser) throws IOException {
        SubBlockMeta subBlockMeta = new SubBlockMeta();
        if (subBlock.dataOffset() + subBlock.dataSize() + subBlock.attachmentSize() >= in.length()) {
            return subBlockMeta;
        }
        in.seek(subBlock.metadataOffset());
        String metadata = in.readString(subBlock.metadataSize()).trim();
        if (metadata.length() <= 16) {
            return subBlockMeta;
        }

        Element root;
        try (ByteArrayInputStream s = new ByteArrayInputStream(metadata.getBytes(Constants.ENCODING))) {
            root = parser.parse(s).getDocumentElement();
        } catch (SAXException e) {
            return subBlockMeta;
        }
        if (root == null) {
            return subBlockMeta;
        }

        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element child) || !child.getNodeName().equals("Tags")) {
                continue;
            }
            NodeList tags = child.getChildNodes();
            for (int tag = 0; tag < tags.getLength(); tag++) {
                if (!(tags.item(tag) instanceof Element tagNode)) {
                    continue;
                }
                String text = tagNode.getTextContent();
                if (text == null) continue;
                switch (tagNode.getNodeName()) {
                    case "StageXPosition" -> subBlockMeta.stageX = new Length(Double.valueOf(text), UNITS.MICROMETER);
                    case "StageYPosition" -> subBlockMeta.stageY = new Length(Double.valueOf(text), UNITS.MICROMETER);
                    case "FocusPosition" -> subBlockMeta.stageZ = new Length(Double.valueOf(text), UNITS.MICROMETER);
                    case "AcquisitionTime" -> {
                        Timestamp t = Timestamp.valueOf(text);
                        if (t != null) subBlockMeta.timestamp = t.asInstant().getMillis() / 1000d;
                    }
                    case "ExposureTime" -> subBlockMeta.exposureTime = Double.parseDouble(text);
                    default -> { }
                }
            }
        }
        return subBlockMeta;
    }

    // --------------------------- HELPERS

    private static String readSegmentId(RandomAccessInputStream in) throws IOException {
        byte[] id = new byte[16];
        in.readFully(id);
        return ascii(ByteBuffer.wrap(id), 0, 16);
    }

    /** @return a little endian buffer with the n bytes at this position */
    private static ByteBuffer readBytes(RandomAccessInputStream in, long position, int n) throws IOException {
        byte[] bytes = new byte[n];
        in.seek(position);
        in.readFully(bytes);
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** @return the ASCII string of these bytes, up to the first 0, trimmed */
    private static String ascii(ByteBuffer b, int offset, int length) {
        int end = 0;
        while (end < length && b.get(offset + end) != 0) end++;
        byte[] bytes = new byte[end];
        b.get(offset, bytes);
        return new String(bytes, StandardCharsets.US_ASCII).trim();
    }

    /**
     * Reads a stream sequentially in large chunks, through a little endian buffer. Goes through
     * {@link RandomAccessInputStream}, so it works with files mapped in {@link loci.common.Location}.
     */
    private static final class ChunkedReader {
        final RandomAccessInputStream in;
        final ByteBuffer buffer;
        long position; // next position to read in the stream
        final long end;

        ChunkedReader(RandomAccessInputStream in, long start, int chunkSize) throws IOException {
            this.in = in;
            this.position = start;
            this.end = in.length();
            this.buffer = ByteBuffer.allocate(chunkSize).order(ByteOrder.LITTLE_ENDIAN);
            buffer.limit(0);
        }

        /** Makes sure the next n bytes are in the buffer */
        void need(int n) throws IOException {
            if (buffer.remaining() >= n) return;
            if (n > buffer.capacity()) throw new IOException("Directory entry larger than the read buffer");
            buffer.compact();
            int toRead = (int) Math.min(buffer.remaining(), end - position);
            in.seek(position);
            in.readFully(buffer.array(), buffer.position(), toRead);
            position += toRead;
            buffer.position(buffer.position() + toRead);
            buffer.flip();
            if (buffer.remaining() < n) throw new EOFException("Truncated sub-block directory");
        }

        void skip(int n) throws IOException {
            need(n);
            buffer.position(buffer.position() + n);
        }
    }
}
