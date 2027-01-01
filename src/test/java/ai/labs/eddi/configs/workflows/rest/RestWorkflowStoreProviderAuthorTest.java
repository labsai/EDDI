/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.workflows.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.runtime.client.configuration.ResourceClientLibrary;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A parser step can carry its {@code semanticFallback} inline, so the workflow
 * store asks who may author a restricted embedding provider too.
 */
class RestWorkflowStoreProviderAuthorTest {

    private static final String ID = "aabbccddee1122334455aabb";
    private static final String DICTIONARY = "eddi://ai.labs.dictionary/dictionarystore/dictionaries/333333333333333333333333?version=";

    private final ObjectMapper mapper = new ObjectMapper();
    private IWorkflowStore workflowStore;
    private SecurityIdentity caller;
    private RestWorkflowStore rest;

    @BeforeEach
    void setUp() throws Exception {
        workflowStore = mock(IWorkflowStore.class);
        var id = mock(IResourceStore.IResourceId.class);
        when(id.getId()).thenReturn(ID);
        when(id.getVersion()).thenReturn(1);
        when(workflowStore.getCurrentResourceId(ID)).thenReturn(id);
        when(workflowStore.create(any())).thenReturn(id);
        when(workflowStore.update(anyString(), any(), any())).thenReturn(2);
        rest = new RestWorkflowStore(workflowStore, mock(ResourceClientLibrary.class), mock(IDocumentDescriptorStore.class),
                mock(IJsonSchemaCreator.class), mock(ResourceAccessGuard.class));
        caller = mock(SecurityIdentity.class);
        when(caller.hasRole("eddi-editor")).thenReturn(true);
        var serialization = mock(IJsonSerialization.class);
        when(serialization.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        rest.llmProviderAuthorPolicy = new LlmProviderAuthorPolicy(caller, serialization, true, List.of("bedrock"), List.of("bedrock", "vertex"),
                false, Optional.empty());
    }

    private static String parserStep(String provider, String region, int dictionaryVersion) {
        return "{\"type\":\"eddi://ai.labs.parser\",\"extensions\":{\"dictionaries\":[{\"type\":\"eddi://ai.labs.parser.dictionaries.regular\","
                + "\"config\":{\"uri\":\"" + DICTIONARY + dictionaryVersion + "\"}}]},\"config\":{\"semanticFallback\":{\"embeddingProvider\":\""
                + provider + "\",\"embeddingParameters\":{\"region\":\"" + region + "\"}}}}";
    }

    private static String rulesStep() {
        return "{\"type\":\"eddi://ai.labs.rules\",\"config\":{\"uri\":\"eddi://ai.labs.rules/rulestore/rulesets/444444444444444444444444?version=1\"}}";
    }

    private WorkflowConfiguration workflow(String... steps) throws Exception {
        return mapper.readValue("{\"workflowSteps\":[" + String.join(",", steps) + "]}", WorkflowConfiguration.class);
    }

    @Test
    @DisplayName("an editor may not create or duplicate a workflow whose parser step runs on Bedrock; an administrator may")
    void createAndDuplicate() throws Exception {
        var bedrock = workflow(rulesStep(), parserStep("bedrock", "us-east-1", 1));
        when(workflowStore.read(ID, 1)).thenReturn(bedrock);

        assertThrows(ForbiddenException.class, () -> rest.createWorkflow(bedrock));
        assertThrows(ForbiddenException.class, () -> rest.duplicateWorkflow(ID, 1, false));
        assertThrows(ForbiddenException.class, () -> rest.duplicateWorkflow(ID, 1, true));
        verify(workflowStore, never()).create(any());
        assertEquals(201, rest.createWorkflow(workflow(parserStep("openai", "x", 1))).getStatus());

        when(caller.hasRole("eddi-admin")).thenReturn(true);
        assertEquals(201, rest.createWorkflow(bedrock).getStatus());
    }

    @Test
    @DisplayName("an editor may edit around an administrator's setting: other steps, and the parser step's dictionary")
    void carryOver() throws Exception {
        when(workflowStore.read(ID, 1)).thenAnswer(i -> workflow(parserStep("bedrock", "us-east-1", 1)));

        assertEquals(200, rest.updateWorkflow(ID, 1, workflow(rulesStep(), parserStep("bedrock", "us-east-1", 1))).getStatus());
        assertEquals(200, rest.updateResourceInWorkflow(ID, 1, URI.create(DICTIONARY + 2)).getStatus(),
                "a cascade re-pointing the parser step's dictionary changes nothing about its provider");
    }

    @Test
    @DisplayName("an editor may not re-point it, nor put it on a second parser step, nor add it to a workflow without it")
    void changesRefused() throws Exception {
        when(workflowStore.read(ID, 1)).thenReturn(workflow(parserStep("bedrock", "us-east-1", 1)));
        var otherRegion = workflow(parserStep("bedrock", "eu-west-1", 1));
        var twice = workflow(parserStep("bedrock", "us-east-1", 1), parserStep("bedrock", "us-east-1", 1));
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(ID, 1, otherRegion));
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(ID, 1, twice));

        when(workflowStore.read(ID, 1)).thenReturn(workflow(rulesStep()));
        var added = workflow(rulesStep(), parserStep("bedrock", "us-east-1", 1));
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(ID, 1, added));
        verify(workflowStore, never()).update(anyString(), any(), any());
    }

    @Test
    @DisplayName("a plain parser step added or removed before the administrator's changes nothing about it")
    void otherParserStepsMayComeAndGo() throws Exception {
        String bedrock = parserStep("bedrock", "us-east-1", 1);
        String plain = parserStep("openai", "x", 1);
        when(workflowStore.read(ID, 1)).thenAnswer(i -> workflow(bedrock));
        assertEquals(200, rest.updateWorkflow(ID, 1, workflow(plain, bedrock)).getStatus());

        when(workflowStore.read(ID, 1)).thenAnswer(i -> workflow(plain, bedrock));
        assertEquals(200, rest.updateWorkflow(ID, 1, workflow(bedrock)).getStatus());
        assertEquals(200, rest.updateWorkflow(ID, 1, workflow(bedrock, plain)).getStatus());
        // The plain step turned into a second Bedrock one is new.
        var second = workflow(bedrock, bedrock);
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(ID, 1, second));

        when(workflowStore.read(ID, 1)).thenAnswer(i -> workflow(bedrock, bedrock));
        assertEquals(200, rest.updateWorkflow(ID, 1, workflow(bedrock, bedrock)).getStatus());
        var third = workflow(bedrock, bedrock, bedrock);
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(ID, 1, third));
    }
}
