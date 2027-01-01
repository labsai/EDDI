/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every document that can name a model provider is stored behind
 * {@link LlmProviderAuthorPolicy}. The policy recognises a provider wherever it
 * is written, but only in a document somebody hands it: a parser's
 * {@code semanticFallback} ran on Bedrock for an editor because its store never
 * asked.
 * <p>
 * The list is kept honest from the other end, the code that builds a model: a
 * new class that does must be added to {@link #BUILDERS} with the store of the
 * document its provider comes from, and that store has to call the policy.
 */
class RestrictedProviderDoorsTest {

    private static final Path MAIN = Path.of("src/main/java/ai/labs/eddi");

    private static final String LLM = "configs/llm/rest/RestLlmStore.java";
    private static final String RAG = "configs/rag/rest/RestRagStore.java";
    private static final String AGENT = "configs/agents/rest/RestAgentStore.java";
    private static final String GROUP = "configs/groups/rest/RestAgentGroupStore.java";
    private static final String PARSER = "configs/parser/rest/RestParserStore.java";
    private static final String WORKFLOW = "configs/workflows/rest/RestWorkflowStore.java";

    /** Takes its provider from its callers, which are listed themselves. */
    private static final List<String> FROM_ITS_CALLERS = List.of();

    private static final Map<String, List<String>> BUILDERS = Map.ofEntries(
            Map.entry("engine/documents/job/SummaryStage.java", List.of(LLM)),
            Map.entry("engine/internal/ConversationTitleService.java", List.of(AGENT)),
            Map.entry("engine/internal/groups/GroupContextBuilder.java", List.of(GROUP)),
            Map.entry("engine/internal/groups/ServiceConvergenceJudge.java", List.of(GROUP)),
            Map.entry("engine/internal/groups/StanceSummaryEngine.java", List.of(GROUP)),
            Map.entry("engine/runtime/internal/DreamService.java", List.of(AGENT)),
            Map.entry("engine/runtime/internal/LessonConsolidationService.java", List.of(GROUP)),
            Map.entry("modules/ingestion/IngestionPipeline.java", List.of(RAG)),
            Map.entry("modules/ingestion/KnowledgeBaseInspector.java", List.of(RAG)),
            Map.entry("modules/ingestion/KnowledgeBaseReembedService.java", List.of(RAG)),
            Map.entry("modules/ingestion/media/ChatCompanionTextGenerator.java", List.of(RAG)),
            Map.entry("modules/llm/guardrails/impl/GuardrailModelClient.java", List.of(LLM)),
            Map.entry("modules/llm/impl/CascadingModelExecutor.java", List.of(LLM)),
            Map.entry("modules/llm/impl/ConversationSummarizer.java", List.of(LLM)),
            Map.entry("modules/llm/impl/DocumentModalityBridge.java", List.of(LLM)),
            Map.entry("modules/llm/impl/LlmTask.java", List.of(LLM)),
            Map.entry("modules/llm/impl/RagContextProvider.java", List.of(RAG)),
            Map.entry("modules/llm/impl/SummarizationService.java", FROM_ITS_CALLERS),
            Map.entry("modules/llm/impl/ToolResponseTruncator.java", List.of(LLM)),
            Map.entry("modules/nlp/InputParserTask.java", List.of(PARSER, WORKFLOW)),
            Map.entry("modules/rag/RagIngestionService.java", List.of(RAG)));

    private static final Pattern BUILDS_A_MODEL = Pattern.compile(
            "(?i)(?:registry|embeddingModelFactory)\\s*\\.\\s*(?:getOrCreate|getOrCreateStreaming|resolveForSideModel)\\(");
    private static final Pattern SUMMARIZES = Pattern.compile("(?i)(?:summarizationService|summarizer)\\s*\\.\\s*summarize(?:WithUsage)?\\(");

    @Test
    @DisplayName("every class that builds a model is listed with the store of the document its provider comes from")
    void everyBuilderIsListed() throws IOException {
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (BUILDS_A_MODEL.matcher(source).find()
                        || source.contains("SummarizationService") && SUMMARIZES.matcher(source).find()) {
                    found.add(MAIN.relativize(file).toString().replace('\\', '/'));
                }
            }
        }
        assertEquals(new TreeSet<>(BUILDERS.keySet()), found, "a class that builds a model from a stored document must be listed in BUILDERS with "
                + "that document's store, and the store must call LlmProviderAuthorPolicy");
    }

    @Test
    @DisplayName("each of those stores asks the policy on create, update and duplicate")
    void everyStoreAsks() throws IOException {
        Map<String, Integer> calls = new TreeMap<>();
        for (String store : BUILDERS.values().stream().flatMap(List::stream).distinct().toList()) {
            String source = Files.readString(MAIN.resolve(store));
            assertTrue(source.contains("llmProviderAuthorPolicy.requireMayAuthor("), store + " never asks LlmProviderAuthorPolicy");
            // The declaration counts as one: create, update and duplicate make three more.
            calls.put(store, source.split("requireMayAuthorProvider\\(", -1).length - 1);
        }
        calls.forEach((store, count) -> assertTrue(count >= 4, store + " asks the policy on " + (count - 1) + " of its write doors only"));
    }
}
