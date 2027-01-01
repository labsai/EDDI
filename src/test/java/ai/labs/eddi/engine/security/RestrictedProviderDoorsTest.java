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
 * <p>
 * It reads source text. A class counts when it names one of the three model
 * services and calls, or refers to, a method of theirs that builds or runs a
 * model, whatever the field is called. Not caught: a class that gets a built
 * model, or a supplier of one, from a listed class; a new service beside those
 * three; a listed class that starts reading its provider from another document;
 * and the direct creates of an import or a sync, which their own tests cover.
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

    /** What builds a model, or runs one it builds. */
    private static final Pattern MODEL_SERVICE = Pattern.compile("\\b(?:ChatModelRegistry|EmbeddingModelFactory|SummarizationService)\\b");
    private static final Pattern BUILDS_OR_RUNS = Pattern
            .compile("(?:\\.|::)\\s*(?:getOrCreate|getOrCreateStreaming|resolveForSideModel|summarize|summarizeWithUsage)\\b");
    /** Vector stores are fetched by a method of the same name. */
    private static final Pattern VECTOR_STORE_CALL = Pattern.compile("(?i)embeddingStoreFactory\\s*\\.\\s*getOrCreate\\w*");
    private static final Pattern COMMENT = Pattern.compile("/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

    /** The method behind each write door, where the check has to stand. */
    private static final Map<String, List<String>> DOORS = Map.of(
            LLM, List.of("updateLlm", "patchLlm", "createLlm", "duplicateLlm"),
            RAG, List.of("update", "createRag", "duplicateRag"),
            AGENT, List.of("checkAndStore", "createAgent", "copyAgent"),
            GROUP, List.of("updateGroup", "createGroup", "duplicateGroup"),
            PARSER, List.of("updateParser", "createParser", "duplicateParser"),
            WORKFLOW, List.of("updateWorkflow", "createWorkflow", "copyWorkflow"));

    @Test
    @DisplayName("every class that builds a model is listed with the store of the document its provider comes from")
    void everyBuilderIsListed() throws IOException {
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                String code = VECTOR_STORE_CALL.matcher(COMMENT.matcher(source).replaceAll("")).replaceAll("");
                if (MODEL_SERVICE.matcher(code).find() && BUILDS_OR_RUNS.matcher(code).find()) {
                    found.add(MAIN.relativize(file).toString().replace('\\', '/'));
                }
            }
        }
        assertEquals(new TreeSet<>(BUILDERS.keySet()), found, "a class that builds a model from a stored document must be listed in BUILDERS with "
                + "that document's store, and the store must call LlmProviderAuthorPolicy");
    }

    @Test
    @DisplayName("each of those stores asks the policy in every method that writes")
    void everyDoorAsks() throws IOException {
        assertEquals(new TreeSet<>(BUILDERS.values().stream().flatMap(List::stream).toList()), new TreeSet<>(DOORS.keySet()));
        for (var store : DOORS.entrySet()) {
            String source = COMMENT.matcher(Files.readString(MAIN.resolve(store.getKey()))).replaceAll("");
            assertTrue(bodyOf(source, "void requireMayAuthorProvider").contains("llmProviderAuthorPolicy.requireMayAuthor("), store.getKey());
            for (String door : store.getValue()) {
                assertTrue(bodyOf(source, "Response " + door).contains("requireMayAuthorProvider("),
                        store.getKey() + "#" + door + " stores a document without asking LlmProviderAuthorPolicy");
            }
        }
    }

    /** The text between the braces of the method {@code declaration} starts. */
    private static String bodyOf(String source, String declaration) {
        int declared = source.indexOf(declaration + "(");
        assertTrue(declared >= 0, "no method '" + declaration + "'");
        int open = source.indexOf('{', declared);
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            depth += c == '{' ? 1 : c == '}' ? -1 : 0;
            if (depth == 0) {
                return source.substring(open, i);
            }
        }
        throw new IllegalStateException("unbalanced braces after '" + declaration + "'");
    }
}
