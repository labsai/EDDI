/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSBoolean;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNumber;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDResources;

import java.util.List;
import java.util.Optional;

/**
 * The check an image must pass before PDFBox allocates a raster or a decode
 * buffer for it, on what its dictionary declares.
 *
 * <p>
 * Neither existing bound sees an image raster: {@link PdfStreamBudget} skips
 * image streams, and {@link PdfDecodeBudget} counts what a filter writes, not
 * the raster PDFBox then sizes from {@code /Width} and {@code /Height}. A
 * hundred bytes of dictionary can ask for a 100,000 × 100,000 raster. So the
 * image is refused here when
 * <ul>
 * <li>a dimension is missing, not a positive whole number, or beyond what a
 * raster can hold;</li>
 * <li>its colour space, or any colour space PDFBox builds under it (an
 * alternate, a base, a process or spot space), has more than
 * {@value #MAX_COMPONENTS} components, or names itself;</li>
 * <li>it, a mask PDFBox would decode with it ({@code /SMask}, a stream
 * {@code /Mask}), or the image PDFBox builds when it applies that mask — at the
 * larger of the two widths and the larger of the two heights — has more than
 * {@link ImageLimits#maxPixels()} pixels; or a CCITT image's decode buffer,
 * which PDFBox sizes from the decode parameters' {@code /Columns}, does;</li>
 * <li>its pixels are converted through a DeviceN colour space and could hold
 * more than {@value #MAX_DEVICE_N_VALUES} distinct values: PDFBox converts them
 * through a cache that keeps one entry per distinct value for the whole image,
 * so the number of values is what is bounded;</li>
 * <li>what decoding it would take — the decoded samples, which the budget will
 * count, plus the buffers and rasters built from them, which it will not — is
 * more than the thread's budget has left.</li>
 * </ul>
 *
 * <p>
 * Every entry is read <b>the way PDFBox reads it</b>: an inline image's
 * abbreviated key first ({@code /W} before {@code /Width}); an XObject's full
 * key only for its size and stencil flag, but its full key and then the
 * abbreviation for its colour space and bit depth ({@code /ColorSpace} then
 * {@code /CS}). A guard that read a different key from the one PDFBox then
 * sizes its raster from would check one number and allocate another. For the
 * same reason only {@code DeviceGray}, {@code DeviceRGB} and {@code DeviceCMYK}
 * are built-in names, resolved through the resources' {@code /DefaultGray},
 * {@code /DefaultRGB} and {@code /DefaultCMYK} — every other name
 * ({@code /Lab}, {@code /Indexed}, an XObject's {@code /G}) is looked up in the
 * resources, as PDFBox looks it up.
 *
 * <p>
 * Everything is computed in {@code long} with exact arithmetic: a product that
 * would overflow is refused, never wrapped. A colour space whose component
 * count cannot be told is assumed to have four, the most an ordinary one has.
 *
 * <p>
 * A JPEG's own frame header can declare a different size from its dictionary;
 * {@link ImageNormalizer} reads it and checks it here as well
 * ({@link #check(Declared, long, long, int)}).
 */
final class ImageDecodeGuard {

    /** Most components a colour space may have before the image is refused. */
    static final int MAX_COMPONENTS = 32;

    /** Components assumed where the colour space does not say. */
    static final int UNKNOWN_COMPONENTS = 4;

    /** {@link #components} for a colour space with too many components. */
    static final int TOO_MANY = -1;

    /** {@link #components} for a colour space name that resolves to nothing. */
    static final int UNRESOLVED = -2;

    /**
     * How many levels deep a colour space is followed: names through the resources,
     * alternates, bases.
     */
    static final int MAX_COLOUR_SPACE_NAMES = 8;

    /** How many colour spaces one image's colour space may consist of. */
    static final int MAX_COLOUR_SPACE_NODES = 256;

    /**
     * The most distinct pixel values an image converted through a DeviceN colour
     * space may have, 512 × 512. PDFBox's {@code PDDeviceN} converts such an image
     * through a {@code HashMap} keyed by the text of every distinct pixel value (a
     * string, an {@code int[3]} and a map node each, roughly 100 to 150 bytes),
     * kept for the whole image; at this bound that is tens of megabytes at most. An
     * image whose sampled pixels and whose sample bits both allow more is refused.
     */
    static final long MAX_DEVICE_N_VALUES = 1L << 18;

