/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageDecodeGuard.Refusal;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Reason;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Refused;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Result;
import ai.labs.eddi.modules.ingestion.extract.ImageNormalizerTest.Decoder;
import ai.labs.eddi.testing.ChildJvm;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PDF image bombs — refused before allocation, inside the budget, within the heap")
class PdfImageBombTest {

    private static Result normalizeFirst(byte[] pdf, Decoder decoder, ImageLimits limits, long maxDecodedBytes)
            throws IOException {
        var normalizer = new ImageNormalizer(decoder::decode);
        return ImageNormalizerTest.normalizeAll(pdf, maxDecodedBytes,
                placement -> normalizer.normalize(placement, limits, Instant.now().plusSeconds(60))).getFirst();
    }

    @Nested
    @DisplayName("declared sizes, checked before anything is allocated")
    class Declared {

        @Test
        @DisplayName("a declared 100,000 × 100,000 image is refused on its pixel count, never decoded")
        void hugeDeclaredImage() throws IOException {
            Decoder decoder = mock(Decoder.class);

            Result result = normalizeFirst(PdfFixtures.imageBombDeclared(100_000, 100_000), decoder, null,
                    ExtractionLimits.defaults().maxDecodedBytes());

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("one pixel over the operator's cap is refused; at the cap it is decoded")
        void pixelCap() throws IOException {
            var limits = ImageLimits.defaults().withMaxPixels(10_000);
            byte[] over = PdfFixtures.imageBombDeclared(101, 100);
            byte[] at = PdfFixtures.singleImage("/Width 100 /Height 100 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                    PdfFixtures.deflate(new byte[30_000]), "/FlateDecode");

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class,
                    ImageNormalizerTest.normalizeAll(over, limits).getFirst()).reason());
            assertInstanceOf(ImageNormalizer.Encoded.class, ImageNormalizerTest.normalizeAll(at, limits).getFirst());
        }

        @Test
        @DisplayName("an image within the pixel cap but past what the budget has left is refused, never decoded")
        void overBudget() throws IOException {
            Decoder decoder = mock(Decoder.class);

            // 6,000 × 6,000 RGB: 36 MP, under the cap; 108 MB of samples against a 32 MB
            // budget
            Result result = normalizeFirst(PdfFixtures.imageBombDeclared(6_000, 6_000), decoder, null, 32L << 20);

            assertEquals(Reason.OVER_BUDGET, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a soft mask declaring 100,000 × 100,000 refuses its small image")
        void maskBomb() throws IOException {
            Decoder decoder = mock(Decoder.class);

            Result result = normalizeFirst(PdfFixtures.imageBombMask(100_000, 100_000), decoder, null,
                    ExtractionLimits.defaults().maxDecodedBytes());

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("sizes that would overflow a long are refused, never wrapped")
        void overflow() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.singleImage("/Width 2147483647 /Height 2147483647 /BitsPerComponent 16"
                    + " /ColorSpace [/DeviceN [/a /b /c /d /e /f /g /h /i /j /k /l /m /n /o /p /q /r /s /t /u /v /w /x"
                    + " /y /z /aa /bb /cc /dd /ee /ff] /DeviceGray null]", PdfFixtures.deflate(new byte[10]),
                    "/FlateDecode");

            Result result = normalizeFirst(pdf, decoder, ImageLimits.defaults().withMaxPixels(Long.MAX_VALUE),
                    ExtractionLimits.defaults().maxDecodedBytes());

            assertEquals(Reason.OVER_BUDGET, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("missing, negative, fractional-overflow and non-numeric dimensions are refused")
        void badDimensions() throws IOException {
            for (String entries : List.of("/Height 10 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    "/Width -5 /Height 10 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    "/Width 10 /Height 99999999999 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    "/Width (ten) /Height 10 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    "/Width 10 /Height 10 /BitsPerComponent 64 /ColorSpace /DeviceGray")) {
                Decoder decoder = mock(Decoder.class);
                byte[] pdf = PdfFixtures.singleImage(entries, PdfFixtures.deflate(new byte[100]), "/FlateDecode");

                Result result = normalizeFirst(pdf, decoder, null, ExtractionLimits.defaults().maxDecodedBytes());

                assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason(), entries);
                verify(decoder, never()).decode(any(), anyInt());
            }
        }
    }

    @Nested
    @DisplayName("the guard's arithmetic")
    class Guard {

        private static COSDictionary image(long width, long height, int bits, Object colorSpace) {
            var dictionary = new COSDictionary();
            dictionary.setLong(COSName.WIDTH, width);
            dictionary.setLong(COSName.HEIGHT, height);
            dictionary.setInt(COSName.BITS_PER_COMPONENT, bits);
            if (colorSpace instanceof COSName name) {
                dictionary.setItem(COSName.COLORSPACE, name);
            } else if (colorSpace instanceof COSArray array) {
                dictionary.setItem(COSName.COLORSPACE, array);
            }
            return dictionary;
        }

        @Test
        @DisplayName("components come from the colour space, bounded; unknown means four")
        void components() {
            assertEquals(1, ImageDecodeGuard.components(COSName.DEVICEGRAY, null));
            assertEquals(3, ImageDecodeGuard.components(COSName.DEVICERGB, null));
            assertEquals(4, ImageDecodeGuard.components(COSName.DEVICECMYK, null));
            assertEquals(ImageDecodeGuard.UNRESOLVED, ImageDecodeGuard.components(COSName.getPDFName("Unheard"), null));
            assertEquals(4, ImageDecodeGuard.components(null, null));
            assertEquals(4, ImageDecodeGuard.components(new COSString("RGB"), null));
            var indexed = new COSArray();
            indexed.add(COSName.INDEXED);
            indexed.add(COSName.DEVICERGB);
            assertEquals(1, ImageDecodeGuard.components(indexed, null));
            var deviceN = new COSArray();
            deviceN.add(COSName.DEVICEN);
            var names = new COSArray();
            for (int i = 0; i < 100; i++) {
                names.add(COSName.getPDFName("c" + i));
            }
            deviceN.add(names);
            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(deviceN, null));
        }

        @Test
        @DisplayName("a stencil mask is one bit of one component when it names no colour space")
        void stencil() {
            var dictionary = image(1_000, 1_000, 8, null);
            dictionary.setBoolean(COSName.IMAGE_MASK, true);

            var declared = ImageDecodeGuard.declared(dictionary, false, null).orElseThrow();

            assertEquals(1, declared.components());
            assertEquals(1, declared.bitsPerComponent());
            assertEquals(125_000, declared.decodedBytes());
        }

        @Test
        @DisplayName("a stencil that names a colour space has its components: PDFBox allocates a byte per component")
        void stencilWithColourSpace() {
            var cmyk = image(1_000, 1_000, 8, COSName.DEVICECMYK);
            cmyk.setBoolean(COSName.IMAGE_MASK, true);
            var deviceN = image(1_568, 1_568, 8, ColourSpaces.deviceN(400, COSName.DEVICEGRAY));
            deviceN.setBoolean(COSName.IMAGE_MASK, true);

            var declared = ImageDecodeGuard.declared(cmyk, false, null).orElseThrow();

            assertEquals(4, declared.components());
            assertEquals(1, declared.bitsPerComponent());
            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS),
                    ImageDecodeGuard.check(deviceN, false, List.of(), null, 40_000_000, 128L << 20, 1));
        }

