/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.mongo;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.HistorizedResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * Versioned store for connection configurations, over whichever backend
 * {@link IResourceStorageFactory} is configured — the package name says
 * {@code mongo} to match its siblings, but nothing here is Mongo-specific.
 * <p>
 * Named lookup goes through the descriptor index rather than a backend-specific
 * query, for the same reason {@code PromptSnippetService} does: a query written
 * against one storage engine is the one thing that would make this store not
 * DB-agnostic, and the set is small and cached a layer up.
 */
@ApplicationScoped
public class ConnectionStore extends AbstractResourceStore<ConnectionConfiguration> implements IConnectionStore {

    private static final Logger LOGGER = Logger.getLogger(ConnectionStore.class);

    /** Descriptor type for connection resources. */
    public static final String RESOURCE_TYPE = "ai.labs.connection";

    private final IDocumentDescriptorStore descriptorStore;

    /**
     * The same collections read from the primary, named explicitly rather than left
     * to the client default: a lagging secondary could miss the latest save, and
     * the connection lookup decides where a credential may be sent, so it must see
     * the latest save. {@code null} only for a store built without storage (a test
     * seam).
     */
    private final HistorizedResourceStore<ConnectionConfiguration> primaryResourceStore;

    @Inject
    public ConnectionStore(IResourceStorageFactory storageFactory, IDocumentBuilder documentBuilder, IDocumentDescriptorStore descriptorStore) {
        super(storageFactory, "connections", documentBuilder, ConnectionConfiguration.class);
        this.descriptorStore = descriptorStore;
        this.primaryResourceStore = resourceStorage == null ? null : new HistorizedResourceStore<>(resourceStorage.primaryReads());
    }

    /**
     * Rejects an unsafe connection at save time.
     * <p>
     * Deliberately on the write path only: a document already stored must keep
     * loading even if the rules tightened after it was written, or a validator
     * change would take down running agents rather than failing an author's save.
     */
    @Override
    protected void validate(ConnectionConfiguration content) {
        if (content != null) {
            content.validate();
        }
    }

    @Override
    public ConnectionConfiguration readByName(String tenantId, String name) throws ResourceStoreException {
        Match match = findByName(tenantId, name);
        return match == null ? null : match.connection();
    }

    @Override
    public String idOfName(String tenantId, String name) throws ResourceStoreException {
        Match match = findByName(tenantId, name);
        return match == null ? null : match.id();
    }

    /**
     * One connection, the resource id it lives under, and when its descriptor was
     * created.
     */
    private record Match(String id, ConnectionConfiguration connection, Date createdOn) {
    }

    /** The first match in index order — what a single-holder lookup wants. */
    private Match findByName(String tenantId, String name) throws ResourceStoreException {
        List<Match> matches = findAllByName(tenantId, name);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private List<Match> findAllByName(String tenantId, String name) throws ResourceStoreException {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String effectiveTenant = ConnectionConfiguration.effectiveTenant(tenantId);
        var matches = new ArrayList<Match>();
        try {
            // null rather than "": a blank filter is still a filter, and the descriptor
            // store turns it into five OR'd regex clauses over fields a connection
            // lookup does not consult.
            List<DocumentDescriptor> descriptors = descriptorStore.readDescriptors(RESOURCE_TYPE, null, 0, IDescriptorStore.NO_LIMIT, false);
            if (descriptors == null) {
                return matches;
            }
            for (DocumentDescriptor descriptor : descriptors) {
                URI resourceUri = descriptor.getResource();
                if (resourceUri == null) {
                    continue;
                }
                String id = idOf(resourceUri);
                ConnectionConfiguration candidate = readIfPresent(id, resourceUri);
                if (candidate == null) {
                    continue;
                }
                if (name.equals(candidate.getName()) && effectiveTenant.equals(ConnectionConfiguration.effectiveTenant(candidate))) {
                    matches.add(new Match(id, candidate, descriptor.getCreatedOn()));
                }
            }
            return matches;
        } catch (ResourceNotFoundException e) {
            return matches;
        }
    }

    /**
     * Reads one descriptor's resource, tolerating a dangling reference but never a
     * store failure.
     * <p>
     * The two cases look alike here and could not be more different downstream. A
     * descriptor whose resource has been deleted must not abort the scan — one
     * stale index entry would break credential resolution for every connection in
     * the deployment. A store that could not answer is the opposite: swallowing it
     * turns "the database blinked" into "no connection by that name", and
     * {@code ConnectionRegistry} caches an absent connection for the whole TTL, so
     * one transient read error fails every turn that uses a live connection for a
     * minute after the database recovered. That one propagates, and the registry
     * deliberately does not cache what it never got an answer for.
     * <p>
     * The live version, not the one the descriptor names: the descriptor is
     * advanced by a response filter after the update has returned, and the update
     * invalidates the registry before that. A lookup in between read the previous
     * version through the stale descriptor and cached it, so a host just removed
     * from {@code allowedHosts} kept receiving the credential for the cache's TTL.
     */
    private ConnectionConfiguration readIfPresent(String id, URI resourceUri) throws ResourceStoreException {
        try {
            return freshRead(id, freshCurrentResourceId(id).getVersion());
        } catch (ResourceNotFoundException e) {
            LOGGER.debugv("Connection descriptor references a missing resource: {0}", resourceUri);
            return null;
        }
    }

    /**
     * Current version of {@code id}, resolved on the primary. A seam, so the lookup
     * can be told apart from the nearest-read {@link #getCurrentResourceId}.
     */
    protected IResourceId freshCurrentResourceId(String id) throws ResourceNotFoundException {
        return primaryResourceStore.getCurrentResourceId(id);
    }

    /** One version of {@code id}, read on the primary. */
    protected ConnectionConfiguration freshRead(String id, Integer version) throws ResourceNotFoundException, ResourceStoreException {
        return primaryResourceStore.read(id, version);
    }

    private static String idOf(URI resourceUri) {
        String path = resourceUri.getPath();
        if (path == null) {
            return "";
        }
        int lastSlash = path.lastIndexOf('/');
        return lastSlash >= 0 ? path.substring(lastSlash + 1) : path;
    }

}
