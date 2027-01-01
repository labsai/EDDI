/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.utils;

import java.text.Normalizer;
import java.text.Normalizer.Form;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Compares text that can be written in more than one way in Unicode: an "u"
 * with two dots is one character (composed, NFC) or a "u" followed by a
 * combining mark (decomposed, NFD). Both look the same, so a person or a model
 * that types one means the other as well. macOS writes file names decomposed,
 * and some PDFs hold such text; most keyboards and models write it composed.
 *
 * @since 6.8.0
 */
public final class UnicodeText {

    private UnicodeText() {
    }

    /** The text composed (NFC); {@code null} stays {@code null}. */
    public static String composed(String text) {
        return text == null ? null : Normalizer.normalize(text, Form.NFC);
    }

    /** The text composed and lower-cased, to look for a part of it. */
    public static String folded(String text) {
        return text == null ? null : composed(text).toLowerCase(Locale.ROOT);
    }

    /** {@link String#equalsIgnoreCase}, whichever way each text is written. */
    public static boolean equalsIgnoreCase(String one, String other) {
        return one != null && other != null && (one.equalsIgnoreCase(other) || composed(one).equalsIgnoreCase(composed(other)));
    }

    /**
     * {@code name} as one of {@code known} spells it: itself when it is one of
     * them, else the known name that is the same text written the other way. When
     * several spellings of it are known, or none, {@code name} is returned.
     */
    public static String asKnown(Collection<String> known, String name) {
        if (known == null || name == null || known.contains(name)) {
            return name;
        }
        String wanted = composed(name);
        List<String> same = known.stream().filter(k -> k != null && wanted.equals(composed(k))).distinct().toList();
        return same.size() == 1 ? same.get(0) : name;
    }
}
