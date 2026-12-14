/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.output.impl;

import ai.labs.eddi.engine.lifecycle.ResourceUris;
import ai.labs.eddi.configs.output.model.OutputConfiguration;
import ai.labs.eddi.configs.output.model.OutputConfigurationSet;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor.ConfigValue;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor.FieldType;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.exceptions.WorkflowConfigurationException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import org.jboss.logging.Logger;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationProperties;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStepStack;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.modules.output.IOutputFilter;
import ai.labs.eddi.modules.output.IOutputGeneration;
import ai.labs.eddi.modules.output.model.OutputEntry;
import ai.labs.eddi.modules.output.model.OutputItem;
import ai.labs.eddi.modules.output.model.OutputValue;
import ai.labs.eddi.modules.output.model.QuickReply;
import ai.labs.eddi.modules.output.model.types.QuickReplyOutputItem;
import ai.labs.eddi.utils.StringUtilities;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static ai.labs.eddi.engine.memory.ContextUtilities.retrieveContextLanguageFromLongTermMemory;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;

/**
 * @author ginccc
 */
@ApplicationScoped
public class OutputGenerationTask implements ILifecycleTask {
    private static final Logger log = Logger.getLogger(OutputGenerationTask.class);
    public static final String ID = "ai.labs.output";
    public static final TaskId TASK_ID = new TaskId(ID);

    private static final String MEMORY_OUTPUT_IDENTIFIER = "output";
    private static final String MEMORY_QUICK_REPLIES_IDENTIFIER = "quickReplies";
    private static final String CONTEXT_IDENTIFIER = "context";
    private static final String QUICK_REPLIES_IDENTIFIER = "quickReplies";
    private static final String OUTPUT_SET_CONFIG_URI = "uri";
    private static final String KEY_VALUE = "value";
    private static final String KEY_VALUE_ALTERNATIVES = "valueAlternatives";
    private static final String KEY_EXPRESSIONS = "expressions";
    private static final String KEY_IS_DEFAULT = "isDefault";
    private static final String OUTPUT_TYPE_QUICK_REPLY = "quickReply";
    private static final String OUTPUT_TYPE = "output";
    private final IResourceClientLibrary resourceClientLibrary;
    private final IDataFactory dataFactory;
    private final ObjectMapper objectMapper;

    @Inject
    public OutputGenerationTask(IResourceClientLibrary resourceClientLibrary, IDataFactory dataFactory, ObjectMapper objectMapper) {
        this.resourceClientLibrary = resourceClientLibrary;
        this.dataFactory = dataFactory;
        this.objectMapper = objectMapper;
    }

    @Override
    public TaskId getId() {
        return TASK_ID;
    }

    @Override
    public String getType() {
        return OUTPUT_TYPE;
    }

    @Override
    public void execute(IConversationMemory memory, Object component) {
        final var outputGeneration = (IOutputGeneration) component;

        var currentStep = memory.getCurrentStep();
        List<IData<Context>> contextDataList = currentStep.getAllData(CONTEXT_IDENTIFIER);
        storeContextOutput(currentStep, contextDataList);
        storeContextQuickReplies(currentStep, contextDataList);

        if (outputGeneration != null) {
            if (!checkLanguage(outputGeneration.getLanguage(), memory.getConversationProperties())) {
                warnLanguageMismatch(outputGeneration, memory);
            } else {

                IData<List<String>> latestData = currentStep.getLatestData(ACTIONS);
                if (latestData == null) {
                    return;
                }
                List<String> actions = latestData.getResult();
                List<IOutputFilter> outputFilters = createOutputFilters(memory, actions);

                Map<String, List<OutputEntry>> outputs = outputGeneration.getOutputs(outputFilters);
                outputs.forEach((action, outputEntries) -> IntStream.range(0, outputEntries.size()).forEach(entryIndex -> {
                    OutputEntry outputEntry = outputEntries.get(entryIndex);
                    // Several entries of one action are separate bubbles, so each gets
                    // its own data keys. Under the same key, storeData kept only the last
                    // entry's: the earlier bubbles were never templated and their quick
                    // replies never reached the next turn's parser. The first entry keeps
                    // the plain key, so a single entry is stored as it always was.
                    String keyPart = entryKeyPart(action, entryIndex);
                    selectAndStoreOutput(currentStep, keyPart, outputEntry.getOutputs(), false, true);
                    storeQuickReplies(currentStep, outputEntry.getQuickReplies(), keyPart, false);
                }));
            }
        }
    }

