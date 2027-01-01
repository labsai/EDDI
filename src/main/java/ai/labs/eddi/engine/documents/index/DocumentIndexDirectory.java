/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The RAG configurations that are document indexes, as they are now: every one
 * whose <b>current</b> version is flagged {@code documentIndex} (the flag
 * cannot be switched off, so a configuration that ever held document chunks is
 * listed). Read through the descriptors of all RAG configurations, as
 * {@code KnowledgeBaseStorageGuard} reads them.
 * <p>
 * Used where chunks must be removed without knowing which index holds them: a
 * deleted root, a changed owner, a GDPR erasure. Removal never depends on the
 * index still being eligible.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentIndexDirectory {

    private static final Logger LOGGER = Logger.getLogger(DocumentIndexDirectory.class);

    static final String RAG_DESCRIPTOR_TYPE = DocumentIndexEligibility.RAG_RESOURCE_HOST;
    static final int PAGE_SIZE = 500;
    static final int MAX_PAGES = 40;

    /** How long {@link #cached()} reuses a listing. */
    static final Duration CACHE_TTL = Duration.ofSeconds(30);

    /** A document index: its id and its current version. */
    public record Index(String id, RagConfiguration config) {
    }

    /** What {@link #cached()} holds for one org. */
    private record Listing(List<Index> indexes, Instant at) {
    }

    /**
     * Thrown when the listing is incomplete; erasure then reports a failed step.
     */
    public static final class IncompleteListingException extends IllegalStateException {
        public IncompleteListingException(String message) {
            super(message);
        }
    }

    private final IRagStore ragStore;
    private final IDocumentDescriptorStore descriptors;
    private final Clock clock;
    private final Map<OrgId, Listing> cached = new ConcurrentHashMap<>();

    @Inject
    public DocumentIndexDirectory(IRagStore ragStore, IDocumentDescriptorStore descriptors) {
        this(ragStore, descriptors, Clock.systemUTC());
    }

    /** Explicit clock (tests). */
    public DocumentIndexDirectory(IRagStore ragStore, IDocumentDescriptorStore descriptors, Clock clock) {
        this.ragStore = ragStore;
        this.descriptors = descriptors;
        this.clock = clock;
    }

    /**
     * Every document index, listed now. Fails closed: a configuration that cannot
     * be read, or more than the listing can page through, throws.
     *
     * @throws IncompleteListingException
     *             when the listing is incomplete
     */
    public List<Index> all() {
        List<Index> indexes = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        boolean listed = false;
        for (int page = 0; page < MAX_PAGES && !listed; page++) {
            List<DocumentDescriptor> batch;
            try {
                batch = descriptors.readDescriptors(RAG_DESCRIPTOR_TYPE, null, page, PAGE_SIZE, false);
            } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
                throw new IncompleteListingException("The list of RAG configurations could not be read");
            }
            if (batch == null || batch.size() < PAGE_SIZE) {
                listed = true;
            }
            if (batch == null) {
                break;
            }
            for (DocumentDescriptor descriptor : batch) {
                String id = idOf(descriptor);
                if (id == null) {
                    continue;
                }
                try {
                    IResourceStore.IResourceId current = ragStore.getCurrentResourceId(id);
                    if (current == null || current.getVersion() == null) {
                        throw new IllegalStateException("no current version");
                    }
                    RagConfiguration config = ragStore.read(id, current.getVersion());
                    if (DocumentIndexEligibility.isDocumentIndex(config)) {
                        indexes.add(new Index(id, config));
                    }
                } catch (IResourceStore.ResourceNotFoundException e) {
                    // Deleted since it was listed.
                } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                    LOGGER.warnf("RAG configuration %s could not be read while listing the document indexes: %s", sanitize(id),
                            sanitize(String.valueOf(e.getMessage())));
                    unreadable.add(id);
                }
            }
        }
        if (!listed) {
            throw new IncompleteListingException("More than " + MAX_PAGES * PAGE_SIZE + " RAG configurations exist");
        }
        if (!unreadable.isEmpty()) {
            throw new IncompleteListingException(unreadable.size() + " RAG configuration(s) could not be read");
        }
        return List.copyOf(indexes);
    }

    /**
     * {@link #all()}, reused for {@link #CACHE_TTL}: for the observers of every
     * deleted root, which a conversation's erasure fires once per file. Callers
     * that need the indexes named by a root's own jobs add those (an index created
     * within the TTL is then still covered). Held per org: one org never sees
     * another's indexes.
     */
    public List<Index> cached() {
        OrgId org = OrgContext.require();
        Listing held = cached.get(org);
        if (held != null && fresh(held)) {
            return held.indexes();
        }
        List<Index> indexes = all();
        cached.values().removeIf(listing -> !fresh(listing));
        cached.put(org, new Listing(indexes, clock.instant()));
        return indexes;
    }

    private boolean fresh(Listing listing) {
        return clock.instant().isBefore(listing.at().plus(CACHE_TTL));
    }

    /** The current version of one configuration, when it is a document index. */
    public Index read(String id) {
        try {
            IResourceStore.IResourceId current = ragStore.getCurrentResourceId(id);
            if (current == null || current.getVersion() == null) {
                return null;
            }
            RagConfiguration config = ragStore.read(id, current.getVersion());
            return DocumentIndexEligibility.isDocumentIndex(config) ? new Index(id, config) : null;
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("RAG configuration " + id + " could not be read", e);
        }
    }

    private static String idOf(DocumentDescriptor descriptor) {
        if (descriptor == null || descriptor.getResource() == null) {
            return null;
        }
        try {
            IResourceStore.IResourceId id = RestUtilities.extractResourceId(descriptor.getResource());
            return id != null ? id.getId() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
