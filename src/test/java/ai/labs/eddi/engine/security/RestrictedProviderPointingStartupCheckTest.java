/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.logging.Logger;
import java.util.logging.LogRecord;
import java.util.logging.Level;
import java.util.logging.Handler;
import java.util.ArrayList;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.llm.IRestLlmStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The startup warning naming the configurations whose restricted model is no
 * longer built — {@link RestrictedProviderPointingStartupCheck} (#1621).
 */
class RestrictedProviderPointingStartupCheckTest {

    private static final String STEERED = "0000000000000000000000a1";
    private static final String LITERAL = "0000000000000000000000a2";
    private static final String BROKEN = "0000000000000000000000a3";
    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private WorkspaceSettings workspaces;
    private IDocumentDescriptorStore descriptorStore;
    private ILlmStore llmStore;
    private IAgentStore agentStore;
    private IRagStore ragStore;
    private RestrictedProviderPointingStartupCheck check;

    @BeforeEach
    void setUp() throws Exception {
        var serialization = mock(IJsonSerialization.class);
        when(serialization.serialize(any())).thenAnswer(call -> MAPPER.writeValueAsString(call.<Object>getArgument(0)));
        // Authorization off: the refusal, and so the warning, does not depend on it.
        var policy = new LlmProviderAuthorPolicy(null, serialization, false, List.of("bedrock"), List.of("bedrock"), true, Optional.empty());
        workspaces = mock(WorkspaceSettings.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        llmStore = mock(ILlmStore.class);
        agentStore = mock(IAgentStore.class);
        ragStore = mock(IRagStore.class);
        when(descriptorStore.readDescriptors(anyString(), anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(List.of());
        check = new RestrictedProviderPointingStartupCheck(policy, workspaces, descriptorStore, llmStore, agentStore,
                mock(IAgentGroupStore.class), ragStore);
    }

    private static IResourceStore.IResourceId version(String id, int version) {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getId()).thenReturn(id);
        when(current.getVersion()).thenReturn(version);
        return current;
    }

    private static DocumentDescriptor descriptor(String resourceUri, String id, String name) {
        var descriptor = new DocumentDescriptor();
        descriptor.setName(name);
        descriptor.setResource(URI.create(resourceUri + id + "?version=1"));
        return descriptor;
    }

    private void llm(String id, String json) throws Exception {
        var current = version(id, 3);
        when(llmStore.getCurrentResourceId(id)).thenReturn(current);
        when(llmStore.read(id, 3)).thenReturn(MAPPER.readValue(json, LlmConfiguration.class));
    }

    @Test
    @DisplayName("names a task and an untyped cascade step whose restricted model a variable points; a literal one is not named")
    void namesAffected() throws Exception {
        llm(STEERED, """
                {"tasks":[{"id":"t","actions":["a"],"type":"bedrock","parameters":{"modelId":"${vars:m}","temperature":"${vars:heat}"},
                 "modelCascade":{"enabled":true,"steps":[{"parameters":{"region":"${vars:r}"}}]}}]}""");
        llm(LITERAL, """
                {"tasks":[{"id":"t","actions":["a"],"type":"bedrock","parameters":{"modelId":"claude"}},
                          {"id":"u","actions":["a"],"type":"openai","parameters":{"modelName":"${vars:m}"}}]}""");
        when(llmStore.getCurrentResourceId(BROKEN)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestLlmStore.resourceURI)), anyString(), eq(0), anyInt(),
                eq(false))).thenReturn(List.of(descriptor(IRestLlmStore.resourceURI, BROKEN, "Broken"),
                        descriptor(IRestLlmStore.resourceURI, STEERED, "Claude"), descriptor(IRestLlmStore.resourceURI, LITERAL, "Fine")));

        assertEquals(List.of("LLM configuration Claude (" + STEERED + " v3): bedrock modelId=${vars:m}, bedrock region=${vars:r}"),
                check.check());

        when(workspaces.isEnforcing()).thenReturn(true);
        assertEquals(List.of(), check.check(), "only an administrator writes the default tenant then");
    }

    @Test
    @DisplayName("a knowledge base's companionText model is scanned; its embedding provider, which is not refused, is not named")
    void knowledgeBase() throws Exception {
        var rag = MAPPER.readValue("""
                {"embeddingProvider":"bedrock","embeddingParameters":{"model":"${vars:e}"},
                 "multimodal":{"companionText":{"provider":"bedrock","parameters":{"modelId":"${vars:m}"}}}}""", RagConfiguration.class);
        var current = version(STEERED, 4);
        when(ragStore.getCurrentResourceId(STEERED)).thenReturn(current);
        when(ragStore.read(STEERED, 4)).thenReturn(rag);
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestRagStore.resourceURI)), anyString(), eq(0), anyInt(),
                eq(false))).thenReturn(List.of(descriptor(IRestRagStore.resourceURI, STEERED, "Manuals")));

        assertEquals(List.of("knowledge base Manuals (" + STEERED + " v4): bedrock modelId=${vars:m}"), check.check());
    }

    @Test
    @DisplayName("a task's document bridge model is scanned")
    void documentBridge() throws Exception {
        llm(STEERED, """
                {"tasks":[{"id":"t","actions":["a"],"type":"openai","parameters":{"modelName":"m"},
                 "documents":{"bridge":{"images":{"type":"bedrock","parameters":{"modelId":"${vars:m}"}}}}}]}""");
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestLlmStore.resourceURI)), anyString(), eq(0), anyInt(),
                eq(false))).thenReturn(List.of(descriptor(IRestLlmStore.resourceURI, STEERED, "Reader")));

        assertEquals(List.of("LLM configuration Reader (" + STEERED + " v3): bedrock modelId=${vars:m}"), check.check());
    }

    @Test
    @DisplayName("an agent's Dream settings are scanned too")
    void agentSettings() throws Exception {
        var agent = MAPPER.readValue("""
                {"userMemoryConfig":{"dream":{"enabled":true,"llmProvider":"bedrock","llmModel":"${vars:m}"}}}""", AgentConfiguration.class);
        var current = version(STEERED, 2);
        when(agentStore.getCurrentResourceId(STEERED)).thenReturn(current);
        when(agentStore.read(STEERED, 2)).thenReturn(agent);
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestAgentStore.resourceURI)), anyString(), eq(0),
                anyInt(), eq(false))).thenReturn(List.of(descriptor(IRestAgentStore.resourceURI, STEERED, "Dreamer")));

        assertEquals(List.of("agent Dreamer (" + STEERED + " v2): bedrock llmModel=${vars:m}"), check.check());
    }

    @Test
    @DisplayName("a pointing parameter templated from a variable is named too")
    void templatedVariable() throws Exception {
        llm(STEERED, """
                {"tasks":[{"id":"t","actions":["a"],"type":"bedrock","parameters":{"modelId":"{vars.m}","temperature":"{vars.heat}"}}]}""");
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestLlmStore.resourceURI)), anyString(), eq(0), anyInt(),
                eq(false))).thenReturn(List.of(descriptor(IRestLlmStore.resourceURI, STEERED, "Claude")));

        assertEquals(List.of("LLM configuration Claude (" + STEERED + " v3): bedrock modelId={vars.m}"), check.check());
    }

    @Test
    @DisplayName("an incomplete scan says so in the warning, even when nothing was found")
    void incompleteScan() throws Exception {
        when(llmStore.getCurrentResourceId(BROKEN)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(descriptorStore.readDescriptors(eq(RestUtilities.extractDescriptorType(IRestLlmStore.resourceURI)), anyString(), eq(0), anyInt(),
                eq(false))).thenReturn(List.of(descriptor(IRestLlmStore.resourceURI, BROKEN, "Broken")));

        var warnings = warnings();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("incomplete") && w.contains("1 configuration(s) could not be read")),
                warnings.toString());
    }

    private List<String> warnings() {
        var records = new ArrayList<String>();
        var logger = Logger.getLogger(RestrictedProviderPointingStartupCheck.class.getName());
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    records.add(record.getParameters() == null
                            ? record.getMessage()
                            : String.format(record.getMessage(), record.getParameters()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        var previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            check.check();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
        return records;
    }
}
