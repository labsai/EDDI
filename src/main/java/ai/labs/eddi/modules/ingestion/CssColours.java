/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.HiddenContentFilter.ColourFunction;
import ai.labs.eddi.modules.ingestion.HiddenContentFilter.Rgb;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the colours a mail declares are to a browser, written as {@code rgb()}:
 * the colour functions, the colours of the system, {@code var()} and
 * {@code light-dark()}. One that is a colour but not worked out here is
 * {@link #ANY}. Each call is looked at once per document.
 */
final class CssColours {

    /** Stands for a colour that can be any; in capitals, so nobody writes it. */
    static final String ANY = "ANY";

    /** What a variable without a value leaves a property at. */
    private static final String UNSET = "unset";

    private static final int MAX_CALL_LENGTH = 500;
    private static final int MAX_DEPTH = 8;
    private static final int MAX_POSSIBLE = 16;
    /** Characters written for calls with variables in them, per document. */
    private static final int MAX_WRITTEN = 5_000_000;

    /** The fallback of a variable that has a value; in capitals, as ANY. */
    private static final String SET = "SET";

    private static final Pattern OWN_CALL = Pattern.compile("var\\( ?(--[^ ,()\\\\$]*+) ?\\)");
    private static final Pattern NAME = Pattern
            .compile("((?i:var)\\(\\s*+)?(?<![-\\w\\\\!\\x80-\\uFFFF])(--[-\\w\\x80-\\uFFFF]*+)(\\\\[-\\w\\x80-\\uFFFF])?");
    /** What declares a variable in other ways, and hyphens written as escapes. */
    private static final Pattern UNREAD = Pattern.compile("@(?:property|[-\\w]*+\\\\)|\\\\(?:-|0{0,4}2d)", Pattern.CASE_INSENSITIVE);
    /** Around what a function is split at. */
    private static final Pattern PAUSE = Pattern.compile("(?<=\\() | (?=[),/])|(?<=[,/]) ");

    private static final Set<String> WHITE = Set.of("canvas", "window", "field", "background", "menu", "activecaption", "appworkspace",
            "inactivecaption", "infobackground", "scrollbar");
    private static final Set<String> BLACK = Set.of("canvastext", "windowtext", "fieldtext", "buttontext", "menutext", "infotext", "captiontext",
            "marktext");

    /** The functions whose arguments hold colours, besides the gradients. */
    private static final Set<String> STOPS = Set.of("from", "to", "color-stop");

    /**
     * The values a document gives a custom property; {@code everywhere} says that
     * each element has one of them.
     */
    private record Definition(Set<String> values, boolean everywhere) {
    }

    private final Map<String, Definition> definitions = new HashMap<>();
    private final Map<String, List<String>> known = new HashMap<>();
    /**
     * Each custom property as it is written first, and those written differently.
     */
    private final Map<String, String> spellings = new HashMap<>();
    private final Set<String> mixed = new HashSet<>();
    /** The spelling each is given a value in, and those with more than one. */
    private final Map<String, String> declared = new HashMap<>();
    private final Set<String> several = new HashSet<>();
    private int written;
    /** Whether a custom property may have a value that is not known. */
    private boolean unclear;
    /** Whether the document asks for the dark colours of the system. */
    private boolean dark;

    /**
     * Looks for what {@link #define} is not told: how a name is written, as one
     * with other capitals is another one to a browser, and escapes in it.
     */
    void read(String css) {
        unclear |= css.length() > HiddenContentFilter.MAX_VALUE_LENGTH || UNREAD.matcher(css).find();
        Matcher name = NAME.matcher(css);
        while (name.find()) {
            unclear |= name.group(3) != null;
            String written = name.group(2);
            String known = HiddenContentFilter.normalised(written);
            if (!written.equals(spellings.computeIfAbsent(known, first -> written))) {
                mixed.add(known);
            }
            if (name.group(1) == null && !written.equals(declared.computeIfAbsent(known, first -> written))) {
                several.add(known);
            }
        }
    }

    /**
     * Marks each {@code var()} of a block that gives the variable a value itself:
     * where the one applies, so does the other.
     */
    static void within(Map<String, String> declarations) {
        if (declarations.keySet().stream().anyMatch(property -> property.startsWith("--"))) {
            declarations.replaceAll((property, value) -> value.contains("var(")
                    ? OWN_CALL.matcher(value)
                            .replaceAll(call -> declarations.containsKey(call.group(1)) ? "var(" + call.group(1) + "," + SET + ")" : call.group())
                    : value);
        }
    }

    /** Takes the custom properties of one block of declarations. */
    void define(Map<String, String> declarations, boolean everywhere) {
        declarations.forEach((property, value) -> {
            unclear |= property.indexOf('\\') >= 0 && (property.startsWith("-") || property.startsWith("\\"));
            if (property.startsWith("--")) {
                Definition definition = definitions.getOrDefault(property, new Definition(new LinkedHashSet<>(), false));
                if (definition.values().size() <= MAX_POSSIBLE) {
                    definition.values().add(value);
                }
                definitions.put(property, new Definition(definition.values(), definition.everywhere() || everywhere));
            }
        });
        dark |= isDark(declarations.getOrDefault("color-scheme", ""));
    }

    static boolean isDark(String scheme) {
        return scheme.contains("(") || scheme.contains("dark") && !scheme.contains("light");
    }

    void useDark() {
        dark = true;
    }

    /**
     * Puts the first colour a value can have in {@code style}, and the others in
     * {@code doubtful}.
     */
    void resolve(Map<String, String> style, Map<String, List<String>> doubtful) {
        for (String property : List.of("color", "-webkit-text-fill-color", "background-color", "background-image", "background")) {
            doubtful.computeIfPresent(property, (name, values) -> values.stream().flatMap(value -> possible(value).stream()).distinct().toList());
            String value = style.get(property);
            if (value == null) {
                continue;
            }
            List<String> possible = possible(value);
            style.put(property, possible.getFirst());
            for (String other : possible.subList(1, possible.size())) {
                if (property.equals("background")) {
                    add(doubtful, "background-image", other.equals(UNSET) ? "none" : other);
                    add(doubtful, "background-color", other.equals(UNSET) ? "transparent" : other);
                } else {
                    add(doubtful, property, other);
                }
            }
        }
    }

    private static void add(Map<String, List<String>> doubtful, String property, String value) {
        List<String> values = new ArrayList<>(doubtful.getOrDefault(property, List.of()));
        values.add(value);
        doubtful.put(property, values);
    }

    /** {@code value} with its colours worked out, once per value it can have. */
    private List<String> possible(String value) {
        StringBuilder out = new StringBuilder();
        List<String> choice = List.of();
        int before = 0;
        int depth = 0;
        int i = 0;
        while (i < value.length()) {
            int end = i;
            while (end < value.length() && isNamePart(value.charAt(end))) {
                end++;
            }
            if (end == i) {
                char c = value.charAt(i++);
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
                // So that each layer of a background is words of its own.
                out.append(c == ',' && depth == 0 ? ", " : c);
                continue;
            }
            String name = value.substring(i, end);
            boolean call = end < value.length() && value.charAt(end) == '(';
            if (call && (name.endsWith("-gradient") || STOPS.contains(name))) {
                out.append(name);
                i = end;
                continue;
            }
            int after = call ? HiddenStylesheetRules.skipParentheses(value, end) : end;
            String token = value.substring(i, after);
            i = after;
            List<String> colours = call && !HiddenContentFilter.isColourCall(name) || !call && !isSystemColour(name)
                    ? List.of(token)
                    // In a gradient "none" takes the part of the colour beside it.
                    : call && depth > 0 && token.contains("none") ? List.of(ANY) : colours(token, 0);
            if (colours.size() == 1 && !colours.contains(UNSET)) {
                out.append(colours.getFirst());
            } else if (choice.isEmpty() && depth == 0) {
                choice = colours;
                before = out.length();
            } else {
                out.append(ANY);
            }
        }
        if (choice.isEmpty()) {
            return List.of(out.toString());
        }
        String start = out.substring(0, before);
        String rest = out.substring(before);
        return choice.stream().map(colour -> colour.equals(UNSET) ? UNSET : start + colour + rest).toList();
    }

    private static boolean isNamePart(char c) {
        return c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '#' || c == '.' || c == '%' || c == '_' || c > 0x7F;
    }

    private static boolean isSystemColour(String name) {
        return HiddenContentFilter.isColourName(name) && HiddenContentFilter.colour(name) == null;
    }

    /**
     * What one colour can be; {@link #UNSET} is never the only or first one of
     * several.
     */
    private List<String> colours(String colour, int depth) {
        if (colour.length() > MAX_CALL_LENGTH || depth > MAX_DEPTH) {
            return List.of(ANY);
        }
        List<String> found = known.get(colour);
        if (found == null) {
            // Until it is known, for one that names itself.
            known.put(colour, List.of(ANY));
            found = workedOut(colour, depth);
            known.put(colour, found);
        }
        return found;
    }

    private List<String> workedOut(String colour, int depth) {
        String name = HiddenContentFilter.functionName(colour);
        List<String> arguments = name == null
                ? List.of()
                : HiddenContentFilter.arguments(colour).stream().map(HiddenContentFilter::cssTrim).toList();
        if ("light-dark".equals(name) && arguments.size() == 2) {
            // Both have to be colours.
            List<String> both = either(arguments, depth);
            return dark || both.contains(ANY) || both.contains(UNSET) ? both : either(arguments.subList(0, 1), depth);
        }
        if ("var".equals(name)) {
            List<String> values = values(arguments);
            return values == null ? List.of(ANY) : either(values, depth);
        }
        if (name != null && colour.contains("var(")) {
            List<String> calls = withoutVariables(colour);
            return calls == null ? List.of(ANY) : either(calls, depth);
        }
        if (!Boolean.TRUE.equals(HiddenContentFilter.validColour(colour))) {
            // A browser drops a function that is no colour, and what is not judged can be
            // any.
            return List.of(name != null && Boolean.FALSE.equals(HiddenContentFilter.validColour(colour)) && depth == 0 ? colour : ANY);
        }
        if (isSystemColour(colour)) {
            return List.of(dark ? ANY : WHITE.contains(colour) ? "#ffffff" : BLACK.contains(colour) ? "#000000" : ANY);
        }
        ColourFunction function = HiddenContentFilter.colourFunction(colour);
        if (function == null || function.name().startsWith("rgb") || HiddenContentFilter.isTransparent(colour)) {
            return List.of(colour);
        }
        Rgb rgb = rgb(function);
        return List.of(rgb == null
                ? ANY
                : "rgb(" + rgb.red() + " " + rgb.green() + " " + rgb.blue() + " / " + Math.min(1, function.opacity()) + ")");
    }

    /** What {@code var()} can stand for, null when that is not known. */
    private List<String> values(List<String> arguments) {
        String name = arguments.getFirst();
        Definition definition = definitions.getOrDefault(name, new Definition(Set.of(), false));
        if (unclear || several.contains(name) || !name.startsWith("--") || name.indexOf('\\') >= 0 || definition.values().size() > MAX_POSSIBLE) {
            return null;
        }
        List<String> values = new ArrayList<>(definition.values());
        boolean set = arguments.size() == 2 && arguments.get(1).equals(SET);
        if (arguments.size() > 1 && !set) {
            values.add(String.join(",", arguments.subList(1, arguments.size())));
        } else if (mixed.contains(name) || !set && !definition.everywhere()) {
            values.add(UNSET);
        }
        return values;
    }

    /**
     * {@code call} with the values of the variables in it, once for each
     * combination; null when there are too many, or one is not known.
     */
    private List<String> withoutVariables(String call) {
        Set<String> calls = Set.of(call);
        for (int round = 0; round <= MAX_POSSIBLE && written <= MAX_WRITTEN; round++) {
            Set<String> next = new LinkedHashSet<>();
            for (String one : calls) {
                int start = one.indexOf("var(");
                if (start < 0) {
                    next.add(one);
                    continue;
                }
                int end = HiddenStylesheetRules.skipParentheses(one, start + 3);
                List<String> values = values(
                        HiddenContentFilter.arguments(one.substring(start, end)).stream().map(HiddenContentFilter::cssTrim).toList());
                for (String value : values == null ? List.of(ANY) : values) {
                    String with = value.equals(UNSET) ? UNSET : one.substring(0, start) + " " + value + " " + one.substring(end);
                    written += with.length();
                    // "none" can stand for the part of another colour.
                    if (values == null || with.length() > MAX_CALL_LENGTH || value.contains("none")) {
                        return null;
                    }
                    // As written: the marker SET is in capitals, all else in small letters.
                    next.add(PAUSE.matcher(HiddenContentFilter.normalised(with, true)).replaceAll(""));
                }
            }
            if (next.size() > MAX_POSSIBLE) {
                return null;
            }
            if (next.equals(calls)) {
                return List.copyOf(next);
            }
            calls = next;
        }
        return null;
    }

    private List<String> either(List<String> values, int depth) {
        Set<String> all = new LinkedHashSet<>();
        for (String value : values) {
            all.addAll(value.equals(UNSET) ? List.of(UNSET) : colours(value, depth + 1));
        }
        if (all.size() > MAX_POSSIBLE || all.contains(ANY)) {
            return List.of(ANY);
        }
        if (all.size() > 1 && all.remove(UNSET)) {
            all.add(UNSET);
        }
        return List.copyOf(all);
    }

    // ------------------------------------------------------------ colour spaces

    /** The colour of a function other than {@code rgb()}, null when not known. */
    private static Rgb rgb(ColourFunction function) {
        List<String> parts = function.components();
        return switch (function.name()) {
            case "hsl", "hsla" -> HiddenContentFilter.hsl(parts);
            case "hwb" -> hwb(parts);
            case "lab" -> lab(number(parts.get(0), 100), number(parts.get(1), 125), number(parts.get(2), 125));
            case "lch" -> {
                double[] ab = turned(number(parts.get(1), 150), parts.get(2));
                yield lab(number(parts.get(0), 100), ab[0], ab[1]);
            }
            case "oklab" -> oklab(number(parts.get(0), 1), number(parts.get(1), 0.4), number(parts.get(2), 0.4));
            case "oklch" -> {
                double[] ab = turned(number(parts.get(1), 0.4), parts.get(2));
                yield oklab(number(parts.get(0), 1), ab[0], ab[1]);
            }
            default -> inSpace(function.space(), number(parts.get(0), 1), number(parts.get(1), 1), number(parts.get(2), 1));
        };
    }

    /** A component; {@code whole} is what 100% stands for. */
    private static double number(String value, double whole) {
        Double number = HiddenContentFilter.number(value);
        double amount = number == null ? 0 : value.endsWith("%") ? number * whole : number;
        return Math.max(-1000, Math.min(1000, amount));
    }

    private static double[] turned(double chroma, String hue) {
        Double degrees = hue.equals("none") ? Double.valueOf(0) : HiddenContentFilter.hueDegrees(hue);
        double angle = Math.toRadians(degrees == null ? 0 : degrees);
        double length = Math.max(0, chroma);
        return new double[]{length * Math.cos(angle), length * Math.sin(angle)};
    }

    private static Rgb hwb(List<String> parts) {
        // A bare number is a percentage here.
        double white = Math.max(0, number(parts.get(1), 100)) / 100;
        double black = Math.max(0, number(parts.get(2), 100)) / 100;
        double sum = white + black;
        if (sum >= 1) {
            return rgb(white / sum, white / sum, white / sum);
        }
        Rgb pure = HiddenContentFilter.hsl(List.of(parts.get(0), "100%", "50%"));
        return pure == null
                ? null
                : rgb(pure.red() / 255.0 * (1 - sum) + white, pure.green() / 255.0 * (1 - sum) + white,
                        pure.blue() / 255.0 * (1 - sum) + white);
    }

    private static Rgb lab(double lightness, double a, double b) {
        double y = (Math.max(0, Math.min(100, lightness)) + 16) / 116;
        double x50 = 0.9642956764 * unlab(y + a / 500);
        double y50 = unlab(y);
        double z50 = 0.8251046025 * unlab(y - b / 200);
        return fromXyz(0.9554734215 * x50 - 0.0230984549 * y50 + 0.0632592432 * z50,
                -0.0283697093 * x50 + 1.0099953980 * y50 + 0.0210415244 * z50,
                0.0123140148 * x50 - 0.0205076492 * y50 + 1.3303659366 * z50);
    }

    private static double unlab(double value) {
        return value > 6.0 / 29 ? value * value * value : (116 * value - 16) / (24389.0 / 27);
    }

    private static Rgb oklab(double lightness, double a, double b) {
        double light = Math.max(0, Math.min(1, lightness));
        double l = cube(light + 0.3963377774 * a + 0.2158037573 * b);
        double m = cube(light - 0.1055613458 * a - 0.0638541728 * b);
        double s = cube(light - 0.0894841775 * a - 1.2914855480 * b);
        return fromLinear(4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
                -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
                -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s);
    }

    private static double cube(double value) {
        return value * value * value;
    }

    private static Rgb inSpace(String space, double red, double green, double blue) {
        return switch (space) {
            case "srgb" -> rgb(red, green, blue);
            case "srgb-linear" -> fromLinear(red, green, blue);
            case "display-p3" -> {
                double r = toLinear(red);
                double g = toLinear(green);
                double b = toLinear(blue);
                yield fromXyz(0.4865709486 * r + 0.2656676932 * g + 0.1982172852 * b,
                        0.2289745641 * r + 0.6917385218 * g + 0.0792869141 * b, 0.0451133819 * g + 1.0439443689 * b);
            }
            default -> null;
        };
    }

    private static Rgb fromXyz(double x, double y, double z) {
        return fromLinear(3.2409699419 * x - 1.5373831776 * y - 0.4986107603 * z,
                -0.9692436363 * x + 1.8759675015 * y + 0.0415550574 * z,
                0.0556300797 * x - 0.2039769589 * y + 1.0569715142 * z);
    }

    private static Rgb fromLinear(double red, double green, double blue) {
        return rgb(fromLinear(red), fromLinear(green), fromLinear(blue));
    }

    private static double fromLinear(double value) {
        return value <= 0.0031308 ? 12.92 * value : 1.055 * Math.pow(value, 1 / 2.4) - 0.055;
    }

    private static double toLinear(double value) {
        double size = Math.abs(value);
        return Math.signum(value) * (size <= 0.04045 ? size / 12.92 : Math.pow((size + 0.055) / 1.055, 2.4));
    }

    private static Rgb rgb(double red, double green, double blue) {
        return new Rgb(channel(red), channel(green), channel(blue));
    }

    private static int channel(double value) {
        return (int) Math.max(0, Math.min(255, Math.round(255 * value)));
    }
}