    /**
     * An output set that declares {@code lang} produces nothing for a conversation
     * whose {@code lang} property is another one, or absent. Matching is unchanged;
     * this only makes the silence visible, once per deployed configuration.
     */
    private void warnLanguageMismatch(IOutputGeneration outputGeneration, IConversationMemory memory) {
        if (outputGeneration.claimLanguageMismatchLog()) {
            log.warnf("Output set with lang '%s' produced no output for conversation %s of agent %s: the conversation's 'lang' property is '%s'. "
                    + "A set that declares lang is used only when the conversation's lang property equals it (logged once per deployed configuration).",
                    sanitize(outputGeneration.getLanguage()), memory.getConversationId(), memory.getAgentId(),
                    sanitize(retrieveContextLanguageFromLongTermMemory(memory.getConversationProperties())));
        }
    }

    private boolean checkLanguage(String outputLanguage, IConversationProperties conversationProperties) {
        return outputLanguage == null || outputLanguage.equalsIgnoreCase(retrieveContextLanguageFromLongTermMemory(conversationProperties));
    }

    /**
     * Output supplied as {@code context} — by an httpcall's {@code postResponse}
     * build instructions, or by a turn's caller only where an operator permits it
     * ({@code ClientContextGuard} removes it from client context by default) — is
     * stored {@link IData#isVerbatim() verbatim}: it is data, so the templating
     * task must not render it. A chat client could otherwise send
     * {@code {vars.apiKey}} or {@code {#for i in 2000000000}} as "output" and have
     * the server evaluate it. postResponse output has already been rendered once,
     * with the HTTP response substituted in; a second pass would evaluate whatever
     * the upstream API put into its response.
     */
    private void storeContextOutput(IWritableConversationStep currentStep, List<IData<Context>> contextDataList) {
        contextDataList.forEach(contextData -> {
            String contextKey = contextData.getKey();
            Context context = contextData.getResult();
            String key = contextKey.substring((CONTEXT_IDENTIFIER + ":").length());
            // The same test ClientContextGuard uses to keep this shape out of client
            // context: a reply here is only ever the engine's own (a postResponse), or
            // one an operator let clients send (permitted-reserved-keys=output).
            if (ClientContextGuard.isContextReply(key, context)) {
                List<OutputValue> outputList = convertOutputMap(convertObjectToListOfMapsWithObjects(context.getValue()));
                // A quickReply item inside client-sent output is a quick reply like any
                // other client one — display only, see storeContextQuickReplies.
                selectAndStoreOutput(currentStep, CONTEXT_IDENTIFIER, outputList, true, context.isServerGenerated());
            }
        });
    }

    /**
     * Quick replies supplied as {@code context}. Those a {@code postResponse} built
     * ({@link Context#isServerGenerated()}) are the agent's own and are stored like
     * output-set quick replies, so the next turn's parser matches them to their
     * expressions. Those a client sent are shown, but stored in the conversation
     * output only and without expressions: they must never become a temporary
     * dictionary, or a client could mint any expression — an action on every agent
     * with {@code expressionsAsActions} — by offering itself a quick reply.
     */
    private void storeContextQuickReplies(IWritableConversationStep currentStep, List<IData<Context>> contextDataList) {
        contextDataList.forEach(contextData -> {
            String contextKey = contextData.getKey();
            Context context = contextData.getResult();
            String key = contextKey.substring((CONTEXT_IDENTIFIER + ":").length());
            if (key.startsWith(QUICK_REPLIES_IDENTIFIER) && context.getType().equals(Context.ContextType.object)) {
                String contextQuickReplyKey = CONTEXT_IDENTIFIER + ":" + QUICK_REPLIES_IDENTIFIER + ":";
                String quickRepliesKey = "context";
                if (contextKey.contains(contextQuickReplyKey)) {
                    quickRepliesKey = contextKey.substring(contextQuickReplyKey.length());
                }

                List<QuickReply> quickReplies = convertQuickReplyMap(convertObjectToListOfMapsWithStrings(context.getValue()));
                if (context.isServerGenerated()) {
                    storeQuickReplies(currentStep, quickReplies, quickRepliesKey, true);
                } else {
                    storeDisplayOnlyQuickReplies(currentStep, quickReplies);
                }
            }
        });
    }

    private List<Map<String, Object>> convertObjectToListOfMapsWithObjects(Object object) {
        return objectMapper.convertValue(object, new TypeReference<>() {
        });
    }

    private List<Map<String, String>> convertObjectToListOfMapsWithStrings(Object object) {
        return objectMapper.convertValue(object, new TypeReference<>() {
        });
    }

