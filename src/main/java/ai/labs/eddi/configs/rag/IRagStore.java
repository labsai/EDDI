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

    /** The newest version, a deleted one included; null when none is left. */
    default RagConfiguration readNewestIncludingDeleted(String id) throws ResourceStoreException {
        throw new UnsupportedOperationException("readNewestIncludingDeleted");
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
