/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard.UseCheck;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An LLM task may only name a summary model or document index its author could
 * read, and not reach a restricted provider through one.
 */
class ConfigurationReferenceAccessTest {

    private static final String PRIVATE = "222222222222222222222222";
    private static final String SHARED = "111111111111111111111111";
    private static final String MISSING = "999999999999999999999999";

    private final ObjectMapper mapper = new ObjectMapper();
    private ResourceAccessGuard guard;
    private ILlmStore llmStore;
    private IRagStore ragStore;
    private SecurityIdentity caller;
    private ConfigurationReferenceAccess access;

    /** What a task names, and how it is written. */
    enum Field {
        SUMMARY("{\"large\":{\"summary\":{\"llm\":\"%s\"}}}", "documents.large.summary.llm"), INDEX("{\"index\":{\"rag\":\"%s\"}}",
                "documents.index.rag");

        private final String json;
        private final String path;

        Field(String json, String path) {
            this.json = json;
            this.path = path;
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess(SHARED, AccessLevel.VIEW)).thenReturn(true);
        // The legacy fallback admits VIEW on an id nothing is known about.
        when(guard.hasAccess(MISSING, AccessLevel.VIEW)).thenReturn(true);
        llmStore = mock(ILlmStore.class);
        ragStore = mock(IRagStore.class);
        for (String id : List.of(PRIVATE, SHARED)) {
            exists(id, "openai");
        }
        when(llmStore.getCurrentResourceId(MISSING)).thenThrow(new IResourceStore.ResourceNotFoundException("no"));
        when(ragStore.getCurrentResourceId(MISSING)).thenThrow(new IResourceStore.ResourceNotFoundException("no"));
        caller = mock(SecurityIdentity.class);
        when(caller.hasRole("eddi-editor")).thenReturn(true);
        var serialization = mock(IJsonSerialization.class);
        when(serialization.serialize(any())).thenAnswer(i -> mapper.writeValueAsString(i.getArgument(0)));
        var policy = new LlmProviderAuthorPolicy(caller, serialization, true, List.of("bedrock"), List.of("bedrock"), false, Optional.empty());
        access = new ConfigurationReferenceAccess(guard, policy, () -> llmStore, () -> ragStore);
    }

    private void exists(String id, String provider) throws Exception {
        var resource = mock(IResourceStore.IResourceId.class);
        when(resource.getId()).thenReturn(id);
        when(resource.getVersion()).thenReturn(1);
        when(llmStore.getCurrentResourceId(id)).thenReturn(resource);
        when(ragStore.getCurrentResourceId(id)).thenReturn(resource);
        var task = new LlmConfiguration.Task();
        task.setType(provider);
        task.setParameters(Map.of("modelId", "m"));
        when(llmStore.read(id, 1)).thenReturn(new LlmConfiguration(List.of(task)));
        var rag = new RagConfiguration();
        rag.setEmbeddingProvider(provider);
        when(ragStore.read(id, 1)).thenReturn(rag);
    }

    private LlmConfiguration naming(Field field, String id) throws Exception {
        return mapper.readValue("{\"tasks\":[" + task("t1", field, id) + "]}", LlmConfiguration.class);
    }

    private static String task(String taskId, Field field, String id) {
        return "{\"id\":\"" + taskId + "\",\"actions\":[\"help\"],\"type\":\"openai\",\"documents\":" + field.json.formatted(id) + "}";
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("a configuration the caller may not view is refused, in the words a missing one is; a shared one is fine")
    void viewIsRequired(Field field) throws Exception {
        var foreign = naming(field, PRIVATE);
        var missing = naming(field, MISSING);

        var refused = assertThrows(ForbiddenException.class, () -> access.requireMayReference(foreign, null, false));
        var unknown = assertThrows(ForbiddenException.class, () -> access.requireMayReference(missing, null, false));

        assertTrue(refused.getMessage().contains(field.path), refused.getMessage());
        assertEquals(unknown.getMessage(), refused.getMessage(), "the answer must not tell whether the id exists");
        assertEquals(unknown.getResponse().getEntity(), refused.getResponse().getEntity());
        assertDoesNotThrow(() -> access.requireMayReference(naming(field, SHARED), null, false));
        // A copy or an import is a new document too.
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(foreign, null, true));
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("a reference the stored version had stays, in any version, but another one does not come with it")
    void storedReferenceCarriesOver(Field field) throws Exception {
        var stored = naming(field, PRIVATE);

        assertDoesNotThrow(() -> access.requireMayReference(naming(field, PRIVATE), stored, false));
        var other = naming(field, PRIVATE);
        var shared = naming(field, SHARED);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(other, shared, false));
    }

    @ParameterizedTest
    @EnumSource(Field.class)
    @DisplayName("an editor may not reach a restricted provider by naming a configuration that runs on one, even one they may view")
    void restrictedProviderBehindAReference(Field field) throws Exception {
        exists(SHARED, "bedrock");
        var naming = naming(field, SHARED);

        var refused = assertThrows(ForbiddenException.class, () -> access.requireMayReference(naming, null, false));
        assertTrue(refused.getMessage().contains("restricted provider"), refused.getMessage());

        // An administrator's choice carries over on its task, and only there.
        assertDoesNotThrow(() -> access.requireMayReference(naming, naming, false));
        var second = mapper.readValue("{\"tasks\":[" + task("t1", field, SHARED) + "," + task("t2", field, SHARED) + "]}", LlmConfiguration.class);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(second, naming, false));
        var sameIdTwice = mapper.readValue("{\"tasks\":[" + task("t1", field, SHARED) + "," + task("t1", field, SHARED) + "]}",
                LlmConfiguration.class);
        assertThrows(ForbiddenException.class, () -> access.requireMayReference(sameIdTwice, naming, false));

        when(caller.hasRole("eddi-admin")).thenReturn(true);
        assertDoesNotThrow(() -> access.requireMayReference(naming, null, false));
    }

    @Test
    @DisplayName("a caller who sees everything may name anything that exists; a missing summary model is a 400, on an import a warning")
    void seesEverything() throws Exception {
        when(guard.seesEverything()).thenReturn(true);
        var missing = naming(Field.SUMMARY, MISSING);

        assertDoesNotThrow(() -> access.requireMayReference(naming(Field.SUMMARY, PRIVATE), null, false));
        assertThrows(IllegalArgumentException.class, () -> access.requireMayReference(missing, null, false));
        assertDoesNotThrow(() -> access.requireMayReference(missing, null, true));
    }

    @Test
    @DisplayName("at run time the agent's owner is asked, and an answer that could not be had is a no")
    void runTime() {
        when(guard.checkOwnerLevel("agent-1", SHARED, AccessLevel.VIEW)).thenReturn(UseCheck.ALLOWED);
        when(guard.checkOwnerLevel("agent-1", PRIVATE, AccessLevel.VIEW)).thenReturn(UseCheck.DENIED);
        when(guard.checkOwnerLevel("agent-1", MISSING, AccessLevel.VIEW)).thenReturn(UseCheck.UNKNOWN);

        assertTrue(access.agentMayUse("agent-1", SHARED));
        assertFalse(access.agentMayUse("agent-1", PRIVATE));
        assertFalse(access.agentMayUse("agent-1", MISSING));
    }
}
