/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ArtifactConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ArtifactValidator;
import ai.labs.eddi.engine.agenttests.BoundedRegex;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaId;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.regex.RegularExpression;
import com.networknt.schema.resource.AllowSchemaLoader;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

/**
 * The declarative artifact validation chain (I17) — JSON Schema, regex and
 * length checks a group config can gate artifact writes behind. Declarative
 * <em>only</em>: there is deliberately no way to configure code execution here.
 * <p>
 * Two entry points, one per failure audience: {@link #requireValidSpecs} runs
 * at config save time and throws so a typo'd spec fails the save (the author's
 * problem, at the moment they can fix it); {@link #firstRejection} runs at
 * write time and returns a rejection <em>sentence</em> for the model (the write
 * is refused, nothing is stored).
 *
 * @author ginccc
 */
public final class ArtifactValidators {

    /** Bound on schema violation messages quoted back to the model. */
    private static final int MAX_QUOTED_VIOLATIONS = 3;

    /**
     * Validation-only mapper: parses candidate content and schema documents, never
     * persists anything.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The only IRIs a schema may load: the JSON Schema meta-schemas the library
     * bundles on the classpath (the {@code https://json-schema.org/...} ids are
     * mapped to these before any loader runs). Everything else — {@code http(s):},
     * {@code file:}, {@code jar:}, any other classpath resource — is refused before
     * a connection or a file read happens. A schema is a group author's text:
     * letting its {@code $ref} reach the network or the disk made it an SSRF
     * primitive and a local-file oracle.
     */
    private static final List<String> LOADABLE_IRI_PREFIXES = List.of("classpath:draft/", "classpath:draft-0");