    /** Bytes per pixel of the RGB(A) image PDFBox builds from any raster. */
    private static final int RGB_BYTES = 4;

    /**
     * Bytes per pixel of applying a mask: the scaled mask, the scaled image, the
     * result.
     */
    private static final int MASKING_BYTES = 1 + RGB_BYTES + RGB_BYTES;

    /** PDFBox's default {@code /Columns} of a CCITT image. */
    private static final int CCITT_DEFAULT_COLUMNS = 1728;

    private ImageDecodeGuard() {
    }

    /** Why an image is not decoded. */
    enum Refusal {
        /**
         * A dimension missing, not a positive whole number, or too large for a raster.
         */
        BAD_DIMENSIONS,
        /** A colour space with more than {@value #MAX_COMPONENTS} components. */
        TOO_MANY_COMPONENTS,
        /**
         * A colour space name with no entry in the resources, or chained deeper than
         * {@value #MAX_COLOUR_SPACE_NAMES} names.
         */
        BAD_COLOUR_SPACE,
        /** More pixels than {@link ImageLimits#maxPixels()}. */
        TOO_MANY_PIXELS,
        /** More than the decode budget has left. */
        OVER_BUDGET
    }

    /**
     * What an image's dictionary declares.
     *
     * @param width
     *            pixels
     * @param height
     *            pixels
     * @param components
     *            colour components per pixel, 1..{@value #MAX_COMPONENTS}, or
     *            {@link #TOO_MANY}
     * @param bitsPerComponent
     *            1..16
     * @param nestedComponents
     *            the most components of a colour space PDFBox converts the image's
     *            pixels through on the way to RGB — a Separation's or DeviceN's
     *            alternate, a DeviceN's process or spot space, an ICC profile's
     *            alternate — each of which costs a raster of its own at the image's
     *            size; 0 when there is none
     * @param deviceN
     *            whether the pixels are converted through a DeviceN colour space,
     *            at the top level or under it, which PDFBox does through a cache of
     *            one entry per distinct pixel value
     */
    record Declared(long width, long height, int components, int bitsPerComponent, int nestedComponents, boolean deviceN) {

        Declared(long width, long height, int components, int bitsPerComponent) {
            this(width, height, components, bitsPerComponent, 0, false);
        }

        Declared(long width, long height, int components, int bitsPerComponent, int nestedComponents) {
            this(width, height, components, bitsPerComponent, nestedComponents, false);
        }

        /**
         * The most distinct pixel values the image can have at this subsampling: no
         * more than its sampled pixels, and no more than its sample bits can tell
         * apart.
         */
        long distinctValues(int subsampling) {
            long sampled = sampledPixels(subsampling);
            long bits = (long) Math.max(1, components) * bitsPerComponent;
            return bits >= 62 ? sampled : Math.min(sampled, 1L << bits);
        }

        long pixels() {
            return Math.multiplyExact(width, height);
        }

        /** Bytes of decoded samples: whole rows, each rounded up to a byte. */
        long decodedBytes() {
            long rowBits = Math.multiplyExact(Math.multiplyExact(width, components), bitsPerComponent);
            return Math.multiplyExact((rowBits + 7) / 8, height);
        }

        /**
         * Bytes of the rasters decoding builds at this subsampling: one sample byte per
         * component, one per component of the widest colour space the pixels are
         * converted through, plus the RGB(A) image.
         */
        long rasterBytes(int subsampling) {
            return Math.multiplyExact(sampledPixels(subsampling),
                    (long) components + Math.max(0, nestedComponents) + RGB_BYTES);
        }

        long sampledPixels(int subsampling) {
            return Math.multiplyExact(ceilDiv(width, subsampling), ceilDiv(height, subsampling));
        }
    }

    /**
     * An image dictionary entry, read as PDFBox reads it: an inline image's
     * abbreviated key first, then the full one; an XObject's full key only.
     */
    static COSBase entry(COSDictionary dictionary, boolean inline, COSName key, COSName abbreviation) {
        return inline ? dictionary.getDictionaryObject(abbreviation, key) : dictionary.getDictionaryObject(key);
    }

    /**
     * {@code /BitsPerComponent} and {@code /ColorSpace}, which PDFBox reads from
     * either spelling for an XObject too: the full key first, the abbreviation when
     * it is absent (an inline image: the abbreviation first). The dimensions have
     * no such fallback for an XObject, see {@link #entry}.
     */
    static COSBase eitherSpelling(COSDictionary dictionary, boolean inline, COSName key, COSName abbreviation) {
        return inline ? dictionary.getDictionaryObject(abbreviation, key) : dictionary.getDictionaryObject(key, abbreviation);
    }

