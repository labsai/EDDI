/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.channels.ChannelIntegrationsChanged;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.LogCaptureSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the router serves when a refresh cannot read everything: a store that
 * fails for a moment must not make every channel unknown, and must not keep a
 * deleted integration alive either.
 */
@DisplayName("ChannelTargetRouter — a refresh that cannot read everything")
class ChannelTargetRouterFailedReadTest {

    private static final String ID_A = "5262b802dc6c4008b54a";
    private static final String ID_B = "5262b802dc6c4008b54b";
    private static final String AGENT_ID = "a1b2c3d4e5f6a7b8c9d0";
    private static final String OTHER_AGENT_ID = "a1b2c3d4e5f6a7b8c9d1";

    private final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    private final AtomicInteger listings = new AtomicInteger();
    private final List<DocumentDescriptor> descriptors = new ArrayList<>();
    private final List<AgentDeploymentStatus> deployments = new ArrayList<>();
    private final Map<String, String> vault = new HashMap<>();
    /** Set to make the listing of the integrations fail. */
    private Exception listingFailure;

    private IChannelIntegrationStore channelStore;
    private IDeploymentStatusReader agentAdmin;
    private IAgentStore agentStore;
    private SecretResolver secretResolver;
    private ChannelTargetRouter router;

    @BeforeEach
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        agentAdmin = mock(IDeploymentStatusReader.class);
        agentStore = mock(IAgentStore.class);
        secretResolver = mock(SecretResolver.class);
        IDocumentDescriptorStore descriptorStore = mock(IDocumentDescriptorStore.class);
        when(descriptorStore.readDescriptors(eq("ai.labs.channel"), anyString(), anyInt(), anyInt(), anyBoolean())).thenAnswer(inv -> {
            listings.incrementAndGet();
            if (listingFailure != null) {
                throw listingFailure;
            }
            return List.copyOf(descriptors);
        });
        when(agentAdmin.readAllDeploymentStatuses(any())).thenAnswer(inv -> List.copyOf(deployments));
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> vault.getOrDefault(inv.<String>getArgument(0), inv.getArgument(0)));
        router = new ChannelTargetRouter(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, mock(VaultHostAllowlist.class),
                mock(ICacheFactory.class));
        router.clock = now::get;
    }

    private void integration(String id, String name, String channelId, String signingSecret) throws Exception {
        integration(id, 1, name, channelId, signingSecret, AGENT_ID);
    }

    private void integration(String id, int version, String name, String channelId, String signingSecret, String agentId) throws Exception {
        var config = new ChannelIntegrationConfiguration();
        config.setName(name);
        config.setChannelType("slack");
        config.setPlatformConfig(new HashMap<>(Map.of("channelId", channelId, "botToken", "xoxb-" + name, "signingSecret", signingSecret)));
        config.setDefaultTargetName("helper");
        var target = new ChannelTarget();
        target.setName("helper");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        config.setTargets(List.of(target));
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + id + "?version=" + version));
        descriptors.add(descriptor);
        when(channelStore.read(id, version)).thenReturn(config);
    }

    private void legacyAgent(String agentId, String channelId, String signingSecret) throws Exception {
        var connector = new ChannelConnector();
        connector.setType(URI.create("slack"));
        connector.setConfig(new HashMap<>(Map.of("channelId", channelId, "botToken", "xoxb-legacy", "signingSecret", signingSecret)));
        var agent = new AgentConfiguration();
        agent.setChannels(List.of(connector));
        deployments.add(new AgentDeploymentStatus(Deployment.Environment.production, agentId, 1, Deployment.Status.READY, new DocumentDescriptor()));
        when(agentStore.read(agentId, 1)).thenReturn(agent);
    }

    private void afterSeconds(long seconds) {
        now.addAndGet(seconds * 1000);
    }

    private boolean serves(String channelId) {
        return router.resolveTarget("slack", channelId, "hello") != null;
    }

    @Nested
    @DisplayName("the integrations cannot be listed")
    class ListingFails {

        @Test
        @DisplayName("every channel stays known, with its credentials, its name and its resource id")
        void mapsAreKept() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));

            listingFailure = new ResourceStoreException("down");
            afterSeconds(61);

            assertTrue(serves("C_OPS"), "one failed read must not make the channel unknown");
            assertEquals(2, listings.get(), "the refresh was tried");
            assertEquals(Set.of("sign-ops"), router.getSigningSecrets("slack"));
            var integration = router.getIntegrationByName("slack", "ops").orElseThrow();
            assertEquals(ID_A, router.resourceIdOf(integration).orElseThrow());
        }

        @Test
        @DisplayName("the next requests try again soon, but not each of them, and the pace falls to the ordinary one")
        void retriesAreSpaced() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            serves("C_OPS");
            listingFailure = new ResourceStoreException("down");
            afterSeconds(61);
            serves("C_OPS");
            serves("C_OPS");
            serves("C_OPS");
            assertEquals(2, listings.get(), "requests right after a failure do not ask a store that is down again");

            afterSeconds(5);
            serves("C_OPS");
            assertEquals(3, listings.get(), "a failed refresh is tried again after seconds, not after the full interval");

            listings.set(0);
            for (int second = 0; second < 600; second++) {
                afterSeconds(1);
                serves("C_OPS");
            }
            assertTrue(listings.get() >= 10 && listings.get() <= 13, "one read a minute once the outage lasts, was " + listings.get());

            listingFailure = null;
            afterSeconds(60);
            serves("C_OPS");
            listings.set(0);
            afterSeconds(59);
            serves("C_OPS");
            assertEquals(0, listings.get(), "a refresh that worked is good for the interval again");
        }

        @Test
        @DisplayName("the retry distance counts from the end of the failed read, not from its start")
        void retryCountsFromTheEnd() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            serves("C_OPS");
            listingFailure = new ResourceStoreException("timed out");
            when(agentAdmin.readAllDeploymentStatuses(any())).thenAnswer(inv -> {
                afterSeconds(30); // a store that is down takes its time to say so
                return List.of();
            });
            afterSeconds(61);
            serves("C_OPS");
            serves("C_OPS");
            assertEquals(2, listings.get());
        }

        @Test
        @DisplayName("a legacy connector an integration replaced stays replaced")
        void replacedLegacyConnectorStaysReplaced() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            legacyAgent(OTHER_AGENT_ID, "C_OPS", "sign-legacy");
            assertEquals(AGENT_ID, router.resolveTarget("slack", "C_OPS", "hello").target().getTargetId());

            listingFailure = new ResourceStoreException("down");
            afterSeconds(61);

            assertEquals(AGENT_ID, router.resolveTarget("slack", "C_OPS", "hello").target().getTargetId());
            assertEquals(Set.of("sign-ops"), router.getSigningSecrets("slack"));
        }

        @Test
        @DisplayName("an integration that has not been read for longer than the limit is dropped, and comes back with the store")
        void keptForALimitedTime() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            serves("C_OPS");
            listingFailure = new ResourceStoreException("down");
            afterSeconds(14 * 60);
            assertTrue(serves("C_OPS"));
            afterSeconds(2 * 60);
            assertFalse(serves("C_OPS"), "nothing says any more whether it still exists");
            assertTrue(router.getSigningSecrets("slack").isEmpty());

            listingFailure = null;
            afterSeconds(60);
            assertTrue(serves("C_OPS"));
        }

        @Test
        @DisplayName("the limit holds between two refreshes too: nothing retained is served past it while the next retry is not yet due")
        void limitHoldsBetweenRefreshes() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            legacyAgent(AGENT_ID, "C_OLD", "sign-legacy");
            assertTrue(serves("C_OPS"));
            assertTrue(serves("C_OLD"));
            var held = router.getIntegrationByName("slack", "ops").orElseThrow();

            listingFailure = new ResourceStoreException("down");
            when(agentAdmin.readAllDeploymentStatuses(any())).thenThrow(new RuntimeException("down"));
            afterSeconds(899);
            assertTrue(serves("C_OPS"), "still inside the limit");
            assertTrue(serves("C_OLD"));
            listings.set(0);
            afterSeconds(2);

            assertFalse(serves("C_OPS"), "read more than 15 minutes ago");
            assertFalse(serves("C_OLD"), "read more than 15 minutes ago");
            assertEquals(Set.of(), router.getSigningSecrets("slack"));
            assertTrue(router.getIntegrationByName("slack", "ops").isEmpty());
            assertTrue(router.resourceIdOf(held).isEmpty());
            assertEquals(0, listings.get(), "no refresh ran: the limit was applied to what is served");
        }

        @Test
        @DisplayName("an entry that passes the limit while the refresh is still reading is not published")
        void expiredDuringTheRefreshIsNotPublished() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));
            var published = ChannelTargetRouter.class.getDeclaredField("integrationMap");
            published.setAccessible(true);
            Object before = published.get(router);
            var publishedLater = new ArrayList<Map<?, ?>>();
            router.clock = () -> {
                try {
                    Object map = published.get(router);
                    if (map != before) {
                        publishedLater.add((Map<?, ?>) map);
                    }
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
                return now.get();
            };
            listingFailure = new ResourceStoreException("down");
            // The integration is retained first; then the deployments take so long that it
            // passes the limit.
            when(agentAdmin.readAllDeploymentStatuses(any())).thenAnswer(inv -> {
                afterSeconds(30);
                return List.of();
            });
            afterSeconds(880);

            assertFalse(serves("C_OPS"));
            assertFalse(publishedLater.isEmpty(), "the refresh published its maps");
            assertTrue(publishedLater.stream().noneMatch(map -> map.containsKey("slack:C_OPS")), "never published once expired");
        }

        @Test
        @DisplayName("what was read just now stays when a retained entry next to it passes the limit")
        void onlyTheRetainedEntryExpires() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-shared");
            integration(ID_B, "dev", "C_DEV", "sign-shared");
            assertTrue(serves("C_OPS"));

            doThrow(new ResourceStoreException("down")).when(channelStore).read(ID_A, 1);
            afterSeconds(899);
            assertTrue(serves("C_OPS"));
            afterSeconds(2);

            assertFalse(serves("C_OPS"));
            assertTrue(serves("C_DEV"));
            assertEquals(Set.of("sign-shared"), router.getSigningSecrets("slack"), "the integration read just now still holds it");
        }

        @Test
        @DisplayName("a secret revoked or rotated in the vault is not served from an earlier read")
        void changedSecretsAreNotKept() throws Exception {
            router.registerSecretInvalidation();
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Consumer<SecretReference>> listener = ArgumentCaptor.forClass(Consumer.class);
            verify(secretResolver).registerInvalidationListener(listener.capture());
            vault.put("${vault:a}", "old-a");
            vault.put("${vault:b}", "old-b");
            vault.put("${vault:legacy}", "old-legacy");
            integration(ID_A, "ops", "C_OPS", "${vault:a}");
            integration(ID_B, "dev", "C_DEV", "${vault:b}");
            legacyAgent(AGENT_ID, "C_OLD", "${vault:legacy}");
            assertEquals(Set.of("old-a", "old-b", "old-legacy"), router.getSigningSecrets("slack"));

            vault.put("${vault:a}", "new-a");
            vault.remove("${vault:b}"); // left as the bare reference by the resolver
            vault.put("${vault:legacy}", "new-legacy");
            listingFailure = new ResourceStoreException("down");
            when(agentAdmin.readAllDeploymentStatuses(any())).thenThrow(new RuntimeException("down"));
            listener.getValue().accept(null);

            assertEquals(Set.of("new-a", "new-legacy"), router.getSigningSecrets("slack"));
            assertTrue(serves("C_OPS"));
        }
    }

    @Nested
    @DisplayName("an integration was changed on this node and the next read fails")
    class ChangedOnThisNode {

        @Test
        @DisplayName("a deleted one is gone at once; the others ride the outage out")
        void deletedIntegrationIsNotKept() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            assertTrue(serves("C_OPS"));

            router.onIntegrationsChanged(new ChannelIntegrationsChanged(ID_A));
            listingFailure = new ResourceStoreException("down");

            assertFalse(serves("C_OPS"), "this node knows that what it read no longer holds");
            assertTrue(serves("C_DEV"));
            assertEquals(Set.of("sign-dev"), router.getSigningSecrets("slack"));
            afterSeconds(14 * 60);
            assertFalse(serves("C_OPS"));
            assertTrue(serves("C_DEV"), "an outage alone still keeps an integration");
        }

        @Test
        @DisplayName("a change that arrives while a refresh reads counts for what that refresh read")
        void changeDuringARefresh() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            var config = channelStore.read(ID_A, 1);
            when(channelStore.read(ID_A, 1)).thenAnswer(inv -> {
                router.onIntegrationsChanged(new ChannelIntegrationsChanged(ID_A));
                return config;
            });
            serves("C_OPS");

            listingFailure = new ResourceStoreException("down");
            assertFalse(serves("C_OPS"));
        }

        @Test
        @DisplayName("an edited one is served again as soon as it can be read")
        void editedIntegrationComesBack() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));
            descriptors.clear();
            integration(ID_A, 2, "ops", "C_OPS", "sign-new", OTHER_AGENT_ID);
            router.onIntegrationsChanged(new ChannelIntegrationsChanged(ID_A));
            listingFailure = new ResourceStoreException("down");
            assertFalse(serves("C_OPS"));

            listingFailure = null;
            afterSeconds(5);
            assertEquals(OTHER_AGENT_ID, router.resolveTarget("slack", "C_OPS", "hello").target().getTargetId());
            assertEquals(Set.of("sign-new"), router.getSigningSecrets("slack"));
        }
    }

    @Nested
    @DisplayName("the deployed agents cannot be listed")
    class LegacyScanFails {

        @Test
        @DisplayName("their Slack connectors stay in use, for a limited time")
        void legacyConnectorsAreKept() throws Exception {
            legacyAgent(AGENT_ID, "C_OLD", "sign-legacy");
            assertTrue(serves("C_OLD"));
            when(agentAdmin.readAllDeploymentStatuses(any())).thenThrow(new RuntimeException("down"));

            afterSeconds(61);
            assertTrue(serves("C_OLD"));
            assertEquals(Set.of("sign-legacy"), router.getSigningSecrets("slack"));

            afterSeconds(15 * 60);
            assertFalse(serves("C_OLD"));
        }

        @Test
        @DisplayName("a deleted integration still disappears, and a new one appears")
        void integrationsAreStillApplied() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));
            when(agentAdmin.readAllDeploymentStatuses(any())).thenThrow(new RuntimeException("one agent has no descriptor"));

            descriptors.clear();
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            afterSeconds(61);

            assertFalse(serves("C_OPS"), "an unrelated failure must not keep a deleted integration alive");
            assertTrue(serves("C_DEV"));
            assertEquals(Set.of("sign-dev"), router.getSigningSecrets("slack"));
        }
    }

    @Nested
    @DisplayName("one document cannot be read")
    class OneDocumentFails {

        @Test
        @DisplayName("its integration stays as last read, the others are refreshed, and one WARN names it")
        void previousEntryIsKept() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            assertTrue(serves("C_OPS"));

            descriptors.clear();
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            integration(ID_B, "dev", "C_DEV_MOVED", "sign-dev");
            when(channelStore.read(ID_A, 1)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            var logged = LogCaptureSupport.captureRecordsOf(ChannelTargetRouter.class, () -> {
                assertTrue(serves("C_OPS"), "the unreadable integration keeps its previous entry");
                assertFalse(serves("C_DEV"));
                assertTrue(serves("C_DEV_MOVED"));
            });

            var warnings = logged.stream().filter(LogCaptureSupport.CapturedRecord::isWarning).toList();
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().message().contains(ID_A), warnings.toString());
        }

        @Test
        @DisplayName("the version read before is not served once the listing names a newer one, and the WARN says so")
        void replacedVersionIsNotKept() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            assertTrue(serves("C_OPS"));

            descriptors.clear();
            integration(ID_A, 2, "ops", "C_OPS", "sign-new", OTHER_AGENT_ID);
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            var newer = channelStore.read(ID_A, 2);
            when(channelStore.read(ID_A, 2)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            var logged = LogCaptureSupport.captureRecordsOf(ChannelTargetRouter.class, () -> {
                assertFalse(serves("C_OPS"), "version 1 was replaced");
                assertTrue(serves("C_DEV"));
                assertEquals(Set.of("sign-dev"), router.getSigningSecrets("slack"));
            });

            var warnings = logged.stream().filter(LogCaptureSupport.CapturedRecord::isWarning).toList();
            assertEquals(1, warnings.size(), warnings.toString());
            assertTrue(warnings.getFirst().message().contains("newer version") && warnings.getFirst().message().contains(ID_A + ":2"),
                    warnings.toString());

            doReturn(newer).when(channelStore).read(ID_A, 2);
            afterSeconds(5);
            assertEquals(OTHER_AGENT_ID, router.resolveTarget("slack", "C_OPS", "hello").target().getTargetId());
        }

        @Test
        @DisplayName("the connectors of an agent version that is no longer the deployed one are not served")
        void replacedAgentVersionIsNotKept() throws Exception {
            legacyAgent(AGENT_ID, "C_OLD", "sign-legacy");
            assertTrue(serves("C_OLD"));
            deployments.clear();
            deployments.add(new AgentDeploymentStatus(Deployment.Environment.production, AGENT_ID, 2, Deployment.Status.READY,
                    new DocumentDescriptor()));
            when(agentStore.read(AGENT_ID, 2)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            assertFalse(serves("C_OLD"));
            assertTrue(router.getSigningSecrets("slack").isEmpty());
        }

        @Test
        @DisplayName("a document that was deleted between the listing and the read is gone, not unreadable")
        void deletedDocumentIsNotKept() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));
            when(channelStore.read(ID_A, 1)).thenThrow(new ResourceNotFoundException("deleted"));
            afterSeconds(61);
            assertFalse(serves("C_OPS"));
        }

        @Test
        @DisplayName("an integration that is no longer listed goes, though another document is unreadable")
        void unlistedIntegrationGoes() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            integration(ID_B, "dev", "C_DEV", "sign-dev");
            assertTrue(serves("C_DEV"));
            descriptors.removeLast();
            when(channelStore.read(ID_A, 1)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            assertTrue(serves("C_OPS"));
            assertFalse(serves("C_DEV"));
        }

        @Test
        @DisplayName("a channel that a readable integration has taken over belongs to that one")
        void readIntegrationWinsTheChannel() throws Exception {
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            assertTrue(serves("C_OPS"));
            descriptors.clear();
            integration(ID_B, "new-owner", "C_OPS", "sign-new");
            integration(ID_A, "ops", "C_OPS", "sign-ops");
            when(channelStore.read(ID_A, 1)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            assertEquals("new-owner", router.getIntegration("slack", "C_OPS").orElseThrow().getName());
            assertEquals(Set.of("sign-new"), router.getSigningSecrets("slack"));
        }

        @Test
        @DisplayName("a deployed agent that cannot be read keeps its connector; an undeployed one loses it")
        void legacyAgentKeepsItsConnector() throws Exception {
            legacyAgent(AGENT_ID, "C_OLD", "sign-legacy");
            legacyAgent(OTHER_AGENT_ID, "C_OLD2", "sign-legacy2");
            assertNotNull(router.legacyTargetFor("slack", "C_OLD"));
            deployments.removeLast();
            when(agentStore.read(AGENT_ID, 1)).thenThrow(new ResourceStoreException("unreadable"));
            afterSeconds(61);
            assertNotNull(router.legacyTargetFor("slack", "C_OLD"));
            assertNull(router.legacyTargetFor("slack", "C_OLD2"));
            assertEquals(Set.of("sign-legacy"), router.getSigningSecrets("slack"));
        }
    }
}
