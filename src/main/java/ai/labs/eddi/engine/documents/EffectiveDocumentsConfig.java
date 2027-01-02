/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.documents.library.LibraryRetention;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The values an LLM task's {@code documents} block actually takes, after
 * resolution: <b>designer value → operator default
 * ({@code eddi.documents.defaults.<path>}) → built-in default</b>, then clamped
 * to the operator bound ({@link DocumentBounds}).
 *
 * <p>
 * A key that is not available in this version
 * ({@link DocumentsConfigValidator#LIVE_KEYS}) resolves to its built-in ("off")
 * value whatever was stored or configured. A stored value the save-time
 * validator would refuse today — written directly to the database, saved by a
 * newer version, or above a bound tightened later — never throws here: it is
 * ignored or clamped, and the reason is reported in {@link #clampWarnings()}
 * for the caller to log once. Runtime code reads only this record, never
 * {@link DocumentsConfig}.
 * </p>
 *
 * @param clampWarnings
 *            every value ignored or clamped during resolution, one sentence
 *            each, naming the key (never a value from a document)
 */
public record EffectiveDocumentsConfig(Structure structure, Split split, UnitForm unitForm, Images images, Tables tables, Audio audio,
        EmbeddedFiles embeddedFiles, Derived derived, Sharing sharing, Library library, Index index, Large large, Bridge bridge,
        List<String> clampWarnings) {

    public EffectiveDocumentsConfig {
        clampWarnings = List.copyOf(clampWarnings);
    }

    public enum Structure {
        OFF, ON_DEMAND, AUTO_EXPAND
    }

    public enum UnitForm {
        AUTO, BLOCKS
    }

    public enum ImageMode {
        EMBEDDED
    }

    public enum PageRender {
        NEVER, SCANNED, VECTOR, ALWAYS
    }

    public enum TableImage {
        NEVER, LOW_CONFIDENCE, ALWAYS
    }

    public enum TableFormat {
        MARKDOWN, CSV, JSON
    }

    public enum EmbeddedExtract {
        NONE
    }

    /**
     * Whether the agent may put files into the library itself: {@link #TOOL} gives
     * it {@code saveToLibrary}; {@link #NEVER} leaves saving to the user, through
     * REST and the Manager.
     */
    public enum Promote {
        TOOL, NEVER
    }

    public enum OnReady {
        NONE, NOTE
    }

    public enum SummaryImages {
        CAPTIONS, KEY, ALL
    }

    public record Split(Strategy strategy, int pagesPerUnit, int maxUnitTokens, int minUnitTokens, int maxUnits) {
        public enum Strategy {
            AUTO, OUTLINE, HEADINGS, PAGES
        }
    }

    /**
     * @param mode
     *            {@code null} — the default — means no image is taken from a
     *            document; {@link ImageMode#EMBEDDED} takes the images it embeds
     */
    public record Images(ImageMode mode, PageRender pageRender, int maxPerUnit, int maxEdgePx, int minEdgePx, int renderDpi) {
    }

    public record Tables(TableImage image, TableFormat format, int maxInlineRows) {
    }

    public record Audio(boolean extract, int maxFiles, int maxPerUnit, int maxDurationSeconds) {
    }

    public record EmbeddedFiles(EmbeddedExtract extract, List<String> mimeTypes) {
        public EmbeddedFiles {
            mimeTypes = List.copyOf(mimeTypes);
        }
    }

    public record Derived(int maxPerSource, long maxBytesPerSource) {
    }

    public record Sharing(boolean delegation, boolean handoff, int maxFilesPerShare, int maxSharesPerTurn, int maxDepth) {
    }

    /**
     * @param retentionDays
     *            {@code null} = the deployment's retention default
     */
    public record Library(boolean enabled, Promote promote, List<String> scopes, List<String> teams, boolean memoryCard,
            int maxCardsRecalled, Integer retentionDays) {
        public Library {
            scopes = List.copyOf(scopes);
            teams = List.copyOf(teams);
        }
    }

    /**
     * @param rag
     *            {@code null} = no semantic document index
     */
    public record Index(String rag) {
    }

    public record Large(int thresholdPages, long thresholdBytes, boolean processOnUpload, OnReady onReady, Summary summary) {
        /**
         * @param llm
         *            {@code null} = no summary model configured
         */
        public record Summary(String llm, int leafOutputTokens, int reduceFanIn, int maxLevels, int maxParallelUnits,
                double maxCostPerDocument, SummaryImages images) {
        }
    }

    /**
     * The modality bridge; {@code null} in
     * {@link EffectiveDocumentsConfig#bridge()} means off. Off as well when it
     * names neither model: then it would only cost a lookup per figure.
     *
     * @param images
     *            the model that describes figures for a model without vision, or
     *            {@code null}
     * @param audio
     *            the model that transcribes embedded audio for a model that hears
     *            none, or {@code null}
     * @param maxCostPerTurn
     *            dollars the bridge may spend in one conversation turn
     */
    public record Bridge(Model images, Model audio, double maxCostPerTurn) {

        /** The built-in {@code bridge.maxCostPerTurn}. */
        public static final double DEFAULT_MAX_COST_PER_TURN = 0.25;

        /** The built-in {@code bridge.images.maxOutputTokens}. */
        public static final int DEFAULT_MAX_OUTPUT_TOKENS = 300;

        /**
         * One bridge model.
         *
         * @param type
         *            the provider type
         * @param parameters
         *            the provider parameters, credentials as references; never
         *            {@code null}
         * @param inputPricePer1M
         *            images: the designer's input price, or {@code null} (catalog)
         * @param outputPricePer1M
         *            images: the designer's output price, or {@code null} (catalog)
         * @param maxOutputTokens
         *            images: the longest description
         * @param pricePerMinute
         *            audio: dollars per minute, or {@code null} (unpriced)
         * @param instructions
         *            images: the system message, or {@code null} (built-in)
         * @param request
         *            images: the text sent with the figure, or {@code null} (built-in)
         */
        public record Model(String type, Map<String, String> parameters, Double inputPricePer1M, Double outputPricePer1M, int maxOutputTokens,
                Double pricePerMinute, String instructions, String request) {

            public Model {
                parameters = parameters == null ? Map.of() : Map.copyOf(parameters);
            }

            /** With the built-in prompts. */
            public Model(String type, Map<String, String> parameters, Double inputPricePer1M, Double outputPricePer1M, int maxOutputTokens,
                    Double pricePerMinute) {
                this(type, parameters, inputPricePer1M, outputPricePer1M, maxOutputTokens, pricePerMinute, null, null);
            }
        }
    }

    /**
     * This configuration for a task whose {@code maxContextTokens} is
     * {@code maxContextTokens}: {@code split.maxUnitTokens} is <em>configured, not
     * discovered</em> — no context-window figure exists at runtime — so a task that
     * caps its context gets units no larger than that cap. Unchanged when the cap
     * is {@code null} or not positive (the default is −1) or already above the unit
     * size. Every consumer of a task's split goes through this, so the unit ids the
     * document tools show, the ones sharing resolves and the ones the forwarder
     * names agree.
     */
    public EffectiveDocumentsConfig withContextLimit(Integer maxContextTokens) {
        if (maxContextTokens == null || maxContextTokens <= 0 || split == null || split.maxUnitTokens() <= maxContextTokens) {
            return this;
        }
        var clamped = new Split(split.strategy(), split.pagesPerUnit(), maxContextTokens, Math.min(split.minUnitTokens(), maxContextTokens),
                split.maxUnits());
        return new EffectiveDocumentsConfig(structure, clamped, unitForm, images, tables, audio, embeddedFiles, derived, sharing, library, index,
                large, bridge, clampWarnings);
    }

    /**
     * Everything at its built-in default: what an agent that configures nothing
     * gets.
     */
    public static EffectiveDocumentsConfig defaults() {
        return resolve(null, DocumentSettings.none());
    }

    /** Resolution against the keys available in this version. */
    public static EffectiveDocumentsConfig resolve(DocumentsConfig designerOrNull, DocumentSettings settings) {
        return resolve(designerOrNull, settings, DocumentsConfigValidator.LIVE_KEYS);
    }

    /** The whole contract, with the live set supplied. */
    static EffectiveDocumentsConfig resolve(DocumentsConfig d, DocumentSettings settings, Set<String> liveKeys) {
        var r = new Resolver(settings != null ? settings : DocumentSettings.none(), liveKeys);
        DocumentsConfig c = d != null ? d : new DocumentsConfig();

        var sp = c.getSplit() != null ? c.getSplit() : new DocumentsConfig.Split();
        var im = c.getImages() != null ? c.getImages() : new DocumentsConfig.Images();
        var tb = c.getTables() != null ? c.getTables() : new DocumentsConfig.Tables();
        var au = c.getAudio() != null ? c.getAudio() : new DocumentsConfig.Audio();
        var ef = c.getEmbeddedFiles() != null ? c.getEmbeddedFiles() : new DocumentsConfig.EmbeddedFiles();
        var dv = c.getDerived() != null ? c.getDerived() : new DocumentsConfig.Derived();
        var sh = c.getSharing() != null ? c.getSharing() : new DocumentsConfig.Sharing();
        var lb = c.getLibrary() != null ? c.getLibrary() : new DocumentsConfig.Library();
        var ix = c.getIndex() != null ? c.getIndex() : new DocumentsConfig.Index();
        var lg = c.getLarge() != null ? c.getLarge() : new DocumentsConfig.Large();
        var sm = lg.getSummary() != null ? lg.getSummary() : new DocumentsConfig.Large.Summary();

        var split = new Split(r.enumValue("split.strategy", sp.getStrategy(), Split.Strategy.class, Split.Strategy.AUTO),
                r.intValue("split.pagesPerUnit", sp.getPagesPerUnit(), 10),
                r.intValue("split.maxUnitTokens", sp.getMaxUnitTokens(), 12_000),
                r.intValue("split.minUnitTokens", sp.getMinUnitTokens(), 500),
                r.intValue("split.maxUnits", sp.getMaxUnits(), 60));
        // images.mode has no "off" value: absent, it resolves to null and no image is
        // extracted
        var images = new Images(r.enumValue("images.mode", im.getMode(), ImageMode.class, null),
                r.enumValue("images.pageRender", im.getPageRender(), PageRender.class, PageRender.NEVER),
                r.intValue("images.maxPerUnit", im.getMaxPerUnit(), 20),
                r.intValue("images.maxEdgePx", im.getMaxEdgePx(), 1568),
                r.intValue("images.minEdgePx", im.getMinEdgePx(), 48),
                r.intValue("images.renderDpi", im.getRenderDpi(), 110));
        var tables = new Tables(r.enumValue("tables.image", tb.getImage(), TableImage.class, TableImage.NEVER),
                r.enumValue("tables.format", tb.getFormat(), TableFormat.class, TableFormat.MARKDOWN),
                r.intValue("tables.maxInlineRows", tb.getMaxInlineRows(), 60));
        var audio = new Audio(r.boolValue("audio.extract", au.getExtract(), false),
                r.intValue("audio.maxFiles", au.getMaxFiles(), 10),
                r.intValue("audio.maxPerUnit", au.getMaxPerUnit(), 2),
                r.intValue("audio.maxDurationSeconds", au.getMaxDurationSeconds(), 600));
        var embedded = new EmbeddedFiles(r.enumValue("embeddedFiles.extract", ef.getExtract(), EmbeddedExtract.class, EmbeddedExtract.NONE),
                r.listValue("embeddedFiles.mimeTypes", ef.getMimeTypes(), List.of()));
        var derived = new Derived(r.intValue("derived.maxPerSource", dv.getMaxPerSource(), 200),
                r.longValue("derived.maxBytesPerSource", dv.getMaxBytesPerSource(), 52_428_800L));
        var sharing = new Sharing(r.boolValue("sharing.delegation", sh.getDelegation(), false),
                r.boolValue("sharing.handoff", sh.getHandoff(), false),
                r.intValue("sharing.maxFilesPerShare", sh.getMaxFilesPerShare(), 5),
                r.intValue("sharing.maxSharesPerTurn", sh.getMaxSharesPerTurn(), 10),
                r.intValue("sharing.maxDepth", sh.getMaxDepth(), 3));
        var library = new Library(r.boolValue("library.enabled", lb.getEnabled(), false),
                r.enumValue("library.promote", lb.getPromote(), Promote.class, Promote.TOOL),
                r.listValue("library.scopes", lb.getScopes(), List.of("self")),
                r.listValue("library.teams", lb.getTeams(), List.of()),
                r.boolValue("library.memoryCard", lb.getMemoryCard(), true),
                r.intValue("library.maxCardsRecalled", lb.getMaxCardsRecalled(), 5),
                r.libraryRetentionDays(lb.getRetentionDays()));
        var index = new Index(r.nullableString("index.rag", ix.getRag()));
        // The summary's operator bounds are also its defaults (WP-4b.2), as for the
        // thresholds below: a task that sets none gets the operator's value.
        var summary = new Large.Summary(r.nullableString("large.summary.llm", sm.getLlm()),
                r.intValue("large.summary.leafOutputTokens", sm.getLeafOutputTokens(), r.boundOr("large.summary.leafOutputTokens", 300)),
                r.intValue("large.summary.reduceFanIn", sm.getReduceFanIn(), r.boundOr("large.summary.reduceFanIn", 12)),
                r.intValue("large.summary.maxLevels", sm.getMaxLevels(), r.boundOr("large.summary.maxLevels", 4)),
                r.intValue("large.summary.maxParallelUnits", sm.getMaxParallelUnits(), r.boundOr("large.summary.maxParallelUnits", 4)),
                r.doubleValue("large.summary.maxCostPerDocument", sm.getMaxCostPerDocument(), r.boundOr("large.summary.maxCostPerDocument", 5.00)),
                r.enumValue("large.summary.images", sm.getImages(), SummaryImages.class, SummaryImages.CAPTIONS));
        // The thresholds' operator bound is also their default: an agent that sets
        // none gets the operator's value, raised or lowered, without a clamp warning.
        var large = new Large(r.intValue("large.thresholdPages", lg.getThresholdPages(), r.boundOr("large.thresholdPages", 80)),
                r.longValue("large.thresholdBytes", lg.getThresholdBytes(), r.boundOr("large.thresholdBytes", 10_485_760L)),
                r.boolValue("large.processOnUpload", lg.getProcessOnUpload(), false),
                r.enumValue("large.onReady", lg.getOnReady(), OnReady.class, OnReady.NOTE), summary);
        Bridge bridge = r.bridge(c.getBridge());

        return new EffectiveDocumentsConfig(r.enumValue("structure", c.getStructure(), Structure.class, Structure.OFF), split,
                r.enumValue("unitForm", c.getUnitForm(), UnitForm.class, UnitForm.AUTO), images, tables, audio, embedded, derived,
                sharing, library, index, large, bridge, r.warnings);
    }

    /**
     * Resolves one key at a time. For each: a designer value applies if its key is
     * live; otherwise an operator default applies if <em>its</em> value is live;
     * otherwise the built-in default. A value that cannot be parsed is ignored with
     * a warning; a number is clamped to its bound with a warning.
     */
    private static final class Resolver {
        private final DocumentSettings settings;
        private final Set<String> liveKeys;
        private final List<String> warnings = new ArrayList<>();

        private final DocumentBounds bounds;

        Resolver(DocumentSettings settings, Set<String> liveKeys) {
            this.settings = settings;
            this.liveKeys = liveKeys;
            DocumentBounds read;
            try {
                read = settings.bounds();
            } catch (RuntimeException e) {
                warnings.add("the operator bounds cannot be read and are ignored");
                read = DocumentBounds.none();
            }
            this.bounds = read != null ? read : DocumentBounds.none();
        }

        /**
         * The operator bound on {@code path}, rounded down, when there is one; else
         * {@code builtIn}. For a key whose bound is also its default.
         */
        int boundOr(String path, int builtIn) {
            return bounds.boundFor(path).map(b -> b.min(BigDecimal.valueOf(Integer.MAX_VALUE)).setScale(0, RoundingMode.FLOOR).intValueExact())
                    .orElse(builtIn);
        }

        double boundOr(String path, double builtIn) {
            return bounds.boundFor(path).map(Resolver::atOrBelow).orElse(builtIn);
        }

        long boundOr(String path, long builtIn) {
            return bounds.boundFor(path).map(b -> b.min(BigDecimal.valueOf(Long.MAX_VALUE)).setScale(0, RoundingMode.FLOOR).longValueExact())
                    .orElse(builtIn);
        }

        private boolean live(String path, String textValue) {
            return DocumentsConfigValidator.isLive(path, textValue == null ? null : TextNode.valueOf(textValue), liveKeys);
        }

        private boolean liveList(String path, List<String> values) {
            var array = JsonNodeFactory.instance.arrayNode();
            values.forEach(array::add);
            return DocumentsConfigValidator.isLive(path, array, liveKeys);
        }

        private void ignoredDesigner(String path) {
            warnings.add("documents." + path + " is not available in this version and is ignored");
        }

        private void ignoredDefault(String path, String why) {
            warnings.add(DocumentSettings.DEFAULTS_PREFIX + path + " " + why + " and is ignored");
        }

        /**
         * The designer value if live, else the operator default parsed by {@code parse}
         * if live, else null.
         */
        private <T> T pick(String path, T designer, String designerText, Function<String, T> parse) {
            if (designer != null) {
                if (live(path, designerText)) {
                    return designer;
                }
                ignoredDesigner(path);
            }
            var configured = readDefault(path);
            if (configured.isEmpty()) {
                return null;
            }
            if (!live(path, configured.get())) {
                ignoredDefault(path, "configures a key that is not available in this version");
                return null;
            }
            try {
                T parsed = parse.apply(configured.get());
                if (parsed == null) {
                    ignoredDefault(path, "is not a valid value");
                }
                return parsed;
            } catch (RuntimeException e) {
                ignoredDefault(path, "is not a valid value");
                return null;
            }
        }

        int intValue(String path, Integer designer, int builtIn) {
            Integer v = pick(path, designer, null, Resolver::parseInteger);
            return clampInt(path, v != null ? v : builtIn, builtIn);
        }

        Integer nullableIntValue(String path, Integer designer) {
            Integer v = nonNegative(path, pick(path, designer, null, Resolver::parseInteger));
            return v == null ? null : clampInt(path, v, 0);
        }

        private Integer nonNegative(String path, Integer v) {
            if (v != null && v < 0) {
                warnings.add("documents." + path + " must not be negative; the default applies");
                return null;
            }
            return v;
        }

        // --- WP-5a.4: library retention ---
        /**
         * {@code library.retentionDays}: bounded like any number, and {@code 0} (keep
         * until removed) only while the operator allows unlimited retention — a stored
         * agent carrying it after the operator withdrew the permission gets the
         * deployment's retention, with a warning, and is never un-deployed.
         */
        Integer libraryRetentionDays(Integer designer) {
            Integer requested = nonNegative("library.retentionDays", pick("library.retentionDays", designer, null, Resolver::parseInteger));
            Integer days = requested == null ? null : clampInt("library.retentionDays", requested, 0);
            if (days != null && days == 0 && requested > 0) {
                // The operator bound is below one day: clamping must not turn a finite
                // retention into the "keep until removed" sentinel.
                warnings.add("documents.library.retentionDays is " + requested
                        + ", but the operator bound leaves no whole day; the deployment's retention applies");
                return null;
            }
            if (days != null && days == 0 && !unlimitedRetentionAllowed()) {
                warnings.add("documents.library.retentionDays is 0 (keep until removed), which this deployment does not allow ("
                        + LibraryRetention.ALLOW_UNLIMITED_PROPERTY + "); the deployment's retention applies");
                return null;
            }
            return days;
        }

        private boolean unlimitedRetentionAllowed() {
            try {
                return settings.libraryUnlimitedRetentionAllowed();
            } catch (RuntimeException e) {
                return false;
            }
        }
        // --- end WP-5a.4 ---

        /**
         * Byte counts stay integral: compared exactly against the bound, never through
         * a {@code double} (which would round values above 2^53).
         */
        long longValue(String path, Long designer, long builtIn) {
            Long v = pick(path, designer, null, Resolver::parseLong);
            long value = v != null ? v : builtIn;
            if (value < 0) {
                warnings.add("documents." + path + " must not be negative; the default applies");
                value = builtIn; // and the default is bounded like any other value
            }
            var bound = bounds.boundFor(path);
            if (bound.isPresent() && BigDecimal.valueOf(value).compareTo(bound.get()) > 0) {
                warnClamped(path, bound.get());
                return bound.get().setScale(0, RoundingMode.FLOOR).longValueExact();
            }
            return value;
        }

        double doubleValue(String path, Double designer, double builtIn) {
            Double v = pick(path, designer, null, Resolver::parseDouble);
            return clamp(path, v != null ? v : builtIn, builtIn);
        }

        boolean boolValue(String path, Boolean designer, boolean builtIn) {
            Boolean v = pick(path, designer, null, s -> switch (s.toLowerCase(Locale.ROOT)) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                default -> null;
            });
            return v != null ? v : builtIn;
        }

        String nullableString(String path, String designer) {
            // A stored blank still counts as set, so a key that is not live is reported.
            String v = pick(path, designer, null, s -> s);
            return v == null || v.isBlank() ? null : v.strip();
        }

        <E extends Enum<E>> E enumValue(String path, String designer, Class<E> type, E builtIn) {
            E fromDesigner = null;
            if (designer != null) {
                if (!live(path, designer)) {
                    ignoredDesigner(path);
                } else {
                    fromDesigner = parseEnum(type, designer);
                    if (fromDesigner == null) {
                        warnings.add("documents." + path + " has an unknown value and is ignored");
                    }
                }
            }
            if (fromDesigner != null) {
                return fromDesigner;
            }
            E fromDefault = pick(path, null, null, s -> parseEnum(type, s));
            return fromDefault != null ? fromDefault : builtIn;
        }

        List<String> listValue(String path, List<String> designer, List<String> builtIn) {
            if (designer != null) {
                if (liveList(path, designer)) {
                    return knownOnly(path, designer);
                }
                ignoredDesigner(path);
            }
            var configured = readDefault(path);
            if (configured.isEmpty()) {
                return builtIn;
            }
            List<String> parsed = Arrays.stream(configured.get().split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
            if (!liveList(path, parsed)) {
                ignoredDefault(path, "configures a key that is not available in this version");
                return builtIn;
            }
            return knownOnly(path, parsed);
        }

        /**
         * Drops list elements that are not known names, for a list with a closed set of
         * names.
         */
        private List<String> knownOnly(String path, List<String> values) {
            Set<String> known = DocumentsConfigValidator.knownValues(path);
            if (known.isEmpty()) {
                return values.stream().filter(v -> v != null && !v.isBlank()).toList();
            }
            // Set.of(...).contains(null) throws, and a stored list may hold a null
            List<String> kept = values.stream().filter(v -> v != null && known.contains(v)).toList();
            if (kept.size() != values.size()) {
                warnings.add("documents." + path + " contains unknown values, which are ignored");
            }
            return kept;
        }

        /**
         * Only a designer switches a bridge model on: an operator default may set the
         * per-turn cost, never a model. A model the designer named is taken only when
         * its keys are live and it has a type.
         */
        Bridge bridge(DocumentsConfig.Bridge designer) {
            if (readDefault("bridge").isPresent()) {
                ignoredDefault("bridge", "is a block, which an operator default cannot set,");
            }
            if (designer == null) {
                return null;
            }
            Bridge.Model images = bridgeModel("bridge.images", designer.getImages(), false);
            Bridge.Model audio = bridgeModel("bridge.audio", designer.getAudio(), true);
            double maxCost = doubleValue("bridge.maxCostPerTurn", designer.getMaxCostPerTurn(), Bridge.DEFAULT_MAX_COST_PER_TURN);
            if (images == null && audio == null) {
                return null;
            }
            return new Bridge(images, audio, maxCost);
        }

        private Bridge.Model bridgeModel(String path, DocumentsConfig.Bridge.Model model, boolean audio) {
            if (model == null) {
                return null;
            }
            if (!liveKeys.contains(path + ".type") || !liveKeys.contains(path + ".parameters")) {
                ignoredDesigner(path);
                return null;
            }
            String type = model.getType() == null ? null : model.getType().strip();
            if (type == null || type.isEmpty()) {
                warnings.add("documents." + path + ".type is not set; that bridge model is off");
                return null;
            }
            if (audio && !DocumentsConfigValidator.BRIDGE_AUDIO_TYPES.contains(type)) {
                warnings.add("documents." + path + ".type names no transcription provider; that bridge model is off");
                return null;
            }
            Map<String, String> parameters = new LinkedHashMap<>();
            if (model.getParameters() != null) {
                model.getParameters().forEach((k, v) -> {
                    if (k != null && v != null) {
                        parameters.put(k, v);
                    }
                });
            }
            Double in = model instanceof DocumentsConfig.Bridge.ImageModel im ? price(path + ".inputPricePer1M", im.getInputPricePer1M()) : null;
            Double out = model instanceof DocumentsConfig.Bridge.ImageModel im ? price(path + ".outputPricePer1M", im.getOutputPricePer1M()) : null;
            Double perMinute = model instanceof DocumentsConfig.Bridge.AudioModel am ? price(path + ".pricePerMinute", am.getPricePerMinute()) : null;
            int maxOutput = model instanceof DocumentsConfig.Bridge.ImageModel im
                    ? intValue(path + ".maxOutputTokens", im.getMaxOutputTokens(), Bridge.DEFAULT_MAX_OUTPUT_TOKENS)
                    : 0;
            String instructions = model instanceof DocumentsConfig.Bridge.ImageModel im
                    ? nullableString(path + ".instructions", im.getInstructions())
                    : null;
            String request = model instanceof DocumentsConfig.Bridge.ImageModel im ? nullableString(path + ".request", im.getRequest()) : null;
            return new Bridge.Model(type, parameters, in, out, maxOutput, perMinute, instructions, request);
        }

        /**
         * A designer price: live and within the range a configuration may charge, else
         * unset.
         */
        private Double price(String path, Double designer) {
            if (designer == null) {
                return null;
            }
            if (!liveKeys.contains(path)) {
                ignoredDesigner(path);
                return null;
            }
            if (!Double.isFinite(designer) || designer < 0) {
                warnings.add("documents." + path + " must not be negative; it is ignored");
                return null;
            }
            double max = path.endsWith(".pricePerMinute") ? ConfiguredPrices.maxPerUnit() : ConfiguredPrices.maxPerMillionTokens();
            if (designer > max) {
                warnings.add("documents." + path + " must be at most " + ConfiguredPrices.plain(max) + "; it is ignored");
                return null;
            }
            return designer;
        }

        private double clamp(String path, double value, double fallback) {
            if (!Double.isFinite(value) || value < 0) {
                warnings.add("documents." + path + " must not be negative; the default applies");
                value = fallback; // and the default is bounded like any other value
            }
            var bound = bounds.boundFor(path);
            if (bound.isPresent()) {
                // The written value decides the warning, as it does at save time.
                if (BigDecimal.valueOf(value).compareTo(bound.get()) > 0) {
                    warnClamped(path, bound.get());
                    return atOrBelow(bound.get());
                }
                // A value written at the bound (0.1 against 0.1) is no violation, but
                // its nearest double can lie just above the bound: return one below it.
                if (new BigDecimal(value).compareTo(bound.get()) > 0) {
                    return atOrBelow(bound.get());
                }
            }
            return value;
        }

        /**
         * Counts are clamped to the bound rounded down: a bound of 0.99999999999999999
         * allows 0, not the 1 a conversion through {@code double} would give.
         */
        private int clampInt(String path, int value, int fallback) {
            if (value < 0) {
                warnings.add("documents." + path + " must not be negative; the default applies");
                value = fallback; // and the default is bounded like any other value
            }
            var bound = bounds.boundFor(path);
            if (bound.isPresent() && BigDecimal.valueOf(value).compareTo(bound.get()) > 0) {
                warnClamped(path, bound.get());
                // below an int value, so the floored bound fits in an int
                return bound.get().setScale(0, RoundingMode.FLOOR).intValueExact();
            }
            return value;
        }

        /**
         * The largest double that does not exceed {@code bound}: the nearest double can
         * round up past an exact decimal bound.
         */
        static double atOrBelow(BigDecimal bound) {
            double nearest = bound.doubleValue();
            if (Double.isInfinite(nearest)) {
                return nearest > 0 ? Double.MAX_VALUE : -Double.MAX_VALUE;
            }
            return new BigDecimal(nearest).compareTo(bound) > 0 ? Math.nextDown(nearest) : nearest;
        }

        private void warnClamped(String path, BigDecimal bound) {
            warnings.add(
                    "documents." + path + " is above the operator bound of " + DocumentBounds.format(bound) + " (" + DocumentBounds.propertyFor(path)
                            + ") and is clamped to it");
        }

        /**
         * The operator default for {@code path}; a lookup that fails counts as unset,
         * with a warning.
         */
        private Optional<String> readDefault(String path) {
            try {
                return settings.defaultFor(path);
            } catch (RuntimeException e) {
                ignoredDefault(path, "cannot be read");
                return Optional.empty();
            }
        }

        /** An operator-default number, or null when the text is not one. */
        private static Integer parseInteger(String text) {
            try {
                return Integer.valueOf(text.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static Long parseLong(String text) {
            try {
                return Long.valueOf(text.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private static Double parseDouble(String text) {
            try {
                return Double.valueOf(text.strip());
            } catch (NumberFormatException e) {
                return null;
            }
        }

        /**
         * Exact names only, as the save validator matches them; operator defaults
         * arrive already stripped ({@link DocumentSettings#defaultFor}).
         */
        private static <E extends Enum<E>> E parseEnum(Class<E> type, String name) {
            for (E constant : type.getEnumConstants()) {
                if (constant.name().equals(name)) {
                    return constant;
                }
            }
            return null;
        }

    }
}
