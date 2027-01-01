/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.perf;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Conversations shaped like stored production ones, for the microbenchmarks in
 * this package: per step an input, parsed expressions, actions, an LLM answer,
 * the audit entries an LLM turn leaves (compiled prompt, token usage, cost) and
 * the matching conversation output; long-term and conversation properties. Not
 * a test; never run by surefire.
 * <p>
 * About 5 KB per step as BSON: 10 steps make the ~50 KB document, 80 steps the
 * ~400 KB production average.
 */
public final class ConversationCorpus {

    private ConversationCorpus() {
    }

    /** A live memory of {@code steps} steps whose baseline is all but the last. */
    public static ConversationMemory memory(int steps, long seed) {
        Random random = new Random(seed);
        var memory = new ConversationMemory("6763f0d2a1b2c3d4e5f60718", "6763f0d2a1b2c3d4e5f60719", 3, "user-42");
        for (int p = 0; p < 12; p++) {
            putProperty(memory, new Property("slot" + p, "value " + text(random, 40),
                    p % 3 == 0 ? Property.Scope.longTerm : Property.Scope.conversation), PROPERTY_TIME);
        }
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("name", "Ana Müller");
        profile.put("tier", "gold");
        profile.put("visits", 17);
        putProperty(memory, new Property("profile", profile, Property.Scope.longTerm), PROPERTY_TIME);
        for (int i = 0; i < steps; i++) {
            if (i > 0) {
                memory.startNextStep();
            }
            fill(memory, i, random);
        }
        memory.setConversationState(ConversationState.READY);
        memory.setRevision(steps);
        memory.setPersistedStepCount(steps - 1);
        return memory;
    }

    private static final Date PROPERTY_TIME = new Date(1_764_999_000_000L);

    /**
     * Sets a conversation property as {@code ConversationProperties.put} does, but
     * with the step entry it mirrors stamped {@code at} instead of the current
     * time, so two conversations built alike are byte-for-byte alike.
     */
    public static void putProperty(ConversationMemory memory, Property property, Date at) {
        memory.getConversationProperties().put(property.getName(), property);
        if (property.getScope() != Property.Scope.step) {
            memory.getCurrentStep().storeData(new Data<>("properties:" + property.getName(), List.of(property), List.of(List.of(property)), at));
        }
    }

    private static void fill(ConversationMemory memory, int i, Random random) {
        var step = memory.getCurrentStep();
        Date now = new Date(1_765_000_000_000L + i * 61_000L + random.nextInt(999));
        String input = "Question " + i + ": " + text(random, 120);
        step.storeData(new Data<>("input:initial", input, List.of(input), now, true));
        step.storeData(new Data<>("input", input, List.of(input), now, true));
        List<String> expressions = List.of("unknown(" + i + ")", "greeting(hello)", "intent(question)");
        step.storeData(new Data<>("expressions:parsed", String.join(",", expressions), null, now, false));
        List<String> actions = List.of("send_message", "llm_answer", "track_" + (i % 4));
        step.storeData(new Data<Object>("actions", actions, null, now, true));
        String answer = text(random, 800) + " — ünïcødé ✓ " + i;
        step.storeData(new Data<>("output:text:llm", answer, null, now, true));
        step.storeData(new Data<>("audit:compiled_prompt", "You are a helpful assistant. " + text(random, 1000), null, now, false));
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("inputTokens", 1200 + random.nextInt(800));
        usage.put("outputTokens", 300 + random.nextInt(300));
        usage.put("totalTokens", 2000L + random.nextInt(900));
        step.storeData(new Data<Object>("audit:token_usage", usage, null, now, false));
        step.storeData(new Data<Object>("audit:cost", 0.0012 + random.nextDouble() / 1000, null, now, false));
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("type", "object");
        context.put("value", Map.of("locale", "de-AT", "channel", "web"));
        step.storeData(new Data<Object>("context:userInfo", context, null, now, false));

        ConversationOutput output = step.getConversationOutput();
        output.put("input", input);
        output.put("expressions", expressions);
        output.put("actions", actions);
        List<Object> outputs = new ArrayList<>();
        Map<String, Object> textOutput = new LinkedHashMap<>();
        textOutput.put("type", "text");
        textOutput.put("text", answer);
        outputs.add(textOutput);
        output.put("output", outputs);
    }

    private static final String WORDS = "the quick brown fox jumps over lazy dog conversation agent memory step "
            + "customer order invoice delivery weather tomorrow please thanks account balance policy refund";

    private static String text(Random random, int length) {
        String[] words = WORDS.split(" ");
        StringBuilder sb = new StringBuilder(length + 16);
        while (sb.length() < length) {
            sb.append(words[random.nextInt(words.length)]).append(' ');
        }
        return sb.substring(0, length);
    }
}
