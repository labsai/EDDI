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
import java.util.regex.Matcher;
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
 * Write methods are found by the store call they make themselves, so one that
 * writes through a new helper is judged at the helper.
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

    /** A call that stores a document of the store it stands in. */
    private static final Pattern WRITES = Pattern
            .compile("\\b(?:restVersionInfo\\s*\\.\\s*(?:create|createDocument|update|patch)|\\w+Store\\s*\\.\\s*(?:create|update))\\(");
    private static final Pattern ASKS = Pattern.compile("\\brequireMayAuthorProvider\\(|\\bllmProviderAuthorPolicy\\s*\\.\\s*requireMayAuthor\\(");
    /** A method of the class itself: four spaces in, as the formatter writes it. */
    private static final Pattern METHOD = Pattern.compile("(?m)^ {4}(?! )[^\\n=;(]*\\b(\\w+)\\([^;{]*\\{");

    /** Methods that write without asking, and why each may. */
    private static final Map<String, Set<String>> NEED_NOT_ASK = Map.of(AGENT, Set.of(
            // The write of checkAndStore, which asks; see onlyTheCheckedPathStoresAnAgent.
            "updateWithCompatibility",
            // Change the signing identity of the stored agent and nothing else.
            "createSigningKey", "supersedeSigningKey", "setMinimumSignatureAlgorithm", "revokeSigningKey"));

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
    @DisplayName("each of those stores asks the policy in every method that writes a document")
    void everyDoorAsks() throws IOException {
        for (String store : new TreeSet<>(BUILDERS.values().stream().flatMap(List::stream).toList())) {
            String source = withoutComments(store);
            Set<String> silent = new TreeSet<>();
            int asking = 0;
            Matcher method = METHOD.matcher(source);
            while (method.find()) {
                String body = bodyAt(source, method.end() - 1);
                if (WRITES.matcher(body).find()) {
                    if (ASKS.matcher(body).find()) {
                        asking++;
                    } else {
                        silent.add(method.group(1));
                    }
                }
            }
            assertEquals(new TreeSet<>(NEED_NOT_ASK.getOrDefault(store, Set.of())), silent,
                    store + ": these methods store a document without asking LlmProviderAuthorPolicy");
            assertTrue(asking >= 2, store + ": only " + asking + " writing method(s) found, so this test no longer reads the class");
        }
    }

    @Test
    @DisplayName("an agent update is stored by one method, called only by the one that asks")
    void onlyTheCheckedPathStoresAnAgent() throws IOException {
        String source = withoutComments(AGENT);
        int checked = source.indexOf("Response checkAndStore(");
        String body = bodyAt(source, source.indexOf('{', checked));
        assertTrue(ASKS.matcher(body).find());
        // Its declaration and this one call.
        assertEquals(3, source.split("\\bupdateWithCompatibility\\(", -1).length);
        assertTrue(body.contains("updateWithCompatibility("));
    }

    private static String withoutComments(String store) throws IOException {
        return COMMENT.matcher(Files.readString(MAIN.resolve(store)).replace("\r\n", "\n")).replaceAll("");
    }

    /** The text from the brace at {@code open} to the one that closes it. */
    private static String bodyAt(String source, int open) {
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            depth += c == '{' ? 1 : c == '}' ? -1 : 0;
            if (depth == 0) {
                return source.substring(open, i);
            }
        }
        throw new IllegalStateException("unbalanced braces at " + open);
    }
}