        @Test
        @DisplayName("decoded samples plus rasters must fit what the budget has left")
        void cost() {
            // 1,000 × 1,000 RGB at subsampling 1: 3 MB of samples + 7 MB of rasters
            var dictionary = image(1_000, 1_000, 8, COSName.DEVICERGB);

            assertEquals(Optional.empty(), ImageDecodeGuard.check(dictionary, false, List.of(), null, 40_000_000, 10_000_000, 1));
            assertEquals(Optional.of(Refusal.OVER_BUDGET),
                    ImageDecodeGuard.check(dictionary, false, List.of(), null, 40_000_000, 9_999_999, 1));
            // Subsampled by 2 the rasters are a quarter: 3 MB + 1.75 MB
            assertEquals(Optional.empty(), ImageDecodeGuard.check(dictionary, false, List.of(), null, 40_000_000, 4_750_000, 2));
        }

        @Test
        @DisplayName("a named colour space is looked up once in the resources")
        void namedColourSpace() {
            var colourSpaces = new COSDictionary();
            colourSpaces.setItem(COSName.getPDFName("CS0"), COSName.DEVICEGRAY);
            colourSpaces.setItem(COSName.getPDFName("Loop"), COSName.getPDFName("Loop"));
            var resources = new COSDictionary();
            resources.setItem(COSName.COLORSPACE, colourSpaces);
            var pdResources = new PDResources(resources);

            assertEquals(1, ImageDecodeGuard.components(COSName.getPDFName("CS0"), pdResources));
            assertEquals(ImageDecodeGuard.UNRESOLVED, ImageDecodeGuard.components(COSName.getPDFName("Loop"), pdResources));
            assertEquals(4, ImageDecodeGuard.components(COSInteger.ONE, pdResources));
        }
    }

    @Nested
    @DisplayName("decompression inside an image stream")
    class Flate {

        @Test
        @DisplayName("a Flate bomb inside an image passes the raw pre-scan and is refused by the decode budget")
        void flateBombInImage() throws IOException {
            // 1,000 × 1,000 gray declares 1 MB; the stream inflates to 64 MB, budget 16 MB
            byte[] pdf = PdfFixtures.imageBombFlate(1_000, 1_000, 64L << 20);

            // The pre-scan skips image streams: this is the gap only the budget closes
            PdfStreamBudget.requireWithin(pdf, 8L << 20, Instant.now().plusSeconds(60));

            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(16L << 20)) {
                var placement = PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60)).images()
                        .getFirst();

