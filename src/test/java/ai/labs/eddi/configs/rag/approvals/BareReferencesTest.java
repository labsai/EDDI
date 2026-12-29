/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.propertysetter.model.PropertySetterConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BareReferencesTest {

    @Test
    @DisplayName("every text setting of 'documents' that is available is known to name a configuration or not to")
    void theSettingsOfDocuments() {
        Set<String> texts = new TreeSet<>();
        addTexts(DocumentsConfig.class, "", texts);
        Set<String> live = DocumentsConfigValidator.LIVE_KEYS.stream().map(key -> key.split("=")[0]).collect(Collectors.toSet());
        texts.removeIf(path -> live.stream().noneMatch(key -> key.equals(path)));

        Set<String> known = new TreeSet<>(Set.of("bridge.images.instructions", "bridge.images.request", "images.mode", "images.pageRender",
                "large.onReady", "large.summary.images", "library.promote", "library.scopes", "library.teams", "split.strategy", "structure",
                "tables.format", "tables.image", "unitForm"));
        BareReferences.FIELDS.keySet().forEach(path -> known.add(String.join(".", path.subList(1, path.size()))));
        assertEquals(known, texts, "Does it name a configuration? Then add it to BareReferences.FIELDS, else name it here");
    }

    private static void addTexts(Class<?> type, String path, Set<String> texts) {
        for (Field field : type.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            if (field.getGenericType().getTypeName().contains("java.lang.String")) {
                texts.add(path + field.getName());
            } else if (field.getType().getName().startsWith(DocumentsConfig.class.getName())) {
                addTexts(field.getType(), path + field.getName() + ".", texts);
            }
        }
    }

    @Test
    @DisplayName("no configuration has a field that could name another one and that nobody looked at")
    void fieldsThatCouldNameAConfiguration() {
        Set<String> found = new TreeSet<>();
        Set<Class<?>> seen = new HashSet<>();
        Deque<Type> open = new ArrayDeque<>(List.<Type>of(AgentConfiguration.class, WorkflowConfiguration.class, LlmConfiguration.class,
                ApiCallsConfiguration.class, McpCallsConfiguration.class, PropertySetterConfiguration.class, RuleSetConfiguration.class));
        while (!open.isEmpty()) {
            Type next = open.pop();
            if (next instanceof ParameterizedType generic) {
                open.addAll(List.of(generic.getActualTypeArguments()));
            } else if (next instanceof Class<?> type && type.getName().startsWith("ai.labs.eddi.") && !type.isEnum() && seen.add(type)) {
                for (Field field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    open.add(field.getGenericType());
                    String of = field.getGenericType().getTypeName();
                    if (of.contains(URI.class.getName()) || of.contains("java.lang.String")
                            && field.getName().matches(
                                    "(?i)(id|ids|ref|refs|uri|uris|rag|llm|.*[a-z](Id|Ids|Ref|Refs|Uri|Uris|Reference|References|Config|Configs))")) {
                        found.add(type.getSimpleName() + "." + field.getName());
                    }
                }
            }
        }
        assertEquals(new TreeSet<>(Set.of("Index.rag", "Summary.llm",
                // Addresses, followed like any other
                "AgentConfiguration.workflows",
                // An extension's type, not a configuration
                "WorkflowStep.type", "ChannelConnector.type",
                // A group runs in conversations of its own
                "HandoffTarget.groupId", "Scorecard.groupIds",
                // Names something else
                "AgentIdentity.agentDid", "DynamicOrigin.createdByAgentId", "DynamicOrigin.createdForUserId",
                "DynamicOrigin.createdInConversationId", "DynamicOrigin.createdInGroupConversationId", "HealthConfig.externalRefs", "Task.id")),
                found, "Does it name a configuration by id alone? Then add it to BareReferences.FIELDS. Name it here");
    }
}
