/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSString;

import java.util.Arrays;

/**
 * The text of a name, a title or another short string of a PDF.
 *
 * <p>
 * Any number of entries may share one string of many megabytes, and PDFBox
 * makes a copy of it, at two bytes a character, each time one of them is asked
 * for. So a string that is longer than such a field ever is gets cut before it
 * is turned into text.
 */
public final class PdfStrings {

    /** Bytes of a string that are read. */
    public static final int MAX_BYTES = 4_096;

    private PdfStrings() {
    }

    /** The text under {@code key}, cut; null when there is no string. */
    public static String text(COSDictionary dictionary, COSName key) {
        return dictionary == null ? null : text(dictionary.getDictionaryObject(key));
    }

    /**
     * A string that is looked up by its text: whole, or null when it is longer than
     * such a name ever is, since two long ones may begin alike.
     */
    public static String name(COSBase value) {
        return value instanceof COSString string && string.getBytes().length <= MAX_BYTES ? string.getString() : null;
    }

    /** The text of a string, cut; null for anything else. */
    public static String text(COSBase value) {
        if (!(value instanceof COSString string)) {
            return null;
        }
        byte[] bytes = string.getBytes();
        return bytes.length <= MAX_BYTES ? string.getString() : new COSString(Arrays.copyOf(bytes, MAX_BYTES)).getString() + "…";
    }
}
