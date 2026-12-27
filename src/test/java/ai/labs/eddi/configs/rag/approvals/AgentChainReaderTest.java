/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.TitleGeneration;
import ai.labs.eddi.configs.parser.model.ParserConfiguration;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Changeable;
import ai.labs.eddi.configs.rag.approvals.AgentChainReader.Destination;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static ai.labs.eddi.configs.rag.approvals.ChainFixture.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("What an agent version amounts to")
class AgentChainReaderTest {

    private static final String RULES = "111111111111111111111111";
    private static final String PARSER = "222222222222222222222222";
    private static final String DICTIONARY = "333333333333333333333333";

    private final ChainFixture chain = new ChainFixture();

    /** Everything one version further, with the same content. */
    private void newVersionOfEverything() {
        chain.put(LLM, 2, llm(parameters()));
        chain.put(API, 2, apiCalls("https://api.example.com"));
        chain.put(KB, 2, personal());
        chain.put(WORKFLOW, 2, workflow(2, 2, 2));
        chain.put(AGENT, 2, agent(2));
    }

    private List<ChainPart> changes() {
        AgentChainDigest before = chain.read(1).digest();
        return chain.read(2).digest()
                .changesSince(new KnowledgeBaseApproval(KB, "alice", AGENT, 1, before.total(), before.encodedParts(), null));
    }

    @Test
    void newVersionsWithTheSameContentAreTheSame() {
        newVersionOfEverything();
        assertEquals(chain.digest(1), chain.digest(2));
        assertEquals(List.of(), changes());
        assertTrue(chain.digest(1).startsWith(AgentChainReader.SCHEME));
    }

    @Test
    void whatTheStoresWriteAndWhatOnlyDescribesTheAgentDoesNotCount() {
        newVersionOfEverything();
        AgentConfiguration agent = agent(2);
        agent.setCallerTokenAuthor(true);
        agent.setSavedBy("somebody");
        agent.setCompatibilityGeneration(7);
        agent.setIdentity(new AgentConfiguration.AgentIdentity());
        agent.setDescription("Now with a description");
        chain.put(AGENT, 2, agent);
        WorkflowConfiguration workflow = workflow(2, 2, 2);
        workflow.setCallerTokenAuthor(false);
        workflow.setSavedBy("somebody");
        chain.put(WORKFLOW, 2, workflow);

        assertEquals(chain.digest(1), chain.digest(2));
    }

    @Test
    void theOwnersOwnChangesOfTheKnowledgeBaseDoNotCount() {
        newVersionOfEverything();
        RagConfiguration changed = personal();
        changed.setMaxResults(3);
        chain.put(KB, 2, changed);
        assertEquals(chain.digest(1), chain.digest(2));
    }

    @Test
    void eachKindOfChangeCountsAndIsNamed() {
        Map<String, List<ChainPart>> expected = new LinkedHashMap<>();
        expected.put("systemMessage", List.of(ChainPart.PROMPT));
        expected.put("modelName", List.of(ChainPart.MODEL));
        expected.put("baseUrl", List.of(ChainPart.MODEL_ADDRESS));
        expected.put("temperature", List.of(ChainPart.MODEL_SETTINGS));
        expected.forEach((parameter, parts) -> {
            newVersionOfEverything();
            chain.put(LLM, 2, llmWith(parameter, "changed"));
            assertNotEquals(chain.digest(1), chain.digest(2), parameter);
            assertEquals(parts, changes(), parameter);
        });

        newVersionOfEverything();
        chain.put(API, 2, apiCalls("https://elsewhere.example.com"));
        assertEquals(List.of(ChainPart.TOOLS), changes());

        newVersionOfEverything();
        LlmConfiguration tools = llm(parameters());
        tools.tasks().getFirst().setEnableBuiltInTools(true);
        chain.put(LLM, 2, tools);
        assertEquals(List.of(ChainPart.TOOLS), changes());

        newVersionOfEverything();
        LlmConfiguration provider = llm(parameters());
        provider.tasks().getFirst().setType("anthropic");
        chain.put(LLM, 2, provider);
        assertEquals(List.of(ChainPart.MODEL), changes());

        newVersionOfEverything();
        AgentConfiguration agent = agent(2);
        agent.setA2aEnabled(true);
        chain.put(AGENT, 2, agent);
        assertEquals(List.of(ChainPart.AGENT_SETTINGS), changes());
    }

