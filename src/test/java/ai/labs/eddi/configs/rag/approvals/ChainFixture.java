/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.impl.PromptSnippetService;
import ai.labs.eddi.modules.llm.bootstrap.RealModelBuilders;
import ai.labs.eddi.modules.llm.impl.ModelDestinations;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One agent over one workflow with a language model, API calls and a personal
 * knowledge base, in stores a test writes versions into.
 */
public class ChainFixture {

    public static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";
    public static final String WORKFLOW = "bbbbbbbbbbbbbbbbbbbbbbbb";
    public static final String LLM = "cccccccccccccccccccccccc";
    public static final String API = "dddddddddddddddddddddddd";
    public static final String KB = "eeeeeeeeeeeeeeeeeeeeeeee";
    public static final String OTHER_KB = "ffffffffffffffffffffffff";

    public final IAgentStore agentStore = mock(IAgentStore.class);
    public final IWorkflowStore workflowStore = mock(IWorkflowStore.class);
    public final IResourceClientLibrary library = mock(IResourceClientLibrary.class);
    /** By {@code id#version}. */
    public final Map<String, Object> documents = new HashMap<>();
    public final AgentChainReader reader = new AgentChainReader(() -> agentStore, () -> workflowStore, () -> library,
            () -> new ModelDestinations(RealModelBuilders.all()), new PersistenceMapperProducer().persistenceMapper());

    /** What prompt snippets and global variables hold now, by name. */
    public final Map<String, Object> snippets = new HashMap<>();
    public final Map<String, Object> variables = new HashMap<>();
    final PromptSnippetService snippetService = mock(PromptSnippetService.class);
    public final GlobalVariableResolver variableResolver = mock(GlobalVariableResolver.class);
    public final CurrentNamedValues namedValues = new CurrentNamedValues(snippetService, variableResolver);

    public ChainFixture() {
        when(snippetService.getForAgent(AGENT)).thenAnswer(call -> Map.copyOf(snippets));
        when(variableResolver.getTemplateData("default")).thenAnswer(call -> Map.copyOf(variables));
        when(variableResolver.getTemplateData("other")).thenReturn(Map.of("tone", "from the other workspace"));
        try {
            when(agentStore.read(anyString(), anyInt())).thenAnswer(call -> find(call.getArgument(0), call.getArgument(1)));
            when(workflowStore.read(anyString(), anyInt())).thenAnswer(call -> find(call.getArgument(0), call.getArgument(1)));
            when(library.getResource(any(URI.class), any())).thenAnswer(call -> {
                IResourceStore.IResourceId id = RestUtilities.extractResourceId(call.getArgument(0));
                return find(id.getId(), id.getVersion());
            });
            when(library.getCurrentResourceId(any(URI.class))).thenAnswer(call -> {
                String id = RestUtilities.extractResourceId(call.getArgument(0)).getId();
                int newest = documents.keySet().stream().filter(key -> key.startsWith(id + "#"))
                        .mapToInt(key -> Integer.parseInt(key.substring(id.length() + 1))).max().orElse(0);
                return newest == 0 ? null : RestUtilities.extractResourceId(uri("ai.labs.llm", id, newest));
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        put(LLM, 1, llm(parameters()));
        put(API, 1, apiCalls("https://api.example.com"));
        put(KB, 1, personal());
        put(WORKFLOW, 1, workflow(1, 1, 1));
        put(AGENT, 1, agent(1));
    }

    private Object find(String id, int version) throws IResourceStore.ResourceNotFoundException {
        Object found = documents.get(id + "#" + version);
        if (found instanceof RuntimeException failure) {
            throw failure;
        }
        if (found == null) {
            throw new IResourceStore.ResourceNotFoundException("no " + id + " " + version);
        }
        return found;
    }

    public void put(String id, int version, Object document) {
        documents.put(id + "#" + version, document);
    }

    String digest(int version) {
        return read(version).digest().total();
    }

    AgentChainReader.AgentChain read(int version) {
        return reader.read(AGENT, version).with(namedValues.forAgent(AGENT));
    }

    public static URI uri(String host, String id, int version) {
        return URI.create("eddi://" + host + "/store/things/" + id + (version > 0 ? "?version=" + version : ""));
    }

    public static AgentConfiguration agent(int workflowVersion) {
        AgentConfiguration agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>(List.of(uri("ai.labs.workflow", WORKFLOW, workflowVersion))));
        return agent;
    }

    public static WorkflowConfiguration.WorkflowStep step(String type, URI uri) {
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://" + type));
        step.setConfig(new HashMap<>(Map.of("uri", uri.toString())));
        return step;
    }

    public static WorkflowConfiguration workflow(int llm, int api, int kb) {
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(new ArrayList<>(List.of(step("ai.labs.rag", uri("ai.labs.rag", KB, kb)),
                step("ai.labs.apicalls", uri("ai.labs.apicalls", API, api)), step("ai.labs.llm", uri("ai.labs.llm", LLM, llm)))));
        return workflow;
    }

    public static Map<String, String> parameters() {
        return new HashMap<>(Map.of("systemMessage", "Answer {userInfo.userId} from the notes.", "modelName", "small", "baseUrl",
                "https://models.example.com/v1", "apiKey", "${vault:model-key}", "temperature", "0.2"));
    }

    public static LlmConfiguration llm(Map<String, String> parameters) {
        var task = new LlmConfiguration.Task();
        task.setType("openai");
        task.setActions(List.of("*"));
        task.setParameters(parameters);
        return new LlmConfiguration(new ArrayList<>(List.of(task)));
    }

    public static LlmConfiguration llmWith(String parameter, String value) {
        Map<String, String> parameters = parameters();
        parameters.put(parameter, value);
        return llm(parameters);
    }

    public static ApiCallsConfiguration apiCalls(String server) {
        var calls = new ApiCallsConfiguration();
        calls.setTargetServerUrl(server);
        calls.setHttpCalls(new ArrayList<>());
        return calls;
    }

    public static RagConfiguration personal() {
        var knowledgeBase = new RagConfiguration();
        knowledgeBase.setName("Notes");
        knowledgeBase.setAudience(KnowledgeBaseAudience.OWNER);
        knowledgeBase.setOwner("alice");
        return knowledgeBase;
    }
}
