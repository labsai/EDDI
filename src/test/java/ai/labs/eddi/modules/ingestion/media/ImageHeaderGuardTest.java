/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.modules.ingestion.extract.JpegCoefficients;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Images whose headers claim more than the file holds. The JDK's readers
 * allocate by those claims, and an allocation that fails ends the server
 * ({@code -XX:+ExitOnOutOfMemoryError}), so each must be refused before a
 * reader acts on it — at upload, by the probe, and again by the run.
 */
@DisplayName("image headers that claim too much")
class ImageHeaderGuardTest {

    /**
     * Far below what any of the files claims, far above what refusing one takes.
     */
    private static final long ALLOCATION_LIMIT = 32L * 1024 * 1024;

    /** Refused by the probe and by the run, without the claimed allocation. */
    private static String refused(byte[] file, String mimeType) {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long before = threads.getCurrentThreadAllocatedBytes();
        var atUpload = assertThrows(UnreadableDocumentException.class, () -> ImageSegmenter.probe(file, mimeType));
        var inTheRun = assertThrows(UnreadableDocumentException.class, () -> ImageSegmenter.segment(file, mimeType));
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;
        assertTrue(allocated < ALLOCATION_LIMIT, allocated + " bytes allocated");
        assertEquals(atUpload.getMessage(), inTheRun.getMessage());
        return atUpload.getMessage();
    }

