/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LessonConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LessonConsolidationConfig;
import ai.labs.eddi.configs.groups.mongo.AgentGroupStore;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saving a group whose stored version holds a plaintext credential in
 * {@code lessonConfig.consolidation.parameters}, through the REST store and the
 * real {@link AgentGroupStore}: the outcome follows from the request and the
 * redacted view of the stored version.
 */
@DisplayName("RestAgentGroupStore — saving a group that holds a stored plaintext credential")
class RestAgentGroupStoreStoredCredentialSaveTest {

    private static final String ID = "group-1";
    private static final String SENT = "sk-consolidation-literal-0123456789";
    private static final String OTHER = "sk-another-literal-9876543210";

    private IResourceStorage<AgentGroupConfiguration> storage;
    private ResourceAccessGuard accessGuard;
    private RestAgentGroupStore rest;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        storage = mock(IResourceStorage.class);
        IResourceStorageFactory factory = mock(IResourceStorageFactory.class);
        when(factory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(storage);
        IResourceStorage.IResource<AgentGroupConfiguration> written = mock(IResourceStorage.IResource.class);
        when(storage.newResource(anyString(), anyInt(), any())).thenReturn(written);
        accessGuard = mock(ResourceAccessGuard.class);
        rest = new RestAgentGroupStore(new AgentGroupStore(factory, mock(IDocumentBuilder.class)), mock(IDocumentDescriptorStore.class),
                mock(IJsonSchemaCreator.class), mock(IGroupWorkspaceStore.class), mock(IScheduleStore.class), accessGuard);
    }

    private static AgentGroupConfiguration group(Map<String, String> parameters) {
        var config = new AgentGroupConfiguration();
        config.setName("team");
        config.setMembers(List.of(new GroupMember("a", "A", 1, null)));
        config.setLessonConfig(new LessonConfig(null, null, null,
                new LessonConsolidationConfig("openai", "gpt-5-mini", parameters, null, null, null, null, null, null, null)));
        return config;
    }

    @SuppressWarnings("unchecked")
    private void givenStored(Map<String, String> parameters) throws Exception {
        IResourceStorage.IResource<AgentGroupConfiguration> current = mock(IResourceStorage.IResource.class);
        when(current.getId()).thenReturn(ID);
        when(current.getVersion()).thenReturn(1);
        when(current.getData()).thenAnswer(i -> group(parameters));
        when(storage.read(ID, 1)).thenReturn(current);
        when(storage.getCurrentVersion(ID)).thenReturn(1);
    }

    /** The status of a save, or the refusal's message. */
    private String outcomeOf(Map<String, String> sent) {
        try {
            return "HTTP " + rest.updateGroup(ID, 1, group(sent)).getStatus();
        } catch (IllegalArgumentException refused) {
            return refused.getMessage();
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"apiKey," + SENT + "," + OTHER, "accessKey," + SENT + "," + OTHER,
            "baseUrl,https://user:" + SENT + "@llm.example/v1,https://user:" + OTHER + "@llm.example/v1",
            "apiKey," + SENT + " ${connection:crm}," + OTHER + " ${connection:crm}"})
    @DisplayName("the same request has the same outcome whichever plaintext value is stored")
    void outcomeDoesNotDependOnTheStoredValue(String key, String sent, String other) throws Exception {
        givenStored(Map.of(key, sent));
        String sameStored = outcomeOf(Map.of(key, sent));
        givenStored(Map.of(key, other));
        String otherStored = outcomeOf(Map.of(key, sent));

        assertEquals(sameStored, otherStored);
    }

    @Test
    @DisplayName("an administrator saves the group as read and the stored value stays")
    void administratorSavesAsRead() throws Exception {
        givenStored(Map.of("apiKey", SENT));
        when(accessGuard.isAdmin()).thenReturn(true);

        assertEquals(200, rest.updateGroup(ID, 1, rest.readGroup(ID, 1)).getStatus());

        ArgumentCaptor<AgentGroupConfiguration> written = ArgumentCaptor.forClass(AgentGroupConfiguration.class);
        verify(storage).newResource(eq(ID), eq(2), written.capture());
        assertEquals(SENT, written.getValue().getLessonConfig().consolidation().parameters().get("apiKey"));
    }

    @Test
    @DisplayName("a group sent back with the redaction marker is refused and nothing is written")
    void redactedCopyIsRefusedAndTheStoredValueStays() throws Exception {
        givenStored(Map.of("apiKey", SENT));

        AgentGroupConfiguration redacted = rest.readGroup(ID, 1);
        var e = assertThrows(BadRequestException.class, () -> rest.updateGroup(ID, 1, redacted));

        assertTrue(e.getMessage().contains("lessonConfig.consolidation.parameters.apiKey"), e.getMessage());
        verify(storage, never()).newResource(anyString(), anyInt(), any());
    }
}
