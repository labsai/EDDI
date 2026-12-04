/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.modules.ingestion.extract.ImageNormalizer.Reason;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;

import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.END_OF_PAGE;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.END_OF_STRIPE;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.IMMEDIATE_GENERIC_REGION;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.IMMEDIATE_TEXT_REGION;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.PAGE_INFORMATION;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.SYMBOL_DICTIONARY;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.endOfStripe;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.pageInformation;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.regionInformation;
import static ai.labs.eddi.modules.ingestion.extract.Jbig2Bytes.whiteGenericRegion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Jbig2Guard — every bitmap the JBIG2 decoder will allocate, bounded before it runs")
class Jbig2GuardTest {

    private static final long MAX_PIXELS = 40_000_000L;
    private static final long BUDGET = 128L * 1024 * 1024;

    private static Optional<Reason> check(byte[] stream, long width, long height) throws IOException {
        return check(stream, width, height, BUDGET);
    }

    private static Optional<Reason> check(byte[] stream, long width, long height, long budget) throws IOException {
        return Jbig2Guard.check(new ByteArrayInputStream(stream), width, height, MAX_PIXELS, budget);
    }

    @Test
    @DisplayName("a generic-region page matching its dictionary is admitted")
    void admitted() throws IOException {
        assertEquals(Optional.empty(), check(Jbig2Bytes.whitePage(16, 16), 16, 16));
    }

    @Test
    @DisplayName("a page larger than the dictionary declares is refused — the decoder would allocate the page's size")
    void pageLargerThanDictionary() throws IOException {
        byte[] bomb = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(100_000, 100_000, false))
                .segment(END_OF_PAGE, 1, new byte[0]).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(bomb, 16, 16));

        byte[] wider = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(17, 16, false)).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(wider, 16, 16));
    }

    @Test
    @DisplayName("a region larger than, or outside, its page is refused")
    void regionOutsidePage() throws IOException {
        byte[] large = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false))
                .segment(IMMEDIATE_GENERIC_REGION, 1, regionInformation(100_000, 100_000, 0, 0)).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(large, 16, 16));

        byte[] shifted = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false))
                .segment(IMMEDIATE_GENERIC_REGION, 1, whiteGenericRegion(16, 16, 8, 0)).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(shifted, 16, 16));

        byte[] unknownHeight = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false))
                .segment(IMMEDIATE_GENERIC_REGION, 1, regionInformation(16, 0xFFFFFFFFL, 0, 0)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(unknownHeight, 16, 16));
    }

    @Test
    @DisplayName("many page-sized regions are refused: the decoder keeps every region's bitmap until the page is done")
    void manyRegions() throws IOException {
        var stream = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(1000, 1000, false));
        for (int i = 0; i <= Jbig2Guard.MAX_PAGES_OF_REGIONS; i++) {
            stream.segment(IMMEDIATE_GENERIC_REGION, 1, regionInformation(1000, 1000, 0, 0));
        }
        assertEquals(Optional.of(Reason.TOO_MANY_PIXELS), check(stream.bytes(), 1000, 1000));
    }

    @Test
    @DisplayName("bitmaps that do not fit what the decode budget has left are refused")
    void overBudget() throws IOException {
        // 1000 × 1000 at one bit per pixel: 125,000 bytes for the page, as much for the
        // region
        byte[] page = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(1000, 1000, false))
                .segment(IMMEDIATE_GENERIC_REGION, 1, regionInformation(1000, 1000, 0, 0)).bytes();
        assertEquals(Optional.of(Reason.OVER_BUDGET), check(page, 1000, 1000, 249_999));
        assertEquals(Optional.empty(), check(page, 1000, 1000, 250_000));
    }

    @Test
    @DisplayName("symbol dictionaries and text regions are refused: their bitmaps are sized inside coded data")
    void symbolCoding() throws IOException {
        byte[] symbols = new Jbig2Bytes().segment(SYMBOL_DICTIONARY, 0, new byte[24])
                .segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(symbols, 16, 16));

        byte[] text = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false))
                .segment(IMMEDIATE_TEXT_REGION, 1, regionInformation(16, 16, 0, 0)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(text, 16, 16));
    }

    @Test
    @DisplayName("an unknown data length, a second page, no page or a file header are refused")
    void structure() throws IOException {
        byte[] unknownLength = new Jbig2Bytes()
                .segment(PAGE_INFORMATION, 1, 0xFFFFFFFFL, pageInformation(16, 16, false)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(unknownLength, 16, 16));

        byte[] twoPages = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false))
                .segment(PAGE_INFORMATION, 2, pageInformation(16, 16, false)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(twoPages, 16, 16));

        byte[] noPage = new Jbig2Bytes().segment(END_OF_PAGE, 1, new byte[0]).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(noPage, 16, 16));

        byte[] fileHeader = new Jbig2Bytes()
                .raw(new byte[]{(byte) 0x97, 0x4A, 0x42, 0x32, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0, 0, 0, 1})
                .segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false)).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(fileHeader, 16, 16));
    }

    @Test
    @DisplayName("a segment naming more than 64 referred-to segments is refused before they are read")
    void referredFlood() throws IOException {
        var header = ByteBuffer.allocate(10);
        header.putInt(0);
        header.put((byte) PAGE_INFORMATION);
        // long form: 111 then a 29-bit count of 2^29 - 1
        header.putInt(0xFFFFFFFF);
        byte[] flood = new Jbig2Bytes().raw(header.array()).bytes();
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(flood, 16, 16));
    }

    @Test
    @DisplayName("more than the segment cap is refused")
    void segmentFlood() throws IOException {
        var stream = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 16, false));
        for (int i = 0; i < Jbig2Guard.MAX_SEGMENTS; i++) {
            stream.segment(END_OF_STRIPE, 1, endOfStripe(0));
        }
        assertEquals(Optional.of(Reason.UNSUPPORTED_FORMAT), check(stream.bytes(), 16, 16));
    }

    @Test
    @DisplayName("a striped page of unknown height is admitted only when every stripe ends within the dictionary's height")
    void stripedUnknownHeight() throws IOException {
        byte[] within = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 0xFFFFFFFFL, true))
                .segment(IMMEDIATE_GENERIC_REGION, 1, whiteGenericRegion(16, 16, 0, 0))
                .segment(END_OF_STRIPE, 1, endOfStripe(15)).bytes();
        assertEquals(Optional.empty(), check(within, 16, 16));

        byte[] beyond = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 0xFFFFFFFFL, true))
                .segment(END_OF_STRIPE, 1, endOfStripe(100_000)).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(beyond, 16, 16));

        byte[] unstriped = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, pageInformation(16, 0xFFFFFFFFL, false))
                .segment(END_OF_STRIPE, 1, endOfStripe(15)).bytes();
        assertEquals(Optional.of(Reason.BAD_DIMENSIONS), check(unstriped, 16, 16));
    }

    @Test
    @DisplayName("a stream that ends inside a segment is refused, never read past")
    void truncated() throws IOException {
        byte[] whole = Jbig2Bytes.whitePage(16, 16);
        byte[] cut = Arrays.copyOf(whole, 20);
        assertEquals(Optional.of(Reason.UNDECODABLE), check(cut, 16, 16));
        byte[] lying = new Jbig2Bytes().segment(PAGE_INFORMATION, 1, 1000, pageInformation(16, 16, false)).bytes();
        assertEquals(Optional.of(Reason.UNDECODABLE), check(lying, 16, 16));
    }

    @Test
    @DisplayName("the JBIG2 reader ships and registers with Image I/O")
    void readerRegistered() {
        assertTrue(Jbig2Guard.readerAvailable());
    }
}
