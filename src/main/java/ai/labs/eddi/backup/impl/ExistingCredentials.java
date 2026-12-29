/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * What a {@code strategy=merge} import writes over a document that exists here:
 * the archive's document, with this deployment's own value wherever the archive
 * has only the export placeholder {@code ${vault:REDACTED}}.
 * <p>
 * Where the archive has the placeholder, it says nothing about the credential
 * stored here. Written as it is, the placeholder replaced a working key.
 * <p>
 * Only the placeholder yields. A real {@code ${vault:name}} reference in the
 * archive is an instruction and is written, unlike in a sync between two
 * instances, where each side has its own vault entries. The pairing of the
 * elements and the check that a stored credential does not follow a changed
 * destination are those of {@link ScrubbedSecrets}.
 */
final class ExistingCredentials {

    /**
     * Its own mapper, for the same reason as in {@link ImportRedactedPlaceholders}.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private ExistingCredentials() {
    }

    /**
     * @param document
     *            what to write
     * @param findings
     *            what the caller has to know about it
     */
    record Kept<T>(T document, List<String> findings) {
    }

    /**
     * @param imported
     *            the archive's document; returned as it is when it carries no
     *            placeholder
     * @param existing
     *            the stored document it replaces, read unredacted
     * @throws IllegalStateException
     *             when the two cannot be combined. Nothing may be written then: the
     *             placeholder would replace the stored credential. The message
     *             names no content and there is no cause, because the content holds
     *             credentials.
     */
    static <T> Kept<T> keepIn(T imported, T existing, IJsonSerialization jsonSerialization) {
        if (imported == null || existing == null) {
            return new Kept<>(imported, List.of());
        }
        try {
            String importedJson = MAPPER.writeValueAsString(imported);
            if (!ScrubbedSecrets.carriesPlaceholder(importedJson)) {
                return new Kept<>(imported, List.of());
            }
            T document = combine(imported, existing, jsonSerialization);
            if (document == null) {
                throw new IllegalStateException("no document");
            }
            List<String> paths = new ArrayList<>();
            collectKeptTexts(MAPPER.readTree(importedJson), MAPPER.valueToTree(document), "$", paths);
            return new Kept<>(document, describe(document, paths));
        } catch (Exception e) {
            throw new IllegalStateException("Merge aborted: the credentials stored in the existing " + imported.getClass().getSimpleName()
                    + " could not be kept (" + e.getClass().getSimpleName() + "), so it was not updated");
        }
    }

    /**
     * {@link #keepIn} for a schedule, which is changed in place: it remembers which
     * of its fields the archive had, and a copy would not. Only its message and its
     * metadata are free content; the import sets the fields that belong to this
     * deployment itself.
     *
     * @return what the caller has to know about it
     */
    static List<String> keepInSchedule(ScheduleConfiguration imported, ScheduleConfiguration existing) {
        List<String> paths = new ArrayList<>();
        if (ScrubbedSecrets.carriesPlaceholder(imported.getMessage()) && existing.getMessage() != null) {
            if (saysMoreThanACredential(imported.getMessage())) {
                paths.add("$.message");
            }
            imported.setMessage(existing.getMessage());
        }
        Map<String, Object> metadata = imported.getMetadata();
        if (metadata != null && ScrubbedSecrets.containsBound(metadata, ScrubbedSecrets::carriesPlaceholder)) {
            Map<String, Object> combined = ScrubbedSecrets.restoreMap(metadata, existing.getMetadata(), ScrubbedSecrets::carriesPlaceholder);
            collectKeptTexts(MAPPER.valueToTree(metadata), MAPPER.valueToTree(combined), "$.metadata", paths);
            imported.setMetadata(combined);
        }
        return describe(imported, paths);
    }

    @SuppressWarnings("unchecked")
    private static <T> T combine(T imported, T existing, IJsonSerialization jsonSerialization) throws Exception {
        if (imported instanceof WorkflowConfiguration workflow) {
            return (T) WorkflowOnTarget.withCredentialsOf(workflow, (WorkflowConfiguration) existing);
        }
        String combined = ScrubbedSecrets.restorePlaceholders(jsonSerialization.serialize(imported), jsonSerialization.serialize(existing),
                jsonSerialization);
        return jsonSerialization.deserialize(combined, (Class<T>) imported.getClass());
    }

    private static List<String> describe(Object document, List<String> paths) {
        if (paths.isEmpty()) {
            return List.of();
        }
        UnaryOperator<String> name = document instanceof WorkflowConfiguration workflow
                ? path -> WorkflowExtensions.namingStep(path, workflow)
                : UnaryOperator.identity();
        int named = Math.min(paths.size(), ImportRedactedPlaceholders.MAX_PATHS);
        return List.of("imported " + document.getClass().getSimpleName() + ": the text at "
                + String.join(", ", paths.subList(0, named).stream().map(name).toList())
                + (paths.size() > named ? " and " + (paths.size() - named) + " more" : "")
                + " was kept as it is stored here, because the export removed a credential from it. If the archive changed anything else in"
                + " that text, make the change here by hand.");
    }

    /**
     * The paths where the stored text was kept although the archive's says more
     * than that a credential belongs there.
     * <p>
     * Decided on the archive's text alone. A comparison with the stored text would
     * tell the caller whether a guess at a credential they may not read was right.
     */
    private static void collectKeptTexts(JsonNode imported, JsonNode written, String path, List<String> paths) {
        if (imported == null || written == null) {
            return;
        }
        if (imported.isTextual() && written.isTextual()) {
            if (saysMoreThanACredential(imported.asText()) && !ScrubbedSecrets.carriesPlaceholder(written.asText())) {
                paths.add(path);
            }
        } else if (imported.isArray() && written.isArray()) {
            for (int i = 0; i < imported.size(); i++) {
                collectKeptTexts(imported.get(i), written.get(i), path + "[" + i + "]", paths);
            }
        } else if (imported.isObject() && written.isObject()) {
            for (Map.Entry<String, JsonNode> field : imported.properties()) {
                collectKeptTexts(field.getValue(), written.get(field.getKey()), path + "." + field.getKey(), paths);
            }
        }
    }

    /**
     * Whether a text with the placeholder holds anything else, apart from scheme
     * words such as {@code Bearer}.
     */
    private static boolean saysMoreThanACredential(String text) {
        return ScrubbedSecrets.carriesPlaceholder(text)
                && (ConfigSecretRedactor.isLiteral(text) || text.replace(ScrubbedSecrets.PLACEHOLDER, "").contains("{"));
    }
}