    /**
     * A little-endian TIFF of one 16 × 16 strip with these fields, 400 bytes long.
     */
    private static byte[] tiff(long[]... changed) {
        long[][] fields = {{256, 4, 16}, {257, 4, 16}, {258, 3, 8}, {259, 3, 1}, {262, 3, 1}, {273, 4, 140}, {277, 3, 1}, {278, 4, 16},
                {279, 4, 256}};
        for (long[] change : changed) {
            for (int i = 0; i < fields.length; i++) {
                fields[i] = fields[i][0] == change[0] ? change : fields[i];
            }
        }
        ByteBuffer tiff = ByteBuffer.allocate(400).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) fields.length);
        for (long[] field : fields) {
            tiff.putShort((short) field[0]).putShort((short) field[1]).putInt(field.length > 3 ? (int) field[3] : 1).putInt((int) field[2]);
        }
        return tiff.array();
    }

    @Test
    @DisplayName("the 400-byte TIFF that ended the server: a strip of 2 GiB in a file of 400 bytes")
    void evilTiff() throws IOException {
        byte[] evil;
        try (InputStream in = getClass().getResourceAsStream("/fixtures/ingestion/evil.tif")) {
            evil = in.readAllBytes();
        }
        String refusal = refused(evil, "image/tiff");
        assertTrue(refusal.contains("more data than the file holds"), refusal);
    }

    @Test
    @DisplayName("the same file with its strip size under another tag: a length the reader falls back to must be refused as well")
    void sizeUnderAnotherTag() throws IOException {
        byte[] renumbered;
        try (InputStream in = getClass().getResourceAsStream("/fixtures/ingestion/t514.tif")) {
            renumbered = in.readAllBytes();
        }
        assertTrue(refused(renumbered, "image/tiff").contains("does not state"));
    }

    @Test
    @DisplayName("whatever tag and type a size is stated under, no TIFF makes its reader allocate by it")
    void anyTagMayClaimAnything() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int tag = 254; tag < 540; tag++) {
            for (int type : new int[]{3, 4, 13}) {
                for (long value : new long[]{0, 30, 0x7FFFFF00L}) {
                    for (int compression : new int[]{1, 2, 5, 8, 32773}) {
                        // One of the entries becomes this one: the file is then short of a field and
                        // has
                        // another one in its place.
                        for (int replaced : new int[]{8, 7, 2}) {
                            byte[] file = tiff(new long[]{259, 3, compression});
                            ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).putShort(10 + replaced * 12, (short) tag)
                                    .putShort(12 + replaced * 12, (short) type).putInt(18 + replaced * 12, (int) value);
                            long before = threads.getCurrentThreadAllocatedBytes();
                            try {
                                ImageSegmenter.segment(file, "image/tiff");
                            } catch (UnreadableDocumentException e) {
                                // Refused is as good as read.
                            }
                            long allocated = threads.getCurrentThreadAllocatedBytes() - before;
                            assertTrue(allocated < ALLOCATION_LIMIT, "tag " + tag + ", type " + type + ", value " + value + ": " + allocated);
                        }
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("fields EDDI does not read are not passed on, and do not stop a file from being read")
    void unknownFieldsAreLeftOut() throws IOException {
        byte[] tiff = written("tiff", "Deflate", new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB));
        byte[] shown = ImageHeaderGuard.forReader(tiff, "image/tiff").file();
        ByteBuffer file = ByteBuffer.wrap(shown).order(shown[0] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int directory = file.getInt(4);
        for (int i = 0; i < file.getShort(directory); i++) {
            int tag = file.getShort(directory + 2 + 12 * i) & 0xFFFF;
            assertTrue(tag >= 256 && tag <= 339 || tag == 530, "tag " + tag);
        }
    }

    @Test
    @DisplayName("the same TIFF with honest sizes is read")
    void honestTiff() {
        assertEquals(1, ImageSegmenter.segment(tiff(), "image/tiff").size());
    }

    @ParameterizedTest
    @CsvSource({
            // Sizes of the lookup table a reader builds: 2^30 entries.
            "258, 3, 30, 1, bits a sample",
            // A JPEG strip has a size of its own.
            "259, 3, 7, 1, JPEG", "259, 3, 6, 1, JPEG",
            "277, 3, 1000, 1, samples a pixel",
            // A list of two billion strips, and one that is not in the file.
            "279, 4, 8, 2000000000, claims more", "273, 4, 399, 2, claims more",
            "259, 99, 1, 1, claims more"})
    @DisplayName("other claims a TIFF reader would act on are refused")
    void otherTiffClaims(long tag, long type, long value, long count, String reason) {
        String refusal = refused(tiff(new long[]{tag, type, value, count}), "image/tiff");
        assertTrue(refusal.contains(reason), refusal);
    }

    @Test
    @DisplayName("a TIFF that states a field twice is refused: two readers could each believe another one")
    void fieldStatedTwice() {
        byte[] twice = tiff();
        // The entry of RowsPerStrip (278), the eighth, becomes a second
        // StripByteCounts.
        ByteBuffer.wrap(twice).order(ByteOrder.LITTLE_ENDIAN).putShort(10 + 7 * 12, (short) 279);
        assertTrue(refused(twice, "image/tiff").contains("twice"));
    }

    @Test
    @DisplayName("a BMP that wraps a JPEG or PNG of any claimed length is refused")
    void embeddedBmp() {
        for (int compression : new int[]{4, 5}) {
            byte[] bmp = Arrays.copyOf(ImageSegmenterTest.bmpHeader(16, 16), 200);
            ByteBuffer header = ByteBuffer.wrap(bmp).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(30, compression).putInt(34, 0x7FFFFF00);
            assertTrue(refused(bmp, "image/bmp").contains("another image"));
        }
    }

    @Test
    @DisplayName("an image one pixel high and a hundred million wide is refused: its rows alone take gigabytes")
    void oneEndlessRow() {
        String refusal = refused(ImageSegmenterTest.pngHeader(100_000_000, 1, 16, 6), "image/png");
        assertTrue(refusal.contains(" MB"), refusal);
        refused(ImageSegmenterTest.tiffHeader(100_000_000, 1), "image/tiff");
    }

    @Test
    @DisplayName("a JPEG of hundreds of scans is refused: each goes over the whole image, in native code")
    void manyScans() throws IOException {
        byte[] jpeg = written("jpg", null, new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB));
        int scan = 0;
        for (int i = 2; (jpeg[i + 1] & 0xFF) != 0xDA; i += 2 + ((jpeg[i + 2] & 0xFF) << 8 | jpeg[i + 3] & 0xFF)) {
            scan = i + 2 + ((jpeg[i + 2] & 0xFF) << 8 | jpeg[i + 3] & 0xFF);
        }
        byte[] data = Arrays.copyOfRange(jpeg, scan, jpeg.length - 2);
        ByteArrayOutputStream many = new ByteArrayOutputStream();
        many.write(jpeg, 0, scan);
        for (int i = 0; i <= JpegCoefficients.MAX_SCANS; i++) {
            many.write(data);
        }
        many.write(jpeg, jpeg.length - 2, 2);

        assertTrue(refused(many.toByteArray(), "image/jpeg").contains("passes"));
        assertEquals(1, ImageSegmenter.segment(jpeg, "image/jpeg").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "Deflate", "ZLib", "LZW", "PackBits", "CCITT T.4", "CCITT T.6", "CCITT RLE"})
    @DisplayName("ordinary TIFFs are read, whatever they are compressed with")
    void ordinaryTiffs(String compression) throws IOException {
        boolean fax = compression.startsWith("CCITT");
        BufferedImage picture = new BufferedImage(200, 120, fax ? BufferedImage.TYPE_BYTE_BINARY : BufferedImage.TYPE_INT_RGB);
        picture.setRGB(20, 10, Color.WHITE.getRGB());

        byte[] tiff = written("tiff", "none".equals(compression) ? null : compression, picture);

        assertEquals(200, ImageSegmenter.probe(tiff, "image/tiff").width());
        BufferedImage read = ImageIO.read(new ByteArrayInputStream(ImageSegmenter.segment(tiff, "image/tiff").getFirst().bytes()));
        assertEquals(Color.WHITE.getRGB(), read.getRGB(20, 10));
        assertEquals(Color.BLACK.getRGB(), read.getRGB(21, 10));
    }

    @Test
    @DisplayName("a 16-bit TIFF is read")
    void deepTiff() throws IOException {
        byte[] tiff = written("tiff", "Deflate", new BufferedImage(300, 200, BufferedImage.TYPE_USHORT_GRAY));
        assertEquals(1, ImageSegmenter.segment(tiff, "image/tiff").size());
    }

    @Test
    @DisplayName("a decode past its time is stopped and refused")
    void decodeStopsInTime() throws IOException {
        byte[] png = written("png", null, new BufferedImage(2_000, 2_000, BufferedImage.TYPE_INT_RGB));
        var error = assertThrows(UnreadableDocumentException.class, () -> ImageSegmenter.segment(png, "image/png", Duration.ofNanos(1)));
        assertTrue(error.getMessage().contains("took too long"), error.getMessage());
    }

    private static byte[] written(String format, String compression, BufferedImage image) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName(format).next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (MemoryCacheImageOutputStream stream = new MemoryCacheImageOutputStream(out)) {
            writer.setOutput(stream);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (compression != null) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionType(compression);
            }
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
