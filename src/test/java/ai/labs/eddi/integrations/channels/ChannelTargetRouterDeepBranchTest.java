/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.api.IDeploymentStatusReader;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.LegacyTarget;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter.ResolvedTarget;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("ChannelTargetRouter — Deep Branch Coverage")
@SuppressWarnings("unchecked")
class ChannelTargetRouterDeepBranchTest {

    private ICache<String, ChannelTarget> threadTargetLock;
    private ChannelTargetRouter router;

    @BeforeEach
    void setUp() throws Exception {
        var channelStore = mock(IChannelIntegrationStore.class);
        var descriptorStore = mock(IDocumentDescriptorStore.class);
        var agentAdmin = mock(IDeploymentStatusReader.class);
        var agentStore = mock(IAgentStore.class);
        var secretResolver = mock(SecretResolver.class);
        var cacheFactory = mock(ICacheFactory.class);
        threadTargetLock = mock(ICache.class);
        doReturn(threadTargetLock).when(cacheFactory).getCache(anyString(), any(Duration.class));

        doReturn(List.of()).when(descriptorStore).readDescriptors(anyString(), anyString(), anyInt(), anyInt(), anyBoolean());
        doReturn(List.of()).when(agentAdmin).readAllDeploymentStatuses(any());

        router = new ChannelTargetRouter(channelStore, descriptorStore, agentAdmin, agentStore, secretResolver, mock(VaultHostAllowlist.class),
                cacheFactory);
        // Prevent refresh from running during tests
        setField(router, "lastRefreshTime", Long.MAX_VALUE);
    }

    private void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private ChannelIntegrationConfiguration createIntegration(String defaultTargetName, List<ChannelTarget> targets,
                                                              Map<String, String> platformConfig) {
        var integration = new ChannelIntegrationConfiguration();
        integration.setName("test-integration");
        integration.setChannelType("slack");
        integration.setDefaultTargetName(defaultTargetName);
        integration.setTargets(targets);
        integration.setPlatformConfig(platformConfig);
        return integration;
    }

    private ChannelTarget createTarget(String name, List<String> triggers) {
        var target = new ChannelTarget();
        target.setName(name);
        target.setTriggers(triggers);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId("agent1");
        return target;
    }

    // ─── resolveFromIntegration ──────────────────────────────────────────

    @Nested
    @DisplayName("resolveFromIntegration")
    class ResolveFromIntegration {

        @Test
        @DisplayName("null message → null")
        void nullMessage() {
            var integration = createIntegration("default", List.of(), Map.of());
            var result = router.resolveFromIntegration(integration, null);
            assertNull(result);
        }

        @Test
        @DisplayName("blank message → null")
        void blankMessage() {
            var integration = createIntegration("default", List.of(), Map.of());
            var result = router.resolveFromIntegration(integration, "   ");
            assertNull(result);
        }

        @Test
        @DisplayName("empty message → null")
        void emptyMessage() {
            var integration = createIntegration("default", List.of(), Map.of());
            var result = router.resolveFromIntegration(integration, "");
            assertNull(result);
        }

        @Test
        @DisplayName("'help' message → null")
        void helpMessage() {
            var integration = createIntegration("default", List.of(), Map.of());
            assertNull(router.resolveFromIntegration(integration, "help"));
        }

        @Test
        @DisplayName("'HELP' message → null")
        void helpUpperCase() {
            var integration = createIntegration("default", List.of(), Map.of());
            assertNull(router.resolveFromIntegration(integration, "HELP"));
        }

        @Test
        @DisplayName("colon with matching trigger → returns stripped message")
        void colonMatchingTrigger() {
            var target = createTarget("gpt4", List.of("gpt4", "gpt"));
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(target, defaultTarget), Map.of());

            var result = router.resolveFromIntegration(integration, "gpt4: what is AI?");
            assertNotNull(result);
            assertEquals("what is AI?", result.strippedMessage());
            assertEquals("gpt4", result.target().getName());
        }

        @Test
        @DisplayName("colon with no matching trigger → default target")
        void colonNoMatch() {
            var target = createTarget("gpt4", List.of("gpt4"));
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(target, defaultTarget), Map.of());

