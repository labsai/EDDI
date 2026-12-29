/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.WatchSettings;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.utils.RestUtilities;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The deployment's watch integrations, read straight from the channel store. A
 * store failure throws: a partial list would let the deployment limit and the
 * schedule repair silently miss one.
 */
@ApplicationScoped
public class WatchIntegrationDirectory {

    private static final Logger LOGGER = Logger.getLogger(WatchIntegrationDirectory.class);

    /** One watch integration, at its current version. */
    public record WatchIntegration(String id, ChannelIntegrationConfiguration configuration) {
        /** The agents this watch delivers to. */
        public List<String> agentTargets() {
            var targets = configuration.getTargets();
            return targets == null
                    ? List.of()
                    : targets.stream().filter(t -> t != null && t.getType() == ChannelTarget.TargetType.AGENT && t.getTargetId() != null)
                            .map(ChannelTarget::getTargetId).toList();
        }

        public WatchSettings settings() {
            return configuration.getWatch();
        }
    }

    private final IChannelIntegrationStore channelStore;
    private final IDocumentDescriptorStore descriptorStore;

    @Inject
    public WatchIntegrationDirectory(IChannelIntegrationStore channelStore, IDocumentDescriptorStore descriptorStore) {
        this.channelStore = channelStore;
        this.descriptorStore = descriptorStore;
    }

    /**
     * The current version of integration {@code id}, if it exists, is a watch and
     * has settings.
     */
    public Optional<WatchIntegration> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try {
            IResourceStore.IResourceId current = channelStore.getCurrentResourceId(id);
            ChannelIntegrationConfiguration configuration = channelStore.read(id, current.getVersion());
            if (configuration == null || !WatchSettings.CHANNEL_TYPE.equalsIgnoreCase(configuration.getChannelType())
                    || configuration.getWatch() == null) {
                return Optional.empty();
            }
            return Optional.of(new WatchIntegration(id, configuration));
        } catch (IResourceStore.ResourceNotFoundException e) {
            return Optional.empty();
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException("The channel store could not be read", e);
        }
    }

    /** Every watch integration, read now. */
    public List<WatchIntegration> scan() {
        List<WatchIntegration> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            var descriptors = descriptorStore.readDescriptors("ai.labs.channel", "", 0, IDescriptorStore.NO_LIMIT, false);
            for (var descriptor : descriptors) {
                var resourceId = RestUtilities.extractResourceId(descriptor.getResource());
                if (resourceId != null && resourceId.getId() != null && seen.add(resourceId.getId())) {
                    find(resourceId.getId()).ifPresent(found::add);
                }
            }
        } catch (IResourceStore.ResourceStoreException | IResourceStore.ResourceNotFoundException e) {
            LOGGER.debugf("Listing watch integrations failed: %s", e.getMessage());
            throw new IllegalStateException("The channel integrations could not be listed", e);
        }
        return found;
    }
}
