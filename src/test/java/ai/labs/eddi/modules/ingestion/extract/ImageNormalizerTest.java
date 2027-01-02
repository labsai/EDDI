/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Encoded;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Reason;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Refused;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Result;
import ai.labs.eddi.modules.ingestion.extract.PdfImageCollector.Placement;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ImageNormalizer — pass-through, re-encode, downscale")
class ImageNormalizerTest {

    private static final ImageNormalizer NORMALIZER = new ImageNormalizer();

    /**
     * Opens the PDF with a budget armed, collects every image of its pages and
     * normalizes each with {@code normalize}.
     */
    static List<Result> normalizeAll(byte[] pdf, long maxDecodedBytes, Function<Placement, Result> normalize)
            throws IOException {
        try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(maxDecodedBytes)) {
            return PdfImageCollector
                    .collect(document, 1, document.getNumberOfPages(), null, Instant.now().plusSeconds(60)).images()
                    .stream().map(normalize).toList();
        }
    }

    static List<Result> normalizeAll(byte[] pdf, ImageLimits limits) throws IOException {
        return normalizeAll(pdf, ExtractionLimits.defaults().maxDecodedBytes(),
                placement -> NORMALIZER.normalize(placement, limits, Instant.now().plusSeconds(60)));
    }

    private static BufferedImage read(Encoded encoded) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(encoded.bytes()));
    }

    @Nested
    @DisplayName("what comes out")
    class Output {

        @Test
        @DisplayName("an RGB JPEG passes through byte for byte, undecoded")
        void passThrough() throws IOException {
            Decoder decoder = mock(Decoder.class);
            var normalizer = new ImageNormalizer(decoder::decode);

            List<Result> results = normalizeAll(PdfFixtures.withImages(2), ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60)));

            var photo = assertInstanceOf(Encoded.class, results.get(1));
            assertTrue(photo.passThrough());
            assertEquals("image/jpeg", photo.mimeType());
            assertArrayEquals(PdfFixtures.photoJpeg(), photo.bytes());
            assertEquals(PdfFixtures.PHOTO_WIDTH, photo.width());
            assertEquals(PdfFixtures.PHOTO_HEIGHT, photo.height());
        }

        @Test
        @DisplayName("a JPEG of hundreds of scans is neither passed on nor decoded to make it smaller")
        void manyScans() {
            byte[] jpeg = PdfFixtures.photoJpeg();
            int data = 2;
            while ((jpeg[data + 1] & 0xFF) != 0xDA) {
                data += 2 + ((jpeg[data + 2] & 0xFF) << 8 | jpeg[data + 3] & 0xFF);
            }
            var many = new ByteArrayOutputStream();
            many.write(jpeg, 0, data);
            for (int i = 0; i <= JpegCoefficients.MAX_SCANS; i++) {
                many.write(jpeg, data, jpeg.length - data - 2);
            }
            many.write(jpeg, jpeg.length - 2, 2);

            assertTrue(ImageNormalizer.shrinkToFit(jpeg, jpeg.length, 40_000_000).isPresent());
            assertTrue(ImageNormalizer.shrinkToFit(many.toByteArray(), jpeg.length, 40_000_000).isEmpty());
            assertFalse(JpegCoefficients.tooManyScans(jpeg));
            assertTrue(JpegCoefficients.tooManyScans(many.toByteArray()));

            var followed = new ByteArrayOutputStream();
            followed.writeBytes(jpeg);
            followed.writeBytes(many.toByteArray());
            assertFalse(JpegCoefficients.tooManyScans(followed.toByteArray()), "what is behind the image is not part of it");
        }

        @Test
        @DisplayName("a Flate image and an inline image are decoded and re-encoded as PNG")
        void flateAndInline() throws IOException {
            List<Result> results = normalizeAll(PdfFixtures.withImages(2), null);

            var flate = assertInstanceOf(Encoded.class, results.get(2));
            assertEquals("image/png", flate.mimeType());
            assertFalse(flate.passThrough());
            BufferedImage decoded = read(flate);
            assertEquals(32, decoded.getWidth());
            assertEquals(32, decoded.getHeight());

            var inline = assertInstanceOf(Encoded.class, results.get(3));
            assertEquals("image/png", inline.mimeType());
            assertEquals(4, read(inline).getWidth());
            assertEquals(0x80, read(inline).getRGB(1, 1) & 0xFF);
        }

        @Test
        @DisplayName("only a plain gray or RGB, 8-bit baseline or progressive JPEG passes through; anything that would look different is decoded")
        void passThroughAllowList() throws IOException {
            byte[] photo = PdfFixtures.photoJpeg();
            String size = "/Width 64 /Height 48 /BitsPerComponent 8 ";
            var cases = new LinkedHashMap<String, byte[]>();
            cases.put("DeviceN of three", PdfFixtures.singleImage(size + "/ColorSpace [/DeviceN [/a /b /c] /DeviceRGB null]",
                    photo, "/DCTDecode"));
            // PDFBox calibrates it on decode; the JPEG that would be passed on carries none
            cases.put("CalRGB", PdfFixtures.singleImage(size + "/ColorSpace [/CalRGB <</WhitePoint [1 1 1] /Gamma [1 2 3]>>]",
                    photo, "/DCTDecode"));
            cases.put("abbreviated colour space and bit depth on an XObject",
                    PdfFixtures.singleImage("/Width 64 /Height 48 /BPC 8 /CS [/CalRGB <</WhitePoint [1 1 1] /Gamma [1 2 3]>>]",
                            photo, "/DCTDecode"));
            cases.put("Lab", PdfFixtures.singleImage(size + "/ColorSpace [/Lab <<>>]", photo, "/DCTDecode"));
            cases.put("decode parameters", PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB"
                    + " /DecodeParms <</ColorTransform 0>>", photo, "/DCTDecode"));
            cases.put("abbreviated decode parameters", PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB"
                    + " /DP <</ColorTransform 0>>", photo, "/DCTDecode"));
            cases.put("12-bit", PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB",
                    PdfFixtures.patchFrame(photo, 0xC0, 12, 64, 48), "/DCTDecode"));
            cases.put("lossless", PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB",
                    PdfFixtures.patchFrame(photo, 0xC3, 8, 64, 48), "/DCTDecode"));
            cases.put("Decode array", PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB /Decode [1 0 1 0 1 0]",
                    photo, "/DCTDecode"));
            for (var entry : cases.entrySet()) {
                Decoder decoder = mock(Decoder.class);
                when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB));
                var normalizer = new ImageNormalizer(decoder::decode);

                Result result = normalizeAll(entry.getValue(), ExtractionLimits.defaults().maxDecodedBytes(),
                        placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

                assertFalse(assertInstanceOf(Encoded.class, result, entry.getKey()).passThrough(), entry.getKey());
            }
            byte[] plainRgb = PdfFixtures.singleImage(size + "/ColorSpace /DeviceRGB", photo, "/DCTDecode");
            assertTrue(assertInstanceOf(Encoded.class, normalizeAll(plainRgb, null).getFirst()).passThrough());
        }

        @Test
        @DisplayName("a JPEG whose frame header follows 130 KB of APP segments is still read and passed through")
        void frameHeaderPastLargeAppSegments() throws IOException {
            byte[] camera = PdfFixtures.withAppSegments(PdfFixtures.photoJpeg(), 2, 65_000);
            byte[] pdf = PdfFixtures.singleImage("/Width 64 /Height 48 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                    camera, "/DCTDecode");

            var encoded = assertInstanceOf(Encoded.class, normalizeAll(pdf, null).getFirst());

            assertTrue(encoded.passThrough());
            assertArrayEquals(camera, encoded.bytes());
        }

        @Test
        @DisplayName("a JPEG after one line feed, which PDFBox skips, is decoded rather than refused or passed through")
        void leadingLineFeed() throws IOException {
            byte[] photo = PdfFixtures.photoJpeg();
            byte[] fed = new byte[photo.length + 1];
            fed[0] = 0x0A;
            System.arraycopy(photo, 0, fed, 1, photo.length);
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB));
            var normalizer = new ImageNormalizer(decoder::decode);
            byte[] pdf = PdfFixtures.singleImage("/Width 64 /Height 48 /BitsPerComponent 8 /ColorSpace /DeviceRGB", fed,
                    "/DCTDecode");

            Result result = normalizeAll(pdf, ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

            assertFalse(assertInstanceOf(Encoded.class, result).passThrough());
        }

        @Test
        @DisplayName("an inline JPEG passes through without the whitespace PDFBox keeps before EI")
        void inlinePassThrough() throws IOException {
            byte[] pdf = PdfFixtures.inlineRaw("/W 64 /H 48 /CS /RGB /BPC 8 /F /DCT", PdfFixtures.photoJpeg());

            var encoded = assertInstanceOf(Encoded.class, normalizeAll(pdf, null).getFirst());

            assertTrue(encoded.passThrough());
            assertArrayEquals(PdfFixtures.photoJpeg(), encoded.bytes());
        }

        @Test
        @DisplayName("a CMYK JPEG is decoded, not passed through, and re-encoded as an RGB JPEG")
        void cmyk() throws IOException {
            List<Result> results = normalizeAll(PdfFixtures.withImages(2), null);

            var cmyk = assertInstanceOf(Encoded.class, results.get(6));
            assertFalse(cmyk.passThrough());
            assertEquals("image/jpeg", cmyk.mimeType());
            assertEquals(3, ImageNormalizer.JpegHeader.read(cmyk.bytes()).components());
            assertEquals(40, read(cmyk).getWidth());
        }

        @Test
        @DisplayName("a JPEG declared RGB that is really CMYK is decoded, not passed through")
        void mislabelledJpeg() throws IOException {
            byte[] pdf = PdfFixtures.singleImage("/Width 40 /Height 30 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                    PdfFixtures.cmykJpeg(), "/DCTDecode");

            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB));
            var normalizer = new ImageNormalizer(decoder::decode);

            Result result = normalizeAll(pdf, ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

            assertFalse(assertInstanceOf(Encoded.class, result).passThrough());
            verify(decoder).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a large image is decoded subsampled and scaled to the longest edge")
        void downscale() throws IOException {
            byte[] pdf = PdfFixtures.singleImage("/Width 3000 /Height 1000 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    PdfFixtures.deflate(new byte[3000 * 1000]), "/FlateDecode");

            var encoded = assertInstanceOf(Encoded.class,
                    normalizeAll(pdf, ImageLimits.defaults().withMaxEdgePx(400)).getFirst());

            assertEquals(400, encoded.width());
            assertEquals(133, encoded.height());
            assertEquals(400, read(encoded).getWidth());
        }

        @Test
        @DisplayName("a large image is decoded subsampled, so its raster is built near the target size")
        void subsampledDecode() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(429, 143, BufferedImage.TYPE_INT_RGB));
            var normalizer = new ImageNormalizer(decoder::decode);
            byte[] pdf = PdfFixtures.singleImage("/Width 3000 /Height 1000 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    PdfFixtures.deflate(new byte[3000 * 1000]), "/FlateDecode");

            normalizeAll(pdf, ExtractionLimits.defaults().maxDecodedBytes(), placement -> normalizer.normalize(placement,
                    ImageLimits.defaults().withMaxEdgePx(400), Instant.now().plusSeconds(60)));

            // 3,000 / 400: every 7th sample, 429 × 143, then scaled to 400 × 133
            verify(decoder).decode(any(), eq(7));
        }

        @Test
        @DisplayName("a JPEG larger than the longest edge is re-encoded, not passed through")
        void largeJpegIsNotPassedThrough() throws IOException {
            var encoded = assertInstanceOf(Encoded.class,
                    normalizeAll(PdfFixtures.withImages(2), ImageLimits.defaults().withMaxEdgePx(32)).get(1));

            assertFalse(encoded.passThrough());
            assertEquals(32, encoded.width());
            assertEquals(24, encoded.height());
        }

        @Test
        @DisplayName("an image that will not fit the byte cap even shrunk is refused, not sent")
        void tooLarge() throws IOException {
            var limits = new ImageLimits(0, 0, 40, 0, 0);

            Result result = normalizeAll(PdfFixtures.withImages(2), limits).get(2);

            assertEquals(Reason.TOO_LARGE, assertInstanceOf(Refused.class, result).reason());
        }
    }

    @Nested
    @DisplayName("what is refused")
    class Refusals {

        @Test
        @DisplayName("JPEG 2000, symbol-coded JBIG2 and JBIG2 behind another filter are refused before PDFBox is asked anything")
        void unsupportedCodecs() throws IOException {
            // 64 zero bytes read as JBIG2 are a symbol dictionary (segment type 0)
            for (String filter : List.of("/JBIG2Decode", "[/FlateDecode /JBIG2Decode]", "/JPXDecode",
                    "[/FlateDecode /JPXDecode]")) {
                Decoder decoder = mock(Decoder.class);
                var normalizer = new ImageNormalizer(decoder::decode);
                byte[] pdf = PdfFixtures.singleImage("/Width 8 /Height 8 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                        new byte[64], filter);

                Result result = normalizeAll(pdf, ExtractionLimits.defaults().maxDecodedBytes(),
                        placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

                assertEquals(Reason.UNSUPPORTED_FORMAT, assertInstanceOf(Refused.class, result).reason(), filter);
                verify(decoder, never()).decode(any(), anyInt());
            }
        }

        @Test
        @DisplayName("a progressive JPEG whose decoder would keep too much is refused undecoded; a baseline one of that size is decoded")
        void progressiveJpegOverTheLimit() throws IOException {
            for (boolean progressive : List.of(true, false)) {
                Decoder decoder = mock(Decoder.class);
                when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB));
                var normalizer = new ImageNormalizer(decoder::decode);
                byte[] pdf = PdfFixtures.singleImage("/Width 7000 /Height 7000 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                        jpegDeclaring(7000, progressive), "/DCTDecode");

                Result result = normalizeAll(pdf, 1L << 30, placement -> normalizer.normalize(placement,
                        new ImageLimits(100_000_000, 400, 0, 0, 0), Instant.now().plusSeconds(60))).getFirst();

                if (progressive) {
                    assertEquals(Reason.OVER_BUDGET, assertInstanceOf(Refused.class, result).reason());
                    verify(decoder, never()).decode(any(), anyInt());
                } else {
                    assertInstanceOf(Encoded.class, result);
                    verify(decoder).decode(any(), anyInt());
                }
            }
        }

        /** A small JPEG whose frame header declares {@code edge} × {@code edge}. */
        private static byte[] jpegDeclaring(int edge, boolean progressive) throws IOException {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            var out = new ByteArrayOutputStream();
            try (var stream = new MemoryCacheImageOutputStream(out)) {
                ImageWriteParam param = writer.getDefaultWriteParam();
                if (progressive) {
                    param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
                }
                writer.setOutput(stream);
                writer.write(null, new IIOImage(new BufferedImage(16, 16, BufferedImage.TYPE_3BYTE_BGR), null, null), param);
            } finally {
                writer.dispose();
            }
            byte[] jpeg = out.toByteArray();
            int frame = new String(jpeg, StandardCharsets.ISO_8859_1).indexOf(progressive ? "\u00FF\u00C2" : "\u00FF\u00C0");
            ByteBuffer.wrap(jpeg).putShort(frame + 5, (short) edge).putShort(frame + 7, (short) edge);
            return jpeg;
        }

        @Test
        @DisplayName("data PDFBox cannot decode costs that image, not the document")
        void undecodable() throws IOException {
            byte[] pdf = PdfFixtures.singleImage("/Width 8 /Height 8 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    "not a JPEG at all".getBytes(StandardCharsets.US_ASCII), "/DCTDecode");

            Result result = normalizeAll(pdf, null).getFirst();

            assertEquals(Reason.UNDECODABLE, assertInstanceOf(Refused.class, result).reason());
        }

        @Test
        @DisplayName("an inline image over the inline cap is listed without its bytes and refused")
        void inlineTooLarge() throws IOException {
            byte[] pdf = PdfFixtures.inlineImage(PdfImageCollector.MAX_INLINE_BYTES + 1, 1);

            Result result = normalizeAll(pdf, null).getFirst();

            assertEquals(Reason.INLINE_TOO_LARGE, assertInstanceOf(Refused.class, result).reason());
        }

        @Test
        @DisplayName("an inline image well within the inline cap keeps its bytes and is decoded")
        void inlineAtTheCap() throws IOException {
            byte[] pdf = PdfFixtures.inlineImage(PdfImageCollector.MAX_INLINE_BYTES / 1024, 1023);

            assertInstanceOf(Encoded.class, normalizeAll(pdf, null).getFirst());
        }

        @Test
        @DisplayName("without an armed decode budget nothing is decoded")
        void noBudget() throws IOException {
            try (PDDocument document = Loader.loadPDF(PdfFixtures.withImages(2))) {
                Placement photo;
                try (var budget = PdfDecodeBudget.open(1 << 20)) {
                    photo = PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60)).images()
                            .get(2);
                }
                assertThrows(IllegalStateException.class,
                        () -> NORMALIZER.normalize(photo, null, Instant.now().plusSeconds(60)));
            }
        }

        @Test
        @DisplayName("past the deadline the document is refused")
        void deadline() throws IOException {
            try (PDDocument document = Loader.loadPDF(PdfFixtures.withImages(2));
                    var budget = PdfDecodeBudget.open(1 << 20)) {
                Placement flate = PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60))
                        .images().get(2);
                assertThrows(UnreadableDocumentException.class,
                        () -> NORMALIZER.normalize(flate, null, Instant.now().minusSeconds(1)));
            }
        }
    }

    @Nested
    @DisplayName("JBIG2")
    class Jbig2 {

        private static byte[] jbig2Pdf(byte[] stream, int width, int height) {
            return PdfFixtures.singleImage("/Width " + width + " /Height " + height
                    + " /BitsPerComponent 1 /ColorSpace /DeviceGray", stream, "/JBIG2Decode");
        }

        @Test
        @DisplayName("a generic-region JBIG2 image is decoded by the shipped plugin and re-encoded as PNG")
        void decodes() throws IOException {
            Result result = normalizeAll(jbig2Pdf(Jbig2Bytes.whitePage(16, 16), 16, 16), null).getFirst();

            Encoded encoded = assertInstanceOf(Encoded.class, result);
            assertEquals("image/png", encoded.mimeType());
            assertFalse(encoded.passThrough());
            BufferedImage image = read(encoded);
            assertEquals(16, image.getWidth());
            assertEquals(16, image.getHeight());
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(0xFFFFFF, image.getRGB(x, y) & 0xFFFFFF, "pixel " + x + "," + y);
                }
            }
        }

        @Test
        @DisplayName("a JBIG2 page larger than its dictionary declares is refused before the decoder is asked")
        void bombRefusedBeforeDecode() throws IOException {
            Decoder decoder = mock(Decoder.class);
            var normalizer = new ImageNormalizer(decoder::decode, () -> true);
            byte[] bomb = new Jbig2Bytes()
                    .segment(Jbig2Bytes.PAGE_INFORMATION, 1, Jbig2Bytes.pageInformation(100_000, 100_000, false))
                    .segment(Jbig2Bytes.IMMEDIATE_GENERIC_REGION, 1, Jbig2Bytes.regionInformation(100_000, 100_000, 0, 0))
                    .bytes();

            Result result = normalizeAll(jbig2Pdf(bomb, 16, 16), ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

            assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a guarded JBIG2 image reaches the decoder")
        void admittedReachesDecoder() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY));
            var normalizer = new ImageNormalizer(decoder::decode, () -> true);

            Result result = normalizeAll(jbig2Pdf(Jbig2Bytes.whitePage(16, 16), 16, 16),
                    ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

            assertInstanceOf(Encoded.class, result);
            verify(decoder).decode(any(), eq(1));
        }

        @Test
        @DisplayName("without a registered JBIG2 reader the image is unsupported, not an exception")
        void noReader() throws IOException {
            Decoder decoder = mock(Decoder.class);
            var normalizer = new ImageNormalizer(decoder::decode, () -> false);

            Result result = normalizeAll(jbig2Pdf(Jbig2Bytes.whitePage(16, 16), 16, 16),
                    ExtractionLimits.defaults().maxDecodedBytes(),
                    placement -> normalizer.normalize(placement, null, Instant.now().plusSeconds(60))).getFirst();

            assertEquals(Reason.UNSUPPORTED_FORMAT, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }
    }

    @Nested
    @DisplayName("the JPEG header")
    class Header {

        @Test
        @DisplayName("reads size and components from the frame header")
        void reads() {
            var header = ImageNormalizer.JpegHeader.read(PdfFixtures.photoJpeg());
            assertEquals(new ImageNormalizer.JpegHeader(PdfFixtures.PHOTO_WIDTH, PdfFixtures.PHOTO_HEIGHT, 3, 0xC0, 8, 0), header);
            assertEquals(4, ImageNormalizer.JpegHeader.read(PdfFixtures.cmykJpeg()).components());
        }

        @Test
        @DisplayName("anything that is not a JPEG with a frame reads as nothing, never throws")
        void garbage() {
            assertEquals(null, ImageNormalizer.JpegHeader.read(new byte[0]));
            assertEquals(null, ImageNormalizer.JpegHeader.read(new byte[]{(byte) 0xFF, (byte) 0xD8}));
            assertEquals(null, ImageNormalizer.JpegHeader.read(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF,
                    (byte) 0xE0, 0, 0}));
            assertEquals(null, ImageNormalizer.JpegHeader.read(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF,
                    (byte) 0xC0, 0, 8, 8}));
            byte[] truncated = new byte[2000];
            truncated[0] = (byte) 0xFF;
            truncated[1] = (byte) 0xD8;
            truncated[2] = (byte) 0xFF;
            truncated[3] = (byte) 0xE1;
            truncated[4] = (byte) 0xFF;
            truncated[5] = (byte) 0xFF;
            assertEquals(null, ImageNormalizer.JpegHeader.read(truncated));
        }
    }

    /** A mockable shape of the decoder seam. */
    interface Decoder {
        BufferedImage decode(Placement placement, int subsampling) throws IOException;
    }

}
