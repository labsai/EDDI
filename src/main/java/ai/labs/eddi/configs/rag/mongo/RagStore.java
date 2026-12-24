/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.mongo;

import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseStorage;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Store for RAG (Knowledge Base) configurations. Database-agnostic: it runs on
 * MongoDB or PostgreSQL through {@link IResourceStorageFactory}; the
 * {@code mongo} package name is historical.
 */
@ApplicationScoped
public class RagStore extends AbstractResourceStore<RagConfiguration> implements IRagStore {

    private static final Logger LOGGER = Logger.getLogger(RagStore.class);

    /**
     * Chunk strategies that were documented and accepted for years but never had a
     * reader — ingestion always built a recursive splitter, so these values already
     * <em>meant</em> {@code "recursive"}.
     */
    private static final Set<String> LEGACY_CHUNK_STRATEGY_ALIASES = Set.of("paragraph", "sentence");

    private static final String DEFAULT_CHUNK_STRATEGY = "recursive";

    private static final int MAX_HOLD_ATTEMPTS = 5;

    @Inject
    public RagStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder) {
        super(storageFactory, "rags", documentBuilder, RagConfiguration.class);
    }

    /**
     * Finding I3: {@code chunkStrategy} has no reader — ingestion always builds a
     * {@code DocumentSplitters.recursive} splitter — so any other value was
     * accepted and then silently ignored. The two <em>advertised</em> aliases are
     * normalised here to the behaviour they always had, which is a data fix that is
     * safe on every write path, including the ones that merely replay a document
     * that already exists.
     * <p>
     * <strong>Deliberately does not reject.</strong> This hook runs on every
     * {@code create} and {@code update}, and three of those callers are replaying a
     * stored document rather than accepting author input:
     * <ul>
     * <li>{@code RestRagStore.duplicateRag} — documented and tested to tolerate an
     * unsupported stored strategy, because a store that serves a document through
     * {@code readRag} must not refuse to copy it;</li>
     * <li>{@code RestImportService.createNewRags} — writes through
     * {@code createResourceDirect}, i.e. straight to this store, and only catches
     * {@code ResourceStoreException}, so an {@code IllegalArgumentException} here
     * escapes and rolls back the <em>entire</em> agent import;</li>
     * <li>{@code UpgradeExecutor} — likewise a replay of existing documents.</li>
     * </ul>
     * Rejecting here silently defeated all three: the REST layer's duplicate
     * leniency was contradicted one layer down, and its test only passed because it
     * mocks {@code IRagStore} and so never reached this method.
     * <p>
     * The author-facing rejection lives at the write boundary instead —
     * {@code RestRagStore.prepareForWrite}, which is the only layer that can tell
     * "an author typed this" from "this document already exists" — and it answers
     * with an actionable 400. Nothing is lost by being lenient here: the value is
     * inert (documents are chunked recursively regardless) and retrieval degrades
     * gracefully via {@link RagConfiguration#findUnsupportedSettings()}. An
     * unsupported value is also left verbatim rather than rewritten, so a duplicate
     * is a faithful copy of its original.
     */
    @Override
    protected void validate(RagConfiguration content) {
        if (content == null) {
            return;
        }
        normalizeLegacyChunkStrategy(content);
    }

    /**
     * Audience and owner are fixed at creation, here as well as in the REST layer:
     * imports and upgrades reach this store directly, and a knowledge base that
     * lost either would answer people its content is not for.
     * <p>
     * The write lands only while the row checked here is unchanged. An erasure on
     * another node rewrites it without a new version ({@link #holdForErasure}), so
     * a version check alone would let a stale update put the erased owner back.
     */
    @Override
    public Integer update(String id, Integer version, RagConfiguration content)
            throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {
        var current = content == null ? null : resourceStorage.read(id, version);
        if (current == null) {
            // Nothing to write over: the update itself says what is wrong.
            return super.update(id, version, content);
        }
        validate(content);
        try {
            RagConfiguration stored = current.getData();
            if (!KnowledgeBaseAudience.of(stored).equals(KnowledgeBaseAudience.of(content))
                    || !Objects.equals(stored.getOwner(), content.getOwner())) {
                throw new IllegalArgumentException("The audience and owner of a knowledge base cannot be changed");
            }
            int next = version + 1;
            if (!resourceStorage.storeHistoryAndUpdateIfUnchanged(resourceStorage.newResource(id, next, content), current)) {
                throw new ResourceModifiedException("Knowledge base " + id + " changed while it was saved; read it again");
            }
            return next;
        } catch (IOException e) {
            throw new ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public RagConfiguration readNewestIncludingDeleted(String id) throws ResourceStoreException {
        try {
            return readIncludingDeleted(id, resourceStore.getNewestVersionIncludingDeleted(id));
        } catch (ResourceNotFoundException e) {
            return null;
        }
    }

    @Override
    public void blankForErasure(String id) throws ResourceStoreException {
        int newest;
        try {
            newest = resourceStore.getNewestVersionIncludingDeleted(id);
        } catch (ResourceNotFoundException e) {
            return;
        }
        if (!resourceStore.hasCurrentVersionOnPrimary(id)) {
            deleteAllPermanently(id);
            return;
        }
        RagConfiguration blank = blank();
        resourceStorage.removeHistory(id);
        try {
            for (int version = 1; version < newest; version++) {
                resourceStorage.store(resourceStorage.newHistoryResourceFor(resourceStorage.newResource(id, version, blank), false));
            }
            // The newest version is archived blank too: an update that read before the
            // hold can still archive what it read (MongoDB archives before it decides),
            // and must find this row there, or have it overwritten.
            var archive = resourceStorage.newHistoryResourceFor(resourceStorage.newResource(id, newest, blank), false);
            resourceStorage.store(archive);
            resourceStorage.replaceHistory(archive);
            // Last, and over the current record: until here it still names its owner,
            // so an erasure that failed part way finds it again.
            resourceStorage.store(resourceStorage.newResource(id, newest, blank));
        } catch (IOException e) {
            throw new ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void holdForErasure(String id, String userId) throws ResourceStoreException {
        for (int attempt = 0; attempt < MAX_HOLD_ATTEMPTS; attempt++) {
            int newest;
            try {
                newest = resourceStore.getNewestVersionIncludingDeleted(id);
            } catch (ResourceNotFoundException e) {
                return;
            }
            if (!resourceStore.hasCurrentVersionOnPrimary(id)) {
                return;
            }
            var current = resourceStorage.read(id, newest);
            if (current == null) {
                continue;
            }
            try {
                RagConfiguration held = current.getData();
                held.setOwner(KnowledgeBaseAudience.beingErased(userId));
                // Conditional, so that a save landing in between is not rolled back.
                if (resourceStorage.replaceIfUnchanged(resourceStorage.newResource(id, newest, held), current)) {
                    return;
                }
            } catch (IOException e) {
                throw new ResourceStoreException(e.getLocalizedMessage(), e);
            }
        }
        throw new ResourceStoreException("Knowledge base " + id + " kept changing while it was held for an erasure");
    }

    private static RagConfiguration blank() {
        RagConfiguration blank = new RagConfiguration();
        blank.setName("Erased personal knowledge base");
        blank.setAudience(KnowledgeBaseAudience.OWNER);
        blank.setStoreNamespace(KnowledgeBaseStorage.NAMESPACE_ID);
        return blank;
    }

    private void normalizeLegacyChunkStrategy(RagConfiguration content) {
        String strategy = content.getChunkStrategy();
        if (strategy == null || !LEGACY_CHUNK_STRATEGY_ALIASES.contains(strategy.trim().toLowerCase(Locale.ROOT))) {
            return;
        }
        LOGGER.warnf("Knowledge base '%s' declares chunkStrategy '%s', which the ingestion pipeline never implemented — "
                + "storing it as '%s', the behaviour it always had.", LogSanitizer.sanitize(content.getName()),
                LogSanitizer.sanitize(strategy), DEFAULT_CHUNK_STRATEGY);
        content.setChunkStrategy(DEFAULT_CHUNK_STRATEGY);
    }
}