    /**
     * @param image
     *            the image dictionary, or an inline image's parameters
     * @param inline
     *            whether it is an inline image, which decides the keys read
     * @param filters
     *            its filter chain, abbreviations expanded
     *            ({@link ImageNormalizer#filters})
     * @param resources
     *            where named and default colour spaces are looked up; may be null
     * @param maxPixels
     *            per image, per mask and per masked result
     * @param remainingBudget
     *            what the thread's decode budget has left
     * @param subsampling
     *            the subsampling the image would be decoded at, at least 1
     * @return why the image must not be decoded, or empty when it may be
     */
    static Optional<Refusal> check(COSDictionary image, boolean inline, List<String> filters, PDResources resources,
                                   long maxPixels, long remainingBudget, int subsampling) {
        int sampling = Math.max(1, subsampling);
        Optional<Declared> declared = declared(image, inline, resources);
        if (declared.isEmpty()) {
            return Optional.of(Refusal.BAD_DIMENSIONS);
        }
        Declared main = declared.get();
        Optional<Refusal> refusal = check(main, maxPixels, remainingBudget, sampling);
        if (refusal.isPresent()) {
            return refusal;
        }
        try {
            long cost = Math.addExact(main.decodedBytes(), main.rasterBytes(sampling));
            long ccittCost = ccittCost(image, filters, main.height(), maxPixels);
            if (ccittCost < 0) {
                return Optional.of(ccittCost == CCITT_TOO_MANY_PIXELS ? Refusal.TOO_MANY_PIXELS : Refusal.BAD_DIMENSIONS);
            }
            cost = Math.addExact(cost, ccittCost);
            if (!inline) {
                for (COSName key : new COSName[]{COSName.SMASK, COSName.MASK}) {
                    COSBase mask = image.getDictionaryObject(key);
                    if (mask instanceof COSArray) {
                        // A colour key: a mask and an ARGB image at the image's size
                        cost = Math.addExact(cost, Math.multiplyExact(main.sampledPixels(sampling), 1 + RGB_BYTES));
                        continue;
                    }
                    if (!(mask instanceof COSStream maskStream)) {
                        continue;
                    }
                    Optional<Declared> maskDeclared = declared(maskStream, false, null);
                    if (maskDeclared.isEmpty()) {
                        return Optional.of(Refusal.BAD_DIMENSIONS);
                    }
                    Declared masked = maskDeclared.get();
                    Optional<Refusal> maskComponents = componentRefusal(masked);
                    if (maskComponents.isPresent()) {
                        return maskComponents;
                    }
                    if (masked.pixels() > maxPixels || deviceNRefusal(masked, sampling)) {
                        return Optional.of(Refusal.TOO_MANY_PIXELS);
                    }
                    // A mask is decoded through the same filters as an image: a CCITT one sizes
                    // its buffer from its own /Columns and /Rows, whatever the mask declares
                    long maskCcitt = ccittCost(maskStream, ImageNormalizer.filters(maskStream, false), masked.height(), maxPixels);
                    if (maskCcitt < 0) {
                        return Optional.of(maskCcitt == CCITT_TOO_MANY_PIXELS ? Refusal.TOO_MANY_PIXELS : Refusal.BAD_DIMENSIONS);
                    }
                    cost = Math.addExact(cost, maskCcitt);
                    // PDFBox applies the mask at the larger width and the larger height of the
                    // two: a 1,568 × 1 image with a 1 × 1,000,000 mask is masked at 1,568 ×
                    // 1,000,000
                    long width = Math.max(ceilDiv(main.width(), sampling), ceilDiv(masked.width(), sampling));
                    long height = Math.max(ceilDiv(main.height(), sampling), ceilDiv(masked.height(), sampling));
                    long result = Math.multiplyExact(width, height);
                    if (result > maxPixels) {
                        return Optional.of(Refusal.TOO_MANY_PIXELS);
                    }
                    cost = Math.addExact(cost, Math.addExact(masked.decodedBytes(), masked.rasterBytes(sampling)));
                    cost = Math.addExact(cost, Math.multiplyExact(result, MASKING_BYTES));
                }
            }
            return cost > remainingBudget ? Optional.of(Refusal.OVER_BUDGET) : Optional.empty();
        } catch (ArithmeticException overflow) {
            return Optional.of(Refusal.OVER_BUDGET);
        }
    }

