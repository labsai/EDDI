/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.backup.IZipArchive;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.dictionary.IDictionaryStore;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.output.IOutputStore;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.propertysetter.IPropertySetterStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.snippets.IPromptSnippetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** What an archive says about one person's knowledge base. */
@SharedWorkingDirTmp
class PersonalKnowledgeBaseExportTest {

    private static RagConfiguration exportedBy(boolean owner) throws Exception {
        var service = new RestExportService(mock(IDocumentDescriptorStore.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                mock(IParserStore.class), mock(IDictionaryStore.class), mock(IRuleSetStore.class), mock(IApiCallsStore.class), mock(ILlmStore.class),
                mock(IPropertySetterStore.class), mock(IOutputStore.class), mock(IMcpCallsStore.class), mock(IRagStore.class),
                mock(IPromptSnippetStore.class), mock(IJsonSerialization.class), mock(IZipArchive.class), mock(SecretScrubber.class),
                mock(IScheduleStore.class), mock(ResourceAccessGuard.class), mock(BackupMetrics.class), mock(IConnectionStore.class));
        KnowledgeBaseOwnerGuard guard = spy(new KnowledgeBaseOwnerGuard());
        doReturn(owner).when(guard).isOwner(any());
        service.useOwnerGuard(guard);
        RagConfiguration config = PersonalKnowledgeBases.withImages(PersonalKnowledgeBases.ownedBy("alice"));
        var convert = RestExportService.class.getDeclaredMethod("convertConfigsToString", Map.class, Set.class);
        convert.setAccessible(true);
        convert.invoke(service, Map.of(mock(IResourceId.class), config), null);
        return config;
    }

    @Test
    void neverWhoseItIs_andItsSourcesOnlyForItsOwner() throws Exception {
        RagConfiguration own = exportedBy(true);
        assertNull(own.getOwner());
        assertEquals(2, own.getSources().size());
        assertNull(PersonalKnowledgeBases.mediaOf(own).getAcknowledgedBy());
        assertNull(PersonalKnowledgeBases.mediaOf(own).getAcknowledgedAt());

        RagConfiguration others = exportedBy(false);
        assertNull(others.getOwner());
        assertTrue(others.getSources() == null || others.getSources().isEmpty());
    }
}