            var result = router.resolveFromIntegration(integration, "unknown: something");
            assertNotNull(result);
            assertEquals("default", result.target().getName());
            assertEquals("unknown: something", result.strippedMessage());
        }

        @Test
        @DisplayName("colon with null targets → default target")
        void colonNullTargets() {
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", null, Map.of());
            integration.setTargets(List.of(defaultTarget));

            // Re-create with the target but no triggers to match
            var result = router.resolveFromIntegration(integration, "key: value");
            assertNotNull(result);
        }

        @Test
        @DisplayName("colon, target has null triggers → skip that target")
        void targetNullTriggers() {
            var target = createTarget("gpt4", null);
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(target, defaultTarget), Map.of());

            var result = router.resolveFromIntegration(integration, "gpt4: test");
            assertNotNull(result);
            assertEquals("default", result.target().getName());
        }

        @Test
        @DisplayName("colon, trigger is null in list → skip that trigger")
        void nullTriggerInList() {
            var triggerList = new ArrayList<String>();
            triggerList.add(null);
            triggerList.add("gpt4");
            var target = createTarget("gpt4", triggerList);
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(target, defaultTarget), Map.of());

            var result = router.resolveFromIntegration(integration, "gpt4: test");
            assertNotNull(result);
            assertEquals("gpt4", result.target().getName());
        }

        @Test
        @DisplayName("no colon in message → default target with full message")
        void noColon() {
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(defaultTarget), Map.of());

            var result = router.resolveFromIntegration(integration, "hello world");
            assertNotNull(result);
            assertEquals("hello world", result.strippedMessage());
            assertEquals("default", result.target().getName());
        }

        @Test
        @DisplayName("no default target — defaultTargetName null → null")
        void noDefaultTargetNull() {
            var target = createTarget("gpt4", List.of("gpt4"));
            var integration = createIntegration(null, List.of(target), Map.of());

            var result = router.resolveFromIntegration(integration, "hello");
            assertNull(result);
        }

        @Test
        @DisplayName("no default target — targets null → null")
        void noDefaultTargetTargetsNull() {
            var integration = createIntegration("default", null, Map.of());

            var result = router.resolveFromIntegration(integration, "hello");
            assertNull(result);
        }

        @Test
        @DisplayName("no default target — no name match → null with warning")
        void noDefaultTargetNameMismatch() {
            var target = createTarget("gpt4", List.of("gpt4"));
            var integration = createIntegration("nonexistent", List.of(target), Map.of());

            var result = router.resolveFromIntegration(integration, "hello");
            assertNull(result);
        }
    }

    // ─── resolveTarget with legacy fallback ─────────────────────────────

    @Nested
    @DisplayName("resolveTarget — legacy fallback")
    class ResolveTargetLegacy {

        @Test
        @DisplayName("Slack legacy target — returns resolved")
        void legacyReturns() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            var result = router.resolveTarget("slack", "C123", "hello");
            assertNotNull(result);
            assertEquals("hello", result.strippedMessage());
        }

        @Test
        @DisplayName("Slack legacy target with empty message → null")
        void legacyEmptyMessage() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveTarget("slack", "C123", ""));
        }

        @Test
        @DisplayName("Slack legacy target with null message → null")
        void legacyNullMessage() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveTarget("slack", "C123", null));
        }

        @Test
        @DisplayName("Slack legacy target with 'help' → null")
        void legacyHelpMessage() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveTarget("slack", "C123", "help"));
        }

        @Test
        @DisplayName("non-Slack channel — no legacy fallback")
        void nonSlackNoFallback() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveTarget("teams", "C123", "hello"));
        }

        @Test
        @DisplayName("legacyTargetFor: the legacy connector's effective target, as resolveTarget routes it")
        void legacyTargetForReturnsTheEffectiveTarget() throws Exception {
            setField(router, "legacyMap", Map.of("C123", new LegacyTarget("agent1", "token", "secret", null),
                    "C456", new LegacyTarget("agent1", "token", "secret", "group-g")));

            assertEquals("agent1", router.legacyTargetFor("slack", "C123").getTargetId());
            assertEquals(ChannelTarget.TargetType.GROUP, router.legacyTargetFor("slack", "C456").getType());
            assertEquals("group-g", router.legacyTargetFor("slack", "C456").getTargetId());
            assertNull(router.legacyTargetFor("slack", "C999"));
            assertNull(router.legacyTargetFor("teams", "C123"));
        }

        @Test
        @DisplayName("legacyTargetFor: a new-style integration on the channel wins — no legacy target")
        void legacyTargetForIsNullWhenAnIntegrationCoversTheChannel() throws Exception {
            var target = createTarget("default", List.of());
            target.setTargetId("agent-b");
            setField(router, "integrationMap",
                    Map.of("slack:C123", createIntegration("default", List.of(target), Map.of("botToken", "xoxb-b"))));
            setField(router, "legacyMap", Map.of("C123", new LegacyTarget("agent1", "token", "secret", null)));

            assertNull(router.legacyTargetFor("slack", "C123"));
        }
    }

    // ─── resolveDefaultForDm ────────────────────────────────────────────

    @Nested
    @DisplayName("resolveDefaultForDm — with data")
    class ResolveDefaultForDmWithData {

        @Test
        @DisplayName("matching integration → resolves")
        void matchingIntegration() throws Exception {
            var defaultTarget = createTarget("default", List.of());
            var integration = createIntegration("default", List.of(defaultTarget), Map.of("channelId", "C123"));
            setField(router, "integrationMap", Map.of("slack:C123", integration));

            var result = router.resolveDefaultForDm("slack", "hello there");
            assertNotNull(result);
        }

        @Test
        @DisplayName("Slack legacy fallback with valid message → returns")
        void legacyFallbackValid() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            var result = router.resolveDefaultForDm("slack", "hello");
            assertNotNull(result);
        }

        @Test
        @DisplayName("Slack legacy fallback with blank → null")
        void legacyFallbackBlank() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveDefaultForDm("slack", "  "));
        }

        @Test
        @DisplayName("Slack legacy fallback with 'help' → null")
        void legacyFallbackHelp() throws Exception {
            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.resolveDefaultForDm("slack", "help"));
        }
    }

    // ─── resolveThreadTarget with legacy credentials ────────────────────

    @Nested
    @DisplayName("resolveThreadTarget — legacy credentials")
    class ThreadTargetLegacy {

        @Test
        @DisplayName("Slack, no integration, has legacy → attaches legacy credentials")
        void slackLegacyCreds() throws Exception {
            var channelTarget = new ChannelTarget();
            channelTarget.setName("test");
            doReturn(channelTarget).when(threadTargetLock).get("slack:C123:ts1");

            var legacyMap = Map.of("C123", new LegacyTarget("agent1", "bot-token", "sign-secret", null));
            setField(router, "legacyMap", legacyMap);

            var result = router.resolveThreadTarget("slack", "C123", "ts1");
            assertNotNull(result);
            assertEquals("bot-token", result.legacyBotToken());
            assertEquals("sign-secret", result.legacySigningSecret());
        }

        @Test
        @DisplayName("non-Slack, no integration → no legacy credentials")
        void nonSlackNoCreds() throws Exception {
            var channelTarget = new ChannelTarget();
            channelTarget.setName("test");
            doReturn(channelTarget).when(threadTargetLock).get("teams:C123:ts1");

            var result = router.resolveThreadTarget("teams", "C123", "ts1");
            assertNotNull(result);
            assertNull(result.legacyBotToken());
            assertNull(result.legacySigningSecret());
        }
    }

    // ─── Routes bound to the verifying app ──────────────────────────────

    @Nested
    @DisplayName("routes bound to the app whose secret verified the event")
    class SignerBoundRoutes {

        private ChannelTarget agentTarget(String agentId) {
            var target = createTarget(agentId, List.of());
            target.setTargetId(agentId);
            return target;
        }

        private ChannelIntegrationConfiguration integrationWith(String name, String secret, ChannelTarget target) {
            var integration = createIntegration(target.getName(), List.of(target),
                    Map.of("channelId", "C_" + name, "signingSecret", secret, "botToken", "xoxb-" + name));
            integration.setName(name);
            return integration;
        }

        @Test
        @DisplayName("DM thread credentials come only from an app holding the secret AND serving the locked target")
        void threadCredentialsRequireSecretAndTarget() throws Exception {
            var integrationA = integrationWith("int-a", "secret-a", agentTarget("agent-A"));
            var integrationB = integrationWith("int-b", "secret-b", agentTarget("agent-B"));
            setField(router, "integrationMap", Map.of("slack:C_int-a", integrationA, "slack:C_int-b", integrationB));

            var own = router.threadCredentialsForDm("slack", agentTarget("agent-A"), "secret-a");
            assertNotNull(own);
            assertSame(integrationA, own.integration());
            assertEquals("xoxb-int-a", own.botToken());

            // B's secret cannot continue a thread locked to A's agent.
            assertNull(router.threadCredentialsForDm("slack", agentTarget("agent-A"), "secret-b"));
            assertNull(router.threadCredentialsForDm("slack", agentTarget("agent-A"), null));
        }

        @Test
        @DisplayName("DM thread credentials of a legacy connector: same secret and same target")
        void threadCredentialsFromLegacyConnector() throws Exception {
            setField(router, "legacyMap", Map.of("C_L", new LegacyTarget("agent-L", "xoxb-l", "secret-l", null)));

            var own = router.threadCredentialsForDm("slack", agentTarget("agent-L"), "secret-l");
            assertNotNull(own);
            assertEquals("xoxb-l", own.botToken());
            assertEquals("secret-l", own.signingSecret());
            assertNull(router.threadCredentialsForDm("slack", agentTarget("agent-L"), "secret-x"));
            assertNull(router.threadCredentialsForDm("slack", agentTarget("agent-Z"), "secret-l"));
        }

        @Test
        @DisplayName("a legacy connector's DM goes to the connector holding the secret, never to an integration")
        void legacyDmGoesToItsConnector() throws Exception {
            var integration = integrationWith("int-a", "secret-a", agentTarget("agent-A"));
            setField(router, "integrationMap", Map.of("slack:C_int-a", integration));
            setField(router, "legacyMap", Map.of(
                    "C_L1", new LegacyTarget("agent-L1", "xoxb-l1", "secret-l1", null),
                    "C_L2", new LegacyTarget("agent-L2", "xoxb-l2", "secret-l2", null)));

            var resolved = router.resolveLegacyDefaultForDm("hello", "secret-l2");
            assertNotNull(resolved);
            assertEquals("agent-L2", resolved.target().getTargetId());
            assertEquals("xoxb-l2", resolved.botToken());
            assertNull(router.resolveLegacyDefaultForDm("hello", "secret-a"), "an integration's secret selects no legacy DM");
            assertNull(router.resolveLegacyDefaultForDm("help", "secret-l2"));
        }

        @Test
        @DisplayName("secretsEqual: equal non-blank secrets only")
        void secretsEqual() {
            assertTrue(ChannelTargetRouter.secretsEqual("s", "s"));
            assertFalse(ChannelTargetRouter.secretsEqual("s", "t"));
            assertFalse(ChannelTargetRouter.secretsEqual(null, null));
            assertFalse(ChannelTargetRouter.secretsEqual(" ", " "));
        }
    }

    // ─── getBotToken ────────────────────────────────────────────────────

    @Nested
    @DisplayName("getBotToken")
    class GetBotToken {

        @Test
        @DisplayName("integration with botToken → returns token")
        void integrationBotToken() throws Exception {
            var integration = createIntegration("default", List.of(), Map.of("botToken", "xoxb-123", "channelId", "C1"));
            setField(router, "integrationMap", Map.of("slack:C1", integration));

            assertEquals("xoxb-123", router.getBotToken("slack", "C1"));
        }

        @Test
        @DisplayName("integration with blank botToken → falls to legacy")
        void integrationBlankToken() throws Exception {
            var integration = createIntegration("default", List.of(), Map.of("botToken", "   ", "channelId", "C1"));
            setField(router, "integrationMap", Map.of("slack:C1", integration));

            var legacyMap = Map.of("C1", new LegacyTarget("agent1", "legacy-token", null, null));
            setField(router, "legacyMap", legacyMap);

            assertEquals("legacy-token", router.getBotToken("slack", "C1"));
        }

        @Test
        @DisplayName("integration with null platformConfig → falls to legacy")
        void integrationNullPlatformConfig() throws Exception {
            var integration = createIntegration("default", List.of(), null);
            // Need a working integrationMap key
            setField(router, "integrationMap", Map.of("slack:C1", integration));

            var legacyMap = Map.of("C1", new LegacyTarget("agent1", "legacy-token", null, null));
            setField(router, "legacyMap", legacyMap);

            assertEquals("legacy-token", router.getBotToken("slack", "C1"));
        }

        @Test
        @DisplayName("no integration, Slack, legacy has null token → null")
        void legacyNullToken() throws Exception {
            var legacyMap = Map.of("C1", new LegacyTarget("agent1", null, null, null));
            setField(router, "legacyMap", legacyMap);

            assertNull(router.getBotToken("slack", "C1"));
        }

        @Test
        @DisplayName("no integration, non-Slack → null")
        void nonSlackNull() {
            assertNull(router.getBotToken("teams", "C1"));
        }
    }

    // ─── bot token of a DM (no integration owns the channel) ───────────

    @Nested
    @DisplayName("bot token for a DM")
    class BotTokenForDm {

        private ChannelIntegrationConfiguration app(String name, String agentId, Map<String, String> platform) {
            var target = createTarget("default", List.of());
            target.setTargetId(agentId);
            var integration = createIntegration("default", List.of(target), platform);
            integration.setName(name);
            return integration;
        }

        @Test
        @DisplayName("getBotTokenForSigner: the named integration's token, not another's")
        void signerByIntegrationName() throws Exception {
            var a = app("app-a", "agent-a", Map.of("botToken", "xoxb-a"));
            var b = app("app-b", "agent-b", Map.of("botToken", "xoxb-b"));
            setField(router, "integrationMap", Map.of("slack:C1", a, "slack:C2", b));

            assertEquals("xoxb-b", router.getBotTokenForSigner("slack", "app-b", "any"));
            assertEquals("xoxb-a", router.getBotTokenForSigner("slack", "app-a", null));
            assertNull(router.getBotTokenForSigner("slack", "unknown", "any"));
        }

        @Test
        @DisplayName("getBotTokenForSigner: a legacy connector is found by the secret that signed")
        void signerByLegacySecret() throws Exception {
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent1", "xoxb-l1", "secret-1", null),
                    "C2", new LegacyTarget("agent2", "xoxb-l2", "secret-2", null)));

            assertEquals("xoxb-l2", router.getBotTokenForSigner("slack", null, "secret-2"));
            assertNull(router.getBotTokenForSigner("slack", null, "secret-unknown"));
            assertNull(router.getBotTokenForSigner("slack", null, null));
            assertNull(router.getBotTokenForSigner("teams", null, "secret-2"));
        }

        @Test
        @DisplayName("getBotTokenForSigner: an integration without a token, or without platform config, gives none")
        void signerWithoutToken() throws Exception {
            setField(router, "integrationMap", Map.of("slack:C1", app("no-token", "agent-a", Map.of()),
                    "slack:C2", app("no-config", "agent-b", null)));

            assertNull(router.getBotTokenForSigner("slack", "no-token", "x"));
            assertNull(router.getBotTokenForSigner("slack", "no-config", "x"));
        }

        @Test
        @DisplayName("getBotTokenForTarget: the one app serving the agent")
        void targetServedByOneApp() throws Exception {
            setField(router, "integrationMap", Map.of(
                    "slack:C1", app("app-a", "agent-a", Map.of("botToken", "xoxb-a")),
                    "slack:C2", app("app-b", "agent-b", Map.of("botToken", "xoxb-b"))));

            assertEquals("xoxb-b", router.getBotTokenForTarget("slack", "agent-b", "T1"));
            assertNull(router.getBotTokenForTarget("slack", "agent-unknown", "T1"));
            assertNull(router.getBotTokenForTarget("slack", null, "T1"));
        }

        @Test
        @DisplayName("getBotTokenForTarget: two apps serving the agent with different tokens is ambiguous — none")
        void targetServedByTwoApps() throws Exception {
            setField(router, "integrationMap", Map.of(
                    "slack:C1", app("app-a", "shared-agent", Map.of("botToken", "xoxb-a")),
                    "slack:C2", app("app-b", "shared-agent", Map.of("botToken", "xoxb-b"))));

            assertNull(router.getBotTokenForTarget("slack", "shared-agent", "T1"));
        }

        @Test
        @DisplayName("getBotTokenForTarget: the user's workspace tells two apps apart; one integration over many channels is one token")
        void targetNarrowedByWorkspace() throws Exception {
            var teamOne = app("app-a", "shared-agent", Map.of("botToken", "xoxb-a", "teamId", "T1"));
            var teamTwo = app("app-b", "shared-agent", Map.of("botToken", "xoxb-b", "teamId", "T2"));
            // The same integration is registered once per channel it covers.
            setField(router, "integrationMap", Map.of("slack:C1", teamOne, "slack:C3", teamOne, "slack:C2", teamTwo));

            assertEquals("xoxb-a", router.getBotTokenForTarget("slack", "shared-agent", "T1"));
            assertEquals("xoxb-b", router.getBotTokenForTarget("slack", "shared-agent", "T2"));
            assertNull(router.getBotTokenForTarget("slack", "shared-agent", null),
                    "without a workspace both apps qualify: ambiguous");
        }

        @Test
        @DisplayName("getBotTokenForTarget: a legacy connector for the agent counts")
        void targetServedByLegacyConnector() throws Exception {
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent-l", "xoxb-l", "secret", null)));

            assertEquals("xoxb-l", router.getBotTokenForTarget("slack", "agent-l", null));
        }

        @Test
        @DisplayName("getBotTokenForTarget: a legacy connector with a group serves the group, not its agentId")
        void legacyConnectorWithAGroupServesTheGroup() throws Exception {
            setField(router, "integrationMap", Map.of("slack:C2", app("app-b", "agent-a", Map.of("botToken", "xoxb-b"))));
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent-a", "xoxb-l", "secret", "group-g")));

            assertEquals("xoxb-b", router.getBotTokenForTarget("slack", "agent-a", null),
                    "the connector routes to its group, so it does not compete for the agent");
            assertEquals("xoxb-l", router.getBotTokenForTarget("slack", "group-g", null),
                    "the group keeps its genuine match");
        }

        /**
         * S5: the app without a usable token was skipped, so the other app's token
         * became "unambiguous" — and an approval outcome for app A's DM went out with
         * app B's token.
         */
        @Test
        @DisplayName("getBotTokenForTarget: a serving app without a usable token is a candidate too — ambiguous, none")
        void tokenlessCandidateMakesItAmbiguous() throws Exception {
            setField(router, "integrationMap", Map.of(
                    "slack:C1", app("app-a", "shared-agent", Map.of()),
                    "slack:C2", app("app-b", "shared-agent", Map.of("botToken", "xoxb-b"))));

            assertNull(router.getBotTokenForTarget("slack", "shared-agent", "T1"));
        }

        @Test
        @DisplayName("getBotTokenForTarget: a tokenless legacy connector serving the agent makes it ambiguous as well")
        void tokenlessLegacyCandidateMakesItAmbiguous() throws Exception {
            setField(router, "integrationMap", Map.of("slack:C2", app("app-b", "shared-agent", Map.of("botToken", "xoxb-b"))));
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("shared-agent", null, "secret", null)));

            assertNull(router.getBotTokenForTarget("slack", "shared-agent", null));
        }

        @Test
        @DisplayName("getBotTokenForTarget: two integrations holding the same token are one app")
        void sameTokenIsOneApp() throws Exception {
            setField(router, "integrationMap", Map.of(
                    "slack:C1", app("app-a", "shared-agent", Map.of("botToken", "xoxb-same")),
                    "slack:C2", app("app-a-copy", "shared-agent", Map.of("botToken", "xoxb-same"))));

            assertEquals("xoxb-same", router.getBotTokenForTarget("slack", "shared-agent", "T1"));
        }

        /**
         * S6: one distributed app — one signing secret, a bot token per workspace.
         * {@code sorted().findFirst()} answered a W2 DM with W1's token.
         */
        @Test
        @DisplayName("getBotTokenForSigner: legacy connectors sharing the secret with different tokens — none")
        void legacySecretSharedByTwoTokens() throws Exception {
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent1", "xoxb-w1", "secret-app", null),
                    "C2", new LegacyTarget("agent2", "xoxb-w2", "secret-app", null)));

            assertNull(router.getBotTokenForSigner("slack", null, "secret-app"));
        }

        @Test
        @DisplayName("getBotTokenForSigner: legacy connectors sharing the secret and the token — that token")
        void legacySecretSharedWithOneToken() throws Exception {
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent1", "xoxb-one", "secret-app", null),
                    "C2", new LegacyTarget("agent2", "xoxb-one", "secret-app", null)));

            assertEquals("xoxb-one", router.getBotTokenForSigner("slack", null, "secret-app"));
        }

        @Test
        @DisplayName("getBotTokenForSigner: a tokenless connector holding the secret makes it ambiguous")
        void legacySecretWithATokenlessConnector() throws Exception {
            setField(router, "legacyMap", Map.of("C1", new LegacyTarget("agent1", null, "secret-app", null),
                    "C2", new LegacyTarget("agent2", "xoxb-two", "secret-app", null)));

            assertNull(router.getBotTokenForSigner("slack", null, "secret-app"));
        }

        @Test
        @DisplayName("signerKeyOf / getBotTokenForSignerKey: the recorded app, and only that app, answers")
        void signerKeyRoundTrip() throws Exception {
            var a = app("app-a", "shared-agent", Map.of("botToken", "xoxb-a"));
            var b = app("app-b", "shared-agent", Map.of("botToken", "xoxb-b"));
            setField(router, "integrationMap", Map.of("slack:C1", a, "slack:C2", b));
            setField(router, "legacyMap", Map.of("C9", new LegacyTarget("agent-l", "xoxb-l", "secret-l", null)));

            String keyA = router.signerKeyOf(new ResolvedTarget(null, null, a, null, null));
            assertEquals("integration:app-a", keyA);
            assertEquals("xoxb-a", router.getBotTokenForSignerKey("slack", keyA));
            assertEquals("xoxb-b", router.getBotTokenForSignerKey("slack", "integration:app-b"));

            String legacyKey = router.signerKeyOf(new ResolvedTarget(null, null, null, "xoxb-l", "secret-l"));
            assertEquals("legacy:C9", legacyKey);
            assertEquals("xoxb-l", router.getBotTokenForSignerKey("slack", legacyKey));

            assertNull(router.getBotTokenForSignerKey("slack", "integration:renamed-away"));
            assertNull(router.getBotTokenForSignerKey("slack", "legacy:C-gone"));
            assertNull(router.getBotTokenForSignerKey("slack", "something-else"));
            assertNull(router.getBotTokenForSignerKey("slack", null));
            assertNull(router.signerKeyOf(null));
            assertNull(router.signerKeyOf(new ResolvedTarget(null, null, null, "xoxb-unknown", "secret-l")));
        }

        @Test
        @DisplayName("getBotTokenForSignerKey: the recorded app without a usable token now gives none")
        void signerKeyWithoutToken() throws Exception {
            setField(router, "integrationMap", Map.of("slack:C1", app("app-a", "agent-a", Map.of())));

            assertNull(router.getBotTokenForSignerKey("slack", "integration:app-a"));
        }
    }

    // ─── hasAnyChannels ─────────────────────────────────────────────────

    @Nested
    @DisplayName("hasAnyChannels")
    class HasAnyChannels {

        @Test
        @DisplayName("Slack with integration → true")
        void slackWithIntegration() throws Exception {
            var integration = createIntegration("default", List.of(), Map.of("channelId", "C1"));
            setField(router, "integrationMap", Map.of("slack:C1", integration));

            assertTrue(router.hasAnyChannels("slack"));
        }

        @Test
        @DisplayName("Slack without integration but with legacy → true")
        void slackWithLegacy() throws Exception {
            var legacyMap = Map.of("C1", new LegacyTarget("agent1", "token", "secret", null));
            setField(router, "legacyMap", legacyMap);

            assertTrue(router.hasAnyChannels("slack"));
        }

        @Test
        @DisplayName("Slack with neither → false")
        void slackWithNeither() {
            assertFalse(router.hasAnyChannels("slack"));
        }

        @Test
        @DisplayName("non-Slack with integration → true")
        void nonSlackWithIntegration() throws Exception {
            var integration = createIntegration("default", List.of(), Map.of("channelId", "C1"));
            integration.setChannelType("teams");
            setField(router, "integrationMap", Map.of("teams:C1", integration));

            assertTrue(router.hasAnyChannels("teams"));
        }

        @Test
        @DisplayName("non-Slack without integration → false")
        void nonSlackWithout() {
            assertFalse(router.hasAnyChannels("teams"));
        }

        @Test
        @DisplayName("null channel type → false")
        void nullType() {
            assertFalse(router.hasAnyChannels(null));
        }
    }

    // ─── getIntegrationByName — ambiguity refusal (Finding C) ─────────────

    @Nested
    @DisplayName("getIntegrationByName — non-unique display name")
    class GetIntegrationByNameAmbiguity {

        private ChannelIntegrationConfiguration named(String channelId, String name, String secret) {
            var cfg = new ChannelIntegrationConfiguration();
            cfg.setName(name);
            cfg.setChannelType("slack");
            var pc = new HashMap<String, String>();
            pc.put("channelId", channelId);
            pc.put("signingSecret", secret);
            cfg.setPlatformConfig(pc);
            return cfg;
        }

        @Test
        @DisplayName("unique name resolves")
        void uniqueNameResolves() throws Exception {
            setField(router, "integrationMap", Map.of(
                    "slack:C_VICTIM", named("C_VICTIM", "Support Hub", "victim-secret")));
            var resolved = router.getIntegrationByName("slack", "Support Hub");
            assertTrue(resolved.isPresent());
            assertEquals("victim-secret", resolved.get().getPlatformConfig().get("signingSecret"));
        }

        @Test
        @DisplayName("two integrations sharing a name → refuse (empty), so an attacker "
                + "cannot bind a decision to the victim by copying its name")
        void duplicateNameRefused() throws Exception {
            // Victim integration and an attacker's integration (different channel, its own
            // secret) both named "Support Hub".
            setField(router, "integrationMap", new LinkedHashMap<>(Map.of(
                    "slack:C_VICTIM", named("C_VICTIM", "Support Hub", "victim-secret"),
                    "slack:C_ATTACKER", named("C_ATTACKER", "Support Hub", "attacker-secret"))));

            var resolved = router.getIntegrationByName("slack", "Support Hub");

            assertTrue(resolved.isEmpty(),
                    "an ambiguous name must resolve to no integration (fail-closed), never to either one");
        }

        @Test
        @DisplayName("resource ids: the resolved integration names its descriptor, a name lists every integration carrying it, "
                + "and an object the router did not hand out has none")
        void resourceIds() throws Exception {
            var victim = named("C_VICTIM", "Support Hub", "victim-secret");
            var attacker = named("C_ATTACKER", "Support Hub", "attacker-secret");
            var other = named("C_OTHER", "Other", "other-secret");
            setField(router, "integrationMap", new LinkedHashMap<>(Map.of("slack:C_VICTIM", victim, "slack:C_ATTACKER", attacker,
                    "slack:C_OTHER", other)));
            var ids = new IdentityHashMap<ChannelIntegrationConfiguration, String>();
            ids.put(victim, "id-victim");
            ids.put(attacker, "id-attacker");
            ids.put(other, "id-other");
            setField(router, "resourceIds", ids);

            assertEquals(Optional.of("id-other"), router.resourceIdOf(router.getIntegrationByName("slack", "Other").orElseThrow()));
            assertEquals(Set.of("id-victim", "id-attacker"), Set.copyOf(router.resourceIdsByName("slack", "Support Hub")));
            assertEquals(List.of(), router.resourceIdsByName("slack", "Nobody"));
            assertEquals(Optional.empty(), router.resourceIdOf(named("C_OTHER", "Other", "other-secret")),
                    "an equal-looking copy is not the router's object");
        }
    }

    // ─── getSigningSecrets with data ─────────────────────────────────────

    @Nested
    @DisplayName("getSigningSecrets — with data")
    class GetSigningSecretsWithData {

        @Test
        @DisplayName("Slack signing secrets returned")
        void slackSecrets() throws Exception {
            setField(router, "signingSecretsByType", Map.of("slack", Set.of("sec1", "sec2")));
            var secrets = router.getSigningSecrets("SLACK");
            assertEquals(2, secrets.size());
            assertTrue(secrets.contains("sec1"));
        }
    }

    @Test
    @DisplayName("isServedByLegacyConnector never answers from a cached integration")
    void legacyOnlyOwnership() throws Exception {
        setField(router, "integrationMap", Map.of("slack:C0INT", new ChannelIntegrationConfiguration()));

        assertFalse(router.isServedByLegacyConnector("slack", "C0INT"));
        assertFalse(router.isServedByLegacyConnector("slack", " "));
        assertTrue(router.isChannelOwned("slack", "C0INT"));
    }
}
