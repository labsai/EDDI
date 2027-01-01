/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PdfPageDamage")
class PdfPageDamageTest {

    private static boolean unreadable(int... raw) throws IOException {
        try (var document = new PDDocument()) {
            var page = new PDPage();
            document.addPage(page);
            var stream = document.getDocument().createCOSStream();
            try (OutputStream out = stream.createRawOutputStream()) {
                for (int b : raw) {
                    out.write(b);
                }
            }
            stream.setItem(COSName.FILTER, COSName.FLATE_DECODE);
            page.setContents(new PDStream(stream));
            return PdfPageDamage.unreadable(page, Instant.now().plusSeconds(10));
        }
    }

    @Test
    @DisplayName("an empty compressed program is a blank page, with or without its checksum")
    void emptyStreamIsBlank() throws Exception {
        assertFalse(unreadable(0x78, 0x9C, 0x03, 0x00));
        assertFalse(unreadable(0x78, 0x9C, 0x03, 0x00, 0x00, 0x00, 0x00, 0x01));
    }

    @Test
    @DisplayName("measuring a program stops at the deadline, also when an array names the same stream over and over")
    void programSizeStopsAtTheDeadline() throws Exception {
        try (var document = new PDDocument()) {
            var stream = document.getDocument().createCOSStream();
            try (OutputStream out = stream.createOutputStream(COSName.FLATE_DECODE)) {
                out.write(new byte[10_000]);
            }
            int[] asked = {0};
            var many = new COSArray() {
                @Override
                public COSBase getObject(int index) {
                    asked[0]++;
                    return super.getObject(index);
                }
            };
            for (int i = 0; i < 50; i++) {
                many.add(stream);
            }
            for (COSBase contents : List.of(stream, many)) {
                var page = new PDPage();
                page.getCOSObject().setItem(COSName.CONTENTS, contents);
                assertEquals(contents == many ? 500_000 : 10_000, PdfPageDamage.programSize(page, 1_000_000, Instant.now().plusSeconds(60)));
                assertEquals(0, PdfPageDamage.programSize(page, 1_000_000, Instant.now().minusSeconds(1)));
            }
            assertEquals(50, asked[0], "none of them is opened once the time is over");
        }
    }

    @Test
    @DisplayName("compressed data that ends before its stream does, or is none, is damage")
    void brokenStream() throws Exception {
        assertTrue(unreadable(0x78, 0x9C, 0x03));
        assertTrue(unreadable(0x78, 0x9C, 0xFF, 0xFF, 0xFF, 0xFF));
    }
}