                assertThrows(PdfDecodeBudget.BudgetExceeded.class,
                        () -> new ImageNormalizer().normalize(placement, null, Instant.now().plusSeconds(60)));
                assertTrue(budget.exceeded());
            }
        }

        @Test
        @DisplayName("the same image inflating to what it declares decodes within the budget")
        void honestImage() throws IOException {
            byte[] pdf = PdfFixtures.imageBombFlate(1_000, 1_000, 1_000_000);

            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(16L << 20)) {
                var placement = PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60)).images()
                        .getFirst();

                assertInstanceOf(ImageNormalizer.Encoded.class,
                        new ImageNormalizer().normalize(placement, null, Instant.now().plusSeconds(60)));
                assertFalse(budget.exceeded());
            }
        }
    }

    @Nested
    @DisplayName("the size PDFBox allocates from, wherever it reads it")
    class WhatPdfBoxReads {

        private static final long BUDGET = ExtractionLimits.defaults().maxDecodedBytes();

        @Test
        @DisplayName("an inline image is sized from /W and /H, as PDFBox reads it, not from /Width and /Height")
        void inlineAbbreviationsFirst() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.inlineRaw("/Width 1 /Height 1 /W 20000 /H 20000 /CS /G /BPC 8", new byte[16]);

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("an inline image's /F is its filter, read before /Filter: a JPEG 2000 behind it is refused")
        void inlineFilterAbbreviationFirst() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.inlineRaw("/W 4 /H 4 /CS /G /BPC 8 /Filter /FlateDecode /F /JPXDecode",
                    new byte[16]);

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.UNSUPPORTED_FORMAT, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a mask is applied at the larger width and the larger height: 1,568 × 1 masked by 1 × 1,000,000 is refused")
        void maskScaling() throws IOException {
            Decoder decoder = mock(Decoder.class);

            Result result = normalizeFirst(PdfFixtures.imageBombMask(1568, 1, 1, 1_000_000), decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a page of operands and no operator is charged to the budget before it is parsed")
        void pageContentIsCharged() throws IOException {
            byte[] pdf = PdfFixtures.operandFlood(64L << 20);

            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(16L << 20)) {
                // assertTimeout, not ...Preemptively: the budget is armed on this thread only
                assertTimeout(Duration.ofSeconds(60), () -> assertThrows(PdfDecodeBudget.BudgetExceeded.class,
                        () -> PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60))));
                assertTrue(budget.exceeded());
            }
        }

        @Test
        @DisplayName("an unfiltered form is charged to the budget on every draw, since every draw parses it again")
        void unfilteredFormIsChargedPerDraw() throws IOException {
            // 1,000 draws of a 100 KB form: 100 MB parsed against a 16 MB budget
            byte[] pdf = PdfFixtures.formRepeated(1_000, 100_000);

            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(16L << 20)) {
                assertThrows(PdfDecodeBudget.BudgetExceeded.class,
                        () -> PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60)));
                assertTrue(budget.exceeded());
            }
        }

        @Test
        @DisplayName("a JPEG behind another filter, named by the abbreviation /DCT, is not decoded to read its header")
        void abbreviatedDctInAChain() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] lying = PdfFixtures.patchFrame(PdfFixtures.photoJpeg(), 0xC0, 8, 2_000, 2_000);
            byte[] pdf = PdfFixtures.singleImage("/Width 64 /Height 48 /BitsPerComponent 8 /ColorSpace /DeviceRGB",
                    PdfFixtures.deflate(lying), "[/FlateDecode /DCT]");

            // Read from what Flate decodes, the header says 2,000 × 2,000: decoding the
            // JPEG itself instead would leave no header to read
            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("CCITT decode parameters are found as PDFBox finds them: /DP first, and by the filter's shape")
        void ccittDecodeParamsAsPdfBoxFindsThem() throws IOException {
            for (String entries : List.of(
                    // /DP before /DecodeParms, on an XObject too
                    "/Width 1 /Height 1000 /BitsPerComponent 1 /ColorSpace /DeviceGray /DP <</K -1 /Columns 2000000>>"
                            + " /DecodeParms <</K -1 /Columns 1>>",
                    // One filter name with an array of parameters: PDFBox ignores the array and
                    // uses
                    // 1,728 columns
                    "/Width 1 /Height 1200000 /BitsPerComponent 1 /ColorSpace /DeviceGray"
                            + " /DecodeParms [<</K -1 /Columns 1>>]")) {
                Decoder decoder = mock(Decoder.class);
                byte[] pdf = PdfFixtures.singleImage(entries, new byte[100], "/CCITTFaxDecode");

                Result result = normalizeFirst(pdf, decoder, null, BUDGET);

                assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason(), entries);
                verify(decoder, never()).decode(any(), anyInt());
            }
        }

        @Test
        @DisplayName("a colour space named through other names is followed; a loop or a missing name is refused")
        void namedColourSpaceChains() {
            var deviceN = new COSArray();
            deviceN.add(COSName.DEVICEN);
            var names = new COSArray();
            for (int i = 0; i < 1000; i++) {
                names.add(COSName.getPDFName("c" + i));
            }
            deviceN.add(names);
            var colourSpaces = new COSDictionary();
            colourSpaces.setItem(COSName.getPDFName("CS0"), COSName.getPDFName("CS1"));
            colourSpaces.setItem(COSName.getPDFName("CS1"), deviceN);
            colourSpaces.setItem(COSName.getPDFName("A"), COSName.getPDFName("B"));
            colourSpaces.setItem(COSName.getPDFName("B"), COSName.getPDFName("A"));
            colourSpaces.setItem(COSName.DEFAULT_GRAY, COSName.getPDFName("CS1"));
            colourSpaces.setItem(COSName.getPDFName("Rgb"), COSName.getPDFName("DeviceRGB"));
            var resources = new COSDictionary();
            resources.setItem(COSName.COLORSPACE, colourSpaces);
            var pdResources = new PDResources(resources);

            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(COSName.getPDFName("CS0"), pdResources));
            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(COSName.DEVICEGRAY, pdResources));
            assertEquals(3, ImageDecodeGuard.components(COSName.getPDFName("Rgb"), pdResources));
            assertEquals(ImageDecodeGuard.UNRESOLVED, ImageDecodeGuard.components(COSName.getPDFName("A"), pdResources));
            assertEquals(ImageDecodeGuard.UNRESOLVED,
                    ImageDecodeGuard.components(COSName.getPDFName("Missing"), pdResources));
        }

        @Test
        @DisplayName("past a non-device name the /Default* replacement applies again, as PDFBox applies it")
        void defaultAppliesAgainAfterAName() {
            var deviceN = new COSArray();
            deviceN.add(COSName.DEVICEN);
            var names = new COSArray();
            for (int i = 0; i < 1000; i++) {
                names.add(COSName.getPDFName("c" + i));
            }
            deviceN.add(names);
            // DeviceRGB -> DefaultRGB -> X -> DeviceGray -> DefaultGray -> Y -> 1,000
            // colourants
            var chained = new COSDictionary();
            chained.setItem(COSName.DEFAULT_RGB, COSName.getPDFName("X"));
            chained.setItem(COSName.getPDFName("X"), COSName.DEVICEGRAY);
            chained.setItem(COSName.DEFAULT_GRAY, COSName.getPDFName("Y"));
            chained.setItem(COSName.getPDFName("Y"), deviceN);
            // DeviceRGB -> DefaultRGB -> X -> DeviceRGB -> DefaultRGB -> …: PDFBox
            // overflows its stack
            var looping = new COSDictionary();
            looping.setItem(COSName.DEFAULT_RGB, COSName.getPDFName("X"));
            looping.setItem(COSName.getPDFName("X"), COSName.DEVICERGB);
            // [/DeviceRGB] is DeviceRGB, default included
            var inArray = new COSDictionary();
            inArray.setItem(COSName.DEFAULT_RGB, deviceN);

            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(COSName.DEVICERGB, resources(chained)));
            assertEquals(ImageDecodeGuard.UNRESOLVED, ImageDecodeGuard.components(COSName.DEVICERGB, resources(looping)));
            var deviceRgbArray = new COSArray();
            deviceRgbArray.add(COSName.DEVICERGB);
            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(deviceRgbArray, resources(inArray)));
            assertEquals(3, ImageDecodeGuard.components(deviceRgbArray, null));
        }

        private static PDResources resources(COSDictionary colourSpaces) {
            var resources = new COSDictionary();
            resources.setItem(COSName.COLORSPACE, colourSpaces);
            return new PDResources(resources);
        }

        @Test
        @DisplayName("a CCITT /Rows that contradicts a positive /Height is ignored, as PDFBox ignores it")
        void ccittBogusRows() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB));
            byte[] pdf = PdfFixtures.singleImage("/Width 100 /Height 100 /BitsPerComponent 1 /ColorSpace /DeviceGray"
                    + " /DecodeParms <</K -1 /Columns 100 /Rows 99999999>>", new byte[100], "/CCITTFaxDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertInstanceOf(ImageNormalizer.Encoded.class, result);
        }

        @Test
        @DisplayName("an image in a colour space that loops is refused before PDFBox recurses into it")
        void loopingColourSpaceImage() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB));
            String colourSpaces = "/Loop /Loop /Gray /DeviceGray";

            // The resource really exists and really loops
            byte[] looping = PdfFixtures.singleImageWithColourSpaces(colourSpaces,
                    "/Width 10 /Height 10 /BitsPerComponent 8 /ColorSpace /Loop", PdfFixtures.deflate(new byte[100]),
                    "/FlateDecode");
            Result result = normalizeFirst(looping, decoder, null, BUDGET);

            assertEquals(Reason.BAD_COLOUR_SPACE, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());

            // The control resolves through the same resources and is decoded
            byte[] resolving = PdfFixtures.singleImageWithColourSpaces(colourSpaces,
                    "/Width 10 /Height 10 /BitsPerComponent 8 /ColorSpace /Gray", PdfFixtures.deflate(new byte[100]),
                    "/FlateDecode");
            assertInstanceOf(ImageNormalizer.Encoded.class, normalizeFirst(resolving, decoder, null, BUDGET));
            verify(decoder).decode(any(), anyInt());
        }

        @Test
        @DisplayName("an Indexed colour space whose base names the space itself is refused before PDFBox resolves it; a real base decodes")
        void indexedBaseThatLoops() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB));

            byte[] looping = PdfFixtures.singleImageWithColourSpaces("/Idx [/Indexed /Idx 1 (ab)]",
                    "/Width 10 /Height 10 /BitsPerComponent 8 /ColorSpace /Idx", PdfFixtures.deflate(new byte[100]),
                    "/FlateDecode");
            Result result = normalizeFirst(looping, decoder, null, BUDGET);

            assertEquals(Reason.BAD_COLOUR_SPACE, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());

            byte[] real = PdfFixtures.singleImageWithColourSpaces("/Idx [/Indexed /DeviceRGB 1 (abcdef)]",
                    "/Width 10 /Height 10 /BitsPerComponent 8 /ColorSpace /Idx", PdfFixtures.deflate(new byte[100]),
                    "/FlateDecode");
            assertInstanceOf(ImageNormalizer.Encoded.class, normalizeFirst(real, decoder, null, BUDGET));
        }

        @Test
        @DisplayName("a mask stream's CCITT /Columns is charged like the image's own: a 64 × 48 mask asking for 20 million columns is refused")
        void maskCcittColumns() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.imageWithMaskStream(
                    "/Width 64 /Height 48 /BitsPerComponent 1 /ColorSpace /DeviceGray"
                            + " /DecodeParms <</K -1 /Columns 20000000 /Rows 48>>",
                    new byte[100], "/CCITTFaxDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a mask stream's CCITT buffer is counted against the budget, not only against the pixel cap")
        void maskCcittBufferIsCosted() throws IOException {
            Decoder decoder = mock(Decoder.class);
            // 800,000 columns × 48 rows is under the pixel cap but a 4.8 MB buffer
            byte[] pdf = PdfFixtures.imageWithMaskStream(
                    "/Width 64 /Height 48 /BitsPerComponent 1 /ColorSpace /DeviceGray"
                            + " /DecodeParms <</K -1 /Columns 800000 /Rows 48>>",
                    new byte[100], "/CCITTFaxDecode");

            Result result = normalizeFirst(pdf, decoder, null, 1L << 20);

            assertEquals(Reason.OVER_BUDGET, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a JPEG mask whose frame header is larger than its dictionary is refused")
        void maskJpegFrameDisagrees() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] lying = PdfFixtures.patchFrame(PdfFixtures.photoJpeg(), 0xC0, 8, 20_000, 20_000);
            byte[] pdf = PdfFixtures.imageWithMaskStream("/Width 64 /Height 48 /BitsPerComponent 8 /ColorSpace /DeviceGray",
                    lying, "/DCTDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("an XObject's /BPC and /CS count when the full keys are absent, as PDFBox falls back to them")
        void xObjectAbbreviatedDepthAndColourSpace() throws IOException {
            Decoder decoder = mock(Decoder.class);
            // 100 × 100 gray at 16 bits is 20,000 + 50,000 bytes; read as 8 bits it would
            // be
            // 60,000 and fit the 65,000 the budget allows
            byte[] sixteen = PdfFixtures.singleImage("/Width 100 /Height 100 /BPC 16 /CS /DeviceGray",
                    PdfFixtures.deflate(new byte[100]), "/FlateDecode");
            String names = String.join(" ", IntStream.range(0, 100).mapToObj(i -> "/c" + i).toList());
            byte[] colourants = PdfFixtures.singleImage("/Width 10 /Height 10 /BitsPerComponent 8 /CS [/DeviceN [" + names
                    + "] /DeviceGray null]", PdfFixtures.deflate(new byte[100]), "/FlateDecode");

            assertEquals(Reason.OVER_BUDGET,
                    assertInstanceOf(Refused.class, normalizeFirst(sixteen, decoder, null, 65_000)).reason());
            assertEquals(Reason.TOO_MANY_COMPONENTS,
                    assertInstanceOf(Refused.class, normalizeFirst(colourants, decoder, null, BUDGET)).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a Flate stream that is the member of a /Contents array is charged before it is parsed, like a lone one")
        void contentsArrayMemberIsCharged() throws IOException {
            byte[] pdf = PdfFixtures.operandFloodInContentsArray(64L << 20);

            try (PDDocument document = Loader.loadPDF(pdf); var budget = PdfDecodeBudget.open(16L << 20)) {
                assertTimeout(Duration.ofSeconds(60), () -> assertThrows(PdfDecodeBudget.BudgetExceeded.class,
                        () -> PdfImageCollector.collect(document, 1, 1, null, Instant.now().plusSeconds(60))));
                assertTrue(budget.exceeded());
            }
        }

        @Test
        @DisplayName("a JPEG whose frame header is larger than its dictionary is refused, XObject or inline")
        void jpegFrameDisagrees() throws IOException {
            byte[] lying = PdfFixtures.patchFrame(PdfFixtures.photoJpeg(), 0xC0, 8, 20_000, 20_000);
            for (byte[] pdf : List.of(
                    PdfFixtures.singleImage("/Width 64 /Height 48 /BitsPerComponent 8 /ColorSpace /DeviceRGB", lying,
                            "/DCTDecode"),
                    PdfFixtures.inlineRaw("/W 64 /H 48 /CS /RGB /BPC 8 /F /DCT", lying))) {
                Decoder decoder = mock(Decoder.class);

                Result result = normalizeFirst(pdf, decoder, null, BUDGET);

                assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason());
                verify(decoder, never()).decode(any(), anyInt());
            }
        }

        @Test
        @DisplayName("an inline JPEG is decoded at full size, so its frame is checked against the budget unsubsampled")
        void inlineJpegAtFullSize() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] large = PdfFixtures.patchFrame(PdfFixtures.photoJpeg(), 0xC0, 8, 4_000, 4_000);
            byte[] pdf = PdfFixtures.inlineRaw("/W 4000 /H 4000 /CS /RGB /BPC 8 /F /DCT", large);

            // 16 MP RGB: subsampled by 2 it would fit (48 + 28 MB), at full size it does
            // not (48 + 112 MB)
            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.OVER_BUDGET, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a DeviceN of more than 32 colourants is refused, not costed as 32")
        void tooManyColourants() throws IOException {
            Decoder decoder = mock(Decoder.class);
            String names = String.join(" ", IntStream.range(0, 100).mapToObj(i -> "/c" + i).toList());
            byte[] pdf = PdfFixtures.singleImage("/Width 10 /Height 10 /BitsPerComponent 8 /ColorSpace [/DeviceN ["
                    + names + "] /DeviceGray null]", PdfFixtures.deflate(new byte[10_000]), "/FlateDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_COMPONENTS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("DeviceGray is counted as the resources' /DefaultGray, which PDFBox uses in its place")
        void defaultColourSpace() {
            var deviceN = new COSArray();
            deviceN.add(COSName.DEVICEN);
            var names = new COSArray();
            for (int i = 0; i < 100; i++) {
                names.add(COSName.getPDFName("c" + i));
            }
            deviceN.add(names);
            var colourSpaces = new COSDictionary();
            colourSpaces.setItem(COSName.DEFAULT_GRAY, deviceN);
            colourSpaces.setItem(COSName.DEFAULT_RGB, COSName.DEVICEGRAY);
            var resources = new COSDictionary();
            resources.setItem(COSName.COLORSPACE, colourSpaces);
            var pdResources = new PDResources(resources);

            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(COSName.DEVICEGRAY, pdResources));
            assertEquals(1, ImageDecodeGuard.components(COSName.DEVICERGB, pdResources));
            assertEquals(4, ImageDecodeGuard.components(COSName.DEVICECMYK, pdResources));
        }

        @Test
        @DisplayName("an XObject reads /Width only: an abbreviated /W does not shrink what is checked")
        void xObjectFullKeysOnly() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.singleImage("/W 1 /H 1 /Width 20000 /Height 20000 /BitsPerComponent 8"
                    + " /ColorSpace /DeviceGray", PdfFixtures.deflate(new byte[100]), "/FlateDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a CCITT image is sized from /DecodeParms /Columns, as PDFBox sizes its buffer")
        void ccittColumns() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] pdf = PdfFixtures.singleImage("/Width 10 /Height 10000 /BitsPerComponent 1 /ColorSpace /DeviceGray"
                    + " /DecodeParms <</Columns 200000 /K -1>>", new byte[100], "/CCITTFaxDecode");

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.TOO_MANY_PIXELS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }
    }

    /** Colour spaces built as COS objects, never handed to PDFBox to allocate. */
    static final class ColourSpaces {

        static COSArray deviceN(int colourants, COSBase alternate) {
            var deviceN = new COSArray();
            deviceN.add(COSName.DEVICEN);
            var names = new COSArray();
            for (int i = 0; i < colourants; i++) {
                names.add(COSName.getPDFName("c" + i));
            }
            deviceN.add(names);
            deviceN.add(alternate);
            deviceN.add(tint());
            return deviceN;
        }

        static COSArray separation(COSBase alternate) {
            var separation = new COSArray();
            separation.add(COSName.SEPARATION);
            separation.add(COSName.getPDFName("X"));
            separation.add(alternate);
            separation.add(tint());
            return separation;
        }

        static COSDictionary tint() {
            var function = new COSDictionary();
            function.setInt(COSName.FUNCTION_TYPE, 2);
            var domain = new COSArray();
            domain.add(COSInteger.ZERO);
            domain.add(COSInteger.ONE);
            function.setItem(COSName.DOMAIN, domain);
            function.setInt(COSName.N, 1);
            return function;
        }

        static PDResources resources(String name, COSBase colourSpace) {
            var colourSpaces = new COSDictionary();
            colourSpaces.setItem(COSName.getPDFName(name), colourSpace);
            var resources = new COSDictionary();
            resources.setItem(COSName.COLORSPACE, colourSpaces);
            return new PDResources(resources);
        }

        static COSDictionary xObject(long width, long height, COSName key, COSBase colourSpace) {
            var dictionary = new COSDictionary();
            dictionary.setItem(COSName.TYPE, COSName.XOBJECT);
            dictionary.setItem(COSName.SUBTYPE, COSName.IMAGE);
            dictionary.setLong(COSName.WIDTH, width);
            dictionary.setLong(COSName.HEIGHT, height);
            dictionary.setInt(COSName.BITS_PER_COMPONENT, 8);
            dictionary.setItem(key, colourSpace);
            return dictionary;
        }
    }

    @Nested
    @DisplayName("the colour space PDFBox builds, followed all the way down")
    class ColourSpaceTree {

        private static final long BUDGET = 128L << 20;

        private Optional<Refusal> check(COSDictionary image, PDResources resources) {
            return ImageDecodeGuard.check(image, false, List.of(), resources, 40_000_000, BUDGET, 1);
        }

        @Test
        @DisplayName("an XObject's /CS is read when /ColorSpace is absent, as PDImageXObject reads it")
        void xObjectAbbreviatedColourSpace() {
            var image = ColourSpaces.xObject(1_568, 1_568, COSName.CS, ColourSpaces.deviceN(800, COSName.DEVICEGRAY));

            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS), check(image, null));
        }

        @Test
        @DisplayName("a soft mask's /CS is read too: a DeviceN mask refuses its image")
        void maskAbbreviatedColourSpace() {
            var image = ColourSpaces.xObject(100, 100, COSName.COLORSPACE, COSName.DEVICEGRAY);
            var mask = new COSStream();
            mask.setLong(COSName.WIDTH, 1_568);
            mask.setLong(COSName.HEIGHT, 1_568);
            mask.setInt(COSName.BITS_PER_COMPONENT, 8);
            mask.setItem(COSName.CS, ColourSpaces.deviceN(800, COSName.DEVICEGRAY));
            image.setItem(COSName.SMASK, mask);

            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS), check(image, null));
        }

        @Test
        @DisplayName("/Lab, /CalRGB, /Indexed and an XObject's /G are resource names, not built-in spaces")
        void bareNamesAreLookedUp() {
            for (String name : List.of("Lab", "CalRGB", "CalGray", "Indexed", "I", "G", "RGB", "CMYK")) {
                var image = ColourSpaces.xObject(1_568, 1_568, COSName.COLORSPACE, COSName.getPDFName(name));
                var resources = ColourSpaces.resources(name, ColourSpaces.deviceN(800, COSName.DEVICEGRAY));

                assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS), check(image, resources), name);
                assertEquals(Optional.of(Refusal.BAD_COLOUR_SPACE), check(image, null), name);
            }
        }

        @Test
        @DisplayName("an inline image's /G, /RGB and /CMYK are device names; its /Lab is a resource name")
        void inlineNames() {
            var resources = ColourSpaces.resources("Lab", ColourSpaces.deviceN(800, COSName.DEVICEGRAY));

            assertEquals(1, ImageDecodeGuard.components(COSName.G, resources, true));
            assertEquals(3, ImageDecodeGuard.components(COSName.RGB, resources, true));
            assertEquals(4, ImageDecodeGuard.components(COSName.CMYK, resources, true));
            assertEquals(ImageDecodeGuard.TOO_MANY, ImageDecodeGuard.components(COSName.LAB, resources, true));
        }

        @Test
        @DisplayName("a dictionary with a /ColorSpace entry is that entry (PDFBOX-4833)")
        void dictionaryForm() {
            var wrapper = new COSDictionary();
            wrapper.setItem(COSName.COLORSPACE, ColourSpaces.deviceN(800, COSName.DEVICEGRAY));
            var image = ColourSpaces.xObject(1_568, 1_568, COSName.COLORSPACE, wrapper);

            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS), check(image, null));
        }

        @Test
        @DisplayName("a Separation over a DeviceN of 1,000 colourants is refused, not costed as one component")
        void nestedAlternate() {
            var image = ColourSpaces.xObject(1_568, 1_568, COSName.COLORSPACE,
                    ColourSpaces.separation(ColourSpaces.deviceN(1_000, COSName.DEVICEGRAY)));

            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS), check(image, null));
        }

        @Test
        @DisplayName("the alternate a Separation is converted through is costed as a raster at the image's size")
        void alternateRasterIsCosted() {
            var image = ColourSpaces.xObject(1_000, 1_000, COSName.COLORSPACE,
                    ColourSpaces.separation(ColourSpaces.deviceN(30, COSName.DEVICEGRAY)));

            var declared = ImageDecodeGuard.declared(image, false, null).orElseThrow();

            assertEquals(1, declared.components());
            assertEquals(30, declared.nestedComponents());
            // 1 MB of samples, then 1 + 30 + 4 bytes a pixel of rasters
            assertEquals(Optional.empty(), ImageDecodeGuard.check(image, false, List.of(), null, 40_000_000, 36_000_000, 1));
            assertEquals(Optional.of(Refusal.OVER_BUDGET),
                    ImageDecodeGuard.check(image, false, List.of(), null, 40_000_000, 35_999_999, 1));
        }

        @Test
        @DisplayName("an ICC profile's alternate is walked, but a CMYK image is not costed twice for it")
        void iccAlternateIsNotASecondRaster() {
            var profile = new COSStream();
            profile.setInt(COSName.N, 4);
            profile.setItem(COSName.ALTERNATE, COSName.DEVICECMYK);
            var icc = new COSArray();
            icc.add(COSName.ICCBASED);
            icc.add(profile);
            var image = ColourSpaces.xObject(1_000, 1_000, COSName.COLORSPACE, icc);

            var declared = ImageDecodeGuard.declared(image, false, null).orElseThrow();

            assertEquals(4, declared.components());
            assertEquals(0, declared.nestedComponents());
            var hostile = new COSStream();
            hostile.setInt(COSName.N, 1);
            hostile.setItem(COSName.ALTERNATE, ColourSpaces.deviceN(800, COSName.DEVICEGRAY));
            var hostileIcc = new COSArray();
            hostileIcc.add(COSName.ICCBASED);
            hostileIcc.add(hostile);
            assertEquals(Optional.of(Refusal.TOO_MANY_COMPONENTS),
                    check(ColourSpaces.xObject(10, 10, COSName.COLORSPACE, hostileIcc), null));
        }

        @Test
        @DisplayName("an Indexed base is converted once, as a table: walked, but not costed at the image's size")
        void indexedBaseIsATable() {
            var indexed = new COSArray();
            indexed.add(COSName.INDEXED);
            indexed.add(ColourSpaces.separation(COSName.DEVICECMYK));
            indexed.add(COSInteger.get(255));
            indexed.add(new COSString(new byte[256]));
            var image = ColourSpaces.xObject(1_000, 1_000, COSName.COLORSPACE, indexed);

            var declared = ImageDecodeGuard.declared(image, false, null).orElseThrow();

            assertEquals(1, declared.components());
            assertEquals(0, declared.nestedComponents());
        }

        @Test
        @DisplayName("an Indexed, Separation or DeviceN that names itself is refused before PDFBox recurses into it")
        void selfReference() {
            var indexed = new COSArray();
            indexed.add(COSName.INDEXED);
            indexed.add(indexed);
            var separation = new COSArray();
            separation.add(COSName.SEPARATION);
            separation.add(COSName.getPDFName("X"));
            separation.add(separation);

            for (COSArray looping : List.of(indexed, separation)) {
                var image = ColourSpaces.xObject(10, 10, COSName.COLORSPACE, looping);

                assertEquals(Optional.of(Refusal.BAD_COLOUR_SPACE), check(image, null));
            }
        }

        @Test
        @DisplayName("the guard counts the components PDFBox builds, for every way of naming a colour space")
        void sameCountAsPdfBox() throws IOException {
            List<COSDictionary> images = List.of(
                    ColourSpaces.xObject(10, 10, COSName.CS, COSName.DEVICEGRAY),
                    ColourSpaces.xObject(10, 10, COSName.COLORSPACE, COSName.LAB),
                    ColourSpaces.xObject(10, 10, COSName.COLORSPACE, COSName.G),
                    ColourSpaces.xObject(10, 10, COSName.COLORSPACE, wrapped(COSName.DEVICEGRAY)));
            PDResources resources = ColourSpaces.resources("Lab", COSName.DEVICECMYK);
            resources.getCOSObject().getCOSDictionary(COSName.COLORSPACE).setItem(COSName.G, COSName.DEVICECMYK);

            for (COSDictionary image : images) {
                var stream = new COSStream();
                image.entrySet().forEach(entry -> stream.setItem(entry.getKey(), entry.getValue()));
                int pdfBox = new PDImageXObject(new PDStream(stream), resources).getColorSpace().getNumberOfComponents();

                assertEquals(pdfBox, ImageDecodeGuard.declared(image, false, resources).orElseThrow().components(),
                        image.toString());
            }
        }

        @Test
        @DisplayName("a DeviceN image that could hold more distinct values than PDFBox's per-value cache may grow to is refused")
        void deviceNTintCacheIsBounded() {
            // Three colourants of 8 bits at 1,000 × 1,000: every pixel can differ, so
            // PDFBox's tint-transform cache could take a million entries
            var image = ColourSpaces.xObject(1_000, 1_000, COSName.COLORSPACE, ColourSpaces.deviceN(3, COSName.DEVICEGRAY));

            assertTrue(ImageDecodeGuard.declared(image, false, null).orElseThrow().deviceN());
            assertEquals(Optional.of(Refusal.TOO_MANY_PIXELS), check(image, null));
            // Subsampled by 2: 250,000 pixels, within the bound
            assertEquals(Optional.empty(), ImageDecodeGuard.check(image, false, List.of(), null, 40_000_000, BUDGET, 2));
            // A mask converted through DeviceN is held to the same bound
            var masked = ColourSpaces.xObject(10, 10, COSName.COLORSPACE, COSName.DEVICEGRAY);
            var mask = new COSStream();
            mask.setLong(COSName.WIDTH, 1_000);
            mask.setLong(COSName.HEIGHT, 1_000);
            mask.setInt(COSName.BITS_PER_COMPONENT, 8);
            mask.setItem(COSName.COLORSPACE, ColourSpaces.deviceN(3, COSName.DEVICEGRAY));
            masked.setItem(COSName.SMASK, mask);
            assertEquals(Optional.of(Refusal.TOO_MANY_PIXELS), check(masked, null));
        }

        @Test
        @DisplayName("a DeviceN image whose sample bits allow few distinct values is decoded at any size")
        void deviceNWithFewValues() {
            // One 8-bit colourant: at most 256 cache entries, however many pixels
            var single = ColourSpaces.xObject(1_568, 1_568, COSName.COLORSPACE, ColourSpaces.deviceN(1, COSName.DEVICEGRAY));
            // A Separation over a DeviceN: the DeviceN sees only the Separation's 256
            // values
            var separation = ColourSpaces.xObject(1_000, 1_000, COSName.COLORSPACE,
                    ColourSpaces.separation(ColourSpaces.deviceN(3, COSName.DEVICEGRAY)));

            assertEquals(Optional.empty(), check(single, null));
            assertEquals(Optional.empty(), check(separation, null));
        }

        private static COSDictionary wrapped(COSBase colourSpace) {
            var wrapper = new COSDictionary();
            wrapper.setItem(COSName.COLORSPACE, colourSpace);
            return wrapper;
        }
    }

    @Nested
    @DisplayName("masks, checked as their own images")
    class Masks {

        private static final long BUDGET = ExtractionLimits.defaults().maxDecodedBytes();

        @Test
        @DisplayName("a 1 × 1 soft mask whose JPEG frame says 46,000 × 46,000 is refused, never decoded")
        void maskJpegFrame() throws IOException {
            Decoder decoder = mock(Decoder.class);
            byte[] lying = PdfFixtures.patchFrame(PdfFixtures.photoJpeg(), 0xC0, 8, 46_000, 46_000);
            byte[] pdf = PdfFixtures.imageWithMaskStream(100, 100, 64, 48, lying, COSName.DCT_DECODE);

            Result result = normalizeFirst(pdf, decoder, null, BUDGET);

            assertEquals(Reason.BAD_DIMENSIONS, assertInstanceOf(Refused.class, result).reason());
            verify(decoder, never()).decode(any(), anyInt());
        }

        @Test
        @DisplayName("a soft mask whose JPEG frame agrees with it is decoded")
        void honestMaskJpeg() throws IOException {
            Decoder decoder = mock(Decoder.class);
            when(decoder.decode(any(), anyInt())).thenReturn(new BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB));
            byte[] pdf = PdfFixtures.imageWithMaskStream(100, 100, 64, 48, PdfFixtures.photoJpeg(), COSName.DCT_DECODE);

            assertInstanceOf(ImageNormalizer.Encoded.class, normalizeFirst(pdf, decoder, null, BUDGET));
        }

        @Test
        @DisplayName("a JPEG 2000 or JBIG2 soft mask is refused like a JPEG 2000 or JBIG2 image")
        void unsupportedMaskCodec() throws IOException {
            for (COSName filter : List.of(COSName.JPX_DECODE, COSName.JBIG2_DECODE)) {
                Decoder decoder = mock(Decoder.class);
                byte[] pdf = PdfFixtures.imageWithMaskStream(100, 100, 10, 10, new byte[16], filter);

                Result result = normalizeFirst(pdf, decoder, null, BUDGET);

                assertEquals(Reason.UNSUPPORTED_FORMAT, assertInstanceOf(Refused.class, result).reason());
                verify(decoder, never()).decode(any(), anyInt());
            }
        }

        @Test
        @DisplayName("a JPEG with a stuffed FF 00 or an unknown marker before its frame is not trusted for its size")
        void jpegHeaderIsStrict() {
            byte[] frame = {(byte) 0xFF, (byte) 0xC0, 0x00, 0x0B, 0x08, 0x07, (byte) 0xD0, 0x07, (byte) 0xD0, 0x03, 0, 0,
                    0};
            byte[] clean = concat(new byte[]{(byte) 0xFF, (byte) 0xD8}, frame);
            byte[] stuffed = concat(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00, 0x00, 0x04, 0x11, 0x22},
                    frame);
            byte[] unknown = concat(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x02, 0x00, 0x04, 0x11, 0x22},
                    frame);

            assertEquals(2_000, ImageNormalizer.JpegHeader.read(clean).width());
            assertEquals(null, ImageNormalizer.JpegHeader.read(stuffed));
            assertEquals(null, ImageNormalizer.JpegHeader.read(unknown));
        }

        private static byte[] concat(byte[] head, byte[] tail) {
            byte[] all = Arrays.copyOf(head, head.length + tail.length);
            System.arraycopy(tail, 0, all, head.length, tail.length);
            return all;
        }

        @Test
        @DisplayName("a CCITT stage whose buffer is more than the budget has left is refused before it is allocated")
        void ccittBufferAgainstBudget() throws IOException {
            var stream = new COSStream();
            stream.setItem(COSName.FILTER, COSName.CCITTFAX_DECODE);
            var parameters = new COSDictionary();
            parameters.setInt(COSName.K, -1);
            parameters.setInt(COSName.COLUMNS, 2_000_000_000);
            stream.setItem(COSName.DECODE_PARMS, parameters);
            stream.setInt(COSName.HEIGHT, 2);
            try (var out = stream.createRawOutputStream()) {
                out.write(new byte[16]);
            }

            try (var budget = PdfDecodeBudget.open(1L << 20)) {
                // 500 MB of buffer against a 1 MB budget: refused by the budget before
                // CCITTFaxFilter sizes it, which would refuse it only past its own 256 MiB
                assertThrows(PdfDecodeBudget.BudgetExceeded.class, () -> {
                    try (var in = stream.createInputStream()) {
                        in.readAllBytes();
                    }
                });
                assertTrue(budget.exceeded());
            }
        }
    }

    @Nested
    @DisplayName("heap, in a JVM of its own")
    class Heap {

        @Test
        @DisplayName("10,000 images are listed and decoded in 256 MB: nothing decoded is kept")
        void manyImages() throws IOException, InterruptedException {
            ChildJvm.Result result = ChildJvm.run(PdfImageHeapProbe.class, List.of("-Xmx256m", "-Djava.awt.headless=true"),
                    List.of(PdfImageHeapProbe.MANY_IMAGES), Duration.ofMinutes(3));

            assertFalse(result.timedOut(), result.output());
            assertEquals(0, result.exitCode(), result.output());
            assertEquals("OK 10000 encoded", result.lastLine(), result.output());
        }

        @Test
        @DisplayName("two million unclosed q operators keep at most 64 saved states")
        void nestedSaves() throws IOException, InterruptedException {
            ChildJvm.Result result = ChildJvm.run(PdfImageHeapProbe.class, List.of("-Xmx256m", "-Djava.awt.headless=true"),
                    List.of(PdfImageHeapProbe.NESTED_SAVES), Duration.ofMinutes(3));

            assertFalse(result.timedOut(), result.output());
            assertEquals(0, result.exitCode(), result.output());
            assertEquals("OK 1 placed", result.lastLine(), result.output());
        }
    }
}