    /** {@link #ccittCost} for a buffer of more pixels than allowed. */
    private static final long CCITT_TOO_MANY_PIXELS = -2;

    /**
     * Bytes of the buffer a CCITT filter in the chain allocates, 0 when there is
     * none, -1 for unusable {@code /Columns}, {@link #CCITT_TOO_MANY_PIXELS} past
     * {@code maxPixels}. PDFBox sizes it from {@code /Columns} and its rows, not
     * from the width and height declared.
     */
    private static long ccittCost(COSDictionary image, List<String> filters, long declaredHeight, long maxPixels) {
        int ccitt = filters.indexOf("CCITTFaxDecode");
        if (ccitt < 0) {
            return 0;
        }
        long columns = ccittColumns(image, ccitt);
        if (columns <= 0) {
            return -1;
        }
        // Its rows as CCITTFaxFilter reads them: /Height (long name first) when it and
        // /Rows are both positive, else the larger of the two; never fewer than the
        // image itself declares
        long ccittHeight = image.getInt(COSName.HEIGHT, COSName.H, 0);
        long ccittRows = decodeParams(image, ccitt).getInt(COSName.ROWS, 0);
        long rows = Math.max(declaredHeight, ccittRows > 0 && ccittHeight > 0 ? ccittHeight : Math.max(ccittRows, ccittHeight));
        if (Math.multiplyExact(columns, rows) > maxPixels) {
            return CCITT_TOO_MANY_PIXELS;
        }
        return Math.multiplyExact((columns + 7) / 8, rows);
    }

    /**
     * The checks on a declared size alone: components, pixels, and decoded samples
     * plus rasters against the budget.
     */
    static Optional<Refusal> check(Declared declared, long maxPixels, long remainingBudget, int subsampling) {
        Optional<Refusal> components = componentRefusal(declared);
        if (components.isPresent()) {
            return components;
        }
        try {
            if (declared.pixels() > maxPixels) {
                return Optional.of(Refusal.TOO_MANY_PIXELS);
            }
            long cost = Math.addExact(declared.decodedBytes(), declared.rasterBytes(Math.max(1, subsampling)));
            if (cost > remainingBudget) {
                return Optional.of(Refusal.OVER_BUDGET);
            }
            return deviceNRefusal(declared, Math.max(1, subsampling)) ? Optional.of(Refusal.TOO_MANY_PIXELS) : Optional.empty();
        } catch (ArithmeticException overflow) {
            return Optional.of(Refusal.OVER_BUDGET);
        }
    }

    /**
     * Reads the declared size, or empty when a dimension is missing, not a positive
     * whole number, or more than {@link Integer#MAX_VALUE} (a raster's limit), or
     * the bit depth is not 1..16.
     */
    static Optional<Declared> declared(COSDictionary image, boolean inline, PDResources resources) {
        long width = positiveWhole(entry(image, inline, COSName.WIDTH, COSName.W));
        long height = positiveWhole(entry(image, inline, COSName.HEIGHT, COSName.H));
        if (width <= 0 || height <= 0) {
            return Optional.empty();
        }
        COSBase colorSpace = eitherSpelling(image, inline, COSName.COLORSPACE, COSName.CS);
        if (isStencil(image, inline)) {
            // One bit, but not necessarily one component: PDFBox substitutes DeviceGray
            // only when no colour space is given, and takes its one-bit path only for one
            // component — any other count gets an interleaved raster of that many bytes a
            // pixel
            if (colorSpace == null) {
                return Optional.of(new Declared(width, height, 1, 1));
            }
            Walk walk = new Walk();
            int components = resolve(colorSpace, named(resources), 0, false, inline, true, walk);
            return Optional.of(new Declared(width, height, components, 1, walk.nested, walk.deviceN));
        }
        COSBase bits = eitherSpelling(image, inline, COSName.BITS_PER_COMPONENT, COSName.BPC);
        int bitsPerComponent = 8;
        if (bits != null) {
            long value = positiveWhole(bits);
            if (value < 1 || value > 16) {
                return Optional.empty();
            }
            bitsPerComponent = (int) value;
        }
        Walk walk = new Walk();
        int components = resolve(colorSpace, named(resources), 0, false, inline, true, walk);
        return Optional.of(new Declared(width, height, components, bitsPerComponent, walk.nested, walk.deviceN));
    }

