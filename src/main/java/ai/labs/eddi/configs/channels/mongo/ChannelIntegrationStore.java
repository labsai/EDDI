/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.mongo;

import ai.labs.eddi.configs.channels.ChannelIntegrationsChanged;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.datastore.AbstractResourceStore;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * DB-agnostic store for channel integration configurations. Extends
 * {@link AbstractResourceStore} which delegates to either MongoDB or PostgreSQL
 * via {@link IResourceStorageFactory}.
 * <p>
 * Every successful write fires {@link ChannelIntegrationsChanged}, so the
 * channel router on this node re-reads the integrations on its next lookup
 * rather than waiting for its 60-second refresh. Best effort: the router finds
 * integrations through their descriptors, which are written after the resource,
 * so a lookup between the two writes can still serve the old settings until the
 * next refresh. Fired here, not in the REST layer, so that every writer — REST,
 * MCP, import, sync, the connector migration, the email sender lists — is
 * covered.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class ChannelIntegrationStore
        extends
            AbstractResourceStore<ChannelIntegrationConfiguration>
        implements
            IChannelIntegrationStore {

    private static final Logger LOGGER = Logger.getLogger(ChannelIntegrationStore.class);

    private final Event<ChannelIntegrationsChanged> changed;

    /** Outside CDI (container tests): no event is fired. */
    public ChannelIntegrationStore(IResourceStorageFactory storageFactory,
            IDocumentBuilder documentBuilder) {
        this(storageFactory, documentBuilder, null);
    }

    @Inject
    public ChannelIntegrationStore(IResourceStorageFactory storageFactory,
            IDocumentBuilder documentBuilder, Event<ChannelIntegrationsChanged> changed) {
        super(storageFactory, "channels", documentBuilder,
                ChannelIntegrationConfiguration.class);
        this.changed = changed;
    }

    @Override
    public IResourceId create(ChannelIntegrationConfiguration content) throws ResourceStoreException {
        requireBacklogOnlyOnWatch(content);
        IResourceId id = super.create(content);
        fireChanged(id != null ? id.getId() : null);
        return id;
    }

    @Override
    @ConfigurationUpdate
    public Integer update(String id, Integer version, ChannelIntegrationConfiguration content)
            throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {
        requireBacklogOnlyOnWatch(content);
        Integer newVersion = super.update(id, version, content);
        fireChanged(id);
        return newVersion;
    }

    @Override
    @ConfigurationUpdate
    public void delete(String id, Integer version) throws ResourceStoreException, ResourceModifiedException, ResourceNotFoundException {
        super.delete(id, version);
        fireChanged(id);
    }

    @Override
    public void deleteAllPermanently(String id) {
        super.deleteAllPermanently(id);
        fireChanged(id);
    }

    /**
     * Refuses a {@code BACKLOG} target outside a watch. The REST store says the
     * same with its own message; this one also covers writers that skip it, such as
     * a ZIP import, so that no other channel ever has to treat a group id it did
     * not expect as an agent id.
     */
    static void requireBacklogOnlyOnWatch(ChannelIntegrationConfiguration content) {
        if (content == null || content.getTargets() == null || WatchSettings.CHANNEL_TYPE.equalsIgnoreCase(content.getChannelType())) {
            return;
        }
        for (ChannelTarget target : content.getTargets()) {
            if (target != null && target.getType() == ChannelTarget.TargetType.BACKLOG) {
                throw new IllegalArgumentException("Target '" + target.getName() + "': type BACKLOG is supported for watch integrations only.");
            }
        }
    }

    /**
     * Never lets a failing observer fail a write that has already committed: the
     * router still catches up at its next refresh.
     */
    private void fireChanged(String id) {
        if (changed == null) {
            return;
        }
        try {
            changed.fire(new ChannelIntegrationsChanged(id));
        } catch (RuntimeException e) {
            LOGGER.warnf("Channel integration change could not be announced; caches catch up at their next refresh: %s",
                    e.getClass().getSimpleName());
        }
    }
}