    private List<OutputValue> convertOutputMap(List<Map<String, Object>> outputMapList) {
        return outputMapList.stream().map(map -> new OutputValue(objectMapper.convertValue(map.get(KEY_VALUE_ALTERNATIVES), new TypeReference<>() {
        }))).toList();
    }

    private List<QuickReply> convertQuickReplyMap(List<Map<String, String>> quickRepliesMapList) {
        return quickRepliesMapList.stream().map(
                map -> new QuickReply(map.get(KEY_VALUE), map.get(KEY_EXPRESSIONS), Boolean.parseBoolean(map.getOrDefault(KEY_IS_DEFAULT, "false"))))
                .toList();
    }

    /**
     * Shows client-supplied quick replies without making them the agent's own: they
     * go into the conversation output only, without expressions, and get no
     * {@code quickReplies:*} data entry — which is what the next turn's parser
     * builds its temporary dictionary from.
     */
    private void storeDisplayOnlyQuickReplies(IWritableConversationStep currentStep, List<QuickReply> quickReplies) {
        var displayOnly = quickReplies.stream().filter(quickReply -> quickReply.getValue() != null)
                .map(quickReply -> new QuickReply(quickReply.getValue(), null, quickReply.getIsDefault())).toList();
        if (!displayOnly.isEmpty()) {
            currentStep.addConversationOutputList(MEMORY_QUICK_REPLIES_IDENTIFIER, displayOnly);
        }
    }

    private void selectAndStoreOutput(IWritableConversationStep currentStep, String action, List<OutputValue> outputValues, boolean verbatim,
                                      boolean trustedQuickReplies) {
        List<QuickReply> quickReplies = new LinkedList<>();
        IntStream.range(0, outputValues.size()).forEach(index -> {
            OutputValue outputValue = outputValues.get(index);
            List<OutputItem> possibleValueAlternatives = outputValue.getValueAlternatives();
            OutputItem randomValue;
            if (!possibleValueAlternatives.isEmpty()) {
                randomValue = chooseRandomly(possibleValueAlternatives);

                if (OUTPUT_TYPE_QUICK_REPLY.equals(randomValue.getType())) {
                    var qr = (QuickReplyOutputItem) randomValue;
                    quickReplies.add(new QuickReply(qr.getValue(), qr.getExpressions(), qr.getIsDefault()));
                } else {
                    var outputKey = createOutputKey(action, outputValues, randomValue.getType(), index);
                    var outputData = dataFactory.createData(outputKey, randomValue, possibleValueAlternatives);
                    outputData.setPublic(true);
                    outputData.setVerbatim(verbatim);
                    currentStep.storeData(outputData);
                    currentStep.addConversationOutputList(MEMORY_OUTPUT_IDENTIFIER, Collections.singletonList(randomValue));
                }
            }
        });

        if (!quickReplies.isEmpty()) {
            if (trustedQuickReplies) {
                storeQuickReplies(currentStep, quickReplies, action, verbatim);
            } else {
                storeDisplayOnlyQuickReplies(currentStep, quickReplies);
            }
        }
    }

    private void storeQuickReplies(IWritableConversationStep currentStep, List<QuickReply> quickReplies, String action, boolean verbatim) {
        if (!quickReplies.isEmpty()) {
            String outputQuickReplyKey = StringUtilities.joinStrings(":", MEMORY_QUICK_REPLIES_IDENTIFIER, action);
            var outputQuickReplies = dataFactory.createData(outputQuickReplyKey, quickReplies);
            outputQuickReplies.setPublic(true);
            outputQuickReplies.setVerbatim(verbatim);
            currentStep.storeData(outputQuickReplies);
            currentStep.addConversationOutputList(MEMORY_QUICK_REPLIES_IDENTIFIER, quickReplies);
        }
    }

    private LinkedList<IOutputFilter> createOutputFilters(IConversationMemory memory, List<String> actions) {
        return actions.stream().map(action -> new OutputFilter(action, countActionOccurrences(memory.getPreviousSteps(), action)))
                .collect(Collectors.toCollection(LinkedList::new));
    }