    /**
     * Whether a DeviceN conversion could build more cache entries than
     * {@link #MAX_DEVICE_N_VALUES}.
     */
    private static boolean deviceNRefusal(Declared declared, int subsampling) {
        return declared.deviceN() && declared.distinctValues(subsampling) > MAX_DEVICE_N_VALUES;
    }

    private static COSDictionary named(PDResources resources) {
        return resources == null ? null : resources.getCOSObject().getCOSDictionary(COSName.COLORSPACE);
    }

    /** Whether PDFBox treats the image as a stencil mask. */
    static boolean isStencil(COSDictionary image, boolean inline) {
        return entry(image, inline, COSName.IMAGE_MASK, COSName.IM) instanceof COSBoolean flag && flag.getValue();
    }

    /**
     * The component count of a colour space: 1..{@value #MAX_COMPONENTS},
     * {@link #TOO_MANY} past that, {@link #UNRESOLVED} for a name PDFBox could not
     * resolve either (or one chained too deep), {@value #UNKNOWN_COMPONENTS} where
     * the colour space does not say.
     */
    static int components(COSBase colorSpace, PDResources resources) {
        return components(colorSpace, resources, false);
    }

    /** {@link #components(COSBase, PDResources)} for an inline image or not. */
    static int components(COSBase colorSpace, PDResources resources, boolean inline) {
        return resolve(colorSpace, named(resources), 0, false, inline, true, new Walk());
    }

    /**
     * What a walk over a colour space's tree has seen besides the top level: the
     * widest space the pixels are converted through, and how many nodes it visited.
     */
    private static final class Walk {
        int nested;
        int nodes;
        /** Whether the pixels are converted through a DeviceN space. */
        boolean deviceN;
    }

    /**
     * Follows a colour space the way {@code PDColorSpace.create} does, and every
     * colour space PDFBox builds under it.
     *
     * <p>
     * A name is built in only if it is {@code DeviceGray}, {@code DeviceRGB} or
     * {@code DeviceCMYK} — for an inline image also {@code G}, {@code RGB} and
     * {@code CMYK}, which {@code PDInlineImage} expands first. A device name goes
     * through its {@code /Default*} entry (once); every other name, {@code /Lab}
     * and {@code /Indexed} included, through the resources' {@code /ColorSpace}
     * entry, as many names deep as the file chains them. A dictionary with a
     * {@code /ColorSpace} entry is that entry (PDFBOX-4833).
     *
     * <p>
     * Under the top level the walk follows a Separation's and a DeviceN's
     * alternate, a DeviceN's process and spot spaces, an ICC profile's alternate
     * and an Indexed space's base, as PDFBox constructs them. Any of them with more
     * than {@value #MAX_COMPONENTS} components refuses the image; the widest one a
     * pixel is converted through — not an Indexed base, which PDFBox converts once,
     * as a table — is recorded in {@link Walk#nested}, since PDFBox builds a raster
     * of that many components at the image's size. A walk deeper than
     * {@value #MAX_COLOUR_SPACE_NAMES} levels — which is where a colour space that
     * names itself ends, and where PDFBox would overflow its stack — or longer than
     * {@value #MAX_COLOUR_SPACE_NODES} nodes, or a name with no entry, is
     * {@link #UNRESOLVED}.
     *
     * @param inline
     *            whether a name is read with an inline image's abbreviations: only
     *            at the top level and for an inline Indexed base, as
     *            {@code PDInlineImage} reads them
     * @param pixels
     *            whether the image's pixels are converted through this colour space
     */
    private static int resolve(COSBase colorSpace, COSDictionary named, int depth, boolean wasDefault,
                               boolean inline, boolean pixels, Walk walk) {
        if (depth > MAX_COLOUR_SPACE_NAMES || ++walk.nodes > MAX_COLOUR_SPACE_NODES) {
            return UNRESOLVED;
        }
        if (colorSpace instanceof COSName name) {
            String device = inline ? longDeviceName(name.getName()) : name.getName();
            COSName defaultName = wasDefault ? null : defaultFor(device);
            if (named != null && defaultName != null && named.getDictionaryObject(defaultName) != null) {
                return resolve(named.getDictionaryObject(defaultName), named, depth + 1, true, false, pixels, walk);
            }
            int builtIn = deviceComponents(device);
            if (builtIn > 0) {
                return builtIn;
            }
            if ("Pattern".equals(device)) {
                return UNKNOWN_COMPONENTS;
            }
            COSBase entry = named == null ? null : named.getDictionaryObject(name);
            // PDFBox follows a name with getColorSpace(name), which may apply a default
            // again: only the one hop from a /Default* entry is exempt from it
            return entry == null ? UNRESOLVED : resolve(entry, named, depth + 1, false, false, pixels, walk);
        }
        if (colorSpace instanceof COSDictionary dictionary) {
            COSBase inner = dictionary.getDictionaryObject(COSName.COLORSPACE);
            return inner == null
                    ? UNKNOWN_COMPONENTS
                    : resolve(inner, named, depth + 1, wasDefault, false, pixels, walk);
        }
        if (!(colorSpace instanceof COSArray array) || array.size() == 0
                || !(array.getObject(0) instanceof COSName family)) {
            return UNKNOWN_COMPONENTS;
        }
        String kind = inline && "I".equals(family.getName()) ? "Indexed" : family.getName();
        return switch (kind) {
            // A device name inside an array is that name, /Default* included
            case "DeviceGray", "DeviceRGB", "DeviceCMYK" ->
                resolve(COSName.getPDFName(kind), named, depth + 1, wasDefault, false, pixels, walk);
            case "CalGray" -> 1;
            case "CalRGB", "Lab" -> 3;
            case "ICCBased" -> iccBased(array, depth, pixels, walk);
            case "Indexed" -> {
                // The base is converted once, as a table of hival + 1 entries: walked for
                // its cap and its loops, not costed at the image's size
                int base = array.size() > 1 ? resolve(array.getObject(1), named, depth + 1, false, inline, false, walk) : 1;
                yield base < 0 ? base : 1;
            }
            case "Separation" -> {
                if (array.size() > 3 && !PdfResourceUse.isSaneTint(array.getObject(3))) {
                    yield UNRESOLVED;
                }
                int alternate = array.size() > 2 ? child(array.getObject(2), named, depth, pixels, walk) : 1;
                yield alternate < 0 ? alternate : 1;
            }
            case "DeviceN" -> deviceN(array, named, depth, pixels, walk);
            default -> UNKNOWN_COMPONENTS;
        };
    }

