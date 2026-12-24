/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.IngestionSourceRef;
import ai.labs.eddi.connections.PersonalSourceLookup;
import ai.labs.eddi.datastore.IResourceStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Reads the current version of the knowledge base for every credential, so a
 * source removed, or an owner erased, during a run stops the run's next
 * request.
 */
@ApplicationScoped
public class StoredPersonalSources implements PersonalSourceLookup {

    private final IRagStore ragStore;

    @Inject
    public StoredPersonalSources(IRagStore ragStore) {
        this.ragStore = ragStore;
    }

    @Override
    public PersonalSource require(IngestionSourceRef ref) {
        RagConfiguration knowledgeBase;
        try {
            IResourceStore.IResourceId current = ragStore.getCurrentResourceId(ref.knowledgeBaseId());
            knowledgeBase = ragStore.read(ref.knowledgeBaseId(), current.getVersion());
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw refused("its knowledge base no longer exists");
        } catch (IResourceStore.ResourceStoreException e) {
            throw refused("its knowledge base could not be read");
        }
        String reason = KnowledgeBaseAudience.ineligibility(knowledgeBase);
        if (reason != null) {
            throw refused(reason);
        }
        if (!KnowledgeBaseAudience.isOwnerOnly(knowledgeBase) || knowledgeBase.getOwner() == null || knowledgeBase.getOwner().isBlank()) {
            throw refused("its knowledge base has no owner");
        }
        IngestionSource source = knowledgeBase.findSource(ref.sourceId());
        if (!KnowledgeBaseAudience.readsPersonalAccount(source)) {
            throw refused("the source was removed or no longer reads its owner's OneDrive");
        }
        return new PersonalSource(knowledgeBase.getOwner(), source.getMicrosoft365Files().getConnection());
    }

    private static ConnectionException refused(String why) {
        return new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                "This ingestion source may not read a personal account: " + why + ".");
    }
}
