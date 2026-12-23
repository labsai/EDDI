/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore.IResourceId;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Document-index chunk deletes in multi-org mode: each stays in its org. */
@DisplayName("Document index deletes stay in the org of the event")
class DocumentIndexOrgTest {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId GLOBEX = OrgId.of("globex");
    private static final String ACME_INDEX = "65f0aa11bb22cc33dd44ee77";
    private static final String GLOBEX_INDEX = "65f0aa11bb22cc33dd44ee88";
    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";

    @BeforeEach
    void multi() {
        OrgContext.configure(OrgMode.MULTI, null);
    }

    @AfterEach
    void single() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
    }

    @Test
    @DisplayName("a retry on another thread runs under the org of the event")
    void retryKeepsTheOrg() throws Exception {
        var directory = mock(DocumentIndexDirectory.class);
        var ingestion = mock(RagIngestionService.class);
        var config = new RagConfiguration();
        when(directory.cached()).thenReturn(List.of(new Index(ACME_INDEX, config)));
        var retried = new CompletableFuture<Optional<OrgId>>();
        when(ingestion.deleteByDocumentId(ACME_INDEX, config, ROOT)).thenReturn(DeleteOutcome.BUSY).thenAnswer(call -> {
            retried.complete(OrgContext.current());
            return DeleteOutcome.DELETED;
        });
        var listener = new DocumentIndexLifecycleListener(directory, ingestion, mock(IDocumentJobStore.class), mock(DocumentIndexing.class),
                task -> Thread.ofVirtual().start(task), Duration.ZERO);

        OrgContext.runAs(ACME, () -> listener.onRootDeleted(new AttachmentRootDeleted(ROOT, OwnerScope.CONVERSATION, "conv", "user-1")));

        assertEquals(Optional.of(ACME), retried.get(30, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("the cached listing is held per org, and refused without one")
    void cachedListingIsPerOrg() throws Exception {
        var descriptors = mock(IDocumentDescriptorStore.class);
        var ragStore = mock(IRagStore.class);
        when(descriptors.readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean()))
                .thenAnswer(call -> List.of(descriptor(OrgContext.require().equals(ACME) ? ACME_INDEX : GLOBEX_INDEX)));
        var current = mock(IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(ragStore.getCurrentResourceId(anyString())).thenReturn(current);
        var config = new RagConfiguration();
        config.setDocumentIndex(true);
        when(ragStore.read(anyString(), anyInt())).thenReturn(config);
        var directory = new DocumentIndexDirectory(ragStore, descriptors);

        for (int i = 0; i < 2; i++) {
            assertEquals(List.of(ACME_INDEX), OrgContext.callAs(ACME, () -> ids(directory)));
            assertEquals(List.of(GLOBEX_INDEX), OrgContext.callAs(GLOBEX, () -> ids(directory)));
        }
        verify(descriptors, times(2)).readDescriptors(anyString(), any(), anyInt(), anyInt(), anyBoolean());
        assertThrows(OrgContextMissingException.class, directory::cached);
    }

    private static List<String> ids(DocumentIndexDirectory directory) {
        return directory.cached().stream().map(Index::id).toList();
    }

    private static DocumentDescriptor descriptor(String id) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.rag/ragstore/rags/" + id + "?version=1"));
        return descriptor;
    }
}
