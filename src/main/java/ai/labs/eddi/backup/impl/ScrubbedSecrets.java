/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.CredentialDestinations;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Puts a target's own secret values back into source content that the export's
 * {@link SecretScrubber} redacted.
 * <p>
 * Shared by {@link StructuralMatcher} and {@link UpgradeExecutor} on purpose.
 * Everything in an export ZIP (and everything a remote instance hands out) has
 * been through the scrubber, so an LLM or httpCalls config holding an API key
 * arrives as {@code ${vault:REDACTED}} while the target still carries the live
 * value. Restoring only on the execute side left the two disagreeing: the
 * matcher compared a placeholder against a real credential, so <em>every</em>
 * agent with a credential compared unequal, could never SKIP, and burned a
 * resource and agent version on every sync that changed nothing.
 * <p>
 * <b>Vault references are the target's too.</b> The scrubber leaves
 * {@code ${vault:openai-key}} legible on purpose — it is a pointer, not a
 * secret — so it used to travel like any other value and overwrite the target's
 * own pointer. That is wrong for the same reason a credential is: which vault
 * entry an environment uses is that environment's business. Staging names
 * {@code ${vault:openai-key}}, production names
 * {@code ${vault:prod-openai-key}}, and a promotion that rewrote production's
 * reference broke every LLM call it made. A value holding a vault reference is
 * therefore bound to the target exactly like a placeholder: where the target
 * has its own value at the same place, that value is kept. Where it has none —
 * a first promotion, a newly added call — the reference travels, because it is
 * the only hint the operator gets of which entry to create.
 *
 * @since 6.0.0
 */
final class ScrubbedSecrets {

    /** The marker {@link SecretScrubber} writes in place of a secret value. */
    static final String PLACEHOLDER = SecretScrubber.REDACTED;

    private static final List<String> VAULT_REFERENCE_PREFIXES = List.of("${vault:", "${eddivault:");

    /**
     * Fields that identify one element of a JSON array across a reorder, in
     * priority order. {@code ApiCall.name}, {@code LlmConfiguration.Task.id} and
     * {@code RagConfiguration.name} are the shapes this actually meets.
     */
    private static final List<String> IDENTITY_FIELDS = List.of("name", "id", "key");

    private ScrubbedSecrets() {
    }

    /** Whether this content carries at least one scrubbed value. */
    static boolean carriesPlaceholder(String json) {
        return json != null && json.contains(PLACEHOLDER);
    }

