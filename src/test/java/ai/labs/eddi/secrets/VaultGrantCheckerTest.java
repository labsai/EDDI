/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;
import ai.labs.eddi.configs.agents.IAgentStore;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.IApiCallsStore;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.mcpcalls.IMcpCallsStore;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.parser.IParserStore;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import ai.labs.eddi.utils.LogCaptureSupport.CapturedRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;

import static ai.labs.eddi.utils.LogCaptureSupport.captureRecordsOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code SecretMetadata.allowedAgents} was documented as "for visibility only —
 * enforcement is via configuration authorship". These tests pin it actually
 * restricting something.
 */
@DisplayName("VaultGrantChecker — allowedAgents is enforced at deploy time")
class VaultGrantCheckerTest {

    private static final String VAULT_REF = "${vault:setup.parent.1.apiKey}";

    // Real ObjectId-shaped ids: RestUtilities.extractResourceId requires >=18 hex
    // characters and returns a null id for anything shorter, so a toy "w1"/"l1"
    // would make the scanner silently find nothing and every test pass vacuously.
    private static final String WORKFLOW_ID = "5f2a1b3c4d5e6f7a8b9c0d1e";
    private static final String LLM_ID = "6a1b2c3d4e5f6a7b8c9d0e1f";

    private ISecretProvider secretProvider;
    private IWorkflowStore workflowStore;
    private ILlmStore llmStore;
    private IApiCallsStore apiCallsStore;
    private IMcpCallsStore mcpCallsStore;
    private IParserStore parserStore;
    private IAgentStore agentStore;
    private IConnectionStore connectionStore;
    private GlobalVariableResolver globalVariableResolver;
    private VaultGrantChecker checker;

    @BeforeEach
    void setUp() throws Exception {
        secretProvider = mock(ISecretProvider.class);
        workflowStore = mock(IWorkflowStore.class);
        llmStore = mock(ILlmStore.class);
        when(secretProvider.isAvailable()).thenReturn(true);

        apiCallsStore = mock(IApiCallsStore.class);
        mcpCallsStore = mock(IMcpCallsStore.class);
        parserStore = mock(IParserStore.class);

        agentStore = mock(IAgentStore.class);
        connectionStore = mock(IConnectionStore.class);
        globalVariableResolver = mock(GlobalVariableResolver.class);
        // Pass-through by default: an unknown variable is left as-is by the real
        // resolver too.
        when(globalVariableResolver.resolveValue(anyString(), anyString())).thenAnswer(i -> i.getArgument(0));
        checker = new VaultGrantChecker(secretProvider, agentStore, workflowStore, llmStore, apiCallsStore, mcpCallsStore,
                mock(IRagStore.class), parserStore, connectionStore, globalVariableResolver);
    }

    /**
     * An httpcall config referencing {@code ${connection:jira}} in the default
     * tenant.
     */
    private AgentConfiguration agentReferencingTheConnection() throws Exception {
        var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
        var apiCalls = new ApiCallsConfiguration();
        apiCalls.setTargetServerUrl("https://api.example.com/${connection:jira}");
        when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
        return agent;
    }

    private static ConnectionConfiguration oauthConnection(String clientSecret) {
        var connection = new ConnectionConfiguration();
        connection.setName("jira");
        connection.setAuthType(AuthType.OAUTH2_CLIENT_CREDENTIALS);
        connection.setBinding(Binding.SERVICE);
        connection.setBaseUrlAllowlist(List.of("https://api.example.com"));
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://auth.example.com/token");
        oauth.setClientId("client");
        oauth.setClientSecret(clientSecret);
        connection.setOauth(oauth);
        return connection;
    }

    /**
     * {@code references()} feeds the "these deployed agents lose access" warning. A
     * false negative there is the dangerous direction — the operator narrows a
     * grant believing nothing uses it — so every way an agent can reach a secret is
     * pinned here rather than assumed to follow from sharing the traversal.
     */
    @Nested
    @DisplayName("references() — does an agent use this secret at all")
    class References {

        private static final String AGENT_ID = "7c1d2e3f4a5b6c7d8e9f0a1b";
        private static final SecretReference KEY = new SecretReference("default", "llm-api-key");

        /** A deployed agent whose one httpcall target carries {@code text}. */
        private void deployedAgentWhoseCallCarries(String text) throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/?key=" + text);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
        }