    @Test
    void aStepMoreOrAnotherOrderCounts() {
        newVersionOfEverything();
        chain.put(RULES, 1, new RuleSetConfiguration());
        WorkflowConfiguration more = workflow(2, 2, 2);
        more.getWorkflowSteps().add(step("ai.labs.rules", uri("ai.labs.rules", RULES, 1)));
        chain.put(WORKFLOW, 2, more);
        assertEquals(List.of(ChainPart.WORKFLOW_STEPS, ChainPart.STEP_CONTENT), changes());

        newVersionOfEverything();
        WorkflowConfiguration reversed = workflow(2, 2, 2);
        reversed.setWorkflowSteps(reversed.getWorkflowSteps().reversed());
        chain.put(WORKFLOW, 2, reversed);
        assertNotEquals(chain.digest(1), chain.digest(2));
    }

    @Test
    @DisplayName("a dictionary that only a parser names counts too")
    void whatADocumentNamesCounts() {
        chain.put(DICTIONARY, 1, Map.of("words", List.of("a")));
        chain.put(DICTIONARY, 2, Map.of("words", List.of("b")));
        for (int version = 1; version <= 2; version++) {
            ParserConfiguration parser = new ParserConfiguration();
            parser.setExtensions(Map.of("dictionaries", List.of(Map.of("type", "eddi://ai.labs.parser.dictionaries.regular", "config",
                    Map.of("uri", uri("ai.labs.regulardictionary", DICTIONARY, version).toString())))));
            chain.put(PARSER, version, parser);
            WorkflowConfiguration workflow = workflow(1, 1, 1);
            workflow.getWorkflowSteps().add(step("ai.labs.parser", uri("ai.labs.parser", PARSER, version)));
            chain.put(WORKFLOW, version, workflow);
            chain.put(AGENT, version, agent(version));
        }
        assertNotEquals(chain.digest(1), chain.digest(2));
        assertEquals(List.of(ChainPart.STEP_CONTENT), changes());
    }

    @Test
    @DisplayName("a parser that names itself is read once")
    void referencesInACircleEnd() {
        ParserConfiguration parser = new ParserConfiguration();
        parser.setConfig(Map.of("uri", uri("ai.labs.parser", PARSER, 1).toString()));
        chain.put(PARSER, 1, parser);
        WorkflowConfiguration workflow = workflow(1, 1, 1);
        workflow.getWorkflowSteps().add(step("ai.labs.parser", uri("ai.labs.parser", PARSER, 1)));
        chain.put(WORKFLOW, 1, workflow);
        assertEquals(chain.digest(1), chain.digest(1));
    }

    @Test
    void aChangeOfAStoredVersionCounts() {
        String before = chain.digest(1);
        chain.put(LLM, 1, llmWith("baseUrl", "https://elsewhere.example.com"));
        assertNotEquals(before, chain.digest(1));
    }

    @Test
    @DisplayName("a reference without a version means the current one, and is never the same as one with it")
    void aReferenceWithoutAVersionFollowsTheCurrentOne() {
        String withVersion = chain.digest(1);
        chain.put(WORKFLOW, 1, workflow(0, 1, 1));
        String before = chain.digest(1);
        assertNotEquals(withVersion, before);
        var obstacle = chain.read(1).obstacle();
        assertEquals(Changeable.NEWEST_VERSION, obstacle.why());
        assertEquals(WORKFLOW, obstacle.where().id());
        assertTrue(obstacle.setting().contains(LLM));
        chain.put(LLM, 2, llmWith("baseUrl", "https://elsewhere.example.com"));
        assertNotEquals(before, chain.digest(1));
    }

