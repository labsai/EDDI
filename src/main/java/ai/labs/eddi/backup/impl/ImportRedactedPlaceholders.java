/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Finds the export placeholder {@code ${vault:REDACTED}} in a configuration an
 * import is about to write.
 * <p>
 * The placeholder is what the export's {@link SecretScrubber} writes in place
 * of a value it took for a secret. It names no secret: a config carrying it
 * cannot run until someone puts the real value or a real {@code ${vault:…}}
 * reference back. Exports from 6.7.1 and earlier wrote it over values that were
 * never secrets as well (an httpcall's request path, a body,
 * {@code valuePath}), so such a backup imported cleanly, deployed {@code READY}
 * and failed only on its first conversation. The import stays lenient &mdash;
 * the config is written, as for a missing vault reference &mdash; but the
 * caller is told where each placeholder sits.
 * <p>
 * Told to every caller, whatever its role: unlike the existence of a named
 * secret, the placeholder is in the archive the caller supplied and discloses
 * nothing about this instance.
 */
final class ImportRedactedPlaceholders {

    /** At most this many locations are named per config; the rest are counted. */
    static final int MAX_PATHS = 10;

    /**
     * Its own mapper, not the import's {@code IJsonSerialization}: this is a read
     * of what is about to be written, and must not show up as (or depend on) the
     * import's own serialization of the document.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private ImportRedactedPlaceholders() {
    }

    /**
     * {@link #find(String, String)} for a document object, named by its class, not
     * reporting the given JSON paths &mdash; fields the import overwrites anyway (a
     * schedule's {@code $.id}, which the server assigns).
     *
     * @throws Exception
     *             when the document cannot be serialized
     */
    static List<String> findIn(Object document, Set<String> ignoredPaths) throws Exception {
        if (document == null) {
            return List.of();
        }
        UnaryOperator<String> describe = document instanceof WorkflowConfiguration workflow
                ? path -> WorkflowExtensions.namingStep(path, workflow)
                : UnaryOperator.identity();
        return find(document.getClass().getSimpleName(), MAPPER.writeValueAsString(document), ignoredPaths, describe);
    }

    /**
     * The findings, each followed by the identity of the document they were found
     * in (a resource URI or a name); unchanged when there is none.
     */
    static List<String> labelled(List<String> findings, String identity) {
        if (identity == null || identity.isBlank()) {
            return findings;
        }
        return findings.stream().map(finding -> finding + " (" + identity + ")").toList();
    }

    /**
     * @param kind
     *            what the config is, for the message (e.g. its class name)
     * @param serializedConfig
     *            the configuration as JSON
     * @return one finding naming the JSON paths that carry the placeholder, or an
     *         empty list
     */
    static List<String> find(String kind, String serializedConfig) {
        return find(kind, serializedConfig, Set.of(), UnaryOperator.identity());
    }

    private static List<String> find(String kind, String serializedConfig, Set<String> ignoredPaths, UnaryOperator<String> describe) {
        if (serializedConfig == null || !serializedConfig.contains(SecretScrubber.REDACTED)) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        try {
            collect(MAPPER.readTree(serializedConfig), "$", paths);
        } catch (Exception unreadable) {
            paths.add("(unparsed)");
        }
        paths.removeAll(ignoredPaths);
        if (paths.isEmpty()) {
            return List.of();
        }
        paths.replaceAll(describe);
        String named = String.join(", ", paths.subList(0, Math.min(paths.size(), MAX_PATHS)))
                + (paths.size() > MAX_PATHS ? " and " + (paths.size() - MAX_PATHS) + " more" : "");
        return List.of("imported " + kind + ": " + SecretScrubber.REDACTED + " at " + named + " is the placeholder an export writes in "
                + "place of a value it scrubbed; it names no secret, so the agent fails where it is used. Put the real value or a "
                + "${vault:...} reference back before deploying, or re-export the agent from this release (exports made by 6.7.1 and "
                + "earlier also scrubbed values that were never secrets, such as request paths and bodies).");
    }

    private static void collect(JsonNode node, String path, List<String> paths) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            if (node.asText().contains(SecretScrubber.REDACTED)) {
                paths.add(path);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collect(node.get(i), path + "[" + i + "]", paths);
            }
        } else if (node.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext();) {
                Map.Entry<String, JsonNode> field = fields.next();
                collect(field.getValue(), path + "." + field.getKey(), paths);
            }
        }
    }
}
