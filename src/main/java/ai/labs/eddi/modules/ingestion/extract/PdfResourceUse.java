/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Charges a page for what PDFBox is about to build from its resources, and says
 * which of them it must not build.
 *
 * <p>
 * {@link PdfStructure} counts each object of a file once, when it is parsed.
 * PDFBox then builds fonts, colour spaces, functions, shadings, patterns and
 * graphics states out of them, one for every dictionary that stands for one,
 * and forty fonts may name the same list. So before an operator that makes
 * PDFBox build something, everything that resource reaches is charged at what
 * becomes of it, again for each resource that reaches it. The walk does not
 * look at what kind of object a list belongs to: it charges all of them, so
 * that a kind nobody thought of is charged too.
 *
 * <p>
 * When a page is drawn, two more rules hold. A number in the file that PDFBox
 * would allocate by must be one a real document has; an object beyond that is
 * not built ({@link Verdict#TOO_LARGE}). And shadings made of triangles or
 * patches are left out ({@link Verdict#LEFT_OUT}): they add shades, not
 * information, and each is a program for a surface of any size.
 */
final class PdfResourceUse {

    /** What may be done with a resource when a page is drawn. */
    enum Verdict {
        DRAWN, LEFT_OUT, TOO_LARGE
    }

    /**
     * What an element of a list becomes at most: a boxed number or a name in two
     * maps, or a small object of its own.
     */
    private static final int ELEMENT = 160;
    private static final int ENTRY = 64;
    private static final int OBJECT = 256;

    /** A font object with its encoding, before anything of its own. */
    private static final int FONT = 64 * 1024;

    /** Colourants of a DeviceN space: the limit of the format. */
    static final int MAX_COLOURANTS = 32;

    /**
     * Inputs of a sampled function: it reads two to their power samples a colour.
     */
    static final int MAX_FUNCTION_INPUTS = 8;

    /** Samples of one, all outputs together; four inks in 17 steps are 334,084. */
    static final long MAX_FUNCTION_SAMPLES = 1_000_000;

    /** Functions joined to one. */
    static final int MAX_JOINED_FUNCTIONS = 256;

    /** Bytes of a function written as a program. */
    static final int MAX_FUNCTION_PROGRAM = 64 * 1024;

    /**
     * Not built with the object that names them: what it belongs to, what has
     * operators of its own, and what is charged where it is read.
     */
    private static final Set<COSName> ELSEWHERE = Set.of(COSName.PARENT, COSName.P, COSName.RESOURCES, COSName.W, COSName.W2,
            COSName.FONT_FILE, COSName.FONT_FILE2, COSName.FONT_FILE3, COSName.METADATA);

    private PdfResourceUse() {
    }

    /**
     * A page begins: what the one before it built is let go, and what PDFBox makes
     * of this one's own lists is charged.
     *
     * @param draws
     *            whether it is drawn, not only read
     */
    static void pageStarts(PDPage page, boolean draws) {
        PdfStructure.pageStarts();
        COSDictionary dictionary = page.getCOSObject();
        chargeList(dictionary.getCOSArray(COSName.B));
        if (draws) {
            chargeList(dictionary.getCOSArray(COSName.ANNOTS));
            use(dictionary.getCOSDictionary(COSName.GROUP), true);
        }
    }

    private static void chargeList(COSArray list) {
        if (list != null) {
            PdfStructure.chargePage((long) list.size() * ELEMENT);
        }
    }

    /**
     * To be called before PDFBox carries out {@code operator}.
     *
     * @param draws
     *            whether the page is drawn: text extraction builds fonts, graphics
     *            states and forms only
     */
    static Verdict use(PDResources resources, Operator operator, List<COSBase> operands, boolean draws) {
        if (resources == null) {
            return Verdict.DRAWN;
        }
        COSDictionary dictionary = resources.getCOSObject();
        return switch (operator.getName()) {
            case "Tf" -> use(named(dictionary, COSName.FONT, operands, true), draws);
            case "gs" -> use(named(dictionary, COSName.EXT_G_STATE, operands, true), draws);
            case "Do" -> use(named(dictionary, COSName.XOBJECT, operands, true), draws);
            case "sh" -> draws ? use(named(dictionary, COSName.SHADING, operands, true), true) : Verdict.DRAWN;
            case "scn", "SCN" -> draws ? use(named(dictionary, COSName.PATTERN, operands, false), true) : Verdict.DRAWN;
            case "cs", "CS" -> draws ? colourSpace(dictionary, operands.isEmpty() ? null : operands.getFirst()) : Verdict.DRAWN;
            case "g", "G" -> draws ? byDefault(dictionary, COSName.DEFAULT_GRAY) : Verdict.DRAWN;
            case "rg", "RG" -> draws ? byDefault(dictionary, COSName.DEFAULT_RGB) : Verdict.DRAWN;
            case "k", "K" -> draws ? byDefault(dictionary, COSName.DEFAULT_CMYK) : Verdict.DRAWN;
            default -> Verdict.DRAWN;
        };
    }

    private static COSBase named(COSDictionary resources, COSName kind, List<COSBase> operands, boolean first) {
        COSDictionary all = resources.getCOSDictionary(kind);
        return all == null || operands.isEmpty() || !((first ? operands.getFirst() : operands.getLast()) instanceof COSName name)
                ? null
                : all.getDictionaryObject(name);
    }

    private static Verdict colourSpace(COSDictionary resources, COSBase name) {
        if (COSName.DEVICEGRAY.equals(name)) {
            return byDefault(resources, COSName.DEFAULT_GRAY);
        }
        if (COSName.DEVICERGB.equals(name)) {
            return byDefault(resources, COSName.DEFAULT_RGB);
        }
        if (COSName.DEVICECMYK.equals(name)) {
            return byDefault(resources, COSName.DEFAULT_CMYK);
        }
        return name instanceof COSName other ? byDefault(resources, other) : Verdict.DRAWN;
    }

    private static Verdict byDefault(COSDictionary resources, COSName name) {
        COSDictionary spaces = resources.getCOSDictionary(COSName.COLORSPACE);
        return spaces == null ? Verdict.DRAWN : use(spaces.getDictionaryObject(name), true);
    }

    /**
     * Charges {@code resource} the first time a page uses it; later uses find what
     * was built in PDFBox's cache.
     */
    private static Verdict use(COSBase resource, boolean draws) {
        if (resource == null || resource instanceof COSName || resource instanceof COSNumber) {
            return Verdict.DRAWN;
        }
        Map<COSBase, Verdict> used = PdfStructure.usedOnPage();
        Verdict known = used.get(resource);
        if (known == null) {
            if (resource instanceof COSDictionary font && COSName.FONT.equals(font.getCOSName(COSName.TYPE))) {
                PdfStructure.chargePage(FONT);
            }
            known = walk(resource, draws);
            used.put(resource, known);
        }
        return known;
    }

    private static Verdict walk(COSBase resource, boolean draws) {
        Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<COSBase> open = new ArrayDeque<>();
        open.add(resource);
        Verdict verdict = Verdict.DRAWN;
        while (!open.isEmpty()) {
            COSBase next = open.poll();
            COSBase object = next instanceof COSObject reference ? reference.getObject() : next;
            if (!(object instanceof COSArray || object instanceof COSDictionary) || !seen.add(object)) {
                continue;
            }
            if (object instanceof COSArray array) {
                PdfStructure.chargePage(OBJECT + (long) array.size() * ELEMENT);
                if (draws && !isSaneColourSpace(array)) {
                    return Verdict.TOO_LARGE;
                }
                for (int i = 0; i < array.size(); i++) {
                    addNested(array.get(i), open);
                }
            } else if (object instanceof COSDictionary dictionary) {
                PdfStructure.chargePage(OBJECT + (long) dictionary.size() * ENTRY);
                if (draws) {
                    if (!isSaneFunction(dictionary)) {
                        return Verdict.TOO_LARGE;
                    }
                    int shading = dictionary.getInt(COSName.SHADING_TYPE);
                    if (shading >= 4 && shading <= 7) {
                        verdict = Verdict.LEFT_OUT;
                    }
                }
                dictionary.forEach((key, value) -> {
                    if (!ELSEWHERE.contains(key)) {
                        addNested(value, open);
                    }
                });
            }
        }
        return verdict;
    }

    private static void addNested(COSBase value, Deque<COSBase> open) {
        if (value instanceof COSObject || value instanceof COSArray || value instanceof COSDictionary) {
            open.add(value);
        }
    }

    /**
     * The number of components sizes what PDFBox makes of every colour, and for an
     * indexed space of all of its colours at once.
     */
    private static boolean isSaneColourSpace(COSArray array) {
        if (array.size() < 2) {
            return true;
        }
        COSBase family = array.getObject(0);
        if (COSName.DEVICEN.equals(family)) {
            return !(array.getObject(1) instanceof COSArray names) || names.size() <= MAX_COLOURANTS;
        }
        if (COSName.ICCBASED.equals(family) && array.getObject(1) instanceof COSStream profile) {
            int components = profile.getInt(COSName.N);
            return components == 1 || components == 3 || components == 4;
        }
        return true;
    }

    /**
     * Whether the function of a {@code Separation} or {@code DeviceN} is one PDFBox
     * may build: for images, whose colours are converted outside the operators
     * above. Charged once a page for each such colour space, as PDFBox builds and
     * keeps it, however often an image in it is drawn or checked.
     */
    static boolean isSaneTint(COSArray colourSpace) {
        if (!(colourSpace.getObject(3) instanceof COSDictionary function)) {
            return true;
        }
        Map<COSArray, Verdict> tints = PdfStructure.tintsOnPage();
        Verdict known = tints.get(colourSpace);
        if (known == null) {
            known = walk(function, true);
            tints.put(colourSpace, known);
        }
        return known != Verdict.TOO_LARGE;
    }

    /**
     * A sampled function is a table of the size it states, whatever the stream
     * holds.
     */
    private static boolean isSaneFunction(COSDictionary function) {
        switch (function.getInt(COSName.FUNCTION_TYPE)) {
            case 0 -> {
                COSArray sizes = function.getCOSArray(COSName.SIZE);
                COSArray range = function.getCOSArray(COSName.RANGE);
                if (sizes == null || range == null) {
                    return true;
                }
                if (sizes.size() > MAX_FUNCTION_INPUTS) {
                    return false;
                }
                long samples = Math.max(1, range.size() / 2);
                long rows = 1;
                for (int i = 0; i < sizes.size(); i++) {
                    long size = sizes.getObject(i) instanceof COSNumber number ? number.longValue() : 0;
                    if (size < 0 || size > MAX_FUNCTION_SAMPLES) {
                        return false;
                    }
                    rows *= Math.max(1, size);
                    if (rows * samples > MAX_FUNCTION_SAMPLES) {
                        return false;
                    }
                }
                PdfStructure.chargePage(rows * (24 + 4 * samples));
                return true;
            }
            case 3 -> {
                COSArray functions = function.getCOSArray(COSName.FUNCTIONS);
                return functions == null || functions.size() <= MAX_JOINED_FUNCTIONS;
            }
            case 4 -> {
                return function instanceof COSStream program && isShort(program);
            }
            default -> {
                return true;
            }
        }
    }

    private static boolean isShort(COSStream program) {
        try (InputStream in = program.createInputStream()) {
            return in.readNBytes(MAX_FUNCTION_PROGRAM + 1).length <= MAX_FUNCTION_PROGRAM;
        } catch (IOException e) {
            return false;
        }
    }
}