    /** A DeviceN: its colourants, its alternate, its process and spot spaces. */
    private static int deviceN(COSArray array, COSDictionary named, int depth, boolean pixels, Walk walk) {
        if (!(array.size() > 1 && array.getObject(1) instanceof COSArray names)) {
            return TOO_MANY;
        }
        int components = bounded(names.size());
        if (components < 0) {
            return components;
        }
        if (array.size() > 3 && !PdfResourceUse.isSaneTint(array.getObject(3))) {
            return UNRESOLVED;
        }
        if (pixels) {
            // Converted with or without attributes, PDFBox may end in
            // toRGBWithTintTransform, whose cache holds one entry per distinct value
            walk.deviceN = true;
        }
        int alternate = array.size() > 2 ? child(array.getObject(2), named, depth, pixels, walk) : components;
        if (alternate < 0) {
            return alternate;
        }
        if (array.size() > 4 && array.getObject(4) instanceof COSDictionary attributes) {
            if (attributes.getDictionaryObject(COSName.PROCESS) instanceof COSDictionary process) {
                int space = child(process.getDictionaryObject(COSName.COLORSPACE), named, depth, pixels, walk);
                if (space < 0) {
                    return space;
                }
            }
            if (attributes.getDictionaryObject(COSName.COLORANTS) instanceof COSDictionary colorants) {
                for (COSName colorant : colorants.keySet()) {
                    int space = child(colorants.getDictionaryObject(colorant), named, depth, pixels, walk);
                    if (space < 0) {
                        return space;
                    }
                }
            }
        }
        return components;
    }

