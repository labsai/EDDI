/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.impl.DiscoverToolsTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The ceiling {@code maxToolsInContext} puts on the lazily-activated part of a
 * {@code toolLoadingStrategy: LAZY} tool surface.
 * <p>
 * Before this class, only the carry-over from earlier turns was capped and each
 * {@code discover_tools} call returned at most {@code maxToolsInContext} tools,
 * so three discoveries in one turn left 60 tools on the request. On Gemini,
 * with the reply tool forced ({@code answerToolChoice: "required"}), a surface
 * that size is refused with a 400 ("too many states"). Now the total is the
 * ceiling: when a discovery would exceed it, the least recently activated tools
 * are unloaded, and the discovery result tells the model which ones.
 * <p>
 * What is never unloaded: the tools the current discovery returned,
 * {@code discover_tools} itself, and every tool that is not lazily managed (the
 * reply tool and the sources {@code lazySources} does not list are always on
 * the request and do not count).
 * <p>
 * Recency is the order of the lazily-managed specs in the active list: an
 * activation appends, a re-discovery moves the tool to the end, and
 * {@link LazyToolCatalog#reactivate} restores the remembered order.
 * <p>
 * Stateless: every method is static.
 */
final class LazyToolCeiling {

    private static final Logger LOGGER = Logger.getLogger(LazyToolCeiling.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** {@code maxToolsInContext} when it is not positive. */
    static final int DEFAULT_MAX_TOOLS_IN_CONTEXT = 20;

    /** Counter of tools unloaded to stay within the ceiling. */
    static final String METRIC_UNLOADED = "eddi.llm.lazy_tools.unloaded";

    private LazyToolCeiling() {
    }

    /** The effective ceiling of a task: {@code maxToolsInContext}, else 20. */
    static int cap(LlmConfiguration.Task task) {
        int configured = task != null ? task.getMaxToolsInContext() : 0;
        return configured > 0 ? configured : DEFAULT_MAX_TOOLS_IN_CONTEXT;
    }

    /**
     * What one discovery did to the surface.
     *
     * @param activated
     *            how many tools were added (a re-discovered tool is not counted)
     * @param unloaded
     *            the tools unloaded to stay within the ceiling, least recently
     *            activated first
     */
    record Activation(int activated, List<String> unloaded) {
        static final Activation NONE = new Activation(0, List.of());
    }

    /**
     * Activates the tools a {@code discover_tools} result names and, when that
     * takes the lazily-activated total over {@code cap}, unloads the least recently
     * activated others.
     *
     * @param discoverResult
     *            the raw (unredacted, untruncated) result of the call
     * @param lazySpecs
     *            the lazily-managed specs ({@code ToolSetup#builtInSpecs()})
     * @param activeSpecs
     *            the request's tool surface, changed in place
     * @param cap
     *            the ceiling; a discovery naming more than this activates its first
     *            {@code cap}
     */
    static Activation activate(String discoverResult, List<ToolSpecification> lazySpecs, List<ToolSpecification> activeSpecs, int cap) {
        List<String> discovered = discoveredNames(discoverResult);
        if (discovered.isEmpty() || lazySpecs == null || lazySpecs.isEmpty()) {
            return Activation.NONE;
        }
        Map<String, ToolSpecification> byName = new HashMap<>();
        for (ToolSpecification spec : lazySpecs) {
            if (!DiscoverToolsTool.NAME.equals(spec.name())) {
                byName.putIfAbsent(spec.name(), spec);
            }
        }
        Set<String> current = new LinkedHashSet<>();
        for (String name : discovered) {
            if (current.size() >= cap) {
                break;
            }
            if (byName.containsKey(name)) {
                current.add(name);
            }
        }
        if (current.isEmpty()) {
            return Activation.NONE;
        }
        Set<String> wasActive = new HashSet<>();
        for (ToolSpecification spec : activeSpecs) {
            wasActive.add(spec.name());
        }
        // A re-discovered tool moves to the end: it is now the most recently activated.
        activeSpecs.removeIf(spec -> current.contains(spec.name()));
        int activated = 0;
        for (String name : current) {
            activeSpecs.add(byName.get(name));
            if (!wasActive.contains(name)) {
                activated++;
            }
        }
        List<String> unloaded = enforce(activeSpecs, lazySpecs, current, cap);
        LOGGER.debugf("LAZY activation: %d tools activated from discovery (%s), %d unloaded to stay within %d", activated, current,
                unloaded.size(), cap);
        return new Activation(activated, unloaded);
    }

    /**
     * Unloads the least recently activated lazily-managed tools until at most
     * {@code cap} of them are active. {@code discover_tools}, the names in
     * {@code keep} and every spec that is not lazily managed are never removed.
     *
     * @return the unloaded names, in the order they were unloaded
     */
    static List<String> enforce(List<ToolSpecification> activeSpecs, List<ToolSpecification> lazySpecs, Set<String> keep, int cap) {
        if (activeSpecs == null || lazySpecs == null || lazySpecs.isEmpty()) {
            return List.of();
        }
        Set<String> lazy = new HashSet<>();
        for (ToolSpecification spec : lazySpecs) {
            if (!DiscoverToolsTool.NAME.equals(spec.name())) {
                lazy.add(spec.name());
            }
        }
        int active = 0;
        for (ToolSpecification spec : activeSpecs) {
            if (lazy.contains(spec.name())) {
                active++;
            }
        }
        List<String> unloaded = new ArrayList<>();
        Iterator<ToolSpecification> it = activeSpecs.iterator();
        while (active > cap && it.hasNext()) {
            String name = it.next().name();
            if (lazy.contains(name) && (keep == null || !keep.contains(name))) {
                it.remove();
                unloaded.add(name);
                active--;
            }
        }
        if (!unloaded.isEmpty()) {
            Metrics.globalRegistry.counter(METRIC_UNLOADED).increment(unloaded.size());
        }
        return unloaded;
    }

    /**
     * The discovery result as the model sees it: unchanged when nothing was
     * unloaded, otherwise with a note — first, so a response limit cannot cut it —
     * naming the unloaded tools.
     */
    static String annotate(String discoverResult, Activation activation) {
        if (activation == null || activation.unloaded().isEmpty()) {
            return discoverResult;
        }
        int count = activation.unloaded().size();
        String note = count + (count == 1 ? " tool" : " tools") + " from earlier discoveries " + (count == 1 ? "was" : "were")
                + " unloaded to stay within the limit of tools loaded at once; call discover_tools again to reload any of them.";
        try {
            JsonNode root = MAPPER.readTree(discoverResult);
            if (root instanceof ObjectNode object) {
                ObjectNode annotated = MAPPER.createObjectNode();
                annotated.put("note", note);
                ArrayNode names = annotated.putArray("unloaded");
                activation.unloaded().forEach(names::add);
                annotated.setAll(object);
                return MAPPER.writeValueAsString(annotated);
            }
        } catch (Exception e) {
            // Not JSON: fall through to the plain-text form.
        }
        return note + " Unloaded: " + String.join(", ", activation.unloaded()) + "\n" + discoverResult;
    }

    /** The tool names of a discovery result, in the order it lists them. */
    static List<String> discoveredNames(String discoverResult) {
        if (discoverResult == null || discoverResult.isBlank()) {
            return List.of();
        }
        try {
            JsonNode tools = MAPPER.readTree(discoverResult).get("tools");
            if (tools == null || !tools.isArray()) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            for (JsonNode tool : tools) {
                if (tool.hasNonNull("name")) {
                    names.add(tool.get("name").asText());
                }
            }
            return names;
        } catch (Exception e) {
            LOGGER.warnf("Failed to parse discover_tools result for LAZY activation: %s", e.getMessage());
            return List.of();
        }
    }
}
