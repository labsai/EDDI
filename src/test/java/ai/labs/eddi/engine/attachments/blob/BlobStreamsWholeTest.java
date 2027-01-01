/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments.blob;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("BlobStreams.whole")
class BlobStreamsWholeTest {

    private static final byte[] BYTES = {1, 2, 3, 4, 5};

    private static InputStream whole(long size) {
        return BlobStreams.whole(new ByteArrayInputStream(BYTES), size);
    }

    @Test
    @DisplayName("an object of its recorded size reads as it is, also byte by byte and after a skip")
    void complete() throws IOException {
        assertArrayEquals(BYTES, whole(5).readAllBytes());
        try (InputStream in = whole(5)) {
            assertEquals(2, in.skip(2));
            assertEquals(3, in.read());
            assertArrayEquals(new byte[]{4, 5}, in.readAllBytes());
            assertEquals(-1, in.read());
        }
        assertEquals(0, BlobStreams.whole(InputStream.nullInputStream(), 0).readAllBytes().length);
    }

    @Test
    @DisplayName("an object that ends early is damaged, not short; a reader that stops before is not told")
    void cutShort() throws IOException {
        assertThrows(BlobDamagedException.class, () -> whole(6).readAllBytes());
        try (InputStream in = whole(6)) {
            assertArrayEquals(BYTES, in.readNBytes(5));
            assertThrows(BlobDamagedException.class, in::read);
        }
    }
}