    /**
     * Whether this content carries anything {@link #restore} would take from the
     * target — a scrubbed placeholder or a vault reference.
     */
    static boolean carriesTargetBoundValue(String json) {
        if (json == null) {
            return false;
        }
        if (json.contains(PLACEHOLDER)) {
            return true;
        }
        for (String prefix : VAULT_REFERENCE_PREFIXES) {
            if (json.contains(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a single value belongs to the target rather than the source: a
     * scrubbed placeholder, or a value naming a vault entry.
     */
    static boolean isTargetBound(String text) {
        return text != null && carriesTargetBoundValue(text);
    }

    /**
     * The source content with every target-bound leaf — a scrubbed placeholder or a
     * vault reference — replaced by the target's own value for that leaf. Object
     * fields are bound by key; array elements by a stable identity where they carry
     * one, and otherwise only by a position the surrounding content proves — see
     * {@link #counterpartOf}. A leaf with no provable counterpart keeps the
     * source's value.
     *
     * @return the merged JSON
     * @throws Exception
     *             when either side cannot be parsed or the merge cannot be
     *             serialized — the caller decides what to do with the unmerged
     *             source
     */
    static String restore(String sourceJson, String targetJson, IJsonSerialization jsonSerialization)
            throws Exception {
        return restore(sourceJson, targetJson, jsonSerialization, ScrubbedSecrets::isTargetBound);
    }

    /**
     * As {@link #restore}, but only a scrubbed placeholder yields to the target's
     * value: a vault reference of the source stays, and counts as any other text
     * where a destination is compared.
     */
    static String restorePlaceholders(String sourceJson, String targetJson, IJsonSerialization jsonSerialization) throws Exception {
        return restore(sourceJson, targetJson, jsonSerialization, ScrubbedSecrets::carriesPlaceholder);
    }

    private static String restore(String sourceJson, String targetJson, IJsonSerialization jsonSerialization, Predicate<String> bound)
            throws Exception {
        Object sourceTree = jsonSerialization.deserialize(sourceJson);
        Object targetTree = jsonSerialization.deserialize(targetJson);
        return jsonSerialization.serialize(merge(Readable.of(sourceTree, bound), Readable.of(targetTree, bound), false, bound));
    }

    /**
     * As {@link #restore}, for one map of a workflow step; null stays null.
     *
     * @param bound
     *            which source texts yield to the target's value
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> restoreMap(Map<String, Object> source, Map<String, Object> target, Predicate<String> bound) {
        return (Map<String, Object>) merge(Readable.of(source, bound), Readable.of(target, bound), false, bound);
    }

    /**
     * Walks two parsed configs in parallel and returns the source with every
     * scrubbed leaf replaced by the target's value for the same leaf.
     *
     * @param destinationChanged
     *            an enclosing object of the source sends its requests somewhere
     *            other than the target's — see {@link #changesDestination}
     * @param bound
     *            which source texts yield to the target's value
     */
    private static Object merge(Readable source, Readable target, boolean destinationChanged, Predicate<String> bound) {
        Object sourceNode = source.stored();
        Object targetNode = target.stored();
        if (sourceNode instanceof String text) {
            if (bound.test(text) && targetNode instanceof String targetText && keepsTarget(text, targetText)
                    && (!destinationChanged || isVaultReference(targetText))) {
                return targetText;
            }
            return text;
        }
        if (sourceNode instanceof Map<?, ?> sourceMap) {
            Map<?, ?> targetMap = targetNode instanceof Map<?, ?> map ? map : Map.of();
            boolean changed = destinationChanged || changesDestination(source.destinations(), targetMap, bound);
            // An LLM task's cascade steps inherit its parameters, so the task's and the
            // steps' credentials are judged on the model calls they really reach.
            boolean modelsChanged = changed || changesInheritedDestination(source.destinations(), targetMap, bound);
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : sourceMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                boolean subtreeChanged = "parameters".equals(key) || "modelCascade".equals(key) ? modelsChanged : changed;
                merged.put(key, merge(source.field(key), target.field(key), subtreeChanged, bound));
            }
            return merged;
        }
        if (sourceNode instanceof List<?> sourceList) {
            List<Object> merged = new ArrayList<>(sourceList.size());
            Map<String, Map<Object, Readable>> targetIndex = new HashMap<>();
            for (int i = 0; i < sourceList.size(); i++) {
                Readable sourceElement = source.element(i);
                // An element with nothing scrubbed in it needs no counterpart at all,
                // so it never risks being paired with the wrong one.
                Readable counterpart = containsBound(sourceElement.stored(), bound)
                        ? counterpartOf(sourceElement, i, sourceList.size(), target, targetIndex, bound)
                        : Readable.NOTHING;
                merged.add(merge(sourceElement, counterpart, destinationChanged, bound));
            }
            return merged;
        }
        return sourceNode;
    }

    /**
     * Whether this source object sends its requests to a different place than its
     * target counterpart: a field naming a destination (any key
     * {@link CredentialDestinations#isDestinationField} accepts, which includes
     * every {@code EndpointParameters} endpoint key — {@code targetServerUrl},
     * {@code baseUrl}, {@code apiEndpoint}, {@code host}, … — or a {@code path}
     * that is an absolute URL on either side) whose origin differs.
     * <p>
     * A literal credential the target holds was authorised for the target's
     * destination; editors cannot read it back, which is the whole point of hiding
     * it. Restoring it by name into a call that keeps the name and changes the host
     * bound that hidden credential to a destination the editor chose, and the next
     * turn sent it there. So under a changed destination a placeholder stays a
     * placeholder and the operator supplies the value. A vault reference still
     * travels: it is a pointer, and a vault key's {@code allowedHosts} is what
     * decides where its secret may go.
     * <p>
     * A destination the source itself carries as a target-bound value is taken from
     * the target by the same merge, so it does not count as a change.
     * <p>
     * The fields of both sides are compared, not only the source's: a source that
     * drops the target's {@code baseUrl} sends to the provider's default endpoint
     * instead, which is a change of destination too. A destination that is not a
     * string — a number where a host belongs — is the same only when it is equal on
     * both sides: skipping it let a numeric host past the comparison and become a
     * different server's address once the config was decoded.
     */
    private static boolean changesDestination(Map<?, ?> sourceMap, Map<?, ?> targetMap, Predicate<String> bound) {
        // A changed provider type, port or useTls counts too: an upgrade that kept
        // the apiKey placeholder and changed type had the target's key restored and
        // sent to the other vendor's default endpoint. The rule is shared with the
        // JSON Patch path, so the two cannot disagree on what a destination is.
        // A target-bound source value counts as unchanged only where merge() really
        // replaces it by the target's: the target holds a string there and
        // keepsTarget() agrees. A bound value the target has nothing for is kept as
        // written by merge(), so it is a destination like any other — skipping it on
        // isTargetBound() alone let "https://attacker.example/v1?ref=${vault:k}"
        // through as a "bound" baseUrl the target never had, and the target's apiKey
        // was restored beside it.
        return CredentialDestinations.changesDestination(sourceMap, targetMap,
                (source, target) -> bound.test(source) && keepsTarget(source, target));
    }

    /**
     * Whether an LLM task (an object with {@code modelCascade}) moves a credential
     * through its cascade: a step is built from the task's {@code parameters} with
     * its own merged over them and the task's {@code type} when it names none
     * ({@link CredentialDestinations#cascadeStepModel}). Judged object by object, a
     * source that kept the {@code apiKey} placeholder and added a step with its own
     * {@code baseUrl} changed no field of the task or of its parameters, so the
     * target's key was restored and the upgrade sent it to the step's endpoint; and
     * a changed task {@code baseUrl} reached a step's restored credential through
     * inheritance. Either way the whole task keeps its placeholders.
     */
    private static boolean changesInheritedDestination(Map<?, ?> sourceTask, Map<?, ?> targetTask, Predicate<String> bound) {
        if (!(sourceTask.get("modelCascade") instanceof Map) && !(targetTask.get("modelCascade") instanceof Map)) {
            return false;
        }
        BiPredicate<String, String> replacedByTarget = (source, target) -> bound.test(source) && keepsTarget(source, target);
        Map<?, ?> sourceParameters = sourceTask.get("parameters") instanceof Map<?, ?> map ? map : Map.of();
        Map<?, ?> targetParameters = targetTask.get("parameters") instanceof Map<?, ?> map ? map : Map.of();
        if (CredentialDestinations.changesDestination(sourceParameters, targetParameters, replacedByTarget)) {
            return true;
        }
        Set<String> boundKeys = new HashSet<>();
        sourceParameters.forEach((key, value) -> {
            if (value instanceof String text && bound.test(text)) {
                boundKeys.add(String.valueOf(key));
            }
        });
        return CredentialDestinations.changedCascadeDestination(sourceTask, targetTask, boundKeys, replacedByTarget) != null;
    }

    /**
     * Whether the text is made of references alone, apart from scheme words such as
     * {@code Bearer}. One that holds a literal beside a vault reference
     * ({@code ${vault:user}:password}) is hidden like any literal and must not
     * follow a changed destination either.
     */
    private static boolean isVaultReference(String text) {
        for (String prefix : VAULT_REFERENCE_PREFIXES) {
            if (text.contains(prefix)) {
                return !ConfigSecretRedactor.isLiteral(text);
            }
        }
        return false;
    }

    /**
     * The target element a scrubbed source element may take its value from, or
     * {@code null} when there is no element the pairing can be proven against.
     * <p>
     * Pairing array elements by position alone was a credential disclosure, not
     * only a lost secret: an httpCalls config whose entries were reordered or had
     * one inserted kept each source entry's own endpoint while taking the value at
     * that index from the target, so one endpoint's live {@code Authorization}
     * header was written into the configuration that calls a different host. The
     * two ways out are to bind by something stable or to refuse; refusing costs an
     * operator one re-entered key, guessing wrong hands a credential to whoever is
     * at the other endpoint.
     * <ul>
     * <li>An element carrying one of {@link #IDENTITY_FIELDS} is bound by that
     * value, wherever in the target list it sits. Two target elements sharing the
     * identity are ambiguous, so neither is used.</li>
     * <li>An element with no identity — a bare string in an array, an anonymous
     * object — falls back to its position, and only when the lists are the same
     * length and the two elements are identical in everything the scrubber did not
     * replace. That is what makes them demonstrably the same entry.</li>
     * </ul>
     */
    private static Readable counterpartOf(Readable sourceElement, int index, int sourceSize, Readable targetList,
                                          Map<String, Map<Object, Readable>> targetIndex, Predicate<String> bound) {
        String identityField = identityFieldOf(sourceElement);
        if (identityField != null) {
            Object identity = ((Map<?, ?>) sourceElement.stored()).get(identityField);
            // Indexed once per list and field: scanning the whole target list for every
            // scrubbed source element made a long array quadratic.
            return targetIndex.computeIfAbsent(identityField, field -> indexBy(field, targetList)).getOrDefault(identity, Readable.NOTHING);
        }

        if (sourceSize != targetList.size()) {
            return Readable.NOTHING;
        }
        Readable targetElement = targetList.element(index);
        return equalApartFrom(sourceElement, targetElement, bound) ? targetElement : Readable.NOTHING;
    }

    /** An identity two target elements share binds neither. */
    private static Map<Object, Readable> indexBy(String identityField, Readable targetList) {
        Map<Object, Readable> index = new HashMap<>();
        for (int i = 0; i < targetList.size(); i++) {
            Readable candidate = targetList.element(i);
            if (candidate.stored() instanceof Map<?, ?> candidateMap && candidateMap.containsKey(identityField)) {
                index.merge(candidateMap.get(identityField), candidate, (first, second) -> Readable.NOTHING);
            }
        }
        return index;
    }

    /**
     * The name of the field that identifies this element, or {@code null} when it
     * carries none. Only scalar values count — an object or array under
     * {@code name} is not a natural key — and only a value the caller can read.
     */
    private static String identityFieldOf(Readable node) {
        if (!(node.stored() instanceof Map<?, ?> map)) {
            return null;
        }
        for (String field : IDENTITY_FIELDS) {
            Object value = map.get(field);
            if (value != null && !(value instanceof Map) && !(value instanceof List) && !node.field(field).isHidden()) {
                return field;
            }
        }
        return null;
    }

    /**
     * Whether the two nodes agree everywhere the source is not a scrubbed value —
     * that is, whether the target is what the source looked like before the export
     * redacted it.
     *
     * @param bound
     *            which source texts count as replaced
     */
    static boolean equalApartFrom(Readable source, Readable target, Predicate<String> bound) {
        if (source.stored() instanceof String text) {
            return bound.test(text) || source.shown().equals(target.shown());
        }
        if (source.stored() instanceof Map<?, ?> sourceMap) {
            if (!(target.stored() instanceof Map<?, ?> targetMap) || sourceMap.size() != targetMap.size()) {
                return false;
            }
            for (Object field : sourceMap.keySet()) {
                String key = String.valueOf(field);
                if (!targetMap.containsKey(key) || !equalApartFrom(source.field(key), target.field(key), bound)) {
                    return false;
                }
            }
            return true;
        }
        if (source.stored() instanceof List<?> sourceList) {
            if (!(target.stored() instanceof List<?>) || sourceList.size() != target.size()) {
                return false;
            }
            for (int i = 0; i < sourceList.size(); i++) {
                if (!equalApartFrom(source.element(i), target.element(i), bound)) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(source.stored(), target.stored());
    }

    /**
     * A parsed document, or a part of one, next to the same part as a redacted read
     * shows it ({@link ConfigSecretRedactor}).
     * <p>
     * Which parts of two documents belong together is decided on what is shown, so
     * the outcome depends only on what a caller who may not read credentials knows
     * already: two plaintext credentials at the same place count as the same text.
     *
     * @param stored
     *            the content itself; what is written is taken from here
     * @param shown
     *            the content with every plaintext credential redacted
     * @param compared
     *            the content for the comparison of destinations, see
     *            {@link CredentialDestinations#comparedWithoutCredential}
     */
    record Readable(Object stored, Object shown, Object compared) {

        static final Readable NOTHING = new Readable(null, null, null);

        /**
         * Built once for a whole document: whether a text is a credential depends on
         * the fields around it.
         */
        static Readable of(Object content, Predicate<String> bound) {
            Object shown = ConfigSecretRedactor.redact(content, Object.class);
            return new Readable(content, shown, comparedForm(content, shown, bound));
        }

        Readable field(String key) {
            return new Readable(fieldOf(stored, key), fieldOf(shown, key), fieldOf(compared, key));
        }

        Readable element(int index) {
            return new Readable(elementOf(stored, index), elementOf(shown, index), elementOf(compared, index));
        }

        /** The number of elements of a list; 0 for anything else. */
        int size() {
            return stored instanceof List<?> list ? list.size() : 0;
        }

        /** The fields as their destinations are compared. */
        Map<?, ?> destinations() {
            return compared instanceof Map<?, ?> map ? map : Map.of();
        }

        /** Whether this is a text that holds a plaintext credential. */
        boolean isHidden() {
            return stored instanceof String && !stored.equals(shown);
        }

        private static Object fieldOf(Object node, String key) {
            return node instanceof Map<?, ?> map ? map.get(key) : null;
        }

        private static Object elementOf(Object node, int index) {
            return node instanceof List<?> list && index < list.size() ? list.get(index) : null;
        }

        private static Object comparedForm(Object stored, Object shown, Predicate<String> bound) {
            if (stored instanceof String text) {
                // One that yields to the target's value goes where the target's does.
                return text.equals(shown) || bound.test(text) ? text : CredentialDestinations.comparedWithoutCredential(text);
            }
            if (stored instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, value) -> copy.put(String.valueOf(key), comparedForm(value, fieldOf(shown, String.valueOf(key)), bound)));
                return copy;
            }
            if (stored instanceof List<?> list) {
                List<Object> copy = new ArrayList<>(list.size());
                for (int i = 0; i < list.size(); i++) {
                    copy.add(comparedForm(list.get(i), elementOf(shown, i), bound));
                }
                return copy;
            }
            return stored;
        }
    }

    /**
     * Whether the target's value replaces a target-bound source value. A
     * placeholder always yields: whatever the target holds is better than a marker
     * that can never work. A vault reference yields only to a target value that can
     * work — a blank one or a placeholder would trade a working pointer for
     * nothing.
     */
    private static boolean keepsTarget(String sourceText, String targetText) {
        return sourceText.contains(PLACEHOLDER) || !targetText.isBlank() && !targetText.contains(PLACEHOLDER);
    }

    /** Whether any text anywhere below this parsed node passes the given test. */
    static boolean containsBound(Object node, Predicate<String> bound) {
        if (node instanceof String text) {
            return bound.test(text);
        }
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                if (containsBound(value, bound)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof List<?> list) {
            for (Object element : list) {
                if (containsBound(element, bound)) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }
}