        @Test
        @DisplayName("a short-form reference counts as the default tenant's key")
        void shortForm() throws Exception {
            deployedAgentWhoseCallCarries("${vault:llm-api-key}");
            assertTrue(checker.references(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("a full-form reference matches its own tenant and not the default one")
        void fullFormOtherTenant() throws Exception {
            deployedAgentWhoseCallCarries("${vault:acme/llm-api-key}");
            assertTrue(checker.references(AGENT_ID, 1, new SecretReference("acme", "llm-api-key")));
            assertFalse(checker.references(AGENT_ID, 1, KEY), "same key name in another tenant is another secret");
        }

        @Test
        @DisplayName("the legacy ${eddivault:…} prefix counts")
        void legacyPrefix() throws Exception {
            deployedAgentWhoseCallCarries("${eddivault:llm-api-key}");
            assertTrue(checker.references(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("a secret reached through a ${connection:…} counts")
        void throughAConnection() throws Exception {
            var agent = agentReferencingTheConnection();
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
            when(connectionStore.readByName("default", "jira")).thenReturn(oauthConnection("${vault:llm-api-key}"));

            assertTrue(checker.references(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("a secret reached through a ${vars:…} counts")
        void throughAVariable() throws Exception {
            deployedAgentWhoseCallCarries("${vars:model-key}");
            when(globalVariableResolver.resolveValue("${vars:model-key}", "default")).thenReturn("${vault:llm-api-key}");

            assertTrue(checker.references(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("an agent that names a different key does not count")
        void differentKey() throws Exception {
            deployedAgentWhoseCallCarries("${vault:some-other-key}");
            assertFalse(checker.references(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("an agent that cannot be read is reported as not referencing, never as an exception")
        void unreadableAgent() throws Exception {
            when(agentStore.read(AGENT_ID, 1)).thenThrow(new ResourceStoreException("store down"));
            assertFalse(checker.references(AGENT_ID, 1, KEY));
        }

        /**
         * S7: "could not read it" is not "does not use it". The impact analysis marks
         * its answer incomplete on UNKNOWN; answering DOES_NOT_REFERENCE here is what
         * made it report complete=true for agents it never inspected.
         */
        @Test
        @DisplayName("checkReferences — an unreadable agent is UNKNOWN, not DOES_NOT_REFERENCE")
        void unreadableAgentIsUnknown() throws Exception {
            when(agentStore.read(AGENT_ID, 1)).thenThrow(new ResourceStoreException("store down"));
            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("checkReferences — an unreadable workflow or extension config is UNKNOWN")
        void unreadablePartIsUnknown() throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenThrow(new ResourceStoreException("store down"));
            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));

            when(workflowStore.read(anyString(), anyInt())).thenThrow(new RuntimeException("store down"));
            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));
        }

        /**
         * A store reports absence with ResourceNotFoundException, so a null read is not
         * a confirmed absence — the part was never inspected.
         */
        @Test
        @DisplayName("checkReferences — a workflow or extension config read as null is UNKNOWN")
        void nullReadIsUnknown() throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(null);
            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));

            when(workflowStore.read(anyString(), anyInt())).thenReturn(null);
            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("checkReferences — a ${vars:…} that cannot be expanded is UNKNOWN, since its value was never scanned")
        void unexpandableVariableIsUnknown() throws Exception {
            deployedAgentWhoseCallCarries("${vars:model-key}");
            when(globalVariableResolver.resolveValue("${vars:model-key}", "default")).thenThrow(new RuntimeException("store down"));

            assertEquals(VaultGrantChecker.ReferenceCheck.UNKNOWN, checker.checkReferences(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("checkReferences — a fully read config that names another key is DOES_NOT_REFERENCE")
        void readableConfigWithoutTheKey() throws Exception {
            deployedAgentWhoseCallCarries("${vault:some-other-key}");
            assertEquals(VaultGrantChecker.ReferenceCheck.DOES_NOT_REFERENCE, checker.checkReferences(AGENT_ID, 1, KEY));
        }

        @Test
        @DisplayName("checkReferences — a reference found in the readable part wins over an unreadable part")
        void foundReferenceWinsOverUnreadablePart() throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            // The agent document itself carries the reference (a Dream credential, say).
            agent.setDescription("${vault:llm-api-key}");
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenThrow(new ResourceStoreException("store down"));
            assertEquals(VaultGrantChecker.ReferenceCheck.REFERENCES, checker.checkReferences(AGENT_ID, 1, KEY));
        }
    }

    @Nested
    @DisplayName("the ${connection:…} hop")
    class ConnectionHop {

        @Test
        @DisplayName("a connection's vault client secret is checked as if the agent named it directly")
        void followsTheHop() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentReferencingTheConnection();
            when(connectionStore.readByName("default", "jira")).thenReturn(oauthConnection(VAULT_REF));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"),
                    "without the hop an agent uses a credential it was never granted simply by naming somebody else's connection");
        }

        @Test
        @DisplayName("a client secret held behind a global variable is expanded and checked too")
        void expandsGlobalVariablesInsideTheConnection() throws Exception {
            // CredentialReferenceResolver resolves ${vars:} FIRST, so a variable holding
            // a vault reference is what actually reaches the vault — and it was
            // invisible to a scan that only looked for the literal ${vault:} text.
            givenGrant(List.of("agent-owner"));
            var agent = agentReferencingTheConnection();
            when(connectionStore.readByName("default", "jira")).thenReturn(oauthConnection("${vars:jira-client-secret}"));
            when(globalVariableResolver.resolveValue("${vars:jira-client-secret}", "default")).thenReturn(VAULT_REF);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"),
                    "a ${vars:} indirection must not hide a vault reference from grant enforcement");
        }

        @Test
        @DisplayName("a ${vars:} whose value is a ${connection:…} does not hide the hop to an ungranted vault secret")
        void followsAConnectionReferenceBehindAVariable() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/${vars:jira-connection}");
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
            when(globalVariableResolver.resolveValue("${vars:jira-connection}", "default")).thenReturn("${connection:jira}");
            when(connectionStore.readByName("default", "jira")).thenReturn(oauthConnection(VAULT_REF));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"),
                    "variables were expanded only before the vault scan, so a connection named through one was never followed");
        }

        @Test
        @DisplayName("a connection's ${vars:} is expanded in the connection's own tenant, not the default one")
        void expandsVariablesInTheConnectionsTenant() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/${connection:acme/jira}");
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
            var connection = oauthConnection("${vars:jira-client-secret}");
            connection.setTenantId("acme");
            when(connectionStore.readByName("acme", "jira")).thenReturn(connection);
            // The same variable name holds nothing secret in the default tenant, so a
            // default-tenant expansion finds nothing to check.
            when(globalVariableResolver.resolveValue("${vars:jira-client-secret}", "default")).thenReturn("not-a-reference");
            when(globalVariableResolver.resolveValue("${vars:jira-client-secret}", "acme")).thenReturn(VAULT_REF);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"),
                    "the runtime resolves the connection's variables in its own tenant, so the grant check must too");
        }

        @Test
        @DisplayName("a connection that cannot be read is a violation naming the connection, not a silent pass")
        void unreadableConnectionFailsClosed() throws Exception {
            givenGrant(List.of("*"));
            var agent = agentReferencingTheConnection();
            when(connectionStore.readByName("default", "jira")).thenThrow(new ResourceStoreException("store down"));

            List<String> violations = checker.findUngrantedReferences(agent, "some-other-agent");

            assertEquals(1, violations.size(), "an unreadable connection used to be skipped at DEBUG, which counted its secrets as granted");
            assertTrue(violations.get(0).contains("${connection:jira}"), violations.get(0));
            assertTrue(violations.get(0).contains("could not be read"), violations.get(0));
        }

        @Test
        @DisplayName("a connection that does not exist is not a grant violation — the runtime refuses it as NOT_FOUND")
        void absentConnectionIsNotAViolation() throws Exception {
            givenGrant(List.of("*"));
            var agent = agentReferencingTheConnection();
            when(connectionStore.readByName("default", "jira")).thenReturn(null);

            assertTrue(checker.findUngrantedReferences(agent, "some-other-agent").isEmpty());
        }
    }

    @Nested
    @DisplayName("${vars:…} expansion on the direct scan")
    class VariableExpansion {

        @Test
        @DisplayName("an LLM apiKey held behind a global variable that expands to a vault reference is checked")
        void expandsGlobalVariablesInExtensionConfigs() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.llm", LLM_ID);
            var task = new LlmConfiguration.Task();
            task.setType("anthropic");
            task.setParameters(new LinkedHashMap<>(Map.of("apiKey", "${vars:anthropic-key}")));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));
            when(globalVariableResolver.resolveValue("${vars:anthropic-key}", "default")).thenReturn(VAULT_REF);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"),
                    "the general scan had the same blind spot as the connection hop");
        }

