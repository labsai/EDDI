/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.workflows.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.engine.runtime.client.configuration.ResourceClientLibrary;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Every way to save a workflow asks who may bind a personal knowledge base. */
class OwnerOnlyKnowledgeBaseStepTest {

    private static final String WORKFLOW = "aabbccddee1122334455";

    private final IWorkflowStore workflows = mock(IWorkflowStore.class);
    private final KnowledgeBaseOwnerGuard owners = mock(KnowledgeBaseOwnerGuard.class);
    private RestWorkflowStore rest;

    @BeforeEach
    void setUp() {
        ResourceAccessGuard everything = mock(ResourceAccessGuard.class);
        when(everything.seesEverything()).thenReturn(true);
        rest = new RestWorkflowStore(workflows, mock(ResourceClientLibrary.class), mock(IDocumentDescriptorStore.class),
                mock(IJsonSchemaCreator.class), everything);
        rest.useOwnerGuard(owners);
        doThrow(new ForbiddenException("not yours")).when(owners).requireMayBind(any(), any());
    }

    @Test
    @DisplayName("creating")
    void create() throws Exception {
        assertThrows(ForbiddenException.class, () -> rest.createWorkflow(new WorkflowConfiguration()));
        verify(workflows, never()).create(any());
    }

    @Test
    @DisplayName("updating")
    void update() throws Exception {
        assertThrows(ForbiddenException.class, () -> rest.updateWorkflow(WORKFLOW, 1, new WorkflowConfiguration()));
        verify(workflows, never()).update(anyString(), anyInt(), any());
    }
}