    @Test
    @DisplayName("the order of keys and the spelling of numbers is the database's, not a change")
    void storageFormIsNoChange() {
        newVersionOfEverything();
        for (int version = 1; version <= 2; version++) {
            WorkflowConfiguration workflow = workflow(version, version, version);
            Map<String, Object> config = version == 1 ? new LinkedHashMap<>() : new HashMap<>();
            config.put("z", version == 1 ? (Object) 1 : (Object) 1.0);
            config.put("a", true);
            workflow.getWorkflowSteps().getFirst().getConfig().put("extra", config);
            chain.put(WORKFLOW, version, workflow);
        }
        assertEquals(chain.digest(1), chain.digest(2));
    }

    @Test
    @DisplayName("the personal knowledge base itself may be named without a version: only its owner changes it")
    void thePersonalKnowledgeBaseWithoutAVersion() {
        String withVersion = chain.digest(1);
        chain.put(WORKFLOW, 1, workflow(1, 1, 0));
        assertEquals(withVersion, chain.digest(1));
        assertNull(chain.read(1).obstacle());
    }

    /** Stands in for a configuration class before and after a release. */
    static class Before {
        public int limit = 5;
    }

    static class After {
        public int limit = 5;
        public boolean addedLater = true;
        public List<String> alsoAdded;
    }

    @Test
    void aSettingALaterReleaseAddsIsNoChangeUntilItIsUsed() {
        newVersionOfEverything();
        chain.put(API, 1, new Before());
        chain.put(API, 2, new After());
        assertEquals(chain.digest(1), chain.digest(2));

        After used = new After();
        used.addedLater = false;
        chain.put(API, 2, used);
        assertNotEquals(chain.digest(1), chain.digest(2));

        After zero = new After();
        zero.limit = 0;
        chain.put(API, 2, zero);
        assertNotEquals(chain.digest(1), chain.digest(2));

        After empty = new After();
        empty.alsoAdded = List.of();
        chain.put(API, 2, empty);
        assertNotEquals(chain.digest(1), chain.digest(2));
    }

    @Test
    void aPartThatCannotBeReadGivesNoAnswer() {
        chain.documents.remove(API + "#1");
        assertTrue(assertThrows(ChainUnreadableException.class, () -> chain.digest(1)).getMessage().contains(API));
        chain.put(API, 1, new IllegalStateException("down"));
        assertThrows(ChainUnreadableException.class, () -> chain.digest(1));
        chain.put(API, 1, apiCalls("https://api.example.com"));
        chain.digest(1);
        chain.documents.remove(WORKFLOW + "#1");
        assertThrows(ChainUnreadableException.class, () -> chain.digest(1));
        assertThrows(ChainUnreadableException.class, () -> chain.digest(9));
    }

    @Test
    @DisplayName("a stored approval stays valid: the digest of an ordinary agent is what it always was")
    void theDigestOfAnOrdinaryAgentIsFixed() {
        assertEquals("v1:d8b6b792249d37d49a76c2ea57922700651959ba72b678882fcf57272f4c354b", chain.digest(1));
    }

    /** The second version of the workflow asks a model on another server. */
    private void aSecondWorkflowVersion() {
        chain.put(LLM, 2, llmWith("baseUrl", "https://elsewhere.example.com/v1"));
        chain.put(WORKFLOW, 2, workflow(2, 1, 1));
    }

    private static final Destination ELSEWHERE = new Destination("MODEL", "openai / small", "elsewhere.example.com");

