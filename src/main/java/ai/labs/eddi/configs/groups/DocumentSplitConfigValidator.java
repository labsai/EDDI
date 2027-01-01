/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.engine.documents.DocumentBounds;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Save-time validation of a group's {@code documentSplit} block (WP 3.2), the
 * same three rules as an agent's {@code documents} block, applied to every key
 * the designer set (an absent key is never an error):
 * <ol>
 * <li>a key that is not in {@link #LIVE_KEYS} is refused — "not available in
 * this version" — so nothing is stored inert to wake up later;</li>
 * <li>an enum-like value that is not a known name is refused;</li>
 * <li>a number that is negative, zero where a count must be at least one, above
 * its save-time ceiling or above its operator bound ({@link DocumentBounds},
 * for the {@code split.*} keys an agent shares) is refused, naming the
 * field.</li>
 * </ol>
 * Further: {@code perUnitInstruction} may use only its three placeholders, and
 * an enabled split must have a member that can take a chapter. Called from
 * {@code AgentGroupStore} on create and update, so every write path is covered;
 * at run time {@code EffectiveDocumentSplit.resolve} never refuses — it ignores
 * a key that is not available and clamps a value above its bound.
 *
 * @since 6.7.0
 */
public final class DocumentSplitConfigValidator {

    /** The JSON field of the block, for messages. */
    public static final String FIELD = "documentSplit";

    /**
     * The keys whose behaviour has shipped, as dotted paths below
     * {@code documentSplit}. An entry {@code path=VALUE} makes only that value
     * available; {@code assign=ROLE:} makes every {@code ROLE:<name>} available.
     * <b>Append-only</b>: each package that makes a key live adds it here, in a
     * delimited block, in the same PR as the behaviour.
     */
    public static final Set<String> LIVE_KEYS = Set.of(
            // --- WP-3.2: the task source, assignment, the pre-flight estimate ---
            "enabled", "split.strategy", "split.pagesPerUnit", "split.maxUnitTokens", "split.minUnitTokens", "split.maxUnits",
            "perUnitInstruction", "assign=ROUND_ROBIN", "assign=ROLE:", "maxUnitsPerMember", "maxParallelUnits", "waitForStructure",
            // --- end WP-3.2 ---
            // --- WP-3.3: ordered merge, unit failure policy, maxCostPerUnit
            // (merge.strategy=HIERARCHICAL and merge.maxInputTokens wait for their
            // follow-up) ---
            "merge.strategy=MODERATOR_SYNTHESIS", "merge.strategy=CONCATENATE", "maxCostPerUnit", "onUnitFailure", "retryOnOtherMember"
    // --- end WP-3.3 ---
    );

    /** The prefix of an assignment to the members of one role. */
    public static final String ROLE_PREFIX = "ROLE:";

    /**
     * Known names of every enum-like key. {@code assign} also takes
     * {@code ROLE:<name>}.
     */
    static final Map<String, Set<String>> ENUM_VALUES = Map.of(
            "split.strategy", Set.of("AUTO", "OUTLINE", "HEADINGS", "PAGES"),
            "assign", Set.of("ROUND_ROBIN", "BID"),
            "merge.strategy", Set.of("MODERATOR_SYNTHESIS", "CONCATENATE", "HIERARCHICAL"),
            "onUnitFailure", Set.of("NOTE_GAP", "FAIL"));

    /** Counts that must be at least one when set. */
    static final Set<String> AT_LEAST_ONE = Set.of("split.pagesPerUnit", "split.maxUnitTokens", "split.maxUnits", "maxUnitsPerMember",
            "maxParallelUnits", "merge.maxInputTokens");

    /**
     * Amounts that must be above zero when set: a cost bound of zero would stop
     * every priced chapter before it is merged.
     */
    static final Set<String> ABOVE_ZERO = Set.of("maxCostPerUnit");

    /** Save-time ceiling on {@code maxUnitsPerMember}. */
    public static final int MAX_UNITS_PER_MEMBER = 50;

    /** Save-time ceiling on {@code maxParallelUnits}: one per member at most. */
    public static final int MAX_PARALLEL_UNITS = AgentGroupConfiguration.MAX_MEMBERS;

    /** Save-time ceiling on the length of {@code perUnitInstruction}. */
    public static final int MAX_INSTRUCTION_CHARS = 4_000;

    /** Save-time ceilings of the group-only numbers. */
    static final Map<String, Integer> CEILINGS = Map.of("maxUnitsPerMember", MAX_UNITS_PER_MEMBER, "maxParallelUnits", MAX_PARALLEL_UNITS);

    /** The placeholders {@code perUnitInstruction} may use. */
    public static final Set<String> PLACEHOLDERS = Set.of("unit.title", "unit.pages", "document.name");

    /**
     * A Qute expression: an opening brace that is not escaped, then everything up
     * to the closing brace.
     */
    private static final Pattern EXPRESSION = Pattern.compile("(?<!\\\\)\\{([^}]*)}");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DocumentSplitConfigValidator() {
    }

    /**
     * @throws IllegalArgumentException
     *             naming every problem, each with its field
     */
    public static void validate(AgentGroupConfiguration config) {
        if (config == null || config.getDocumentSplit() == null) {
            return; // no block: the operator bounds are not even read
        }
        List<String> problems = problems(config, LIVE_KEYS, DocumentBounds.current());
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
    }

    /**
     * The whole contract, with the live set and the bounds supplied. Empty = valid.
     */
    public static List<String> problems(AgentGroupConfiguration config, Set<String> liveKeys, DocumentBounds bounds) {
        List<String> problems = new ArrayList<>();
        DocumentSplitConfig block = config == null ? null : config.getDocumentSplit();
        if (block == null) {
            return problems;
        }
        for (Map.Entry<String, JsonNode> leaf : setKeys(block).entrySet()) {
            String path = leaf.getKey();
            JsonNode value = leaf.getValue();
            String field = FIELD + "." + path;
            if (!isLive(path, value, liveKeys)) {
                problems.add(field + " is not available in this version");
                continue;
            }
            String problem = enumProblem(path, value, field);
            if (problem == null) {
                problem = numberProblem(path, value, field, bounds);
            }
            if (problem != null) {
                problems.add(problem);
            }
        }
        String instruction = block.perUnitInstruction();
        if (instruction != null && liveKeys.contains("perUnitInstruction")) {
            problems.addAll(instructionProblems(instruction));
        }
        if (Boolean.TRUE.equals(block.enabled())) {
            String noTaker = noMemberCanTakeAChapter(config, block.assign());
            if (noTaker != null) {
                problems.add(noTaker);
            }
        }
        return problems;
    }

    /**
     * Whether {@code path} with {@code value} is available: the key itself is live,
     * the value is live as {@code path=VALUE}, or — for {@code assign} — a
     * {@code ROLE:<name>} while {@code assign=ROLE:} is live.
     */
    public static boolean isLive(String path, JsonNode value, Set<String> liveKeys) {
        if (liveKeys.contains(path)) {
            return true;
        }
        if (value == null || !value.isTextual()) {
            return false;
        }
        String text = value.asText();
        if ("assign".equals(path) && text.startsWith(ROLE_PREFIX)) {
            return liveKeys.contains("assign=" + ROLE_PREFIX);
        }
        return liveKeys.contains(path + "=" + text);
    }

    /** Every key the designer set, as dotted path → JSON value. */
    public static Map<String, JsonNode> setKeys(DocumentSplitConfig block) {
        Map<String, JsonNode> leaves = new LinkedHashMap<>();
        if (block != null) {
            collect("", MAPPER.valueToTree(block), leaves);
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
            if (value.isObject()) {
                collect(path, value, leaves);
            } else {
                leaves.put(path, value);
            }
        }
    }

    private static String enumProblem(String path, JsonNode value, String field) {
        Set<String> known = ENUM_VALUES.get(path);
        if (known == null) {
            return null;
        }
        String text = value.isTextual() ? value.asText() : value.toString();
        if ("assign".equals(path) && text.startsWith(ROLE_PREFIX)) {
            return text.substring(ROLE_PREFIX.length()).isBlank() ? field + " must name a role after ROLE:" : null;
        }
        if (!value.isTextual() || !known.contains(text)) {
            return field + " has unknown value '" + text + "' (known: " + String.join(", ", known.stream().sorted().toList())
                    + ("assign".equals(path) ? ", ROLE:<name>" : "") + ")";
        }
        return null;
    }

    private static String numberProblem(String path, JsonNode value, String field, DocumentBounds bounds) {
        if (!value.isNumber()) {
            return null;
        }
        if ((value.isFloatingPointNumber() && !Double.isFinite(value.asDouble())) || value.decimalValue().signum() < 0) {
            return field + " must not be negative (was " + value.asText() + ")";
        }
        BigDecimal number = value.decimalValue();
        if (ABOVE_ZERO.contains(path) && number.signum() == 0) {
            return field + " must be above 0 (leave it out for the default)";
        }
        if (AT_LEAST_ONE.contains(path) && number.compareTo(BigDecimal.ONE) < 0) {
            return field + " must be at least 1 (was " + value.asText() + ")";
        }
        Integer ceiling = CEILINGS.get(path);
        if (ceiling != null && number.compareTo(BigDecimal.valueOf(ceiling)) > 0) {
            return field + " is " + value.asText() + ", above the most allowed (" + ceiling + ")";
        }
        if (path.startsWith("split.")) {
            // The split keys are an agent's documents.split keys, and bounded alike.
            var bound = bounds.boundFor(path);
            if (bound.isPresent() && number.compareTo(bound.get()) > 0) {
                return field + " is " + value.asText() + ", above the operator bound of " + DocumentBounds.format(bound.get()) + " ("
                        + DocumentBounds.propertyFor(path) + ")";
            }
        }
        return null;
    }

    /**
     * {@code perUnitInstruction} uses exactly the three placeholders: any other
     * expression, section or namespace is refused, so the text an author writes is
     * the text a member reads with three values filled in.
     */
    static List<String> instructionProblems(String instruction) {
        List<String> problems = new ArrayList<>();
        String field = FIELD + ".perUnitInstruction";
        if (instruction.isBlank()) {
            problems.add(field + " must not be blank (leave it out for the default)");
            return problems;
        }
        if (instruction.length() > MAX_INSTRUCTION_CHARS) {
            problems.add(field + " is " + instruction.length() + " characters long, more than " + MAX_INSTRUCTION_CHARS);
        }
        Matcher matcher = EXPRESSION.matcher(instruction);
        while (matcher.find()) {
            String expression = matcher.group(1).strip();
            if (!PLACEHOLDERS.contains(expression)) {
                problems.add(field + " may use only {unit.title}, {unit.pages} and {document.name}, not {" + matcher.group(1) + "}");
                break;
            }
        }
        return problems;
    }

    /**
     * Why no member could take a chapter, or {@code null}: a HUMAN is never given
     * one, and {@code ROLE:<name>} needs a non-HUMAN member with that role.
     */
    private static String noMemberCanTakeAChapter(AgentGroupConfiguration config, String assign) {
        List<GroupMember> members = config.getMembers() != null ? config.getMembers() : List.of();
        List<GroupMember> agents = members.stream().filter(m -> m != null && m.memberType() != MemberType.HUMAN).toList();
        if (agents.isEmpty()) {
            return FIELD + " is enabled, but the group has no member other than HUMAN ones to take a chapter";
        }
        if (assign != null && assign.startsWith(ROLE_PREFIX)) {
            String role = assign.substring(ROLE_PREFIX.length()).strip();
            if (!role.isEmpty() && agents.stream().noneMatch(m -> role.equalsIgnoreCase(m.role()))) {
                return FIELD + ".assign is " + assign + ", but no member other than a HUMAN one has the role '" + role + "'";
            }
        }
        return null;
    }
}