    static boolean isLoadableSchemaIri(String iri) {
        if (iri == null) {
            return false;
        }
        for (String prefix : LOADABLE_IRI_PREFIXES) {
            if (iri.startsWith(prefix) && !iri.contains("..")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Schema factory whose first loader vetoes every IRI outside
     * {@link #LOADABLE_IRI_PREFIXES}. {@code AllowSchemaLoader} throws for a
     * refused IRI, so the library's default classpath/URI loaders behind it never
     * see one.
     */
    private static final JsonSchemaFactory SCHEMA_FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012,
            builder -> builder.schemaLoaders(loaders -> loaders.values(list -> list.addFirst(
                    new AllowSchemaLoader(iri -> isLoadableSchemaIri(iri.toString()))))));

    /**
     * The 2020-12 meta-schema, resolved from the library's bundled copy (no network
     * I/O). {@code getSchema(spec)} alone only parses — it accepts schemas with
     * invalid keyword values — so save-time validation additionally validates the
     * spec <em>as an instance</em> against this. Null only if the bundled resource
     * could not load, in which case save-time validation degrades to parse-only
     * rather than rejecting every config.
     */
    private static final JsonSchema META_SCHEMA;

    static {
        JsonSchema metaSchema = null;
        try {
            metaSchema = SCHEMA_FACTORY.getSchema(SchemaLocation.of(SchemaId.V202012));
        } catch (Exception e) {
            Logger.getLogger(ArtifactValidators.class)
                    .warnf("2020-12 meta-schema unavailable; schema specs are checked by parse only: %s", e.getMessage());
        }
        META_SCHEMA = metaSchema;
    }

    /**
     * Wall-clock budget for one config-authored regex against one artifact's
     * content. A catastrophically backtracking pattern must abort instead of
     * pinning the member turn for its full timeout.
     */
    private static final long REGEX_DEADLINE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private ArtifactValidators() {
    }

    /**
     * Save-time spec check: every validator must carry a kind and a spec its kind
     * can actually use. Throws {@link IllegalArgumentException} (the same contract
     * as {@code HitlConfigValidation}) so the config save fails with an actionable
     * message rather than every future artifact write failing at runtime.
     */
    public static void requireValidSpecs(ArtifactConfig config) {
        if (config == null || config.validators().isEmpty()) {
            return;
        }
        List<ArtifactValidator> validators = config.validators();
        for (int i = 0; i < validators.size(); i++) {
            ArtifactValidator validator = validators.get(i);
            String path = "artifactConfig.validators[" + i + "]";
            if (validator == null || validator.kind() == null) {
                throw new IllegalArgumentException(path + " must name a kind (JSON_SCHEMA, REGEX or MAX_LENGTH)");
            }
            String spec = validator.spec();
            if (spec == null || spec.isBlank()) {
                throw new IllegalArgumentException(path + " (" + validator.kind() + ") needs a spec");
            }
            switch (validator.kind()) {
                case JSON_SCHEMA -> {
                    String problem = schemaSpecProblem(spec);
                    if (problem != null) {
                        throw new IllegalArgumentException(path + " is not a valid JSON schema: " + problem);
                    }
                }
                case REGEX -> {
                    try {
                        Pattern.compile(spec);
                    } catch (PatternSyntaxException e) {
                        throw new IllegalArgumentException(path + " is not a valid regex: " + e.getMessage());
                    }
                    Optional<String> unbounded = unboundedWork(spec);
                    if (unbounded.isPresent()) {
                        throw new IllegalArgumentException(path + " is not a usable regex: it " + unbounded.get());
                    }
                }
                case MAX_LENGTH -> {
                    int max;
                    try {
                        max = Integer.parseInt(spec.trim());
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException(path + " (MAX_LENGTH) spec must be a positive integer, not '" + spec + "'");
                    }
                    if (max <= 0) {
                        throw new IllegalArgumentException(path + " (MAX_LENGTH) must be > 0");
                    }
                }
            }
        }
    }

    /**
     * Write-time gate: runs the chain in config order and returns the first failure
     * as a rejection sentence for the model, or {@code null} when every validator
     * passes. A broken spec that slipped past save-time validation (hand-edited
     * storage) rejects the write rather than admitting it — the gate fails closed.
     */
    public static String firstRejection(List<ArtifactValidator> validators, String content) {
        if (validators == null || validators.isEmpty()) {
            return null;
        }
        String candidate = content != null ? content : "";
        for (ArtifactValidator validator : validators) {
            if (validator == null || validator.kind() == null || validator.spec() == null) {
                return "This discussion's artifact validation is misconfigured; the write was refused.";
            }
            String rejection = switch (validator.kind()) {
                case MAX_LENGTH -> checkMaxLength(validator.spec(), candidate);
                case REGEX -> checkRegex(validator.spec(), candidate);
                case JSON_SCHEMA -> checkJsonSchema(validator.spec(), candidate);
            };
            if (rejection != null) {
                return rejection;
            }
        }
        return null;
    }

    private static String checkMaxLength(String spec, String content) {
        int max;
        try {
            max = Integer.parseInt(spec.trim());
        } catch (NumberFormatException e) {
            return "This discussion's artifact length validator is misconfigured; the write was refused.";
        }
        if (content.length() > max) {
            return "The content is %d characters, over this discussion's %d-character limit for artifacts. Shorten it."
                    .formatted(content.length(), max);
        }
        return null;
    }

    private static String checkRegex(String spec, String content) {
        if (unboundedWork(spec).isPresent()) {
            // Stored before the save-time check existed: the deadline cannot stop it, so
            // it is not run.
            return "This discussion's artifact pattern validator could not finish in time; the write was refused.";
        }
        try {
            if (!Pattern.compile(spec, Pattern.DOTALL).matcher(deadlineGuarded(content)).find()) {
                return "The content does not match this discussion's required pattern for artifacts. Expected to find a match of: " + spec;
            }
        } catch (PatternSyntaxException e) {
            return "This discussion's artifact pattern validator is misconfigured; the write was refused.";
        } catch (MatchDeadlineExceededException e) {
            return "This discussion's artifact pattern validator did not finish in time; the write was refused.";
        }
        return null;
    }

    /**
     * Why a config-authored regex can run past the match deadline, which only sees
     * work that reads the content: a counted repetition of something that matches
     * empty ({@code (?:a?){100000000}}) spins without reading. The same scan agent
     * test regexes use ({@link BoundedRegex#excessiveRepetition}).
     */
    private static Optional<String> unboundedWork(String regex) {
        return BoundedRegex.excessiveRepetition(regex);
    }

    /**
     * Save-time schema check, three layers: the spec must parse, it must itself
     * satisfy the 2020-12 meta-schema — {@code getSchema(spec)} alone accepts e.g.
     * {@code {"type": "strng"}} and only misbehaves at write time — and its
     * evaluation must be bounded ({@link ArtifactSchemaComplexity}). Returns the
     * problem, or {@code null} for a valid spec.
     */
    private static String schemaSpecProblem(String spec) {
        JsonNode schemaNode;
        try {
            schemaNode = MAPPER.readTree(spec);
        } catch (Exception e) {
            return e.getMessage();
        }
        if (META_SCHEMA != null) {
            Set<ValidationMessage> violations = META_SCHEMA.validate(schemaNode);
            if (!violations.isEmpty()) {
                return violations.stream()
                        .limit(MAX_QUOTED_VIOLATIONS)
                        .map(ValidationMessage::getMessage)
                        .collect(Collectors.joining("; "));
            }
        }
        String complexity = ArtifactSchemaComplexity.problem(schemaNode);
        if (complexity != null) {
            return complexity;
        }
        try {
            // initializeValidators resolves every $ref now, so a reference to a
            // remote or file schema fails the save instead of the first write; with
            // SCHEMA_CONFIG so a pattern the deadline cannot bound fails it too
            SCHEMA_FACTORY.getSchema(spec, SCHEMA_CONFIG).initializeValidators();
        } catch (Exception e) {
            return refProblem(e);
        }
        return null;
    }

    /**
     * A refused {@code $ref} surfaces as a nested exception whose message names the
     * IRI; say plainly that only inline and bundled schemas are allowed.
     */
    private static String refProblem(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.contains("is not allowed to be loaded")) {
                return "$ref may only point inside the schema itself (e.g. \"#/$defs/x\") or at a bundled JSON Schema meta-schema; "
                        + "remote and file references are not loaded (" + message + ")";
            }
        }
        return e.getMessage();
    }

    /**
     * Thrown by {@link #deadlineGuarded}'s wrapper when the match budget is spent.
     */
    private static final class MatchDeadlineExceededException extends RuntimeException {
        MatchDeadlineExceededException() {
            super("regex match exceeded its time budget", null, false, false);
        }
    }

    /**
     * Wraps content so a regex match aborts once {@link #REGEX_DEADLINE_NANOS} is
     * spent. Backtracking re-reads characters, so the deadline check in
     * {@code charAt} (sampled, to keep the fast path cheap) is hit constantly by
     * exactly the pathological patterns it exists to stop. Single-matcher use only
     * — the sampling counter is not thread-safe, matching a Matcher's own contract.
     */
    private static CharSequence deadlineGuarded(String content) {
        return deadlineGuarded(content, System.nanoTime() + REGEX_DEADLINE_NANOS);
    }

    private static CharSequence deadlineGuarded(String content, long deadline) {
        return new CharSequence() {
            private int accesses;

            @Override
            public int length() {
                return content.length();
            }

            @Override
            public char charAt(int index) {
                if ((++accesses & 0x3FF) == 0 && System.nanoTime() > deadline) {
                    throw new MatchDeadlineExceededException();
                }
                return content.charAt(index);
            }

            @Override
            public CharSequence subSequence(int start, int end) {
                return content.subSequence(start, end);
            }

            @Override
            public String toString() {
                return content;
            }
        };
    }

    /**
     * Deadline shared by every {@code pattern} / {@code patternProperties} match of
     * one {@link #checkJsonSchema} call; set only while that call validates.
     */
    private static final ThreadLocal<Long> SCHEMA_REGEX_DEADLINE = new ThreadLocal<>();

    /**
     * The library's default evaluates schema regexes with an unbounded JDK
     * {@code Matcher.find()}, so a backtracking {@code pattern} in a group author's
     * schema could pin the member turn on model-written content, unlike the
     * {@code REGEX} validator, which was always deadline-bound. This factory keeps
     * the JDK dialect but reads the content through {@link #deadlineGuarded}, with
     * one {@link #REGEX_DEADLINE_NANOS} budget for the whole schema validation.
     */
    private static final SchemaValidatorsConfig SCHEMA_CONFIG = SchemaValidatorsConfig.builder()
            .regularExpressionFactory(ArtifactValidators::deadlineBoundRegex)
            .build();

    private static RegularExpression deadlineBoundRegex(String regex) {
        Optional<String> unbounded = unboundedWork(regex);
        if (unbounded.isPresent()) {
            throw new IllegalArgumentException("pattern '" + regex + "' " + unbounded.get());
        }
        Pattern pattern = Pattern.compile(regex);
        return value -> {
            Long deadline = SCHEMA_REGEX_DEADLINE.get();
            // Checked before every match as well as during it: the guard inside a match
            // samples every 1024th character read, and each match gets a fresh counter,
            // so a schema evaluating many patterns against many short keys (the library
            // runs every patternProperties pattern on every property name) never
            // reached a sample and ran on long after the budget was spent.
            if (deadline != null && System.nanoTime() > deadline) {
                throw new MatchDeadlineExceededException();
            }
            CharSequence guarded = deadline != null ? deadlineGuarded(value, deadline) : deadlineGuarded(value);
            return pattern.matcher(guarded).find();
        };
    }

    private static String checkJsonSchema(String spec, String content) {
        JsonSchema schema;
        try {
            // Again here, for a schema stored before the save-time check existed (or
            // before it learned to refuse a construct): its evaluation reads no clock, so
            // a schema whose cost cannot be bounded is not run.
            ArtifactSchemaComplexity.Finding refused = ArtifactSchemaComplexity.check(MAPPER.readTree(spec));
            if (refused != null && refused.unsupported()) {
                return "This discussion's artifact schema uses a construct artifact schemas do not support (" + refused.message()
                        + "); the write was refused. The group's artifact schema has to be corrected and saved again.";
            }
            if (refused != null) {
                return "This discussion's artifact schema validator could not finish in time; the write was refused.";
            }
            schema = SCHEMA_FACTORY.getSchema(spec, SCHEMA_CONFIG);
            schema.initializeValidators();
        } catch (Exception e) {
            return "This discussion's artifact schema validator is misconfigured; the write was refused.";
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(content);
        } catch (Exception e) {
            return "The content must be valid JSON to pass this discussion's artifact schema, and it is not. Fix the JSON and retry.";
        }
        Set<ValidationMessage> violations;
        SCHEMA_REGEX_DEADLINE.set(System.nanoTime() + REGEX_DEADLINE_NANOS);
        try {
            violations = schema.validate(node);
        } catch (MatchDeadlineExceededException e) {
            return "This discussion's artifact schema validator did not finish in time; the write was refused.";
        } catch (StackOverflowError e) {
            // a recursion the complexity check did not foresee: refuse, never let the Error
            // escape the tool call
            return "This discussion's artifact schema validator did not finish in time; the write was refused.";
        } catch (Exception e) {
            // a $ref first reached during validation (e.g. under a dynamic ref) that the
            // loader refused — fail closed, never admit the write
            return "This discussion's artifact schema validator is misconfigured; the write was refused.";
        } finally {
            SCHEMA_REGEX_DEADLINE.remove();
        }
        if (!violations.isEmpty()) {
            String quoted = violations.stream()
                    .limit(MAX_QUOTED_VIOLATIONS)
                    .map(ValidationMessage::getMessage)
                    .collect(Collectors.joining("; "));
            String suffix = violations.size() > MAX_QUOTED_VIOLATIONS
                    ? " (and " + (violations.size() - MAX_QUOTED_VIOLATIONS) + " more)"
                    : "";
            return "The content does not satisfy this discussion's artifact schema: " + quoted + suffix + ". Fix it and retry.";
        }
        return null;
    }
}