        /**
         * The in-place expansion had no exception handling, so a variable-store failure
         * escaped to the catch-all of findUngrantedReferences(agentId, version), which
         * answers "no violations": the agent deployed with nothing checked.
         */
        @Test
        @DisplayName("a variable store that fails is a violation, not a pass")
        void variableStoreFailureFailsClosed() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.llm", LLM_ID);
            var task = new LlmConfiguration.Task();
            task.setType("anthropic");
            task.setParameters(new LinkedHashMap<>(Map.of("apiKey", "${vars:anthropic-key}")));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));
            when(globalVariableResolver.resolveValue(anyString(), anyString())).thenThrow(new IllegalStateException("variable store down"));
            when(agentStore.read(eq("agent-1"), anyInt())).thenReturn(agent);

            assertFalse(checker.findUngrantedReferences("agent-1", 1).isEmpty(),
                    "an unreadable variable may hold any vault reference, so the check must not pass");
        }

        @Test
        @DisplayName("a variable that expands to plain text contributes nothing")
        void plainVariableIsIgnored() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.llm", LLM_ID);
            var task = new LlmConfiguration.Task();
            task.setType("anthropic");
            task.setParameters(new LinkedHashMap<>(Map.of("modelName", "${vars:default-model}")));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));
            when(globalVariableResolver.resolveValue("${vars:default-model}", "default")).thenReturn("claude-sonnet-4-6");

            assertTrue(checker.findUngrantedReferences(agent, "some-other-agent").isEmpty());
            // Without this the test passes with expansion skipped entirely: the default
            // pass-through stub also yields no vault reference.
            verify(globalVariableResolver, atLeastOnce()).resolveValue("${vars:default-model}", "default");
        }
    }

    /**
     * An agent whose single LLM config carries {@link #VAULT_REF} as its apiKey.
     */
    private AgentConfiguration agentReferencingTheVault() throws Exception {
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1")));

        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.llm"));
        var stepConfig = new LinkedHashMap<String, Object>();
        stepConfig.put("uri", "eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1");
        step.setConfig(stepConfig);

        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenReturn(workflow);

        var task = new LlmConfiguration.Task();
        task.setType("anthropic");
        task.setParameters(new LinkedHashMap<>(Map.of("apiKey", VAULT_REF, "modelName", "claude-sonnet-4-6")));
        when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));

        return agent;
    }

    /**
     * An agent with one workflow step of {@code stepType} pointing at
     * {@code configId}.
     */
    private AgentConfiguration agentWithStep(String stepType, String configId) throws Exception {
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1")));

        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://" + stepType));
        var stepConfig = new LinkedHashMap<String, Object>();
        stepConfig.put("uri", "eddi://" + stepType + "/store/things/" + configId + "?version=1");
        step.setConfig(stepConfig);

        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenReturn(workflow);
        return agent;
    }

    private void givenGrant(List<String> allowedAgents) throws Exception {
        when(secretProvider.getMetadata(any())).thenReturn(new SecretMetadata("default", "setup.parent.1.apiKey", Instant.now(), null, null,
                "checksum", "desc", allowedAgents));
    }

    @Nested
    @DisplayName("a scoped grant")
    class ScopedGrant {

        @Test
        @DisplayName("an agent NOT on the list is reported")
        void ungrantedAgentIsReported() throws Exception {
            givenGrant(List.of("agent-owner"));

            List<String> violations = checker.findUngrantedReferences(agentReferencingTheVault(), "some-other-agent");

            assertEquals(List.of(VAULT_REF), violations,
                    "an operator who scoped a secret to one agent must not silently get no enforcement");
        }

        @Test
        @DisplayName("the agent ON the list is allowed")
        void grantedAgentIsAllowed() throws Exception {
            givenGrant(List.of("agent-owner"));

            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "agent-owner").isEmpty());
        }
    }

    @Nested
    @DisplayName("shapes that mean 'not restricted'")
    class Unrestricted {

        @Test
        @DisplayName("the wildcard the setup wizard writes allows everyone")
        void wildcardAllowsEveryone() throws Exception {
            givenGrant(List.of("*"));

            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "any-agent").isEmpty(),
                    "every key AgentSetupService vaults carries the wildcard — enforcing against it would break every deployment");
        }

        @Test
        @DisplayName("an empty or absent list allows everyone")
        void emptyAndNullAllowEveryone() throws Exception {
            givenGrant(List.of());
            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "any-agent").isEmpty());

            givenGrant(null);
            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "any-agent").isEmpty());
        }
    }

    @Nested
    @DisplayName("uncertainty never becomes a violation")
    class FailOpenOnUncertainty {

        /**
         * A deployment gate that fires on a transient store failure is worse than the
         * hole it closes.
         */
        @Test
        @DisplayName("unreadable metadata is not a violation")
        void unreadableMetadataIsNotAViolation() throws Exception {
            when(secretProvider.getMetadata(any())).thenThrow(new ISecretProvider.SecretProviderException("vault down"));

            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "some-other-agent").isEmpty());
        }

        /**
         * Let through, but not silently: the resolver checks no grants, so a deploy
         * during a store outage is the one moment a restricted secret goes unchecked,
         * and the operator has to be able to see that it happened.
         */
        @Test
        @DisplayName("unreadable metadata is logged at WARN, naming the agent and the reference")
        void unreadableMetadataIsLoggedAtWarn() throws Exception {
            when(secretProvider.getMetadata(any())).thenThrow(new ISecretProvider.SecretProviderException("vault down"));
            var agent = agentReferencingTheVault();

            List<CapturedRecord> logs = captureRecordsOf(VaultGrantChecker.class,
                    () -> checker.findUngrantedReferences(agent, "some-other-agent"));

            assertTrue(logs.stream().anyMatch(r -> r.isWarning() && r.message().contains("some-other-agent") && r.message().contains(VAULT_REF)),
                    "a grant check skipped over a provider error has to be visible: " + logs);
        }

        /**
         * Deploying before the secret exists is a supported flow — agent sync promotes
         * a workflow to an instance that does not hold the source's secret, then
         * deploys it. The grant the secret is later created with is checked at creation
         * instead (VaultGrantImpactAnalyzer.checkCreate).
         */
        @Test
        @DisplayName("a secret that does not exist is not a violation — its grant is checked when it is created")
        void absentSecretIsNotAViolation() throws Exception {
            when(secretProvider.getMetadata(any())).thenThrow(new ISecretProvider.SecretNotFoundException("Secret not found"));
            var agent = agentReferencingTheVault();

            List<CapturedRecord> logs = captureRecordsOf(VaultGrantChecker.class,
                    () -> assertTrue(checker.findUngrantedReferences(agent, "some-other-agent").isEmpty()));

            assertTrue(logs.stream().noneMatch(CapturedRecord::isWarning), "a supported flow is not a warning: " + logs);
        }

        @Test
        @DisplayName("a disabled vault checks nothing")
        void disabledVaultChecksNothing() throws Exception {
            when(secretProvider.isAvailable()).thenReturn(false);

            assertTrue(checker.findUngrantedReferences(agentReferencingTheVault(), "some-other-agent").isEmpty());
        }

        @Test
        @DisplayName("an unreadable workflow fails closed rather than throwing")
        void unreadableWorkflowFailsClosed() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentReferencingTheVault();
            when(workflowStore.read(anyString(), anyInt())).thenThrow(new RuntimeException("store down"));

            List<String> violations = checker.findUngrantedReferences(agent, "some-other-agent");

            assertEquals(1, violations.size(), "a workflow the scan could not read used to deploy unchecked");
            assertTrue(violations.get(0).contains(WORKFLOW_ID));
        }

        @Test
        @DisplayName("an agent with no workflows, or a null agent, is trivially clean")
        void nothingToCheck() {
            assertTrue(checker.findUngrantedReferences(new AgentConfiguration(), "a").isEmpty());
            assertTrue(checker.findUngrantedReferences(null, "a").isEmpty());
        }
    }

    @Nested
    @DisplayName("every extension type is scanned, not just LLM configs")
    class AllExtensionTypes {

        /**
         * The LLM-only suite could not tell a working scanner from one that had
         * silently stopped covering httpcalls or MCP: both stores were mocked and never
         * reached.
         */
        @Test
        @DisplayName("an httpcall config's vault reference is found")
        void apiCallsAreScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);

            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/" + VAULT_REF);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        @Test
        @DisplayName("an MCP config's vault reference is found")
        void mcpCallsAreScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.mcpcalls", LLM_ID);

            var mcpCalls = new McpCallsConfiguration();
            mcpCalls.setMcpServerUrl("https://mcp.example.com");
            mcpCalls.setApiKey(VAULT_REF);
            when(mcpCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(mcpCalls);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        /**
         * A parser's semanticFallback names an embedding model, whose API key is a
         * vault reference resolved by EmbeddingModelFactory. Parser documents were not
         * read at all, so such a key was used without the agent being granted it.
         */
        @Test
        @DisplayName("a parser document's vault reference is found")
        void parserDocumentsAreScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.parser", LLM_ID);

            var parser = new ParserConfiguration();
            parser.setConfig(Map.of("semanticFallback", Map.of("embeddingProvider", "openai", "embeddingParameters", Map.of("apiKey", VAULT_REF))));
            when(parserStore.read(eq(LLM_ID), anyInt())).thenReturn(parser);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        /**
         * Only the document a step's config.uri names was scanned; a parser is usually
         * configured inline in the workflow step itself.
         */
        @Test
        @DisplayName("a vault reference in a step's inline configuration is found, and its tenant reported")
        void inlineStepConfigurationIsScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = new AgentConfiguration();
            agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1")));
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.parser"));
            var stepConfig = new LinkedHashMap<String, Object>();
            stepConfig.put("semanticFallback", Map.of("embeddingProvider", "openai", "embeddingParameters", Map.of("apiKey", VAULT_REF)));
            step.setConfig(stepConfig);
            var workflow = new WorkflowConfiguration();
            workflow.setWorkflowSteps(List.of(step));
            when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenReturn(workflow);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));

            var spaced = "${vault:t.acme.1a2b3c4d/openai-key}";
            stepConfig.put("semanticFallback", Map.of("embeddingProvider", "openai", "embeddingParameters", Map.of("apiKey", spaced)));
            when(agentStore.read(eq("agent-1"), anyInt())).thenReturn(agent);
            assertTrue(checker.referencedTenants("agent-1", 1).contains("t.acme.1a2b3c4d"), String.valueOf(checker.referencedTenants("agent-1", 1)));
        }

        @Test
        @DisplayName("a granted agent passes on those types too")
        void grantedAgentPassesForEveryType() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.mcpcalls", LLM_ID);

            var mcpCalls = new McpCallsConfiguration();
            mcpCalls.setApiKey(VAULT_REF);
            when(mcpCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(mcpCalls);

            assertTrue(checker.findUngrantedReferences(agent, "agent-owner").isEmpty());
        }
    }

    @Nested
    @DisplayName("surfaces outside the workflow resources")
    class BeyondWorkflows {

        /**
         * AgentConfiguration.DreamConfig.parameters explicitly supports vault
         * references and is handed to ChatModelRegistry by DreamService, so a Dream
         * credential lives outside every workflow resource and a workflow-only
         * traversal could not see it.
         */
        @Test
        @DisplayName("a reference on the agent document itself is found")
        void agentDocumentIsScanned() throws Exception {
            givenGrant(List.of("agent-owner"));

            var agent = new AgentConfiguration();
            agent.setWorkflows(List.of());
            var userMemory = new AgentConfiguration.UserMemoryConfig();
            userMemory.getDream().setParameters(new LinkedHashMap<>(Map.of("apiKey", VAULT_REF)));
            agent.setUserMemoryConfig(userMemory);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        @Test
        @DisplayName("the id/version overload reads the agent and reports the same violation")
        void idVersionOverloadReadsTheAgent() throws Exception {
            givenGrant(List.of("agent-owner"));
            // Built BEFORE the stub: agentReferencingTheVault() itself stubs, and a
            // when(...) inside a when(...) is an UnfinishedStubbing error.
            var agent = agentReferencingTheVault();
            when(agentStore.read("agent-x", 3)).thenReturn(agent);

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences("agent-x", 3));
        }

        @Test
        @DisplayName("an unreadable agent yields no violations rather than throwing")
        void unreadableAgentIsSafe() throws Exception {
            when(agentStore.read(anyString(), anyInt())).thenThrow(new RuntimeException("store down"));

            assertTrue(checker.findUngrantedReferences("agent-x", 3).isEmpty());
        }
    }

    @Nested
    @DisplayName("reference discovery")
    class Discovery {

        /**
         * The scan serializes each config rather than enumerating its secret-bearing
         * fields — enumeration is how this kind of check silently stops covering a
         * newly added credential field.
         */
        @Test
        @DisplayName("finds a reference in any field, not only a known apiKey")
        void findsReferencesInArbitraryFields() throws Exception {
            givenGrant(List.of("agent-owner"));

            var agent = new AgentConfiguration();
            agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1")));

            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.llm"));
            var stepConfig = new LinkedHashMap<String, Object>();
            stepConfig.put("uri", "eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1");
            step.setConfig(stepConfig);
            var workflow = new WorkflowConfiguration();
            workflow.setWorkflowSteps(List.of(step));
            when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenReturn(workflow);

            var task = new LlmConfiguration.Task();
            task.setType("openai");
            // Not "apiKey" — a field a hand-rolled scanner would have missed.
            task.setParameters(new LinkedHashMap<>(Map.of("someFutureCredentialField", VAULT_REF)));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }
    }

    @Nested
    @DisplayName("referenced tenants — the workspace deploy check")
    class ReferencedTenants {

        private static final String AGENT_ID = "7c1d2e3f4a5b6c7d8e9f0a1c";

        private void agentWhoseCallCarries(String text) throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/?key=" + text);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
        }

        @Test
        @DisplayName("names every explicit tenant, vault and variables alike, and not the short forms")
        void explicitTenants() throws Exception {
            agentWhoseCallCarries("${vault:t.eng.1a2b3c4d/openai}&m=${vars:u.alice.5e6f7a8b/model}&x=${vault:plain}");

            assertEquals(Set.of("t.eng.1a2b3c4d", "u.alice.5e6f7a8b"), checker.referencedTenants(AGENT_ID, 1));
        }

        @Test
        @DisplayName("a malformed opener of one namespace cannot swallow a reference of the other")
        void malformedOpenerHidesNothing() throws Exception {
            // One scanner for ${vault: and ${vars: read each of these as ONE reference
            // with a bogus tenant ("a${vault:t.finance…"), while the runtime — vault and
            // variables each resolved by their own rules — resolved the inner one.
            agentWhoseCallCarries("${vars:a${vault:t.finance.9e8d7c6b/key}&y=${vault:b${vars:u.dave.1f2e3d4c/model}"
                    + "&z=${vars:c${vars:u.erin.5a6b7c8d/region}");

            Set<String> tenants = checker.referencedTenants(AGENT_ID, 1);

            assertTrue(tenants.contains("t.finance.9e8d7c6b"), "the vault reference inside a malformed ${vars: opener: " + tenants);
            assertTrue(tenants.contains("u.dave.1f2e3d4c"), "the variable inside a malformed ${vault: opener: " + tenants);
            assertTrue(tenants.contains("u.erin.5a6b7c8d"), "the variable inside a malformed ${vars: opener: " + tenants);
        }

        @Test
        @DisplayName("sees a secret hidden behind a variable, as the runtime does")
        void seesThroughVariables() throws Exception {
            agentWhoseCallCarries("${vars:u.carol.0a0b0c0d/token}");
            when(globalVariableResolver.resolveValue("${vars:u.carol.0a0b0c0d/token}", "default")).thenReturn("${vault:t.finance.9e8d7c6b/key}");

            assertTrue(checker.referencedTenants(AGENT_ID, 1).contains("t.finance.9e8d7c6b"),
                    "a variable in carol's own space holding finance's secret must not smuggle it past the membership check");
        }

        @Test
        @DisplayName("follows a connection into its document, so a team secret cannot hide behind one")
        void followsConnections() throws Exception {
            agentWhoseCallCarries("${connection:finance-api}");
            when(connectionStore.readByName("default", "finance-api")).thenReturn(oauthConnection("${vault:t.finance.9e8d7c6b/key}"));

            assertTrue(checker.referencedTenants(AGENT_ID, 1).contains("t.finance.9e8d7c6b"),
                    "an agent that names only the connection must still count as using finance's secret");
        }

        @Test
        @DisplayName("an unreadable workflow or scanned config fails closed; an unscanned step type does not")
        void unreadableResourcesFailClosed() throws Exception {
            // "Could not read it" is not "it names no tenant" — a workflow cached from an
            // earlier build can still resolve whatever it names.
            agentWhoseCallCarries("unused");
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenThrow(new RuntimeException("store down"));
            assertThrows(VaultGrantChecker.UnverifiableReferencesException.class, () -> checker.referencedTenants(AGENT_ID, 1));

            when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenThrow(new RuntimeException("store down"));
            assertThrows(VaultGrantChecker.UnverifiableReferencesException.class, () -> checker.referencedTenants(AGENT_ID, 1));

            // An output step is not read by design, so it is not "unreadable".
            var agent = agentWithStep("ai.labs.output", LLM_ID);
            when(agentStore.read("output-agent-0000000000", 1)).thenReturn(agent);
            assertTrue(checker.referencedTenants("output-agent-0000000000", 1).isEmpty());
        }

        @Test
        @DisplayName("a missing agent names nothing — the deploy answers 404 — but a store failure fails closed")
        void missingVersusUnreadableAgent() throws Exception {
            when(agentStore.read(AGENT_ID, 1)).thenThrow(new ResourceNotFoundException("gone"));
            assertTrue(checker.referencedTenants(AGENT_ID, 1).isEmpty());

            when(agentStore.read(AGENT_ID, 2)).thenThrow(new RuntimeException("store down"));
            assertThrows(VaultGrantChecker.UnverifiableReferencesException.class, () -> checker.referencedTenants(AGENT_ID, 2));
        }

        @Test
        @DisplayName("an unreadable connection fails closed; an absent one names nothing")
        void unreadableConnectionFailsClosed() throws Exception {
            agentWhoseCallCarries("${connection:finance-api}");
            when(connectionStore.readByName("default", "finance-api")).thenThrow(new RuntimeException("store down"));
            assertThrows(VaultGrantChecker.UnverifiableReferencesException.class, () -> checker.referencedTenants(AGENT_ID, 1));

            doReturn(null).when(connectionStore).readByName("default", "finance-api");
            assertTrue(checker.referencedTenants(AGENT_ID, 1).isEmpty());
        }
    }

    @Nested
    @DisplayName("referenced connections — the use check at deployment")
    class ReferencedConnections {

        private static final String AGENT_ID = "7c1d2e3f4a5b6c7d8e9f0a1d";

        private void agentWhoseCallCarries(String header) throws Exception {
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            var apiCalls = new ApiCallsConfiguration();
            apiCalls.setTargetServerUrl("https://api.example.com/?auth=" + header);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(apiCalls);
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
        }

        @Test
        @DisplayName("a connection named in an API call is found, with its tenant")
        void foundInAnApiCall() throws Exception {
            agentWhoseCallCarries("${connection:crm}&other=${connection:t.eng.1a2b3c4d/tickets}");

            assertEquals(Set.of(new ConnectionReference("default", "crm"), new ConnectionReference("t.eng.1a2b3c4d", "tickets")),
                    checker.referencedConnections(AGENT_ID, 1));
        }

        @Test
        @DisplayName("a connection that only appears once a variable is expanded is found")
        void foundThroughAVariable() throws Exception {
            agentWhoseCallCarries("${vars:crm-auth}");
            when(globalVariableResolver.resolveValue("${vars:crm-auth}", "default")).thenReturn("${connection:crm}");

            assertEquals(Set.of(new ConnectionReference("default", "crm")), checker.referencedConnections(AGENT_ID, 1));
        }

        @Test
        @DisplayName("the key of an A2A agent inside an LLM task, and of an MCP server, are scanned too")
        void foundInMcpServersAndA2aAgents() throws Exception {
            var agent = agentWithStep("ai.labs.llm", LLM_ID);
            var a2a = new LlmConfiguration.A2AAgentConfig();
            a2a.setUrl("https://peer.example.com");
            a2a.setApiKey("${connection:peer-login}");
            var task = new LlmConfiguration.Task();
            task.setA2aAgents(List.of(a2a));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));
            when(agentStore.read(AGENT_ID, 1)).thenReturn(agent);
            assertEquals(Set.of(new ConnectionReference("default", "peer-login")), checker.referencedConnections(AGENT_ID, 1));

            var mcpAgent = agentWithStep("ai.labs.mcpcalls", LLM_ID);
            var mcpCalls = new McpCallsConfiguration();
            mcpCalls.setMcpServerUrl("https://mcp.example.com");
            mcpCalls.setApiKey("${connection:mcp-login}");
            when(mcpCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(mcpCalls);
            when(agentStore.read(AGENT_ID, 2)).thenReturn(mcpAgent);
            assertEquals(Set.of(new ConnectionReference("default", "mcp-login")), checker.referencedConnections(AGENT_ID, 2));
        }

        @Test
        @DisplayName("a connection named only inside another connection's document is not the agent's")
        void notFollowedIntoConnections() throws Exception {
            agentWhoseCallCarries("${connection:crm}");
            when(connectionStore.readByName("default", "crm")).thenReturn(oauthConnection("${connection:inner}"));

            assertEquals(Set.of(new ConnectionReference("default", "crm")), checker.referencedConnections(AGENT_ID, 1));
        }

        @Test
        @DisplayName("what cannot be read fails closed; a missing agent names nothing")
        void failsClosed() throws Exception {
            agentWhoseCallCarries("unused");
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenThrow(new RuntimeException("store down"));
            assertThrows(VaultGrantChecker.UnverifiableReferencesException.class, () -> checker.referencedConnections(AGENT_ID, 1));

            when(agentStore.read(AGENT_ID, 2)).thenThrow(new ResourceNotFoundException("gone"));
            assertTrue(checker.referencedConnections(AGENT_ID, 2).isEmpty());
        }
    }

    /**
     * The scan must read exactly what the runtime reads. Each of these was a way
     * the two disagreed, and every disagreement let a credential-bearing config
     * deploy without its grant being checked.
     */
    @Nested
    @DisplayName("the scan reads what the runtime reads")
    class MatchesTheRuntime {

        private AgentConfiguration agentWithRawStep(String stepType, String configUri) throws Exception {
            var agent = new AgentConfiguration();
            agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1")));
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create(stepType));
            var stepConfig = new LinkedHashMap<String, Object>();
            stepConfig.put("uri", configUri);
            step.setConfig(stepConfig);
            var workflow = new WorkflowConfiguration();
            workflow.setWorkflowSteps(List.of(step));
            when(workflowStore.read(eq(WORKFLOW_ID), anyInt())).thenReturn(workflow);
            return agent;
        }

        private void llmConfigCarrying(Map<String, String> parameters) throws Exception {
            var task = new LlmConfiguration.Task();
            task.setType("anthropic");
            task.setParameters(new LinkedHashMap<>(parameters));
            when(llmStore.read(eq(LLM_ID), anyInt())).thenReturn(new LlmConfiguration(List.of(task)));
        }

        @Test
        @DisplayName("a config URI padded with whitespace is trimmed, as ResourceUris.require does")
        void paddedConfigUriIsScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithRawStep("eddi://ai.labs.llm", "  eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1 ");
            llmConfigCarrying(Map.of("apiKey", VAULT_REF));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        @Test
        @DisplayName("the ai.labs.langchain alias of the LLM step is scanned")
        void langchainAliasIsScanned() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithRawStep("eddi://ai.labs.langchain", "eddi://ai.labs.llm/llmstore/llms/" + LLM_ID + "?version=1");
            llmConfigCarrying(Map.of("apiKey", VAULT_REF));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        @Test
        @DisplayName("the store is chosen by exact host, not by a substring anywhere in the type")
        void storeIsChosenByExactHost() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithRawStep("eddi://ai.labs.mcpcalls?x=ai.labs.llm",
                    "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/" + LLM_ID + "?version=1");
            var mcpCalls = new McpCallsConfiguration();
            mcpCalls.setMcpServerUrl("https://mcp.example.com");
            mcpCalls.setApiKey(VAULT_REF);
            when(mcpCallsStore.read(eq(LLM_ID), anyInt())).thenReturn(mcpCalls);
            when(llmStore.read(anyString(), anyInt())).thenThrow(new ResourceNotFoundException("wrong store"));

            assertEquals(List.of(VAULT_REF), checker.findUngrantedReferences(agent, "some-other-agent"));
        }

        @Test
        @DisplayName("an unterminated opener in one field cannot swallow a real reference in a later one")
        void unterminatedOpenerDoesNotHideALaterReference() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentReferencingTheVault();
            var parameters = new LinkedHashMap<String, String>();
            parameters.put("systemMessage", "see ${vault:oops");
            parameters.put("apiKey", VAULT_REF);
            llmConfigCarrying(parameters);

            List<String> violations = checker.findUngrantedReferences(agent, "some-other-agent");

            assertEquals(List.of(VAULT_REF), violations, "the runtime resolves apiKey on its own, so the scan must too");
        }

        @Test
        @DisplayName("an unreadable credential-bearing extension config fails closed")
        void unreadableExtensionConfigFailsClosed() throws Exception {
            givenGrant(List.of("agent-owner"));
            var agent = agentWithStep("ai.labs.httpcalls", LLM_ID);
            when(apiCallsStore.read(eq(LLM_ID), anyInt())).thenThrow(new ResourceStoreException("store down"));

            List<String> violations = checker.findUngrantedReferences(agent, "some-other-agent");

            assertEquals(1, violations.size());
            assertTrue(violations.get(0).contains(LLM_ID) && violations.get(0).contains("could not be read"), violations.get(0));
        }

        @Test
        @DisplayName("a step whose config cannot carry a credential is still not read")
        void unscannedConfigTypeIsNotUnreadable() throws Exception {
            var agent = agentWithStep("ai.labs.output", LLM_ID);

            assertTrue(checker.findUngrantedReferences(agent, "some-other-agent").isEmpty());
        }
    }
}
