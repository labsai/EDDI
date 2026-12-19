/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A content type that says nothing - absent, blank or
 * {@code application/octet-stream} - is not a mislabel.
 *
 * <p>
 * Multipart clients that do not know a part's type send the generic one. It was
 * compared with the detected type like a specific claim, so every file with a
 * recognisable signature was refused as a "MIME type mismatch".
 */
class MimeValidatorUndeclaredTypeTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 'I', 'H', 'D', 'R'};
    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n".getBytes();

    @ParameterizedTest
    @ValueSource(strings = {"application/octet-stream", "Application/Octet-Stream", "application/octet-stream; name=photo.png", " "})
    @DisplayName("a generic or blank declared type is compatible with content of any signature")
    void genericTypeIsCompatibleWithRecognisedContent(String declared) {
        assertTrue(MimeValidator.isCompatibleContent(declared, PNG));
        assertTrue(MimeValidator.isCompatibleContent(declared, PDF));
        assertTrue(MimeValidator.isCompatible(declared, "application/zip"));
    }

    @Test
    @DisplayName("a specific declared type that contradicts the content is still refused")
    void specificWrongTypeIsStillRefused() {
        assertFalse(MimeValidator.isCompatibleContent("application/pdf", PNG));
        assertFalse(MimeValidator.isCompatibleContent("image/png", PDF));
        assertFalse(MimeValidator.isCompatibleContent("image/png", "plain text, no signature".getBytes()));
    }

    @Test
    @DisplayName("an undeclared type is handed to the store as null, a declared one as it is")
    void undeclaredBecomesNull() {
        assertNull(MimeValidator.declaredOrNull(null));
        assertNull(MimeValidator.declaredOrNull(""));
        assertNull(MimeValidator.declaredOrNull("application/octet-stream"));
        assertNull(MimeValidator.declaredOrNull("APPLICATION/OCTET-STREAM; charset=binary"));
        assertEquals("image/png", MimeValidator.declaredOrNull("image/png"));
        assertEquals("text/plain; charset=utf-8", MimeValidator.declaredOrNull("text/plain; charset=utf-8"));
    }
}