    /**
     * An ICC profile: {@code /N} components, and the alternate PDFBox falls back to
     * when it cannot use the profile, built without the resources.
     */
    private static int iccBased(COSArray array, int depth, boolean pixels, Walk walk) {
        if (!(array.size() > 1 && array.getObject(1) instanceof COSStream profile)) {
            return UNKNOWN_COMPONENTS;
        }
        int components = bounded(profile.getInt(COSName.N, UNKNOWN_COMPONENTS));
        if (components < 0) {
            return components;
        }
        COSBase alternate = profile.getDictionaryObject(COSName.ALTERNATE);
        if (alternate instanceof COSName name) {
            // PDICCBased wraps a name in an array before it creates the colour space
            var wrapped = new COSArray();
            wrapped.add(name);
            alternate = wrapped;
        }
        if (alternate != null) {
            // Walked for its cap, its loops and what it converts through, but its own
            // count is not a raster at the image's size: PDFBox converts the raster
            // itself in the alternate when the profile fails, and a profile it can use
            // never touches the alternate
            int space = resolve(alternate, null, depth + 1, false, false, pixels, walk);
            if (space < 0) {
                return space;
            }
        }
        return components;
    }

    /**
     * A colour space PDFBox builds under another one; recorded as the widest a
     * pixel goes through when the parent's pixels are converted through it.
     */
    private static int child(COSBase colorSpace, COSDictionary named, int depth, boolean pixels, Walk walk) {
        int components = resolve(colorSpace, named, depth + 1, false, false, pixels, walk);
        if (components > 0 && pixels) {
            walk.nested = Math.max(walk.nested, components);
        }
        return components;
    }

    private static String longDeviceName(String name) {
        return switch (name) {
            case "G" -> "DeviceGray";
            case "RGB" -> "DeviceRGB";
            case "CMYK" -> "DeviceCMYK";
            default -> name;
        };
    }

    private static COSName defaultFor(String device) {
        return switch (device) {
            case "DeviceGray" -> COSName.DEFAULT_GRAY;
            case "DeviceRGB" -> COSName.DEFAULT_RGB;
            case "DeviceCMYK" -> COSName.DEFAULT_CMYK;
            default -> null;
        };
    }

    private static int deviceComponents(String name) {
        return switch (name) {
            case "DeviceGray" -> 1;
            case "DeviceRGB" -> 3;
            case "DeviceCMYK" -> 4;
            default -> 0;
        };
    }

    private static int bounded(int components) {
        if (components < 1) {
            return UNKNOWN_COMPONENTS;
        }
        return components > MAX_COMPONENTS ? TOO_MANY : components;
    }

    private static Optional<Refusal> componentRefusal(Declared declared) {
        return switch (declared.components()) {
            case TOO_MANY -> Optional.of(Refusal.TOO_MANY_COMPONENTS);
            case UNRESOLVED -> Optional.of(Refusal.BAD_COLOUR_SPACE);
            default -> Optional.empty();
        };
    }

    /**
     * The decode parameters of the filter at {@code index}, exactly as PDFBox's
     * {@code Filter.getDecodeParams} finds them, for an XObject as for an inline
     * image: {@code /DP} before {@code /DecodeParms}, and a dictionary or an array
     * according to whether {@code /F} or {@code /Filter} is one name or an array.
     * Any other combination means none: an empty dictionary.
     */
    static COSDictionary decodeParams(COSDictionary image, int index) {
        COSBase filter = image.getDictionaryObject(COSName.F, COSName.FILTER);
        COSBase parameters = image.getDictionaryObject(COSName.DP, COSName.DECODE_PARMS);
        if (filter instanceof COSName && parameters instanceof COSDictionary dictionary) {
            return dictionary;
        }
        if (filter instanceof COSArray && parameters instanceof COSArray array && index < array.size()
                && array.getObject(index) instanceof COSDictionary dictionary) {
            return dictionary;
        }
        return new COSDictionary();
    }

    /**
     * {@code /Columns} of the CCITT filter at {@code index}, as
     * {@code CCITTFaxFilter} reads it: {@code getInt} with a default of 1,728, so a
     * value that is not a number is the default too.
     */
    private static long ccittColumns(COSDictionary image, int index) {
        return decodeParams(image, index).getInt(COSName.COLUMNS, CCITT_DEFAULT_COLUMNS);
    }

    /** A positive whole number up to {@link Integer#MAX_VALUE}, else -1. */
    private static long positiveWhole(COSBase value) {
        if (!(value instanceof COSNumber number)) {
            return -1;
        }
        // A real is truncated, as PDFBox reads it; one too large for a long saturates
        // and is refused with the rest
        long whole = number.longValue();
        return whole >= 1 && whole <= Integer.MAX_VALUE ? whole : -1;
    }

    private static long ceilDiv(long value, int divisor) {
        return (value + divisor - 1) / divisor;
    }
}
