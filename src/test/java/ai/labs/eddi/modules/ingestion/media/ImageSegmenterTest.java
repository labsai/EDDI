/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.modules.ingestion.extract.JpegCoefficients;
import ai.labs.eddi.modules.ingestion.extract.UnreadableDocumentException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("an image becomes the one segment it is embedded as")
public class ImageSegmenterTest {

    public static byte[] image(int width, int height, String format) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xFF0000);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    /** A PNG that declares a canvas in its header and carries no pixel data. */
    public static byte[] pngHeaderOnly(int width, int height) {
        ByteBuffer ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 2).put((byte) 0).put((byte) 0).put((byte) 0);
        ByteBuffer png = ByteBuffer.allocate(8 + 12 + 13 + 12);
        png.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        png.putInt(13).put("IHDR".getBytes(StandardCharsets.US_ASCII)).put(ihdr.array());
        CRC32 crc = new CRC32();
        crc.update("IHDR".getBytes(StandardCharsets.US_ASCII));
        crc.update(ihdr.array());
        png.putInt((int) crc.getValue());
        png.putInt(0).put("IEND".getBytes(StandardCharsets.US_ASCII));
        CRC32 end = new CRC32();
        end.update("IEND".getBytes(StandardCharsets.US_ASCII));
        png.putInt((int) end.getValue());
        return png.array();
    }

    /**
     * A PNG header of any depth and colour type, with an empty IDAT and no pixels.
     */
    public static byte[] pngHeader(int width, int height, int depth, int colorType) {
        ByteBuffer ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put((byte) depth).put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0);
        ByteBuffer png = ByteBuffer.allocate(8 + 25 + 12 + 12);
        png.put(new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        chunk(png, "IHDR", ihdr.array());
        chunk(png, "IDAT", new byte[0]);
        chunk(png, "IEND", new byte[0]);
        return png.array();
    }

    private static void chunk(ByteBuffer png, String type, byte[] data) {
        byte[] name = type.getBytes(StandardCharsets.US_ASCII);
        png.putInt(data.length).put(name).put(data);
        CRC32 crc = new CRC32();
        crc.update(name);
        crc.update(data);
        png.putInt((int) crc.getValue());
    }

    /**
     * A GIF whose screen and only image declare {@code width × height}, with no
     * pixels.
     */
    static byte[] gifHeader(int width, int height) {
        ByteBuffer gif = ByteBuffer.allocate(6 + 7 + 10 + 3 + 1).order(ByteOrder.LITTLE_ENDIAN);
        gif.put("GIF89a".getBytes(StandardCharsets.US_ASCII));
        gif.putShort((short) width).putShort((short) height).put((byte) 0).put((byte) 0).put((byte) 0);
        gif.put((byte) 0x2C).putShort((short) 0).putShort((short) 0).putShort((short) width)
                .putShort((short) height).put((byte) 0);
        gif.put((byte) 2).put((byte) 0).put((byte) 0);
        gif.put((byte) 0x3B);
        return gif.array();
    }

    /** A 24-bit BMP header declaring {@code width × height}, with no pixels. */
    static byte[] bmpHeader(int width, int height) {
        ByteBuffer bmp = ByteBuffer.allocate(54).order(ByteOrder.LITTLE_ENDIAN);
        bmp.put((byte) 'B').put((byte) 'M').putInt(54).putInt(0).putInt(54);
        bmp.putInt(40).putInt(width).putInt(height).putShort((short) 1).putShort((short) 24).putInt(0).putInt(0)
                .putInt(2835).putInt(2835).putInt(0).putInt(0);
        return bmp.array();
    }

    /**
     * A grey 8-bit TIFF whose IFD declares {@code width × height}, with no pixels.
     */
    static byte[] tiffHeader(int width, int height) {
        return tiffHeader(width, height, height);
    }

    static byte[] tiffHeader(int width, int height, int rowsPerStrip) {
        int[][] entries = {{256, 4, width}, {257, 4, height}, {258, 3, 8}, {259, 3, 1}, {262, 3, 1},
                {273, 4, 0}, {277, 3, 1}, {278, 4, rowsPerStrip}, {279, 4, 0}};
        ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + entries.length * 12 + 4).order(ByteOrder.LITTLE_ENDIAN);
        tiff.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8);
        tiff.putShort((short) entries.length);
        for (int[] entry : entries) {
            tiff.putShort((short) entry[0]).putShort((short) entry[1]).putInt(1);
            if (entry[1] == 3) {
                tiff.putShort((short) entry[2]).putShort((short) 0);
            } else {
                tiff.putInt(entry[2]);
            }
        }
        tiff.putInt(0);
        return tiff.array();
    }

    /**
     * A JPEG of {@code width × height} with an EXIF APP1 naming {@code orientation}
     * and a GPS-ish payload.
     */
    static byte[] jpegWithExif(int width, int height, int orientation) throws IOException {
        byte[] jpeg = image(width, height, "jpg");
        ByteBuffer tiff = ByteBuffer.allocate(8 + 2 + 12 + 4).order(ByteOrder.BIG_ENDIAN);
        tiff.put((byte) 'M').put((byte) 'M').putShort((short) 42).putInt(8).putShort((short) 1);
        tiff.putShort((short) 0x0112).putShort((short) 3).putInt(1).putShort((short) orientation).putShort((short) 0);
        tiff.putInt(0);
        byte[] payload = concat("Exif\0\0".getBytes(StandardCharsets.US_ASCII), tiff.array(),
                "GPSLatitude 48.2082".getBytes(StandardCharsets.US_ASCII));
        ByteBuffer app1 = ByteBuffer.allocate(4 + payload.length);
        app1.put((byte) 0xFF).put((byte) 0xE1).putShort((short) (payload.length + 2)).put(payload);
        return concat(new byte[]{jpeg[0], jpeg[1]}, app1.array(), Arrays.copyOfRange(jpeg, 2, jpeg.length));
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static boolean contains(byte[] haystack, String needle) {
        return new String(haystack, StandardCharsets.ISO_8859_1).contains(needle);
    }

    /** A one-colour JPEG, progressive or baseline. */
    static byte[] largeJpeg(int width, int height, boolean progressive) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        var out = new ByteArrayOutputStream();
        try (var stream = new MemoryCacheImageOutputStream(out)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (progressive) {
                param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            }
            writer.setOutput(stream);
            writer.write(null, new IIOImage(new BufferedImage(width, height, BufferedImage.TYPE_3BYTE_BGR), null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    @Test
    @DisplayName("a progressive JPEG is refused when the full-size data its decoder keeps is over the limit; a baseline one of that size is read")
    void progressiveJpegIsCountedInFull() throws IOException {
        var refused = assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.probe(largeJpeg(6_200, 6_200, true), "image/jpeg"));
        assertTrue(refused.getMessage().contains("baseline"), refused.getMessage());

        assertEquals(6_200, ImageSegmenter.probe(largeJpeg(6_200, 6_200, false), "image/jpeg").width());
        assertEquals(4_000, ImageSegmenter.probe(largeJpeg(4_000, 3_000, true), "image/jpeg").width(),
                "an ordinary progressive photo is read");
    }

    @Test
    @DisplayName("what a JPEG decoder keeps: nothing for one interleaved scan, every component's blocks otherwise")
    void jpegCoefficients() throws IOException {
        byte[] baseline = largeJpeg(160, 160, false);
        assertEquals(0, JpegCoefficients.bytes(baseline, 160, 160));
        // Colour is stored at half the resolution both ways: 1.5 samples a pixel.
        assertEquals(160 * 160 * 3, JpegCoefficients.bytes(largeJpeg(160, 160, true), 160, 160));

        // The same frame, its first scan naming one component of three.
        byte[] separate = baseline.clone();
        int scan = new String(separate, StandardCharsets.ISO_8859_1).indexOf("\u00FF\u00DA");
        separate[scan + 4] = 1;
        assertEquals(160 * 160 * 3, JpegCoefficients.bytes(separate, 160, 160));

        assertEquals(160 * 160 * 8, JpegCoefficients.bytes(new byte[]{(byte) 0xFF, (byte) 0xD8}, 160, 160),
                "headers that cannot be followed count as the most");
        assertEquals(192 * 192 * 8, JpegCoefficients.bytes(new byte[]{(byte) 0xFF, (byte) 0xD8}, 161, 162),
                "padded to whole units, as the decoder pads them");

        // Four components of 65,000 by 258 pixels: under the limit without the padding,
        // over it with it. Its first scan lies past the part that was read.
        byte[] truncated = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC2, 0, 20, 8, 1, 2, (byte) 0xFD, (byte) 0xE8, 4, 1, 0x11, 0, 2, 0x11, 0,
                3,
                0x11, 0, 4, 0x11, 0, (byte) 0xFF, (byte) 0xE1, (byte) 0xFF, (byte) 0xF0};
        assertTrue(65_000L * 258 * 8 < JpegCoefficients.MAX_BYTES);
        assertTrue(JpegCoefficients.bytes(truncated, 65_000, 258) > JpegCoefficients.MAX_BYTES);
    }

    @Test
    @DisplayName("a PNG's compressed text is not decompressed: a damaged one does not matter")
    void compressedTextIsSkipped() throws IOException {
        byte[] png = image(40, 30, "png");
        ByteBuffer text = ByteBuffer.allocate(png.length + 12 + 12);
        text.put(png, 0, 33);
        chunk(text, "zTXt", "Comment\0\0bad".getBytes(StandardCharsets.ISO_8859_1));
        text.put(png, 33, png.length - 33);
        byte[] file = Arrays.copyOf(text.array(), text.position());

        assertEquals("image/png", ImageSegmenter.segment(file, "image/png").getFirst().mimeType());
    }

    @Test
    @DisplayName("a PNG is re-encoded as PNG, its metadata chunks dropped")
    void pngReencodedWithoutMetadata() throws IOException {
        byte[] png = image(40, 30, "png");
        // A text chunk such as a camera or an editor writes, before IEND.
        ByteBuffer text = ByteBuffer.allocate(png.length + 12 + 20);
        text.put(png, 0, png.length - 12);
        chunk(text, "tEXt", "Comment\0secret-note".getBytes(StandardCharsets.ISO_8859_1));
        text.put(png, png.length - 12, 12);
        MediaSegment segment = ImageSegmenter.segment(text.array(), "image/png").getFirst();

        assertEquals("image/png", segment.mimeType());
        assertFalse(contains(segment.bytes(), "secret-note"));
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(segment.bytes()));
        assertEquals(40, sent.getWidth());
        assertEquals("whole", segment.locator().id());
        assertEquals("doc-1#whole", segment.segmentId("doc-1"));
    }

    @Test
    @DisplayName("a JPEG loses its EXIF and GPS data, and an EXIF rotation is applied to the pixels")
    void exifStrippedAndOrientationApplied() throws IOException {
        byte[] jpeg = jpegWithExif(40, 20, 6);
        assertTrue(contains(jpeg, "GPSLatitude"), "the fixture carries it");

        MediaSegment segment = ImageSegmenter.segment(jpeg, "image/jpeg").getFirst();

        assertFalse(contains(segment.bytes(), "Exif"));
        assertFalse(contains(segment.bytes(), "GPSLatitude"));
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(segment.bytes()));
        assertEquals(20, sent.getWidth(), "rotated a quarter turn");
        assertEquals(40, sent.getHeight());
    }

    @Test
    @DisplayName("the probe reads the header only")
    void probe() {
        var info = ImageSegmenter.probe(pngHeader(1200, 800, 8, 6), "image/png");
        assertEquals(1200, info.width());
        assertEquals(800, info.height());
        assertEquals(32, info.bitsPerPixel());
    }

    @Test
    @DisplayName("a file that says PNG and decodes as something else is refused")
    void formatMustMatch() throws IOException {
        var error = assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.probe(image(4, 4, "png"), "image/jpeg"));
        assertTrue(error.getMessage().contains("decodes as png"), error.getMessage());
    }

    @Test
    @DisplayName("a deep-sample PNG under the pixel cap is refused by the decoded size, before decoding")
    void deepSamplePngBomb() {
        // 6000 × 6000 is 36 MP, under the pixel cap; at 16-bit RGBA it decodes to 288
        // MB.
        var error = assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.segment(pngHeader(6000, 6000, 16, 6), "image/png"));
        assertTrue(error.getMessage().contains(" MB"), error.getMessage());
    }

    @Test
    @DisplayName("the probe refuses by the same decoded size, so an upload is not accepted to fail in every run")
    void probeChecksDecodedSize() {
        assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.probe(pngHeader(6000, 6000, 16, 6), "image/png"));
    }

    @Test
    @DisplayName("a TIFF in one strip counts that strip at full size: its reader decodes it whole before subsampling")
    void tiffStripIsCounted() {
        // 12,000 × 10,000 grey is above the pixel cap; 9,900 × 9,900 is under it, and
        // subsampled by three it is far under 128 MB without its 98 MB strip.
        var error = assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.probe(tiffHeader(9_900, 9_900), "image/tiff"));
        assertTrue(error.getMessage().contains(" MB"), error.getMessage());
    }

    @Test
    @DisplayName("a TIFF strip declaring more rows than the image has counts the image's rows")
    void tiffStripIsClippedToTheImage() {
        assertEquals(3_000, ImageSegmenter.probe(tiffHeader(3_000, 2_000, 65_535), "image/tiff").width());
    }

    @Test
    @DisplayName("GIF, BMP and TIFF headers declaring gigapixels are refused from the header")
    void otherFormatBombs() {
        for (var bomb : Map.of("image/gif", gifHeader(60_000, 60_000), "image/bmp",
                bmpHeader(12_000, 12_000), "image/tiff", tiffHeader(30_000, 30_000)).entrySet()) {
            var error = assertThrows(UnreadableDocumentException.class,
                    () -> ImageSegmenter.segment(bomb.getValue(), bomb.getKey()), bomb.getKey());
            // The JDK's BMP reader refuses a header whose canvas the file cannot hold
            // before
            // EDDI's own cap is asked; either way nothing was decoded.
            assertTrue(error.getMessage().contains("megapixels")
                    || "image/bmp".equals(bomb.getKey()) && error.getMessage().contains("Invalid width/height"),
                    bomb.getKey() + ": " + error.getMessage());
        }
    }

    @Test
    @DisplayName("a GIF or BMP is converted to PNG, the type the provider embeds")
    void converted() throws IOException {
        assertEquals("image/png", ImageSegmenter.segment(image(10, 10, "gif"), "image/gif").getFirst().mimeType());
        assertEquals("image/png", ImageSegmenter.segment(image(10, 10, "bmp"), "image/bmp").getFirst().mimeType());
    }

    @Test
    @DisplayName("an image over 3072 px on its long edge is downscaled and sent as JPEG")
    void downscaled() throws IOException {
        MediaSegment segment = ImageSegmenter.segment(image(4000, 100, "png"), "image/png").getFirst();
        assertEquals("image/jpeg", segment.mimeType());
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(segment.bytes()));
        assertEquals(ImageSegmenter.MAX_EDGE, sent.getWidth());
    }

    @Test
    @DisplayName("a header declaring 50k × 50k is refused before anything is decoded")
    void decompressionBombRefused() {
        var error = assertThrows(UnreadableDocumentException.class,
                () -> ImageSegmenter.segment(pngHeaderOnly(50_000, 50_000), "image/png"));
        assertTrue(error.getMessage().contains("megapixels"), error.getMessage());
    }

    @Test
    @DisplayName("damaged bytes are refused as unreadable, not thrown as a crash")
    void damagedRefused() {
        byte[] truncated = new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0, 0};
        assertThrows(UnreadableDocumentException.class, () -> ImageSegmenter.segment(truncated, "image/png"));
    }

    @Test
    @DisplayName("media types come from the signature, never the name")
    void detectedFromBytes() throws IOException {
        assertEquals("image/png", MediaTypes.detect(image(2, 2, "png")));
        assertEquals("image/jpeg", MediaTypes.detect(image(2, 2, "jpg")));
        assertNull(MediaTypes.detect("%PDF-1.7 not an image".getBytes(StandardCharsets.US_ASCII)));
    }
}
