/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.configs.PriceSaveCheck;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexLookup;
import ai.labs.eddi.engine.documents.library.LibraryRetention;
import ai.labs.eddi.engine.documents.summary.SummaryModel;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Save-time validation of an LLM task's {@link DocumentsConfig}. Three rules,
 * applied to every key the designer set (an absent key is never an error):
 * <ol>
 * <li>a key that is not in {@link #LIVE_KEYS} is refused — "not available in
 * this version" — so that nothing is stored inert to wake up later;</li>
 * <li>an enum-like value that is not a known name is refused;</li>
 * <li>a number above its operator bound ({@link DocumentBounds}) is refused,
 * naming the field, the value and the bound; a negative number is refused.</li>
 * </ol>
 * Called from {@code LlmStore}, so every write path (create, update, JSON
 * patch, import, setup, upgrade) is covered. At deploy time the same values are
 * never refused: {@code EffectiveDocumentsConfig.resolve} ignores a key that is
 * not available and clamps a value above its bound, with a warning, so a bound
 * tightened later never un-deploys an agent.
 */
public final class DocumentsConfigValidator {

    /**
     * The designer keys whose behaviour has shipped, as dotted paths below
     * {@code documents} (e.g. {@code sharing.delegation}). An entry
     * {@code path=VALUE} makes only that value of an enum-like key available (e.g.
     * {@code structure=ON_DEMAND}). <b>Append-only</b>: each package that makes a
     * key live adds it here, in a delimited block, in the same PR as the behaviour.
     */
    public static final Set<String> LIVE_KEYS = Set.of(
            // --- WP-0.1: the block exists; no key is available yet ---
            // --- WP-1.2: converseWithAgent(…, attachments) ---
            "sharing.delegation", "sharing.maxFilesPerShare", "sharing.maxSharesPerTurn", "sharing.maxDepth",
            // --- end WP-1.2 ---
            // --- WP-2a.6: describeDocument / readDocumentUnit, the split they show ---
            "structure=OFF", "structure=ON_DEMAND", "split.strategy", "split.pagesPerUnit", "split.maxUnitTokens", "split.minUnitTokens",
            "split.maxUnits",
            // --- end WP-2a.6 ---
            // --- WP-2b.2b: embedded images in a unit's blocks ---
            "images.mode", "images.maxPerUnit", "images.maxEdgePx", "images.minEdgePx",
            // --- end WP-2b.2b ---
            // --- WP-2b.3: ordered blocks, AUTO_EXPAND ---
            "structure=AUTO_EXPAND", "unitForm",
            // --- end WP-2b.3 ---
            // --- WP-2b.4: page and region rendering ---
            "images.pageRender", "images.renderDpi", "tables.image",
            // --- end WP-2b.4 ---
            // --- WP-8.3: structural tables and exportTable ---
            "tables.format", "tables.maxInlineRows",
            // --- end WP-8.3 ---
            // --- WP-5a.2: the personal library and its four tools (scopes self and global)
            // ---
            "library.enabled", "library.promote", "library.scopes=self", "library.scopes=global",
            // --- end WP-5a.2 ---
            // --- WP-4.4a: card-only forwarding; onReady CONTINUE is not live ---
            "large.thresholdPages", "large.thresholdBytes", "large.processOnUpload", "large.onReady=NONE", "large.onReady=NOTE",
            // --- end WP-4.4a ---
            // --- WP-8.1: embedded audio files in a unit's blocks ---
            "audio.extract", "audio.maxFiles", "audio.maxPerUnit", "audio.maxDurationSeconds",
            // --- end WP-8.1 ---
            // --- WP-5a.3: memory cards and their recall ---
            "library.memoryCard", "library.maxCardsRecalled",
            // --- end WP-5a.3 ---
            // --- WP-5b.2: team libraries - the team scope, the agent's teams ---
            "library.scopes=team", "library.teams",
            // --- end WP-5b.2 ---
            // --- WP-5a.4: library retention (0 only with retention.allow-unlimited) ---
            "library.retentionDays",
            // --- end WP-5a.4 ---
            // --- WP-8.2: the modality bridge (figure descriptions, audio transcripts) ---
            "bridge.maxCostPerTurn", "bridge.images.type", "bridge.images.parameters", "bridge.images.inputPricePer1M",
            "bridge.images.outputPricePer1M", "bridge.images.maxOutputTokens", "bridge.images.instructions", "bridge.images.request",
            "bridge.audio.type", "bridge.audio.parameters", "bridge.audio.pricePerMinute",
            // --- end WP-8.2 ---
            // --- WP-6.2: semantic searchDocument in a document index ---
            "index.rag",
            // --- end WP-6.2 ---
            // --- WP-4b.2: the background summary; images KEY and ALL are not built yet ---
            "large.summary.llm", "large.summary.leafOutputTokens", "large.summary.reduceFanIn", "large.summary.maxLevels",
            "large.summary.maxParallelUnits", "large.summary.maxCostPerDocument", "large.summary.images=CAPTIONS",
            // --- end WP-4b.2 ---
            // --- WP-7.4: handoff_to_team(…, attachments) through the team library ---
            "sharing.handoff"
    // --- end WP-7.4 ---
    );

    /**
     * Keys that are objects in the JSON whose entries are not documents keys (a
     * provider's parameter map): the object itself is the key.
     */
    static final Set<String> OBJECT_KEYS = Set.of("bridge.images.parameters", "bridge.audio.parameters");

    /**
     * The transcription providers the bridge can build: the
     * {@code AudioTranscriptionModel} implementations on the classpath.
     */
    public static final Set<String> BRIDGE_AUDIO_TYPES = Set.of("openai", "azure-openai");

    /**
     * Parameter names (lower case) that carry a credential: a bridge model's value
     * for one of them must be a reference ({@code ${vault:…}}, or a
     * {@code ${vars:…}} variable), never the credential itself.
     */
    static final Set<String> CREDENTIAL_PARAMETERS = Set.of("apikey", "nonazureapikey", "secretkey", "accesskeyid", "secretaccesskey",
            "sessiontoken", "token", "accesstoken", "authtoken", "password", "authorization");

    /** Known names of every enum-like key; for a list key, of each element. */
    static final Map<String, Set<String>> ENUM_VALUES = Map.ofEntries(
            Map.entry("structure", Set.of("OFF", "ON_DEMAND", "AUTO_EXPAND")),
            Map.entry("split.strategy", Set.of("AUTO", "OUTLINE", "HEADINGS", "PAGES")),
            Map.entry("unitForm", Set.of("AUTO", "BLOCKS")),
            Map.entry("images.mode", Set.of("EMBEDDED")),
            Map.entry("images.pageRender", Set.of("NEVER", "SCANNED", "VECTOR", "ALWAYS")),
            Map.entry("tables.image", Set.of("NEVER", "LOW_CONFIDENCE", "ALWAYS")),
            Map.entry("tables.format", Set.of("MARKDOWN", "CSV", "JSON")),
            Map.entry("embeddedFiles.extract", Set.of("NONE")),
            Map.entry("library.promote", Set.of("TOOL", "NEVER")),
            Map.entry("library.scopes", Set.of("self", "global", "team")),
            Map.entry("large.onReady", Set.of("NONE", "NOTE")),
            Map.entry("large.summary.images", Set.of("CAPTIONS", "KEY", "ALL")), Map.entry("bridge.audio.type", BRIDGE_AUDIO_TYPES));

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The known names of an enum-like key (each element, for a list); empty if the
     * key is not enum-like.
     */
    public static Set<String> knownValues(String path) {
        return ENUM_VALUES.getOrDefault(path, Set.of());
    }

    private DocumentsConfigValidator() {
    }

    /**
     * @throws IllegalArgumentException
     *             naming {@code fieldPath} and the offending key
     */
    public static void validate(DocumentsConfig config, String fieldPath) {
        if (config == null) {
            return; // no block: the operator bounds are not even read
        }
        validate(config, fieldPath, LIVE_KEYS, DocumentBounds.current(), DocumentIndexLookup::fromContainer);
    }

    /** The whole contract, with the live set and the bounds supplied. */
    static void validate(DocumentsConfig config, String fieldPath, Set<String> liveKeys, DocumentBounds bounds) {
        validate(config, fieldPath, liveKeys, bounds, DocumentIndexLookup::fromContainer);
    }

    /**
     * The whole contract, with the live set, the bounds and the RAG lookup
     * supplied. The lookup is obtained only when {@code index.rag} is set.
     */
    static void validate(DocumentsConfig config, String fieldPath, Set<String> liveKeys, DocumentBounds bounds,
                         Supplier<Function<Reference, RagConfiguration>> ragLookup) {
        validate(config, fieldPath, liveKeys, bounds, ragLookup, LibraryRetention::unlimitedAllowed);
    }

    /**
     * The whole contract, with everything supplied, including whether the operator
     * allows unlimited library retention (read only when a designer sets
     * {@code library.retentionDays} to {@code 0}).
     */
    static void validate(DocumentsConfig config, String fieldPath, Set<String> liveKeys, DocumentBounds bounds,
                         Supplier<Function<Reference, RagConfiguration>> ragLookup, BooleanSupplier unlimitedRetentionAllowed) {
        if (config == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> leaf : setKeys(config).entrySet()) {
            String path = leaf.getKey();
            JsonNode value = leaf.getValue();
            String field = fieldPath + "." + path;
            if (!isLive(path, value, liveKeys)) {
                throw new IllegalArgumentException(notAvailable(path, value, field, liveKeys));
            }
            checkEnum(path, value, field);
            checkNumber(path, value, field, bounds);
        }
        // --- WP-8.2: a bridge model's parameters are text, and hold no credential ---
        checkBridgeParameters(config, fieldPath);
        // --- WP-6.1: documents.index.rag must name an eligible document index ---
        checkIndexReference(config, fieldPath, ragLookup);
        // --- WP-4b.2: documents.large.summary.llm must name an LLM configuration ---
        checkSummaryModel(config, fieldPath);
        // --- WP-5a.4: retentionDays 0 keeps documents forever, only when allowed ---
        checkUnlimitedRetention(config, fieldPath, unlimitedRetentionAllowed);
    }

    /**
     * {@code library.retentionDays: 0} keeps a user's documents until they are
     * removed — the one value that lengthens retention instead of shortening it, so
     * the bound check (0 is below every bound) cannot catch it. Refused unless the
     * operator sets {@value LibraryRetention#ALLOW_UNLIMITED_PROPERTY}.
     */
    private static void checkUnlimitedRetention(DocumentsConfig config, String fieldPath, BooleanSupplier unlimitedRetentionAllowed) {
        Integer days = config.getLibrary() == null ? null : config.getLibrary().getRetentionDays();
        if (days != null && days == 0 && !unlimitedRetentionAllowed.getAsBoolean()) {
            throw new IllegalArgumentException(fieldPath + ".library.retentionDays is 0 (keep until removed), which this deployment does "
                    + "not allow (" + LibraryRetention.ALLOW_UNLIMITED_PROPERTY + " is not true); set a number of days");
        }
    }

    /**
     * A bridge model's {@code type} is required once the model is named, and a
     * credential parameter must be a reference: a key is never stored in the
     * configuration (it would be exported, shown and versioned with it).
     */
    private static void checkBridgeParameters(DocumentsConfig config, String fieldPath) {
        DocumentsConfig.Bridge bridge = config.getBridge();
        if (bridge == null) {
            return;
        }
        checkBridgeModel(bridge.getImages(), fieldPath + ".bridge.images");
        checkBridgeModel(bridge.getAudio(), fieldPath + ".bridge.audio");
        List<String> priceProblems = new ArrayList<>();
        if (bridge.getImages() != null) {
            ConfiguredPrices.checkTokenPrice(bridge.getImages().getInputPricePer1M(), fieldPath + ".bridge.images.inputPricePer1M",
                    priceProblems);
            ConfiguredPrices.checkTokenPrice(bridge.getImages().getOutputPricePer1M(), fieldPath + ".bridge.images.outputPricePer1M",
                    priceProblems);
        }
        if (bridge.getAudio() != null) {
            ConfiguredPrices.checkUnitPrice(bridge.getAudio().getPricePerMinute(), fieldPath + ".bridge.audio.pricePerMinute", priceProblems);
        }
        PriceSaveCheck.refuseOrWarn(priceProblems);
    }

    private static void checkBridgeModel(DocumentsConfig.Bridge.Model model, String field) {
        if (model == null) {
            return;
        }
        if (model.getType() == null || model.getType().isBlank()) {
            throw new IllegalArgumentException(field + ".type is required");
        }
        if (model.getParameters() == null) {
            return;
        }
        for (Map.Entry<String, String> parameter : model.getParameters().entrySet()) {
            String name = parameter.getKey();
            if (name == null || !CREDENTIAL_PARAMETERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            String value = parameter.getValue();
            if (value != null && !value.isBlank() && !isReference(value)) {
                throw new IllegalArgumentException(field + ".parameters." + name
                        + " must be a vault reference (${vault:…}) or a variable (${vars:…}); a credential is never stored in the configuration");
            }
        }
    }

    /** Whether {@code value} is wholly one vault or variable reference. */
    static boolean isReference(String value) {
        String v = value.strip();
        return (v.startsWith("${vault:") || v.startsWith("${eddivault:") || v.startsWith("${vars:")) && v.endsWith("}")
                && v.indexOf('}') == v.length() - 1;
    }

    /**
     * {@code large.summary.llm} must be an LLM configuration reference — a URI
     * {@code eddi://ai.labs.llm/llmstore/llms/<id>} or a bare id — so a typo is
     * refused at save rather than found by the first summary. Whether the
     * configuration exists is checked when a summary is asked for: it may be
     * created after the agent. Reached only once the key is live.
     */
    private static void checkSummaryModel(DocumentsConfig config, String fieldPath) {
        String reference = config.getLarge() == null || config.getLarge().getSummary() == null ? null : config.getLarge().getSummary().getLlm();
        if (reference == null) {
            return;
        }
        try {
            SummaryModel.parse(reference);
        } catch (SummaryModel.Unusable e) {
            throw new IllegalArgumentException(fieldPath + ".large.summary.llm must name an LLM configuration: " + e.getMessage());
        }
    }

    /**
     * {@code index.rag} must name a RAG configuration that is an eligible document
     * index (DocumentIndexEligibility), so a task can never point its users'
     * documents at an agent's knowledge base. Reached only once the key is live:
     * before that, rule 1 has refused it.
     */
    private static void checkIndexReference(DocumentsConfig config, String fieldPath,
                                            Supplier<Function<Reference, RagConfiguration>> ragLookup) {
        String reference = config.getIndex() == null ? null : config.getIndex().getRag();
        if (reference == null) {
            return;
        }
        String reason = DocumentIndexEligibility.referenceIneligibility(reference, ragLookup.get());
        if (reason != null) {
            throw new IllegalArgumentException(fieldPath + ".index.rag must name a document index: " + reason);
        }
    }

    /**
     * Whether {@code path} with {@code value} is available: the key itself is live,
     * or — for a text or list of texts — every value is live as {@code path=VALUE}.
     */
    public static boolean isLive(String path, JsonNode value, Set<String> liveKeys) {
        if (liveKeys.contains(path)) {
            return true;
        }
        if (value != null && value.isTextual()) {
            return liveKeys.contains(path + "=" + value.asText());
        }
        if (value != null && value.isArray() && !value.isEmpty()) {
            for (JsonNode element : value) {
                if (!element.isTextual() || !liveKeys.contains(path + "=" + element.asText())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Every key the designer set, as dotted path → JSON value. Objects are walked
     * (an empty object sets nothing), except {@link #OBJECT_KEYS}; lists and
     * scalars are leaves.
     */
    public static Map<String, JsonNode> setKeys(DocumentsConfig config) {
        Map<String, JsonNode> leaves = new LinkedHashMap<>();
        if (config != null) {
            collect("", MAPPER.valueToTree(config), leaves);
        }
        return leaves;
    }

    private static void collect(String prefix, JsonNode node, Map<String, JsonNode> leaves) {
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String path = prefix.isEmpty() ? field.getKey() : prefix + "." + field.getKey();
            JsonNode value = field.getValue();
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isObject() && !OBJECT_KEYS.contains(path)) {
                collect(path, value, leaves);
            } else {
                leaves.put(path, value);
            }
        }
    }

    /**
     * The refusal of a value that is not available. A name no version accepts — not
     * among the design's names, a typo such as {@code ON_DEMAD} — on a key that has
     * values available in this version is answered with those values: "not
     * available in this version" would tell the operator to wait for an upgrade. A
     * name the design knows but this version has not shipped, and every key with no
     * value available, keep the "not available" refusal.
     */
    private static String notAvailable(String path, JsonNode value, String field, Set<String> liveKeys) {
        Set<String> known = ENUM_VALUES.get(path);
        if (known != null) {
            String unknown = null;
            if (value.isArray()) {
                for (JsonNode element : value) {
                    if (!element.isTextual() || !known.contains(element.asText())) {
                        unknown = shown(element);
                        break;
                    }
                }
            } else if (!value.isTextual() || !known.contains(value.asText())) {
                unknown = shown(value);
            }
            List<String> accepted = known.stream().filter(name -> liveKeys.contains(path + "=" + name)).sorted().toList();
            if (unknown != null && !accepted.isEmpty()) {
                return field + " has unknown value '" + unknown + "' (accepted in this version: " + String.join(", ", accepted) + ")";
            }
        }
        return field + " is not available in this version";
    }

    /**
     * A value as a refusal shows it: a text as itself, anything else as its JSON.
     */
    static String shown(JsonNode value) {
        return value.isTextual() ? value.asText() : value.toString();
    }

    private static void checkEnum(String path, JsonNode value, String field) {
        Set<String> known = ENUM_VALUES.get(path);
        if (known == null) {
            return;
        }
        if (value.isArray()) {
            for (JsonNode element : value) {
                if (!element.isTextual() || !known.contains(element.asText())) {
                    throw new IllegalArgumentException(field + " contains unknown value '" + shown(element) + "' (known: "
                            + String.join(", ", known.stream().sorted().toList()) + ")");
                }
            }
        } else if (!value.isTextual() || !known.contains(value.asText())) {
            throw new IllegalArgumentException(field + " has unknown value '" + shown(value) + "' (known: "
                    + String.join(", ", known.stream().sorted().toList()) + ")");
        }
    }

    private static void checkNumber(String path, JsonNode value, String field, DocumentBounds bounds) {
        if (!value.isNumber()) {
            return;
        }
        // Exact decimal comparison: a byte count above 2^53 must not round past its
        // bound.
        if ((value.isFloatingPointNumber() && !Double.isFinite(value.asDouble())) || value.decimalValue().signum() < 0) {
            throw new IllegalArgumentException(field + " must not be negative (was " + value.asText() + ")");
        }
        BigDecimal number = value.decimalValue();
        bounds.boundFor(path).ifPresent(bound -> {
            if (number.compareTo(bound) > 0) {
                throw new IllegalArgumentException(field + " is " + value.asText() + ", above the operator bound of "
                        + DocumentBounds.format(bound) + " (" + DocumentBounds.propertyFor(path) + ")");
            }
        });
    }

}
