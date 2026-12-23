/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.configs.changes.ChangeNotePolicy.Mode;
import ai.labs.eddi.configs.changes.ChangeNotePolicy.NoteRejectedException;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ChangeNotePolicy")
class ChangeNotePolicyTest {

    private static ChangeNotePolicy policy(String mode, int maxLength) {
        return new ChangeNotePolicy(mode, maxLength, new SecretScrubber(new ObjectMapper()));
    }

    @Test
    void optionalModeAcceptsANoteAndItsAbsence() throws Exception {
        ChangeNotePolicy policy = policy("optional", 280);

        assertEquals("Raised the temperature", policy.accept("  Raised the temperature ", true));
        assertNull(policy.accept(null, true));
        assertNull(policy.accept("   ", true));
    }

    @Test
    void requiredModeRefusesAConfigWriteWithoutANoteOnly() throws Exception {
        ChangeNotePolicy policy = policy("required", 280);

        NoteRejectedException e = assertThrows(NoteRejectedException.class, () -> policy.accept(null, true));
        // isMissingChangeNote in the UIs' api-client.ts recognises exactly this start,
        // the bracket included.
        assertTrue(e.getMessage().startsWith("This deployment requires a change note: send the X-EDDI-Change-Note header ("), e.getMessage());
        assertTrue(e.getMessage().contains("at most 280 characters"), e.getMessage());
        assertTrue(e.getMessage().contains("X-EDDI-Change-Note"), e.getMessage());
        assertNull(policy.accept(null, false), "a write outside the configuration collections is not asked");
        assertEquals("why", policy.accept("why", true));
    }

    @Test
    void offModeDropsNotes() throws Exception {
        assertNull(policy("off", 280).accept("ignored", true));
        assertNull(policy("off", 280).accept(null, true));
    }

    @Test
    void anOverLongNoteIsRefusedNotTruncated() throws Exception {
        ChangeNotePolicy policy = policy("optional", 5);

        assertEquals("12345", policy.accept("12345", true));
        assertThrows(NoteRejectedException.class, () -> policy.accept("123456", true));
        // Counted in code points: five emoji are five characters.
        assertEquals("😀😀😀😀😀", policy.accept("😀😀😀😀😀", true));
    }

    @Test
    void controlAndInvisibleFormattingCharactersAreRemoved() throws Exception {
        ChangeNotePolicy policy = policy("optional", 280);
        String bidiOverride = new String(Character.toChars(0x202E));
        String zeroWidth = new String(Character.toChars(0x200B));
        String lineSeparator = new String(Character.toChars(0x2028));

        assertEquals("a b", policy.accept("a\nb", true));
        assertEquals("abc", policy.accept("a" + bidiOverride + "b" + zeroWidth + lineSeparator + "c", true));
        assertNull(policy.accept("\t\r\n", true));
    }

    @Test
    void aNoteThatLooksLikeACredentialIsRefused() {
        ChangeNotePolicy policy = policy("optional", 280);

        NoteRejectedException e = assertThrows(NoteRejectedException.class,
                () -> policy.accept("Q7mZ2xL9pR4vT8kW3nB6yH1c", true));
        assertEquals("Change notes must not contain credentials", e.getMessage());
    }

    @Test
    void theModeIsParsedStrictly() {
        assertEquals(Mode.REQUIRED, ChangeNotePolicy.parseMode(" Required "));
        assertEquals(Mode.OPTIONAL, ChangeNotePolicy.parseMode(null));
        assertThrows(IllegalArgumentException.class, () -> ChangeNotePolicy.parseMode("mandatory"));
    }
}