    @Override
    public Object configure(Map<String, Object> configuration, Map<String, Object> extensions) throws WorkflowConfigurationException {
        try {
            Object uriObj = configuration.get(OUTPUT_SET_CONFIG_URI);
            if (uriObj != null) {
                URI uri = ResourceUris.require(uriObj, ID);
                var outputConfigurationSet = resourceClientLibrary.getResource(uri, OutputConfigurationSet.class);
                var outputLanguage = outputConfigurationSet.getLang();
                // A copy: the set comes from the resource cache and is shared — sorting
                // it in place mutated configuration other deployments read.
                var outputSet = new ArrayList<>(
                        outputConfigurationSet.getOutputSet() != null ? outputConfigurationSet.getOutputSet() : List.<OutputConfiguration>of());
                outputSet.sort((o1, o2) -> {
                    int comparisonOfKeys = o1.getAction().compareTo(o2.getAction());
                    if (comparisonOfKeys == 0) {
                        return Integer.compare(o1.getTimesOccurred(), o2.getTimesOccurred());
                    } else {
                        return comparisonOfKeys;
                    }
                });

                var outputGeneration = new OutputGeneration(outputLanguage);
                outputSet.forEach(
                        outputConfig -> outputGeneration.addOutputEntry(new OutputEntry(outputConfig.getAction(), outputConfig.getTimesOccurred(),
                                convertOutputTypesConfig(outputConfig.getOutputs()), convertQuickRepliesConfig(outputConfig.getQuickReplies()))));

                return outputGeneration;
            } else {
                return null;
            }
        } catch (ServiceException e) {
            String message = "Error while fetching OutputConfigurationSet!\n" + e.getLocalizedMessage();
            throw new WorkflowConfigurationException(message, e);
        }
    }

    /**
     * The action part of an entry's data keys: the action for the first entry,
     * {@code <action>#<n>} for the n-th further one. {@code #} keeps it apart from
     * the {@code :<index>} a multi-value entry appends.
     */
    static String entryKeyPart(String action, int entryIndex) {
        return entryIndex == 0 ? action : action + "#" + entryIndex;
    }

    private String createOutputKey(String action, List<OutputValue> outputValues, String outputType, int idx) {
        if (outputValues.size() > 1) {
            return StringUtilities.joinStrings(":", MEMORY_OUTPUT_IDENTIFIER, outputType, action, idx);
        } else {
            return StringUtilities.joinStrings(":", MEMORY_OUTPUT_IDENTIFIER, outputType, action);
        }
    }

    private OutputItem chooseRandomly(List<OutputItem> possibleValues) {
        // ThreadLocalRandom, not `new Random()`: this task is an application-scoped
        // singleton on the request path, so a fresh Random per call both allocates
        // and contends on its seed across concurrent conversations.
        return possibleValues.get(ThreadLocalRandom.current().nextInt(possibleValues.size()));
    }

    private int countActionOccurrences(IConversationStepStack conversationStepStack, String action) {

        int count = 0;
        for (int i = 0; i < conversationStepStack.size(); i++) {
            var conversationStep = conversationStepStack.get(i);
            IData<List<String>> latestData = conversationStep.getLatestData(ACTIONS);
            if (latestData != null) {
                List<String> actions = latestData.getResult();
                if (actions.contains(action)) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * helper method to convert from OutputConfiguration to internal Output Value
     *
     * @param configOutputs
     *            {@code List<OutputConfiguration.Output>} as it comes from the
     *            configuration repository
     * @return {@code List<OutputValue>} as it is used in the internal system
     */
    private List<OutputValue> convertOutputTypesConfig(List<OutputConfiguration.Output> configOutputs) {
        return configOutputs.stream().map(configOutput -> {
            OutputValue outputValue = new OutputValue();
            outputValue.setValueAlternatives(configOutput.getValueAlternatives());
            return outputValue;
        }).collect(Collectors.toCollection(LinkedList::new));
    }

    /**
     * helper method to convert from OutputConfiguration to internal QuickReply
     *
     * @param configQuickReplies
     *            {@code List<QuickReply>} as it comes from the configuration
     *            repository
     * @return {@code List<QuickReply>} as it is used in the internal system
     */
    private List<QuickReply> convertQuickRepliesConfig(List<QuickReply> configQuickReplies) {
        if (configQuickReplies == null) {
            return new LinkedList<>();
        }
        return configQuickReplies.stream().map(configQuickReply -> {
            QuickReply quickReply = new QuickReply();
            quickReply.setValue(configQuickReply.getValue());
            quickReply.setExpressions(configQuickReply.getExpressions());
            // isDefault was dropped here, so a configured default never reached the client.
            quickReply.setIsDefault(configQuickReply.getIsDefault());
            return quickReply;
        }).collect(Collectors.toCollection(LinkedList::new));
    }

    @Override
    public ExtensionDescriptor getExtensionDescriptor() {
        ExtensionDescriptor extensionDescriptor = new ExtensionDescriptor(new TaskId(ID));
        extensionDescriptor.setDisplayName("Output Generation");

        ConfigValue configValue = new ConfigValue("Resource URI", FieldType.URI, false, null);
        extensionDescriptor.getConfigs().put(OUTPUT_SET_CONFIG_URI, configValue);
        return extensionDescriptor;
    }
}