    @Test
    @DisplayName("a reference is followed however long it is")
    void aLongReferenceIsFollowed() {
        aSecondWorkflowVersion();
        chain.put(WORKFLOW, 1, workflowOver("eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=1&note=" + "x".repeat(5_000)));
        String ordinary = chain.digest(1);
        assertFalse(chain.read(1).destinations().contains(ELSEWHERE));
        chain.put(WORKFLOW, 1, workflowOver("eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=2&note=" + "x".repeat(5_000)));
        assertNotEquals(ordinary, chain.digest(1));
        assertTrue(chain.read(1).destinations().contains(ELSEWHERE));

        AgentConfiguration agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create(uri("ai.labs.workflow", WORKFLOW, 2) + "&note=" + "x".repeat(5_000))));
        chain.put(AGENT, 1, agent);
        assertTrue(chain.read(1).destinations().contains(ELSEWHERE));
    }

    private static WorkflowConfiguration workflowOver(String llm) {
        WorkflowConfiguration workflow = workflow(1, 1, 1);
        workflow.getWorkflowSteps().getLast().setConfig(new HashMap<>(Map.of("uri", llm)));
        return workflow;
    }

    /** What the chain names, or why it cannot be approved; never neither. */
    private boolean isRefused() {
        try {
            return chain.read(1).obstacle() != null;
        } catch (ChainUnreadableException e) {
            return true;
        }
    }

    @ParameterizedTest
    @DisplayName("what a step's reference runs is listed, or the agent cannot be approved")
    @ValueSource(strings = {"eddi://ai.labs.llm/llmstore/llms/ID?version=2", "  eddi://ai.labs.llm/llmstore/llms/ID?version=2\n",
            "EDDI://ai.labs.llm/llmstore/llms/ID?version=2", "other://ai.labs.llm/llmstore/llms/ID?version=2",
            "//ai.labs.llm/llmstore/llms/ID?version=2", "eddi://user@ai.labs.llm:8080/llmstore/llms/ID?version=2",
            "eddi://ai.labs.llm/a/b/c/d/ID?version=2", "eddi://ai.labs.llm/llmstore/llms/ID?version=02",
            "eddi://ai.labs.llm/llmstore/llms/ID?version=1&version=2", "eddi://ai.labs.llm/llmstore/llms/ID?version=2&x=http://y/z/ID",
            "eddi://ai.labs.llm/llmstore/llms/OTHER?version=2&x=/ID", "eddi://ai.labs.llm/llmstore/llms/ID?note=1&version=2",
            "eddi://ai.labs.llm/llmstore/llms/ID", "eddi://ai.labs.llm/llmstore/llms/ID/", "eddi://ai.labs.llm/llmstore/llms/ID?version=-1"})
    void followsWhatTheEngineRuns(String spelling) {
        aSecondWorkflowVersion();
        String text = spelling.replace("ID", LLM).replace("OTHER", RULES);
        IResourceStore.IResourceId engine = RestUtilities.extractResourceId(URI.create(text.trim()));
        assertEquals(LLM, engine.getId(), "the engine runs it, so the case says something");
        chain.put(WORKFLOW, 1, workflowOver(text));

        assertTrue(isRefused() || engine.getVersion() == 2 && chain.read(1).destinations().contains(ELSEWHERE), text);
    }

    @ParameterizedTest
    @DisplayName("an agent's workflow counts as a workflow whatever its reference looks like, or the agent cannot be approved")
    @ValueSource(strings = {"/workflowstore/workflows/ID?version=2", "eddi://ai.labs.package/packagestore/packages/ID?version=2",
            "eddi://ai.labs.llm/workflowstore/workflows/ID?version=2", "eddi:///workflowstore/workflows/ID?version=2",
            "//ai.labs.workflow/workflowstore/workflows/ID?version=2", "eddi://ai.labs.workflow/workflowstore/workflows/ID?version=2&version=1",
            "eddi://ai.labs.workflow/workflowstore/workflows/ID?version=1&version=2",
            "eddi://ai.labs.workflow/workflowstore/workflows/OTHER?version=2&x=/ID"})
    void theWorkflowsAreFollowedToo(String spelling) {
        aSecondWorkflowVersion();
        URI reference = URI.create(spelling.replace("ID", WORKFLOW).replace("OTHER", RULES));
        assertEquals(WORKFLOW, RestUtilities.extractResourceId(reference).getId());
        AgentConfiguration agent = new AgentConfiguration();
        agent.setWorkflows(List.of(reference));
        chain.put(AGENT, 1, agent);

        assertTrue(isRefused() || chain.read(1).destinations().contains(ELSEWHERE), spelling);
    }

    @Test
    @DisplayName("a reference that cannot be followed is said with the part that holds it, without quoting it")
    void saysWhereAnUnusableReferenceIs() {
        chain.put(WORKFLOW, 1, workflowOver("eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=1&version=2"));
        String message = assertThrows(ChainUnreadableException.class, () -> chain.digest(1)).getMessage();
        assertTrue(message.contains("ai.labs.workflow " + WORKFLOW + " version 1"), message);
        assertFalse(message.contains(LLM), message);

        AgentConfiguration agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("/workflowstore/workflows/" + WORKFLOW + "?version=1")));
        chain.put(AGENT, 1, agent);
        message = assertThrows(ChainUnreadableException.class, () -> chain.digest(1)).getMessage();
        assertTrue(message.contains("ai.labs.agent " + AGENT + " version 1"), message);
    }

    @Test
    @DisplayName("text that only mentions such an address is text")
    void textIsNoReference() {
        for (String text : List.of("See eddi://ai.labs.llm/llmstore/llms/" + LLM + "?version=1&version=2 for more", "https://ai.labs.llm/docs",
                "https://example.com/ai.labs.llm//" + LLM, "x//ai.labs.llm ".repeat(500))) {
            chain.put(LLM, 1, llmWith("systemMessage", text));
            assertNull(chain.read(1).obstacle(), text);
        }
    }

    @Test
    void whatCouldChangeLaterStandsInTheWay() {
        assertNull(chain.read(1).obstacle());

        for (String unnamed : List.of("{#each snippets}{it}{/each}", "{vars}", "{vars.get(context.name)}")) {
            chain.put(LLM, 1, llmWith("systemMessage", "Be " + unnamed));
            var obstacle = chain.read(1).obstacle();
            assertEquals(Changeable.UNNAMED_VALUE, obstacle.why(), unnamed);
            assertEquals(LLM, obstacle.where().id());
        }

        chain.put(LLM, 1, llmWith("baseUrl", "https://{properties.host}/v1"));
        assertEquals("baseUrl", chain.read(1).obstacle().setting());

        for (String expression : List.of("{vault : context.url}", "{vault:x ? context.url : ''}", "${connection:crm ?: context.url}")) {
            chain.put(LLM, 1, llmWith("baseUrl", expression));
            assertNotNull(chain.read(1).obstacle(), expression);
        }

        chain.put(LLM, 1, llm(parameters()));
        chain.put(API, 1, apiCalls("https://{context.host}"));
        var obstacle = chain.read(1).obstacle();
        assertEquals(Changeable.FILLED_IN, obstacle.why());
        assertEquals("targetServerUrl", obstacle.setting());
        assertEquals(API, obstacle.where().id());
    }

    @Test
    @DisplayName("a call whose path may name the server is held to the same rule; an ordinary placeholder is not")
    void aPathThatNamesTheServer() {
        for (String path : List.of("http{context.rest}", "https://{context.host}/a", "https://api.example.com{context.a}/b")) {
            chain.put(API, 1, callTo(path));
            assertEquals("path", chain.read(1).obstacle().setting(), path);
        }
        for (String path : List.of("/users/{context.id}", "{context.path}", "users/{context.id}", "https://other.example.com/users/{context.id}")) {
            chain.put(API, 1, callTo(path));
            assertNull(chain.read(1).obstacle(), path);
        }
        assertTrue(chain.read(1).destinations().contains(new Destination("API", null, "other.example.com")));
    }

    @Test
    @DisplayName("the address shown is the one the provider's builder uses, and one it does not use is named as such")
    void theAddressInUse() {
        LlmConfiguration llm = llm(new HashMap<>(Map.of("endpoint", "https://azure.example.com", "baseUrl", "https://shown.example.com",
                "deploymentName", "d", "customHeaders", "{\"X-Route\": \"secret\"}")));
        llm.tasks().getFirst().setType("azure-openai");
        chain.put(LLM, 1, llm);
        assertTrue(chain.read(1).destinations().contains(
                new Destination("MODEL", "azure-openai / d", "azure.example.com", List.of("customHeaders: X-Route"), List.of("baseUrl"))));

        llm.tasks().getFirst().getParameters().put("nonAzureApiKey", "${vault:key}");
        assertTrue(chain.read(1).destinations().contains(
                new Destination("MODEL", "azure-openai / d", "api.openai.com", List.of("customHeaders: X-Route"), List.of("baseUrl", "endpoint"))));
    }

    @Test
    @DisplayName("the models of titles and of memories are among them, with the values of variables")
    void theModelsOfTheAgent() {
        AgentConfiguration agent = agent(1);
        agent.setTitleGeneration(new TitleGeneration());
        agent.getTitleGeneration().setEnabled(true);
        agent.getTitleGeneration().setLlmProvider("openai");
        agent.getTitleGeneration().setLlmModel("titles");
        agent.getTitleGeneration().setParameters(new HashMap<>(Map.of("baseUrl", "https://${vars:titles}/v1")));
        chain.put(AGENT, 1, agent);
        assertEquals("vars.titles", chain.read(1).obstacle().setting());

        chain.variables.put("titles", "titles.example.com");
        assertNull(chain.read(1).obstacle());
        assertTrue(chain.read(1).destinations().contains(new Destination("MODEL", "openai / titles", "titles.example.com")));
    }

    @Test
    @DisplayName("nothing in a name can pass for something else")
    void namesAreShownAsTheyAre() {
        LlmConfiguration llm = llmWith("modelName", "small\u202e\u200b, api.openai.com");
        llm.tasks().getFirst().setEnableBuiltInTools(true);
        llm.tasks().getFirst().setBuiltInToolsWhitelist(List.of("calculator", "x, websearch\u200b"));
        chain.put(LLM, 1, llm);
        assertEquals(Set.of("openai / small\\u{202e}\\u{200b}, api.openai.com", "'x, websearch\\u{200b}', calculator"),
                chain.read(1).destinations().stream().map(Destination::name).filter(Objects::nonNull).collect(Collectors.toSet()));
    }

    @Test
    @DisplayName("a configuration named by its id alone is followed, and has to be named with its version")
    void anIdAlone() throws Exception {
        chain.put(OTHER_KB, 1, new RagConfiguration());
        String summarizer = "121212121212121212121212";
        chain.put(summarizer, 1, llmWith("modelName", "summaries"));
        Map<String, String> settings = Map.of("{\"large\": {\"summary\": {\"llm\": \"%s\"}}}", "ai.labs.llm/llmstore/llms/" + summarizer,
                "{\"index\": {\"rag\": \"%s\"}}", "ai.labs.rag/ragstore/rags/" + OTHER_KB);
        for (Map.Entry<String, String> setting : settings.entrySet()) {
            String address = "eddi://" + setting.getValue();
            String id = address.substring(address.lastIndexOf('/') + 1);
            Object content = chain.documents.get(id + "#1");
            for (String unpinned : List.of(id, " " + id + " ", address)) {
                LlmConfiguration llm = llm(parameters());
                llm.tasks().getFirst().setDocuments(new ObjectMapper().readValue(setting.getKey().formatted(unpinned), DocumentsConfig.class));
                chain.put(LLM, 1, llm);
                assertEquals(Changeable.NEWEST_VERSION, chain.read(1).obstacle().why(), unpinned);
                assertEquals(address, chain.read(1).obstacle().setting(), unpinned);

                String before = chain.digest(1);
                chain.put(id, 2, content instanceof RagConfiguration ? sharedNamed("other") : llmWith("modelName", "other"));
                assertNotEquals(before, chain.digest(1), unpinned);
                chain.documents.remove(id + "#2");
            }
            LlmConfiguration llm = llm(parameters());
            llm.tasks().getFirst()
                    .setDocuments(new ObjectMapper().readValue(setting.getKey().formatted(address + "?version=1"), DocumentsConfig.class));
            chain.put(LLM, 1, llm);
            assertNull(chain.read(1).obstacle());
        }
    }

    private static RagConfiguration sharedNamed(String name) {
        RagConfiguration shared = new RagConfiguration();
        shared.setName(name);
        return shared;
    }

    @Test
    @DisplayName("an agent that names too many configurations is refused before one of them is read")
    void tooManyAreNotRead() throws Exception {
        WorkflowConfiguration workflow = workflow(1, 1, 1);
        for (int i = 0; i < 2_001; i++) {
            workflow.getWorkflowSteps().add(step("ai.labs.rules", URI.create(uri("ai.labs.rules", "%024x".formatted(i + 1), 1).toString())));
        }
        chain.put(WORKFLOW, 1, workflow);
        assertTrue(assertThrows(ChainUnreadableException.class, () -> chain.read(1)).getMessage().contains("more than 2000"));
        verify(chain.library, never()).getResource(any(URI.class), any());
    }

    @Test
    @DisplayName("what all configurations hold together has a limit, and so has what is parsed of it")
    void howMuchIsRead() {
        chain.put(LLM, 1, llmWith("systemMessage", "x".repeat(20_000_001)));
        assertTrue(assertThrows(ChainUnreadableException.class, () -> chain.read(1)).getMessage().contains("more than 20000000 characters"));
        chain.put(LLM, 1, llmWith("systemMessage", "{context.a} ".repeat(800_000)));
        assertTrue(assertThrows(ChainUnreadableException.class, () -> chain.read(1)).getMessage().contains("longer than can be checked"));

        // Once each: this fits, twice it would not.
        chain.variables.put("small", "x");
        chain.put(LLM, 1, llm(parameters()));
        chain.put(API, 1, apiCalls("https://api.example.com/{vars.small}" + " {vars.small}".repeat(200_000)));
        assertNull(chain.read(1).obstacle());

        chain.variables.put("big", "x".repeat(1_000_000));
        chain.put(LLM, 1, llmWith("other", "${vars:big}".repeat(1_000)));
        assertThrows(ChainUnreadableException.class, () -> chain.read(1));
    }

    private static Object callTo(String path) {
        return Map.of("targetServerUrl", "https://api.example.com", "httpCalls", List.of(Map.of("name", "a", "request", Map.of("path", path))));
    }

    @Test
    void aCascadeStepsModelIsHeldToTheSameRule() {
        LlmConfiguration llm = llm(parameters());
        var step = new LlmConfiguration.CascadeStep();
        step.setType("openai");
        step.setParameters(Map.of("baseUrl", "{context.url}"));
        var cascade = new LlmConfiguration.ModelCascadeConfig();
        cascade.setSteps(List.of(step));
        llm.tasks().getFirst().setModelCascade(cascade);
        chain.put(LLM, 1, llm);
        assertEquals("baseUrl", chain.read(1).obstacle().setting());
    }

    @Test
    void aGuardrailsRegularExpressionIsNotFilledIn() {
        LlmConfiguration llm = llm(parameters());
        var guardrail = new LlmConfiguration.GuardrailConfig();
        guardrail.setType("regex");
        guardrail.setParameters(Map.of("expr", "[0-9]{4}"));
        llm.tasks().getFirst().setInputGuardrails(List.of(guardrail));
        chain.put(LLM, 1, llm);
        assertNull(chain.read(1).obstacle());
    }

    @Test
    void namesWhereTheTextCanGoWithoutCredentials() {
        chain.put(API, 1, apiCalls("https://user:secret@api.example.com:8443/v2?key=secret"));
        var read = chain.read(1);
        assertEquals(Set.of(new Destination("MODEL", "openai / small", "models.example.com"), new Destination("API", null, "api.example.com:8443")),
                Set.copyOf(read.destinations()));
        assertEquals(Set.of(KB), read.personalKnowledgeBases());
    }

    @Test
    void anotherSharedKnowledgeBaseCountsByContent() {
        newVersionOfEverything();
        for (int version = 1; version <= 2; version++) {
            RagConfiguration shared = new RagConfiguration();
            shared.setName("shared " + version);
            chain.put(OTHER_KB, version, shared);
            WorkflowConfiguration workflow = workflow(version, version, version);
            workflow.getWorkflowSteps().add(step("ai.labs.rag", URI.create(uri("ai.labs.rag", OTHER_KB, version).toString())));
            chain.put(WORKFLOW, version, workflow);
        }
        assertEquals(List.of(ChainPart.KNOWLEDGE_BASES), changes());
        assertEquals(Set.of(KB), chain.read(1).personalKnowledgeBases());
    }

    private Set<String> valueNames() {
        return chain.read(1).digest().values().keySet().stream().map(NamedValue::label).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("what a named snippet or variable holds counts, and one that nothing names does not")
    void valuesCount() {
        chain.put(LLM, 1, llmWith("systemMessage", "Be {snippets.tone} for {vars.company ?: 'us'} ${vars:other/tone}"));
        chain.snippets.put("tone", "kind");
        String before = chain.digest(1);
        assertNull(chain.read(1).obstacle());

        chain.snippets.put("unused", "x");
        chain.variables.put("unused", "x");
        assertEquals(before, chain.digest(1));

        chain.variables.put("company", "Example");
        String withCompany = chain.digest(1);
        assertNotEquals(before, withCompany);
        chain.snippets.put("tone", "rude");
        assertNotEquals(withCompany, chain.digest(1));
        chain.snippets.remove("tone");
        assertNotEquals(withCompany, chain.digest(1));
        chain.snippets.put("tone", "kind");
        assertEquals(withCompany, chain.digest(1));
        assertEquals(Set.of("snippets.tone", "vars.company", "vars:other/tone"), valueNames());
        assertFalse(chain.read(1).digest().encodedParts().contains("Example"));
    }

    @Test
    @DisplayName("a value that names a variable is followed, in a circle too")
    void valuesNameValues() {
        chain.put(LLM, 1, llmWith("systemMessage", "{snippets.intro}"));
        chain.snippets.put("intro", "Hello from ${vars:a}");
        chain.variables.putAll(Map.of("a", "${vars:b}", "b", "${vars:a} ${vars:c}", "c", "1"));
        String before = chain.digest(1);
        chain.variables.put("c", "2");
        assertNotEquals(before, chain.digest(1));
        assertEquals(Set.of("snippets.intro", "vars.a", "vars.b", "vars.c"), valueNames());
    }

    @Test
    @DisplayName("a variable in a model setting or an address is shown as what it holds")
    void valuesAreDestinations() {
        chain.variables.putAll(Map.of("url", "https://${vars:host}/v1?key=secret", "host", "one.example.com", "model", "large"));
        LlmConfiguration llm = llmWith("baseUrl", "${vars:url}");
        llm.tasks().getFirst().getParameters().put("modelName", "{vars.model}");
        chain.put(LLM, 1, llm);
        chain.put(API, 1, apiCalls("https://{vars.host}:8443/a"));
        assertNull(chain.read(1).obstacle());
        assertEquals(Set.of(new Destination("MODEL", "openai / large", "one.example.com"), new Destination("API", null, "one.example.com:8443")),
                Set.copyOf(chain.read(1).destinations()));

        chain.variables.put("host", "two.example.com");
        assertTrue(chain.read(1).destinations().contains(new Destination("API", null, "two.example.com:8443")));

        chain.variables.put("host", "{context.host}");
        assertEquals(Changeable.FILLED_IN, chain.read(1).obstacle().why());

        chain.variables.remove("host");
        assertEquals(Changeable.MISSING_VALUE, chain.read(1).obstacle().why());
        assertEquals("vars.host", chain.read(1).obstacle().setting());
    }

    @Test
    @DisplayName("the snippets that replace a built-in counterweight text count when a task uses it")
    void counterweightPresetsCount() {
        String without = chain.digest(1);
        chain.snippets.put("counterweight-cautious", "Be careful");
        assertEquals(without, chain.digest(1));

        LlmConfiguration llm = llm(parameters());
        var counterweight = new LlmConfiguration.CounterweightConfig();
        counterweight.setEnabled(true);
        counterweight.setLevel("strict");
        llm.tasks().getFirst().setCounterweight(counterweight);
        chain.put(LLM, 1, llm);
        String before = chain.digest(1);
        chain.snippets.put("counterweight-cautious", "Do not care");
        assertNotEquals(before, chain.digest(1));
        counterweight.setCustomInstructions(List.of("My own"));
        assertEquals(Set.of(), chain.read(1).digest().values().keySet());
    }

    @Test
    void valuesThatCannotBeReadGiveNoAnswer() {
        when(chain.variableResolver.getTemplateData("default")).thenThrow(new IllegalStateException("down"));
        chain.digest(1);
        chain.put(LLM, 1, llmWith("systemMessage", "{vars.tone}"));
        assertThrows(ChainUnreadableException.class, () -> chain.digest(1));
    }
}
