/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;

/**
 * Persistence store for RAG knowledge-base configurations (embedding provider,
 * vector store, and default retrieval). {@code ResourceClientLibrary} and the
 * LLM task load these at execution time; the REST RAG API exposes CRUD and
 * ingestion.
 */
public interface IRagStore extends IResourceStore<RagConfiguration> {

    /**
     * The newest version stored, of a soft-deleted knowledge base too, read from
     * the primary.
     *
     * @throws IResourceStore.ResourceNotFoundException
     *             if no version is left
     */
    Integer getNewestVersionIncludingDeleted(String id) throws IResourceStore.ResourceNotFoundException;

    /** The newest version, a deleted one included; null when none is left. */
    default RagConfiguration readNewestIncludingDeleted(String id) throws ResourceStoreException {
        throw new UnsupportedOperationException("readNewestIncludingDeleted");
    }

    /**
     * Marks the current version as being erased for {@code userId}: from then on
     * nobody owns it, so a run in flight writes nothing more that stays, while a
     * repeated erasure of that person still finds it. Everything else in it is kept
     * for that repeat. A deleted knowledge base is left as it is.
     */
    default void holdForErasure(String id, String userId) throws ResourceStoreException {
        throw new UnsupportedOperationException("holdForErasure");
    }

    /**
     * Replaces every stored version by an empty knowledge base that nobody may
     * read, keeping the id and the version numbers so that workflows naming one
     * still deploy. A deleted knowledge base loses its history instead.
     */
    default void blankForErasure(String id) throws ResourceStoreException {
        throw new UnsupportedOperationException("blankForErasure");
    }
}
