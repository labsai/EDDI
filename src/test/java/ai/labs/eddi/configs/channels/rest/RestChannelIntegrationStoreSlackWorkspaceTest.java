/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.channels.rest;

import ai.labs.eddi.configs.channels.IChannelIntegrationStore;
import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore.LegacyConnector;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.serialization.IDescriptorStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChannelTypeRegistry;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.slack.SlackConfig;
import ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.SingleRecordReads;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B-d2: SlackWorkspaceVerifier honours a declared teamId when the integration's
 * bot token belongs to that workspace, but the editor also chooses the token,
 * and a vault reference is only a name. Declaring another integration's
 * workspace, or naming its token reference, needs edit access to it.
 */
@DisplayName("Slack integrations — a workspace or token reference of an integration you cannot edit is refused")
class RestChannelIntegrationStoreSlackWorkspaceTest {

    private static final String VICTIM_ID = "aabbccddeeff112233445566";
    private static final String MALLORY_ID = "ddeeff001122334455667788";

    private IChannelIntegrationStore channelStore;
    private IDocumentDescriptorStore descriptorStore;
    private ResourceAccessGuard accessGuard;
    private DocumentDescriptor victimDescriptor;
    private RestChannelIntegrationStore sut;

    @BeforeEach
    void setUp() throws Exception {
        channelStore = mock(IChannelIntegrationStore.class);
        descriptorStore = mock(IDocumentDescriptorStore.class);
        victimDescriptor = new DocumentDescriptor();
        victimDescriptor.setResource(URI.create("eddi://ai.labs.channel/channelstore/channels/" + VICTIM_ID + "?version=1"));
        when(descriptorStore.readDescriptors(eq("ai.labs.channel"), eq(""), eq(0), eq(IDescriptorStore.NO_LIMIT), eq(false)))
                .thenReturn(List.of(victimDescriptor));
        var victim = slack("victim", "CVICTIM01", "TVICTIM01", "${vault:slack-bot-token}");
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(victim);
        when(channelStore.create(any())).thenReturn(new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return "ccddee00112233445566aabb";
            }

            @Override
            public Integer getVersion() {
                return 1;
            }
        });
        accessGuard = mock(ResourceAccessGuard.class);
        var credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.validateForSave(any(), anyMap())).thenReturn(List.of());
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, null, null, ChannelTypeRegistry.builtIns(),
                credentials);
    }

    private static ChannelIntegrationConfiguration slack(String name, String channelId, String teamId, String botToken) {
        var cfg = new ChannelIntegrationConfiguration();
        cfg.setName(name);
        cfg.setChannelType("slack");
        Map<String, String> pc = new HashMap<>();
        pc.put("channelId", channelId);
        pc.put("signingSecret", "${vault:" + name + "-signing}");
        if (teamId != null) {
            pc.put("teamId", teamId);
        }
        if (botToken != null) {
            pc.put("botToken", botToken);
        }
        cfg.setPlatformConfig(pc);
        var target = new ChannelTarget();
        target.setName("default");
        target.setTargetId("agent-abc");
        target.setType(ChannelTarget.TargetType.AGENT);
        cfg.setTargets(List.of(target));
        cfg.setDefaultTargetName("default");
        return cfg;
    }

    private SlackWorkspaceVerifier slackSays(Map<String, String> workspaceOfToken) {
        var verifier = mock(SlackWorkspaceVerifier.class);
        when(verifier.workspaceOf(any())).thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null));
        workspaceOfToken.forEach((token, team) -> when(verifier.workspaceOf(token)).thenReturn(team == null
                ? new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.UNAVAILABLE, null)
                : new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, team)));
        sut.slackWorkspaceVerifier = verifier;
        return verifier;
    }

    @Test
    @DisplayName("an integration that declares no workspace is covered by the workspace of its token, on either side: 400")
    void workspaceOfTheTokenCounts() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        // The stored integration declares nothing; its token belongs to TVICTIM01.
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "xoxb-victim"));
        var verifier = slackSays(Map.of("xoxb-victim", "TVICTIM01", "xoxb-mallory", "TVICTIM01"));

        assertThrows(BadRequestException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", null, "xoxb-mallory")));
        assertThrows(BadRequestException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", "TVICTIM01", "xoxb-mallory")));
        verify(channelStore, never()).create(any());

        // Another workspace is nobody else's business.
        assertEquals(201, sut.createChannel(slack("elsewhere", "CELSE01", "TOTHER01", "xoxb-elsewhere")).getStatus());
        // Only the stored integration is looked up, never the one being saved.
        verify(verifier, never()).workspaceOf("xoxb-mallory");
        verify(verifier, never()).workspaceOf("xoxb-elsewhere");
    }

    @Test
    @DisplayName("somebody who is no administrator gets the same hint whatever the token is, and Slack and the vault are not asked")
    void hintWithoutLookingAtTheToken() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        var secrets = secretsBehindTheHostCheck(null);
        Map<String, String> answers = new HashMap<>();
        answers.put("xoxb-unanswered", null);
        answers.put("xoxb-good", "TFRESH01");
        var verifier = slackSays(answers);

        for (String token : List.of("xoxb-good", "xoxb-refused", "xoxb-unanswered", "${vault:some-secret}")) {
            var response = sut.createChannel(slack("fresh", "CFRESH01", null, token));

            assertEquals(201, response.getStatus(), token);
            assertEquals("slack-workspace-from-token", response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER), token);
            assertEquals(Map.of("warnings", List.of(RestChannelIntegrationStore.SLACK_WORKSPACE_FROM_TOKEN)), response.getEntity(), token);
        }
        verify(verifier, never()).workspaceOf(any());
        verify(secrets, never()).resolveValue(any(), any());

        assertNull(sut.createChannel(slack("fresh", "CFRESH01", "TFRESH01", "xoxb-good"))
                .getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER), "a named workspace needs no hint");
    }

    @Test
    @DisplayName("a new workspace that has to be compared is asked for (400), whatever the token is, and Slack is not asked")
    void teamIdIsAskedForWhenItIsNeeded() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        Map<String, String> answers = new HashMap<>();
        answers.put("xoxb-unanswered", null);
        answers.put("xoxb-elsewhere", "TOTHER01");
        var verifier = slackSays(answers);

        for (String token : List.of("xoxb-elsewhere", "xoxb-refused", "xoxb-unanswered", "${vault:some-secret}")) {
            var refused = assertThrows(BadRequestException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", null, token)));
            assertEquals(RestChannelIntegrationStore.SLACK_TEAM_ID_NEEDED, refused.getMessage(), token);
            assertEquals(Map.of("error", "SLACK_TEAM_ID_NEEDED", "message", RestChannelIntegrationStore.SLACK_TEAM_ID_NEEDED),
                    refused.getResponse().getEntity(), "what the Manager goes by");
        }
        verify(verifier, never()).workspaceOf(any());
        verify(channelStore, never()).create(any());

        // Nothing there that serves a workspace: nothing to ask for.
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, null));
        assertEquals(201, sut.createChannel(slack("mallory", "CMALLORY01", null, "xoxb-elsewhere")).getStatus());
    }

    @Test
    @DisplayName("an edit that leaves the token and the missing workspace as stored is saved; one that changes the token or the signing secret is asked for the id")
    void ordinaryEditIsNotAskedForTheTeamId() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("sales", "CSALES01", null, "${vault:sales-bot}"));
        var verifier = slackSays(Map.of());

        var renamed = signedWith(slack("sales two", "CSALES01", null, "${vault:sales-bot}"), "${vault:sales-signing}");
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, renamed));
        verify(channelStore).update(eq(MALLORY_ID), eq(1), any());

        assertThrows(BadRequestException.class,
                () -> sut.updateChannel(MALLORY_ID, 1, null, slack("sales", "CSALES01", null, "${vault:another-bot}")));
        var signedByAnother = signedWith(slack("sales", "CSALES01", null, "${vault:sales-bot}"), "${vault:another-signing}");
        assertEquals(RestChannelIntegrationStore.SLACK_TEAM_ID_NEEDED,
                assertThrows(BadRequestException.class, () -> sut.updateChannel(MALLORY_ID, 1, null, signedByAnother)).getMessage());
        // The rule for another integration's references holds for every edit.
        assertThrows(BadRequestException.class,
                () -> sut.updateChannel(MALLORY_ID, 1, null, slack("sales", "CSALES01", null, "${vault:slack-bot-token}")));
        verify(channelStore, times(1)).update(any(), any(), any());
        verify(verifier, never()).workspaceOf(any());
    }

    @Test
    @DisplayName("when Slack cannot be asked and the answer is needed, the save is refused for now: 503, nothing stored")
    void slackUnavailableRefusesForNow() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "xoxb-victim"));
        Map<String, String> answers = new HashMap<>();
        answers.put("xoxb-victim", null);
        slackSays(answers);

        assertThrows(ServiceUnavailableException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", "TMALLORY01", "xoxb-mallory")));

        verify(channelStore, never()).create(any());
    }

    private SecretResolver secretsBehindTheHostCheck(RuntimeException hostCheckThrows) {
        var secrets = mock(SecretResolver.class);
        // As the real one: the check sees the record, and then the value is read.
        when(secrets.resolveWithBinding(any(), any(), any())).thenAnswer(inv -> {
            Consumer<SecretMetadata> check = inv.getArgument(2);
            if (check != null) {
                check.accept(mock(SecretMetadata.class));
            }
            return new SecretResolver.BoundValue("xoxb-resolved", null);
        });
        var credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.validateForSave(any(), anyMap())).thenReturn(List.of());
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, secrets, null, ChannelTypeRegistry.builtIns(),
                credentials);
        sut.vaultHostAllowlist = mock(VaultHostAllowlist.class);
        if (hostCheckThrows != null) {
            doThrow(hostCheckThrows).when(sut.vaultHostAllowlist).requireAllowed(any(), any(SecretMetadata.class), any(), any());
        }
        sut.slackConfig = mock(SlackConfig.class);
        when(sut.slackConfig.getApiBaseUrl()).thenReturn("https://slack.com/api");
        return secrets;
    }

    @Test
    @DisplayName("a token whose secret may not be sent to Slack is neither resolved nor sent when its workspace is looked up")
    void hostsAreCheckedBeforeTheTokenIsUsed() throws Exception {
        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        var secrets = secretsBehindTheHostCheck(new VaultHostAllowlist.HostRefusedException("allowedHosts does not list slack.com"));
        var verifier = slackSays(Map.of("xoxb-resolved", "TFRESH01"));

        var response = sut.createChannel(slack("fresh", "CFRESH01", null, "${vault:other-key}"));

        assertEquals(RestChannelIntegrationStore.WARNING_SLACK_WORKSPACE_UNCONFIRMED,
                response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
        verify(secrets, never()).resolveValue(any(), any());
        verify(verifier, never()).workspaceOf(any());

        // Allowed: resolved, asked and confirmed.
        secrets = secretsBehindTheHostCheck(null);
        slackSays(Map.of("xoxb-resolved", "TFRESH01"));
        assertNull(sut.createChannel(slack("fresh", "CFRESH01", null, "${vault:other-key}"))
                .getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
        verify(secrets, atLeastOnce()).resolveWithBinding(any(), any(), any());
        verify(sut.vaultHostAllowlist, atLeastOnce()).requireAllowed(eq("${vault:other-key}"), any(SecretMetadata.class), eq("https://slack.com/api"),
                any());
    }

    @Test
    @DisplayName("the hosts checked are those of the record the token is read from: a secret narrowed in between is not sent to Slack")
    void hostsAndTokenComeFromOneRead() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "${vault:slack-bot-token}"));
        var provider = mock(ISecretProvider.class);
        when(provider.isAvailable()).thenReturn(true);
        var open = metadataWithHosts(null);
        // Restricted to another host since the list was last read.
        var narrowed = metadataWithHosts(List.of("api.example.com"));
        when(provider.getMetadata(any())).thenReturn(open);
        doAnswer(inv -> {
            Consumer<SecretMetadata> check = inv.getArgument(1);
            if (check != null) {
                check.accept(narrowed);
            }
            return new ISecretProvider.ResolvedSecret("xoxb-victim", narrowed);
        }).when(provider).resolveWithMetadata(any(), any());
        var secrets = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        secrets.init();
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, secrets, null, ChannelTypeRegistry.builtIns(), null);
        sut.vaultHostAllowlist = new VaultHostAllowlist(provider);
        sut.slackConfig = mock(SlackConfig.class);
        when(sut.slackConfig.getApiBaseUrl()).thenReturn("https://slack.com/api");
        var verifier = slackSays(Map.of("xoxb-victim", "TVICTIM01"));

        assertEquals(201, sut.createChannel(slack("mallory", "CMALLORY01", "TMALLORY01", "xoxb-mallory")).getStatus(),
                "a token that may not be sent gives no workspace");
        verify(verifier, never()).workspaceOf(any());
    }

    private static SecretMetadata metadataWithHosts(List<String> hosts) {
        var metadata = mock(SecretMetadata.class);
        when(metadata.allowedHosts()).thenReturn(hosts);
        return metadata;
    }

    @Test
    @DisplayName("an edit that leaves the workspace settings as they are does not need another integration's token; one that changes them does")
    void ordinaryEditDoesNotNeedAnothersToken() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "xoxb-victim"));
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("sales", "CSALES01", "TSALES01", "${vault:sales-bot}"));
        Map<String, String> answers = new HashMap<>();
        answers.put("xoxb-victim", null);
        var verifier = slackSays(answers);

        var renamed = signedWith(slack("sales two", "CSALES02", "TSALES01", "${vault:sales-bot}"), "${vault:sales-signing}");
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, renamed));
        verify(verifier, never()).workspaceOf(any());

        for (var changed : List.of(slack("sales", "CSALES01", "TELSE01", "${vault:sales-bot}"),
                slack("sales", "CSALES01", "TSALES01", "${vault:another-bot}"),
                signedWith(slack("sales", "CSALES01", "TSALES01", "${vault:sales-bot}"), "${vault:another-signing}"))) {
            assertThrows(ServiceUnavailableException.class, () -> sut.updateChannel(MALLORY_ID, 1, null, changed));
        }
        // A workspace the other one declares, and its references, are compared with
        // every
        // save.
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", "TSALES01", "xoxb-victim"));
        assertThrows(BadRequestException.class, () -> sut.updateChannel(MALLORY_ID, 1, null, renamed));
        verify(channelStore, times(1)).update(any(), any(), any());
    }

    @Test
    @DisplayName("hosts that cannot be read are no answer about the workspace: 503, nothing stored, nothing resolved")
    void unreadableHostsRefuseForNow() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "${vault:slack-bot-token}"));
        var secrets = secretsBehindTheHostCheck(new VaultHostAllowlist.HostNotAllowedException("vault unreadable"));
        slackSays(Map.of("xoxb-resolved", "TFRESH01"));

        assertThrows(ServiceUnavailableException.class,
                () -> sut.createChannel(slack("mallory", "CMALLORY01", "TMALLORY01", "${vault:mallory-bot}")));

        verify(channelStore, never()).create(any());
        verify(secrets, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("another integration's token that cannot be read now is no answer (503, nothing stored); one that never resolves blocks nobody")
    void unreadableTokenRefusesForNow() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(VICTIM_ID, 1)).thenReturn(slack("victim", "CVICTIM01", null, "${vault:slack-bot-token}"));
        Map<String, String> values = new HashMap<>(Map.of("mallory-bot", "xoxb-mallory", "other", "xoxb-other"));
        Set<String> unreadable = new HashSet<>(Set.of("slack-bot-token"));
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, vaultWith(values, unreadable), null,
                ChannelTypeRegistry.builtIns(), null);
        slackSays(Map.of());
        var mine = slack("mallory", "CMALLORY01", "TMALLORY01", "${vault:mallory-bot}");
        assertThrows(ServiceUnavailableException.class, () -> sut.createChannel(mine));

        verify(channelStore, never()).create(any());

        unreadable.clear();
        assertEquals(201, sut.createChannel(mine).getStatus(), "no such secret");
        // Read, but no token: also when the value names a secret that cannot be read,
        // or itself.
        unreadable.add("other");
        for (String value : List.of("${vault:other}", "${vault:slack-bot-token}")) {
            values.put("slack-bot-token", value);
            assertEquals(201, sut.createChannel(mine).getStatus(), value);
        }
    }

    /**
     * The real resolver over a vault with {@code values}, in which the
     * {@code unreadable} secrets exist but cannot be read.
     */
    private static SecretResolver vaultWith(Map<String, String> values, Set<String> unreadable) throws Exception {
        var provider = mock(ISecretProvider.class);
        SingleRecordReads.composedFrom(provider);
        when(provider.isAvailable()).thenReturn(true);
        doAnswer(inv -> {
            String key = inv.<SecretReference>getArgument(0).keyName();
            if (unreadable.contains(key)) {
                throw new ISecretProvider.SecretProviderException("vault down");
            }
            if (!values.containsKey(key)) {
                throw new ISecretProvider.SecretNotFoundException(key);
            }
            return values.get(key);
        }).when(provider).resolve(any());
        doAnswer(inv -> {
            String key = inv.<SecretReference>getArgument(0).keyName();
            if (!unreadable.contains(key) && !values.containsKey(key)) {
                throw new ISecretProvider.SecretNotFoundException(key);
            }
            return new SecretMetadata("default", key, Instant.now(), null, null, "c", null, List.of("*"));
        }).when(provider).getMetadata(any());
        var secrets = new SecretResolver(provider, new SimpleMeterRegistry(), 5, 100, "enforce");
        secrets.init();
        return secrets;
    }

    @Test
    @DisplayName("an unreadable token does not stop a save that has nothing to compare: the administrator gets the warning")
    void unreadableTokenOnlyWarnsAfterASave() throws Exception {
        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        var secrets = secretsBehindTheHostCheck(null);
        slackSays(Map.of());
        when(secrets.resolveWithBinding(any(), any(), any())).thenThrow(new IllegalStateException("vault down"));

        var response = sut.createChannel(slack("fresh", "CFRESH01", null, "${vault:fresh-bot}"));

        assertEquals(201, response.getStatus());
        assertEquals(RestChannelIntegrationStore.WARNING_SLACK_WORKSPACE_UNCONFIRMED,
                response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
    }

    @Test
    @DisplayName("another spelling of the stored references is no change; other text around them is")
    void spellingOfAReferenceIsNoChange() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("sales", "CSALES01", null, "${vault:sales-bot}"));
        slackSays(Map.of());

        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null,
                signedWith(slack("sales", "CSALES01", null, "${vault:default/sales-bot}"), "${eddivault:sales-signing}")));
        verify(channelStore).update(eq(MALLORY_ID), eq(1), any());

        for (String changed : List.of("x${vault:sales-bot}", "${vault:other/sales-bot}")) {
            assertEquals(RestChannelIntegrationStore.SLACK_TEAM_ID_NEEDED, assertThrows(BadRequestException.class,
                    () -> sut.updateChannel(MALLORY_ID, 1, null, slack("sales", "CSALES01", null, changed))).getMessage(), changed);
        }
    }

    @Test
    @DisplayName("an integration without a workspace whose token Slack does not accept is saved, and the answer says what is missing")
    void unconfirmedWorkspaceIsSavedWithAWarning() throws Exception {
        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        slackSays(Map.of());

        var response = sut.createChannel(slack("fresh", "CFRESH01", null, "xoxb-not-yet-valid"));

        assertEquals(201, response.getStatus());
        assertEquals(RestChannelIntegrationStore.WARNING_SLACK_WORKSPACE_UNCONFIRMED,
                response.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
        assertTrue(String.valueOf(response.getEntity()).contains("platformConfig.botToken"), String.valueOf(response.getEntity()));

        // Declared, or confirmed by Slack: nothing to say.
        slackSays(Map.of("xoxb-good", "TFRESH01"));
        assertNull(sut.createChannel(slack("fresh2", "CFRESH02", null, "xoxb-good")).getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
    }

    @Test
    @DisplayName("a missing secret, a token Slack refuses, no answer from Slack and a failed lookup read the same")
    void unconfirmedWorkspaceReadsTheSameWhateverTheReason() throws Exception {
        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        Map<String, String> answers = new HashMap<>();
        answers.put("xoxb-unanswered", null);
        var verifier = slackSays(answers);
        when(verifier.workspaceOf("xoxb-failing")).thenThrow(new IllegalStateException("lookup failed"));

        var missing = sut.createChannel(slack("fresh", "CFRESH01", null, "${vault:no-such-secret}"));

        assertEquals(201, missing.getStatus());
        assertEquals(RestChannelIntegrationStore.WARNING_SLACK_WORKSPACE_UNCONFIRMED,
                missing.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER));
        for (String token : List.of("xoxb-refused", "xoxb-unanswered", "xoxb-failing")) {
            var other = sut.createChannel(slack("fresh", "CFRESH01", null, token));
            assertEquals(missing.getStatus(), other.getStatus(), token);
            assertEquals(missing.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER),
                    other.getHeaderString(RestChannelIntegrationStore.WARNINGS_HEADER), token);
            assertEquals(missing.getEntity(), other.getEntity(), token);
        }
    }

    @Test
    @DisplayName("declaring another integration's workspace without edit access to it: 400, nothing stored")
    void foreignWorkspaceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.createChannel(slack("mallory", "CMALLORY01", "TVICTIM01", "${vault:mallory-bot}")));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("naming another integration's bot-token reference without edit access to it: 400, nothing stored")
    void foreignTokenReferenceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertThrows(BadRequestException.class, () -> sut.createChannel(slack("mallory", "CMALLORY01", null, "${vault:slack-bot-token}")));
        verify(channelStore, never()).create(any());
    }

    /**
     * The vault resolves each of these to the victim's token: the legacy prefix,
     * the default tenant written out, and a reference inside a longer value (the
     * resolver expands references anywhere in it). The teamId is one no integration
     * declares, so only the token check can refuse them.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"${eddivault:slack-bot-token}", "${vault:default/slack-bot-token}", "${eddivault:default/slack-bot-token}",
            "${vault:empty-secret}${vault:slack-bot-token}", "xoxb-${vault:slack-bot-token}"})
    @DisplayName("another spelling of another integration's bot-token reference, without edit access to it: 400, nothing stored")
    void aliasOfForeignTokenReferenceRefused(String botToken) throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.createChannel(slack("mallory", "CMALLORY01", "TUNCLAIMED01", botToken)));

        assertTrue(refused.getMessage().contains("platformConfig.botToken"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    /**
     * The workspace and the token are ones no integration names, so only the
     * signing-secret check can refuse these.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"${vault:victim-signing}", "${eddivault:victim-signing}", "${vault:default/victim-signing}",
            "${eddivault:default/victim-signing}", "${vault:empty-secret}${vault:victim-signing}"})
    @DisplayName("any spelling of another integration's signing-secret reference, without edit access to it: 400, nothing stored")
    void foreignSigningSecretReferenceRefused(String signingSecret) throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.createChannel(signedWith(slack("mallory", "CMALLORY01", "TUNCLAIMED01", "${vault:mallory-bot}"), signingSecret)));

        assertTrue(refused.getMessage().contains("platformConfig.signingSecret"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("an update that names another integration's signing-secret reference without edit access to it: 400, nothing stored")
    void updateToForeignSigningSecretRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class, () -> sut.updateChannel(MALLORY_ID, 1, null,
                signedWith(slack("mallory", "CMALLORY01", "TUNCLAIMED01", "${vault:mallory-bot}"), "${vault:victim-signing}")));

        assertTrue(refused.getMessage().contains("platformConfig.signingSecret"), refused.getMessage());
        verify(channelStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("one team's several integrations of one Slack app share its signing secret, token and workspace, and are saved")
    void ownAppInAnotherChannelAllowed() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);

        assertDoesNotThrow(() -> sut.createChannel(
                signedWith(slack("victim-sales", "CVICTIM02", "TVICTIM01", "${vault:slack-bot-token}"), "${vault:victim-signing}")));
        verify(channelStore).create(any());
    }

    @Test
    @DisplayName("a signing-secret key of the same name in another tenant is another secret, and is saved")
    void sameSigningKeyNameOtherTenantAllowed() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertDoesNotThrow(() -> sut.createChannel(
                signedWith(slack("other", "COTHER01", "TOTHER01", "${vault:other-bot}"), "${vault:other/victim-signing}")));
        verify(channelStore).create(any());
    }

    private static ChannelIntegrationConfiguration approvedBy(String approver, String agentId) {
        var config = slack("sales", "CSALES01", "TSALES01", "${vault:sales-bot}");
        var settings = config.getPlatformConfig();
        settings.put("hitlApproverUserIds", approver);
        config.setPlatformConfig(settings);
        config.getTargets().get(0).setTargetId(agentId);
        return config;
    }

    private static ChannelIntegrationConfiguration with(ChannelIntegrationConfiguration config, String key, String value) {
        var settings = config.getPlatformConfig();
        settings.put(key, value);
        config.setPlatformConfig(settings);
        return config;
    }

    /** The integration is Alice's; the caller is a co-editor of it. */
    private void savedBy(String caller, ChannelIntegrationConfiguration stored) throws Exception {
        sut.approverAuthority = mock(ChannelApproverAuthority.class);
        when(accessGuard.ownerOf(MALLORY_ID)).thenReturn("alice");
        when(accessGuard.callerSpaces()).thenReturn(CallerSpaces.of(caller, Set.of()));
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(stored);
    }

    private void refusedAsNotTheOwner(ChannelIntegrationConfiguration config) throws Exception {
        assertThrows(ForbiddenException.class, () -> sut.updateChannel(MALLORY_ID, 1, null, config));
        verify(channelStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("a co-editor cannot change the approver list, whatever the targets are: agents it decides for need not be among them")
    void coEditorCannotChangeTheApproverList() throws Exception {
        savedBy("carol", approvedBy("U0OWNER", "agent-p"));
        // (a) the agent of a card already posted is taken out of the targets.
        refusedAsNotTheOwner(approvedBy("U0CAROL", "carols-agent"));
        // (b) an agent that only names the integration was never a target.
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(approvedBy("U0OWNER", "carols-agent"));
        refusedAsNotTheOwner(approvedBy("U0OWNER,U0CAROL", "carols-agent"));
        // Nor plant one where there is none, for the day the owner may edit the agent.
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("sales", "CSALES01", "TSALES01", "${vault:sales-bot}"));
        refusedAsNotTheOwner(approvedBy("U0CAROL", "carols-agent"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"signingSecret,carols-own-secret", "botToken,xoxb-carol", "teamId,TCAROL001"})
    @DisplayName("nor the app that vouches for the approvers, while there is a list")
    void coEditorCannotReplaceTheApp(String key, String value) throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        savedBy("carol", approvedBy("U0OWNER", "agent-p"));
        refusedAsNotTheOwner(with(approvedBy("U0OWNER", "agent-p"), key, value));
    }

    @Test
    @DisplayName("the owner may change the list; a co-editor may change everything else")
    void ownerChangesTheList() throws Exception {
        savedBy("alice", approvedBy("U0OWNER", "agent-p"));
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, approvedBy("U0OTHER", "agent-p")));

        savedBy("carol", approvedBy("U0OWNER,U0OTHER", "agent-p"));
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null,
                with(approvedBy("U0OTHER, U0OWNER", "agent-p"), "hitlApprovalChannel", "CAPPROVE1")));
    }

    @Test
    @DisplayName("the deployment default's list decides for every agent that names none: administrators only, not even its owner")
    void defaultIntegrationIsTheAdministrators() throws Exception {
        savedBy("alice", approvedBy("U0OWNER", "agent-p"));
        when(sut.approverAuthority.isDeploymentDefault(any())).thenReturn(true);
        refusedAsNotTheOwner(approvedBy("U0ALICE", "agent-p"));

        when(accessGuard.seesEverything()).thenReturn(true);
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, approvedBy("U0ALICE", "agent-p")));
    }

    @Test
    @DisplayName("a co-editor cannot add a target the list would decide for with the owner's right")
    void addedTarget() throws Exception {
        savedBy("carol", approvedBy("U0OWNER", "carols-agent"));
        when(sut.approverAuthority.ownerMayEdit(MALLORY_ID, "agent-p")).thenReturn(true);
        refusedAsNotTheOwner(approvedBy("U0OWNER", "agent-p"));

        when(accessGuard.hasAccess("agent-p", AccessLevel.EDIT)).thenReturn(true);
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, approvedBy("U0OWNER", "agent-p")));
    }

    @Test
    @DisplayName("a name that appoints approvers cannot be taken, by create, rename or duplicate; keeping it is fine")
    void reservedNames() throws Exception {
        savedBy("alice", slack("sales", "CSALES01", "TSALES01", "${vault:sales-bot}"));
        when(sut.approverAuthority.isNamedByOthers("ops-slack")).thenReturn(true);

        assertThrows(ForbiddenException.class, () -> sut.createChannel(slack("ops-slack", "COPS00001", "TOPS00001", "${vault:ops-bot}")));
        refusedAsNotTheOwner(slack("ops-slack", "CSALES01", "TSALES01", "${vault:sales-bot}"));
        when(sut.approverAuthority.isNamedByOthers("sales (copy)")).thenReturn(true);
        assertThrows(ForbiddenException.class, () -> sut.duplicateChannel(MALLORY_ID, 1));
        when(sut.approverAuthority.isNamedByOthers("free")).thenThrow(new IllegalStateException("store down"));
        assertThrows(ServiceUnavailableException.class, () -> sut.createChannel(slack("free", "CFREE0001", "TFREE0001", "${vault:free-bot}")));
        verify(channelStore, never()).create(any());

        savedBy("alice", slack("ops-slack", "COPS00001", "TOPS00001", "${vault:ops-bot}"));
        when(sut.approverAuthority.isNamedByOthers("ops-slack")).thenReturn(true);
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, slack("ops-slack", "COPS00002", "TOPS00001", "${vault:ops-bot}")));
    }

    @Test
    @DisplayName("a secret restricted to particular agents is checked when a save introduces it, not when it was there before")
    void restrictedSecretsAreCheckedWhenIntroduced() throws Exception {
        sut.spaceReferenceGuard = mock(SpaceReferenceGuard.class);
        doThrow(new ForbiddenException("restricted")).when(sut.spaceReferenceGuard)
                .requireNoAgentRestrictedSecrets(argThat(references -> String.valueOf(references).contains("corp-bot")), any());

        assertThrows(ForbiddenException.class, () -> sut.createChannel(slack("mine", "CMINE0001", "TMINE0001", "${vault:corp-bot}")));
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("mine", "CMINE0001", "TMINE0001", "${vault:my-bot}"));
        assertThrows(ForbiddenException.class,
                () -> sut.updateChannel(MALLORY_ID, 1, null, slack("mine", "CMINE0001", "TMINE0001", "${vault:corp-bot}")));
        when(channelStore.read(MALLORY_ID, 1)).thenReturn(slack("mine", "CMINE0001", "TMINE0001", "${vault:corp-bot}"));
        assertThrows(ForbiddenException.class, () -> sut.duplicateChannel(MALLORY_ID, 1));
        assertDoesNotThrow(() -> sut.updateChannel(MALLORY_ID, 1, null, slack("mine", "CMINE0002", "TMINE0001", "${eddivault:corp-bot}")));
    }

    /**
     * The other direction, for the startup migration: whom a connector shares its
     * Slack identity with although its owner may not edit it.
     */
    @Nested
    @DisplayName("a legacy connector compared with the integrations and the other connectors")
    class LegacyConnectorConflict {

        private static final String AGENT_ID = "ffeeddccbbaa998877665544";
        private static final String OTHER_AGENT_ID = "ffeeddccbbaa998877665533";

        private final Set<String> editable = new HashSet<>();
        private final List<LegacyConnector> others = new ArrayList<>();

        @BeforeEach
        void setUp() {
            slackSays(Map.of("xoxb-b", "TVICTIM01", "xoxb-legacy", "TVICTIM01", "xoxb-elsewhere", "TELSE0001"));
        }

        private LegacyConnector connector(String agentId, String channelId, String botToken, String signingSecret) {
            return new LegacyConnector(agentId, Map.of("channelId", channelId, "botToken", botToken, "signingSecret", signingSecret));
        }

        private String conflict(String channelId, String botToken, String signingSecret) {
            var mine = connector(AGENT_ID, channelId, botToken, signingSecret);
            others.add(mine);
            return sut.legacyConnectorConflict(mine, others, editable::contains).orElse("");
        }

        @Test
        @DisplayName("an integration's workspace, references and channel, unless the owner may edit it")
        void integration() {
            assertTrue(conflict("CATTACK01", "xoxb-b", "s").contains(VICTIM_ID), "its own app in the same workspace");
            assertTrue(conflict("CATTACK01", "${vault:slack-bot-token}", "s").contains(VICTIM_ID));
            assertTrue(conflict("CATTACK01", "xoxb-elsewhere", "${eddivault:default/victim-signing}").contains(VICTIM_ID));
            assertTrue(conflict("CVICTIM01", "xoxb-elsewhere", "s").contains(VICTIM_ID));
            assertEquals("", conflict("CATTACK01", "xoxb-elsewhere", "s"));
            assertEquals("", conflict("CATTACK01", "xoxb-revoked", "s"), "a token Slack refuses serves no workspace");

            editable.add(VICTIM_ID);
            assertEquals("", conflict("CVICTIM01", "${vault:slack-bot-token}", "${vault:victim-signing}"));
        }

        @Test
        @DisplayName("another agent's connector counts the same way; the agent's own do not")
        void connector() {
            editable.add(VICTIM_ID);
            others.add(connector(OTHER_AGENT_ID, "CLEGACY01", "xoxb-legacy", "${vault:legacy-signing}"));
            assertTrue(conflict("CLEGACY01", "xoxb-elsewhere", "s").contains(OTHER_AGENT_ID));
            assertTrue(conflict("CATTACK01", "xoxb-elsewhere", "${vault:legacy-signing}").contains(OTHER_AGENT_ID));
            assertTrue(conflict("CATTACK01", "xoxb-b", "s").contains(OTHER_AGENT_ID));
            editable.add(OTHER_AGENT_ID);
            assertEquals("", conflict("CATTACK01", "xoxb-b", "s"));
        }

        @Test
        @DisplayName("when Slack does not answer there is no answer")
        void slackUnavailable() {
            Map<String, String> unanswered = new HashMap<>();
            unanswered.put("xoxb-b", null);
            slackSays(unanswered);
            assertThrows(ServiceUnavailableException.class, () -> conflict("CATTACK01", "xoxb-b", "s"));
        }

    }

    @Test
    @DisplayName("a channel an unapproved legacy connector names is refused to everybody but an administrator; a served one to both")
    void channelOfAnUnapprovedConnector() throws Exception {
        var router = mock(ChannelTargetRouter.class);
        when(router.isServedByLegacyConnector("slack", "CHELD0001")).thenReturn(true);
        sut = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, router);
        var wanted = slack("corp two", "CHELD0001", "TVICTIM01", "${vault:corp-two}");
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
        assertThrows(BadRequestException.class, () -> sut.createChannel(wanted));

        when(accessGuard.isAdmin()).thenReturn(true);
        when(accessGuard.seesEverything()).thenReturn(true);
        assertEquals(201, sut.createChannel(wanted).getStatus());
        when(router.isServedByApprovedLegacyConnector("slack", "CHELD0001")).thenReturn(true);
        assertThrows(BadRequestException.class, () -> sut.createChannel(wanted));
    }

    /**
     * The same rule for the {@code channels[]} connector of a deployed agent, which
     * edit access to that agent answers.
     */
    @Nested
    @DisplayName("references a deployed agent's legacy connector uses")
    class LegacyConnectors {

        private static final String AGENT_ID = "ffeeddccbbaa998877665544";

        private ChannelTargetRouter router;
        private RestChannelIntegrationStore store;

        @BeforeEach
        void setUp() {
            Map<String, String> connector = Map.of("channelId", "CLEGACY01", "botToken", "${vault:legacy-bot}", "signingSecret",
                    "${vault:legacy-signing}");
            router = mock(ChannelTargetRouter.class);
            when(router.agentsWithLegacySlackConnector(any())).thenAnswer(inv -> {
                BiPredicate<String, Map<String, String>> settings = inv.getArgument(0);
                return settings.test(AGENT_ID, connector) ? Set.of(AGENT_ID) : Set.of();
            });
            store = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, null, router, ChannelTypeRegistry.builtIns(),
                    null);
        }

        private ChannelIntegrationConfiguration withReferences(String botToken, String signingSecret) {
            return signedWith(slack("sales", "CSALES01", "TSALES01", botToken), signingSecret);
        }

        private void stored(ChannelIntegrationConfiguration config) throws Exception {
            when(channelStore.read(MALLORY_ID, 1)).thenReturn(config);
        }

        @ParameterizedTest(name = "{0} {1}")
        @CsvSource({"${vault:legacy-bot},${vault:sales-signing}", "${vault:sales-bot},${vault:legacy-signing}",
                "${vault:sales-bot},${eddivault:default/legacy-signing}"})
        @DisplayName("without edit access to the agent: 400 that says what to do, nothing stored")
        void refusedWithoutEditAccessToTheAgent(String botToken, String signingSecret) throws Exception {
            var refused = assertThrows(BadRequestException.class, () -> store.createChannel(withReferences(botToken, signingSecret)));

            assertTrue(refused.getMessage().contains("Ask the agent's owner"), refused.getMessage());
            assertFalse(refused.getMessage().contains(AGENT_ID), "the message does not name the agent");
            verify(channelStore, never()).create(any());
        }

        @Test
        @DisplayName("a legacy connector's token that cannot be read now answers 503; one whose value names a secret itself blocks nobody")
        void unreadableLegacyTokenRefusesForNow() throws Exception {
            Map<String, String> values = new HashMap<>(Map.of("sales-bot", "xoxb-sales"));
            Set<String> unreadable = new HashSet<>(Set.of("legacy-bot"));
            store = new RestChannelIntegrationStore(channelStore, descriptorStore, accessGuard, null, vaultWith(values, unreadable), router,
                    ChannelTypeRegistry.builtIns(), null);
            store.slackWorkspaceVerifier = mock(SlackWorkspaceVerifier.class);
            when(store.slackWorkspaceVerifier.workspaceOf(any()))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null));
            when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
            var mine = withReferences("${vault:sales-bot}", "${vault:sales-signing}");
            assertThrows(ServiceUnavailableException.class, () -> store.createChannel(mine));
            verify(channelStore, never()).create(any());

            unreadable.clear();
            values.put("legacy-bot", "${vault:legacy-bot}");
            assertEquals(201, store.createChannel(mine).getStatus());
        }

        @Test
        @DisplayName("an integration that serves the workspace of a legacy connector's token needs edit access to that agent too")
        void sameWorkspaceAsALegacyConnector() throws Exception {
            Map<String, String> literalConnector = Map.of("channelId", "CLEGACY01", "botToken", "xoxb-legacy", "signingSecret",
                    "${vault:legacy-signing}");
            doAnswer(inv -> {
                BiPredicate<String, Map<String, String>> settings = inv.getArgument(0);
                return settings.test(AGENT_ID, literalConnector) ? Set.of(AGENT_ID) : Set.of();
            }).when(router).agentsWithLegacySlackConnector(any());
            var verifier = mock(SlackWorkspaceVerifier.class);
            when(verifier.workspaceOf(any())).thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.REFUSED, null));
            when(verifier.workspaceOf("xoxb-legacy"))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TLEGACY01"));
            when(verifier.workspaceOf("xoxb-own-app"))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TLEGACY01"));
            store.slackWorkspaceVerifier = verifier;
            when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);

            // Its own app and its own references, but the same workspace: the same people.
            assertThrows(BadRequestException.class,
                    () -> store.createChannel(signedWith(slack("sales", "CSALES01", null, "xoxb-own-app"), "${vault:sales-signing}")));
            assertThrows(BadRequestException.class,
                    () -> store.createChannel(signedWith(slack("sales", "CSALES01", "TLEGACY01", "xoxb-own-app"), "${vault:sales-signing}")));
            verify(channelStore, never()).create(any());

            when(accessGuard.hasAccess(AGENT_ID, AccessLevel.EDIT)).thenReturn(true);
            assertDoesNotThrow(
                    () -> store.createChannel(signedWith(slack("sales", "CSALES01", null, "xoxb-own-app"), "${vault:sales-signing}")));
        }

        @Test
        @DisplayName("an integration without a workspace is asked for it before it is compared with a connector, an ordinary edit of it is not")
        void teamIdIsAskedForWhenItIsNeeded() throws Exception {
            var verifier = mock(SlackWorkspaceVerifier.class);
            store.slackWorkspaceVerifier = verifier;
            when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
            var config = signedWith(slack("sales", "CSALES01", null, "${vault:sales-bot}"), "${vault:sales-signing}");

            var refused = assertThrows(BadRequestException.class, () -> store.createChannel(config));
            assertEquals(RestChannelIntegrationStore.SLACK_TEAM_ID_NEEDED, refused.getMessage());

            stored(signedWith(slack("before", "CSALES01", null, "${vault:sales-bot}"), "${vault:sales-signing}"));
            assertDoesNotThrow(() -> store.updateChannel(MALLORY_ID, 1, null, config));
            verify(verifier, never()).workspaceOf(any());
        }

        @Test
        @DisplayName("with edit access to the agent, and for references no connector uses: saved")
        void allowed() throws Exception {
            assertDoesNotThrow(() -> store.createChannel(withReferences("${vault:sales-bot}", "${vault:sales-signing}")));
            when(accessGuard.hasAccess(AGENT_ID, AccessLevel.EDIT)).thenReturn(true);
            assertDoesNotThrow(() -> store.createChannel(withReferences("${vault:legacy-bot}", "${vault:legacy-signing}")));
            verify(channelStore, times(2)).create(any());
        }

        @Test
        @DisplayName("an integration stored with the reference stays savable while it keeps it")
        void unchangedReferenceIsSaved() throws Exception {
            stored(withReferences("${vault:legacy-bot}", "${vault:legacy-signing}"));

            var edited = withReferences("${vault:default/legacy-bot}", "${vault:legacy-signing}");
            edited.getTargets().getFirst().setTriggers(List.of("sales"));
            assertDoesNotThrow(() -> store.updateChannel(MALLORY_ID, 1, null, edited));

            verify(channelStore).update(eq(MALLORY_ID), eq(1), any());
        }

        @Test
        @DisplayName("an update that adds the reference, or turns another channel type into Slack with it: 400, nothing stored")
        void addedReferenceIsRefused() throws Exception {
            var edited = withReferences("${vault:sales-bot}", "${vault:legacy-signing}");
            stored(withReferences("${vault:sales-bot}", "${vault:sales-signing}"));
            assertThrows(BadRequestException.class, () -> store.updateChannel(MALLORY_ID, 1, null, edited));

            var webhook = withReferences("${vault:sales-bot}", "${vault:legacy-signing}");
            webhook.setChannelType("webhook");
            stored(webhook);
            assertThrows(BadRequestException.class, () -> store.updateChannel(MALLORY_ID, 1, null, edited));

            verify(channelStore, never()).update(any(), any(), any());
        }

        @Test
        @DisplayName("an agent the caller may edit is not compared: its token is not sent to Slack, whose outage cannot fail the save")
        void editableAgentIsNotAskedAbout() throws Exception {
            Map<String, String> literalConnector = Map.of("channelId", "CLEGACY01", "botToken", "xoxb-legacy", "signingSecret",
                    "${vault:legacy-signing}");
            doAnswer(inv -> {
                BiPredicate<String, Map<String, String>> settings = inv.getArgument(0);
                return settings.test(AGENT_ID, literalConnector) ? Set.of(AGENT_ID) : Set.of();
            }).when(router).agentsWithLegacySlackConnector(any());
            var verifier = mock(SlackWorkspaceVerifier.class);
            when(verifier.workspaceOf(any()))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TLEGACY01"));
            when(verifier.workspaceOf("xoxb-legacy"))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.UNAVAILABLE, null));
            store.slackWorkspaceVerifier = verifier;
            when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
            var config = signedWith(slack("sales", "CSALES01", "TLEGACY01", "xoxb-own-app"), "${vault:sales-signing}");

            assertThrows(RuntimeException.class, () -> store.createChannel(config), "without edit access an unknown workspace refuses");
            verify(channelStore, never()).create(any());

            when(accessGuard.hasAccess(AGENT_ID, AccessLevel.EDIT)).thenReturn(true);
            clearInvocations(verifier);
            assertDoesNotThrow(() -> store.createChannel(config));
            verify(verifier, never()).workspaceOf("xoxb-legacy");
        }

        @Test
        @DisplayName("another channel type turned into Slack is judged for its workspace, though it already held the same settings")
        void channelTypeTurnedIntoSlackIsJudgedForItsWorkspace() throws Exception {
            Map<String, String> literalConnector = Map.of("channelId", "CLEGACY01", "botToken", "xoxb-legacy", "signingSecret",
                    "${vault:legacy-signing}");
            doAnswer(inv -> {
                BiPredicate<String, Map<String, String>> settings = inv.getArgument(0);
                return settings.test(AGENT_ID, literalConnector) ? Set.of(AGENT_ID) : Set.of();
            }).when(router).agentsWithLegacySlackConnector(any());
            var verifier = mock(SlackWorkspaceVerifier.class);
            when(verifier.workspaceOf(any()))
                    .thenReturn(new SlackWorkspaceVerifier.Workspace(SlackWorkspaceVerifier.Outcome.VERIFIED, "TLEGACY01"));
            store.slackWorkspaceVerifier = verifier;
            when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);
            var webhook = signedWith(slack("sales", "CSALES01", "TLEGACY01", "xoxb-own-app"), "${vault:sales-signing}");
            webhook.setChannelType("webhook");
            stored(webhook);

            assertThrows(BadRequestException.class, () -> store.updateChannel(MALLORY_ID, 1, null,
                    signedWith(slack("sales", "CSALES01", "TLEGACY01", "xoxb-own-app"), "${vault:sales-signing}")));

            verify(channelStore, never()).update(any(), any(), any());
        }

        @Test
        @DisplayName("deployments that cannot be read refuse the save (503), but not an administrator's")
        void unreadableDeployments() throws Exception {
            doThrow(new IllegalStateException("deployments unreadable")).when(router).agentsWithLegacySlackConnector(any());
            assertThrows(ServiceUnavailableException.class,
                    () -> store.createChannel(withReferences("${vault:sales-bot}", "${vault:sales-signing}")));
            verify(channelStore, never()).create(any());

            when(accessGuard.seesEverything()).thenReturn(true);
            assertDoesNotThrow(() -> store.createChannel(withReferences("${vault:legacy-bot}", "${vault:legacy-signing}")));
        }
    }

    private static ChannelIntegrationConfiguration signedWith(ChannelIntegrationConfiguration cfg, String signingSecret) {
        Map<String, String> pc = new HashMap<>(cfg.getPlatformConfig());
        pc.put("signingSecret", signingSecret);
        cfg.setPlatformConfig(pc);
        return cfg;
    }

    @Test
    @DisplayName("the same key name in another tenant is another secret, and is saved")
    void sameKeyNameOtherTenantAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertDoesNotThrow(() -> sut.createChannel(slack("other", "COTHER01", "TOTHER01", "${vault:other/slack-bot-token}")));
    }

    @Test
    @DisplayName("an update that declares another integration's workspace without edit access to it: 400, nothing stored")
    void updateToForeignWorkspaceRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class,
                () -> sut.updateChannel(MALLORY_ID, 1, null, slack("mallory", "CMALLORY01", "TVICTIM01", "${vault:mallory-bot}")));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).update(any(), any(), any());
    }

    @Test
    @DisplayName("duplicating an integration you may view but not edit, which keeps its workspace and token: 400, nothing stored")
    void duplicateOfForeignIntegrationRefused() throws Exception {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        var refused = assertThrows(BadRequestException.class, () -> sut.duplicateChannel(VICTIM_ID, 1));

        assertTrue(refused.getMessage().contains("platformConfig.teamId"), refused.getMessage());
        verify(channelStore, never()).create(any());
    }

    @Test
    @DisplayName("the same team's second channel integration (edit access to the first) is saved")
    void ownWorkspaceAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(true);

        assertDoesNotThrow(() -> sut.createChannel(slack("victim-sales", "CVICTIM02", "TVICTIM01", "${vault:slack-bot-token}")));
    }

    @Test
    @DisplayName("an unrelated workspace and token are saved")
    void unrelatedAllowed() {
        when(accessGuard.canAccess(victimDescriptor, AccessLevel.EDIT)).thenReturn(false);

        assertDoesNotThrow(() -> sut.createChannel(slack("other", "COTHER01", "TOTHER01", "${vault:other-bot}")));
    }
}
