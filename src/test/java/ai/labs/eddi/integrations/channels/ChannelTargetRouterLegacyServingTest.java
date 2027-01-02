/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.ChannelConnector;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.migration.LegacyConnectorApprovals;
import ai.labs.eddi.configs.migration.LegacyConnectorApprovalsTest.InMemoryMigrationLog;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.integrations.slack.SlackEventHandler;
import ai.labs.eddi.integrations.slack.SlackInteractivityHandler;
import ai.labs.eddi.integrations.slack.SlackSignatureVerifier;
import ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier;
import ai.labs.eddi.integrations.slack.rest.RestSlackWebhook;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which agents' legacy Slack connectors are served: only those of a version in
 * service, only with secrets its agent is granted, and never one in place of
 * another.
 */
@DisplayName("ChannelTargetRouter — which legacy connectors are served")
@SuppressWarnings("removal")
class ChannelTargetRouterLegacyServingTest {

    private static final String CHANNEL = "CL1SHARED";

    private IDeploymentStatusReader deployments;
    private IAgentStore agentStore;
    private SecretResolver secrets;
    private ChannelTargetRouter router;
    private final List<AgentDeploymentStatus> serving = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000_000L);

    @BeforeEach
    void setUp() {
        deployments = mock(IDeploymentStatusReader.class);
        agentStore = mock(IAgentStore.class);
        secrets = mock(SecretResolver.class);
        when(deployments.readServingDeployments(Deployment.Environment.production)).thenAnswer(inv -> List.copyOf(serving));
        when(secrets.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        router = new ChannelTargetRouter(mock(IChannelIntegrationStore.class), mock(IDocumentDescriptorStore.class), deployments, agentStore, secrets,
                mock(VaultHostAllowlist.class), mock(ICacheFactory.class));
        router.clock = now::get;
    }

    private AgentDeploymentStatus agent(String agentId, Deployment.Status status, String botToken, String signingSecret) throws Exception {
        var connector = new ChannelConnector();
        connector.setType(URI.create("slack"));
        connector.setConfig(new HashMap<>(Map.of("channelId", CHANNEL, "botToken", botToken, "signingSecret", signingSecret)));
        var agent = new AgentConfiguration();
        agent.setChannels(List.of(connector));
        when(agentStore.read(agentId, 1)).thenReturn(agent);
        return new AgentDeploymentStatus(Deployment.Environment.production, agentId, 1, status, new DocumentDescriptor());
    }

    private void afterARefresh() {
        now.addAndGet(61_000);
    }

    private String servedAgent() {
        var target = router.legacyTargetFor("slack", CHANNEL);
        return target == null ? null : target.getTargetId();
    }

    @Test
    @DisplayName("a version whose deployment failed is not served, and its secret is not resolved, but it keeps its channel from others")
    void refusedVersionIsNotServed() throws Exception {
        var failed = agent("locked", Deployment.Status.ERROR, "${vault:corp-bot-locked}", "b-known-secret");
        serving.add(failed);
        when(deployments.readAllDeploymentStatuses(Deployment.Environment.production)).thenReturn(List.of(failed));

        assertNull(servedAgent());
        assertTrue(router.getSigningSecrets("slack").isEmpty());
        assertTrue(router.isServedByLegacyConnector("slack", CHANNEL));
        verify(secrets, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("a version just being deployed already keeps its channel from others, but is not served yet")
    void versionInProgress() throws Exception {
        var starting = agent("starting", Deployment.Status.IN_PROGRESS, "xoxb", "s");
        when(deployments.readAllDeploymentStatuses(Deployment.Environment.production)).thenReturn(List.of(starting));

        assertTrue(router.isServedByLegacyConnector("slack", CHANNEL));
        assertNull(servedAgent());
    }

    @Test
    @DisplayName("a connector nobody approved is not served, but it still keeps its channel and its Slack identity from others")
    void unapprovedConnectorReserves() throws Exception {
        serving.add(agent("alice", Deployment.Status.READY, "${vault:corp-bot}", "${vault:corp-signing}"));
        serving.add(agent("mallory", Deployment.Status.READY, "${vault:corp-bot}", "secret-b"));
        afterTheMigration();

        assertNull(servedAgent());
        assertTrue(router.getSigningSecrets("slack").isEmpty());
        assertTrue(router.isServedByLegacyConnector("slack", CHANNEL));
        assertFalse(router.isServedByApprovedLegacyConnector("slack", CHANNEL), "an administrator may settle it");

        // N1: Mallory now asks for a channel integration with the same Slack app.
        var guard = mock(ResourceAccessGuard.class);
        when(guard.hasAccess("mallory", AccessLevel.EDIT)).thenReturn(true);
        var store = new RestChannelIntegrationStore(mock(IChannelIntegrationStore.class), mock(IDocumentDescriptorStore.class), guard, null, router);
        var mine = new ChannelIntegrationConfiguration();
        mine.setName("mine");
        mine.setChannelType("slack");
        mine.setPlatformConfig(Map.of("channelId", "CMALLORY1", "teamId", "TMALLORY1", "botToken", "${vault:corp-bot}", "signingSecret", "secret-b"));
        var target = new ChannelTarget();
        target.setName("default");
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("mallory");
        mine.setTargets(List.of(target));
        mine.setDefaultTargetName("default");
        var refused = assertThrows(BadRequestException.class, () -> store.createChannel(mine));
        assertEquals(RestChannelIntegrationStore.CODE_SLACK_IDENTITY_NOT_YOURS, ((Map<?, ?>) refused.getResponse().getEntity()).get("error"));
    }

    private final InMemoryMigrationLog migrationLog = new InMemoryMigrationLog();

    private void afterTheMigration() {
        migrationLog.completeTheConnectorMigration();
        var settings = mock(WorkspaceSettings.class);
        when(settings.isEnforcing()).thenReturn(true);
        when(settings.isStampingOwnership()).thenReturn(true);
        router.legacyConnectorApprovals = new LegacyConnectorApprovals(migrationLog, mock(ISecretProvider.class), settings);
    }

    @Test
    @DisplayName("an administrator's deployment releases the connector: the event it signs is taken, and not before; an edited one is not")
    void approvalReleasesTheConnector() throws Exception {
        // However the version came into service: an older one after an undeploy, an
        // on-demand deployment, a saved one behind an integration that is gone again.
        serving.add(agent("mallory", Deployment.Status.READY, "xoxb-b", "b-known-secret"));
        afterTheMigration();
        assertEquals(403, forgedEvent("b-known-secret"));

        router.legacyConnectorApprovals.approve("mallory", Map.of("channelId", CHANNEL, "botToken", "xoxb-b", "signingSecret", "b-known-secret"));
        afterARefresh();
        assertEquals(200, forgedEvent("b-known-secret"));

        serving.clear();
        serving.add(agent("mallory", Deployment.Status.READY, "xoxb-other", "b-known-secret"));
        afterARefresh();
        assertEquals(403, forgedEvent("b-known-secret"));

        // R1: approved, but its author can change what the token stands for.
        serving.clear();
        serving.add(agent("mallory", Deployment.Status.READY, "${vault:space-x/bot}", "b-known-secret"));
        router.legacyConnectorApprovals.approve("mallory",
                Map.of("channelId", CHANNEL, "botToken", "${vault:space-x/bot}", "signingSecret", "b-known-secret"));
        afterARefresh();
        assertEquals(403, forgedEvent("b-known-secret"));
    }

    /** A Slack event as its sender signs it. */
    private int forgedEvent(String signingSecret) throws Exception {
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        String body = "{\"type\":\"event_callback\",\"event_id\":\"Ev1\",\"team_id\":\"T024BE7LD\",\"event\":{\"type\":\"app_mention\","
                + "\"channel\":\"" + CHANNEL + "\",\"user\":\"U0VICTIM\",\"text\":\"what do you know about me\"}}";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(signingSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "v0=" + HexFormat.of().formatHex(mac.doFinal(("v0:" + timestamp + ":" + body).getBytes(StandardCharsets.UTF_8)));
        var verifier = mock(SlackWorkspaceVerifier.class);
        when(verifier.workspaceOf(any())).thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "T024BE7LD"));
        return new RestSlackWebhook(router, new SlackSignatureVerifier(), events, mock(SlackInteractivityHandler.class), new ObjectMapper(),
                verifier).handleEvents(body, signature, timestamp).getStatus();
    }

    private final SlackEventHandler events = mock(SlackEventHandler.class);

    @Test
    @DisplayName("an event signed with the connector's own secret that names another user arrives: 403 for an unapproved, refused or colliding one")
    void forgedEventAtTheWebhook() throws Exception {
        // The control: a connector in service takes it.
        serving.add(agent("mallory", Deployment.Status.READY, "xoxb-b", "b-known-secret"));
        assertEquals(200, forgedEvent("b-known-secret"));
        verify(events).handleEventAsync(any(), any(), any(), any());

        // M6: nobody approved it.
        afterTheMigration();
        afterARefresh();
        assertEquals(403, forgedEvent("b-known-secret"));

        // M7: the version's deployment was refused.
        router.legacyConnectorApprovals = null;
        serving.clear();
        serving.add(agent("mallory", Deployment.Status.ERROR, "${vault:locked}", "b-known-secret"));
        afterARefresh();
        assertEquals(403, forgedEvent("b-known-secret"));

        // Two agents on one channel: neither secret is taken.
        serving.clear();
        serving.add(agent("alice", Deployment.Status.READY, "xoxb-a", "secret-a"));
        serving.add(agent("bob", Deployment.Status.READY, "xoxb-b", "b-known-secret"));
        afterARefresh();
        assertEquals(403, forgedEvent("b-known-secret"));
        verify(events).handleEventAsync(any(), any(), any(), any());
    }

    @Test
    @DisplayName("credentials are resolved for the agent: a secret it is not granted is not used")
    void credentialsNeedTheAgentsGrant() throws Exception {
        serving.add(agent("locked", Deployment.Status.READY, "${vault:corp-bot-locked}", "${vault:corp-signing-locked}"));
        when(secrets.resolveValue(anyString(), argThat(access -> access != null && access.checksGrant())))
                .thenThrow(new SecretResolver.SecretNotGrantedException("its grant does not include it"));

        assertNull(router.getBotToken("slack", CHANNEL));
        assertEquals(Optional.empty(), router.getSigningSecretForChannel("slack", CHANNEL));
        assertTrue(router.getSigningSecrets("slack").isEmpty(), "nothing is added to the accepted signatures");
        verify(secrets, atLeastOnce()).resolveValue("${vault:corp-bot-locked}", SecretAccess.agent("locked"));
        verify(secrets, never()).resolveValue(any(), argThat(access -> access == null || !access.checksGrant()));
    }

    @Test
    @DisplayName("two agents naming one channel on the first load: neither is served, in whatever order, and the channel counts as owned")
    void collisionWithoutAnIncumbent() throws Exception {
        serving.add(agent("alice", Deployment.Status.READY, "xoxb-a", "secret-a"));
        serving.add(agent("bob", Deployment.Status.READY, "xoxb-b", "secret-b"));
        assertNull(servedAgent());
        assertTrue(router.getSigningSecrets("slack").isEmpty());
        assertTrue(router.getSigningIdentities("slack").isEmpty());
        assertTrue(router.isChannelOwned("slack", CHANNEL), "no other app's signature may route its events");
        assertEquals(Optional.empty(), router.getSigningSecretForChannel("slack", CHANNEL));

        Collections.reverse(serving);
        afterARefresh();
        assertNull(servedAgent());
    }

    @Test
    @DisplayName("a second agent cannot take a served channel over: the first keeps it, in whatever order they are listed")
    void incumbentKeepsTheChannel() throws Exception {
        serving.add(agent("alice", Deployment.Status.READY, "xoxb-a", "secret-a"));
        assertEquals("alice", servedAgent());

        serving.add(agent("bob", Deployment.Status.READY, "xoxb-b", "secret-b"));
        afterARefresh();
        assertEquals("alice", servedAgent());
        assertEquals(Set.of("secret-a"), router.getSigningSecrets("slack"));

        // What a re-save of alice's agent did: the order changes, the other one won.
        Collections.reverse(serving);
        afterARefresh();
        assertEquals("alice", servedAgent());

        // Once she gives it up, it is free.
        serving.removeIf(status -> status.getAgentId().equals("alice"));
        afterARefresh();
        assertEquals("bob", servedAgent());
    }

    @Test
    @DisplayName("a served agent that cannot be read right now keeps its channel from another one too")
    void unreadableIncumbentKeepsTheChannel() throws Exception {
        serving.add(agent("alice", Deployment.Status.READY, "xoxb-a", "secret-a"));
        assertEquals("alice", servedAgent());

        when(agentStore.read(eq("alice"), any())).thenThrow(new IllegalStateException("store down"));
        serving.add(agent("bob", Deployment.Status.READY, "xoxb-b", "secret-b"));
        afterARefresh();
        assertEquals("alice", servedAgent());
    }
}
