/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.configs.shared.FailureClass;
import ai.labs.eddi.configs.shared.LlmFailureClassifier;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.modules.llm.impl.ChatModelRegistry;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.llm.impl.ProviderRetryHints;
import ai.labs.eddi.modules.llm.impl.ProviderThrottledException;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The companion text, from a chat model built by {@link ChatModelRegistry} —
 * which resolves global variables and vault references and enforces a secret's
 * {@code allowedHosts}, as for every LLM task.
 *
 * <p>
 * One user message: the instructions as text, then the image. No system prompt,
 * no tools, no conversation; the answer is capped at {@code maxOutputTokens} by
 * the request and at {@link MultimodalSettings#MAX_COMPANION_CHARACTERS}
 * afterwards.
 */
@ApplicationScoped
public class ChatCompanionTextGenerator implements CompanionTextGenerator {

    private final ChatModelRegistry chatModelRegistry;

    @Inject
    public ChatCompanionTextGenerator(ChatModelRegistry chatModelRegistry) {
        this.chatModelRegistry = chatModelRegistry;
    }

    @Override
    public String describe(MediaSegment segment, MultimodalSettings.CompanionText settings) {
        if (settings == null || !settings.configured()) {
            throw new CompanionTextException(CompanionTextException.Kind.CONFIGURATION,
                    "No companionText model is configured", null);
        }
        if (segment.modality() != MediaModality.IMAGE) {
            throw new CompanionTextException("Companion text for " + segment.modality().id() + " is not supported yet");
        }
        String provider = settings.getProvider().trim();
        ChatModel model;
        try {
            Map<String, String> parameters = settings.getParameters() == null
                    ? new HashMap<>()
                    : new HashMap<>(settings.getParameters());
            chatModelRegistry.requireLiteralCredentialStays(provider, parameters);
            model = chatModelRegistry.getOrCreate(provider, parameters,
                    // The access an ingestion run holds: no agent, so a secret the companion
                    // model's key names must be granted to knowledge-base ingestion.
                    RagIngestionService.KNOWLEDGE_BASE_INGESTION);
        } catch (ChatModelRegistry.UnsupportedLlmTaskException | RuntimeException e) {
            throw new CompanionTextException(CompanionTextException.Kind.CONFIGURATION,
                    "The companion model could not be built: " + e.getMessage(), e);
        }
        Image image = Image.builder()
                .base64Data(Base64.getEncoder().encodeToString(segment.bytes()))
                .mimeType(segment.mimeType())
                .build();
        ChatRequest request = ChatRequest.builder()
                .messages(UserMessage.from(TextContent.from(settings.instructionsOrDefault()), ImageContent.from(image)))
                .maxOutputTokens(settings.maxOutputTokensOrDefault())
                .build();
        ChatResponse response;
        try {
            response = model.chat(request);
        } catch (RuntimeException e) {
            Optional<ProviderRetryHints.Hint> hint = ProviderRetryHints.parse(e);
            if (hint.isPresent()) {
                throw new ProviderThrottledException(provider, hint.get().retryAfter(), hint.get().daily(),
                        hint.get().quotaId(), e);
            }
            throw new CompanionTextException(kindOf(e), "The companion model failed: " + e.getMessage(), e);
        }
        String text = response == null || response.aiMessage() == null ? null : response.aiMessage().text();
        return CompanionTextGenerator.capped(text);
    }

    /**
     * A failure that is not a throttle, by what a later attempt can do about it: a
     * 5xx or a timeout may pass; a 401/403 or an unknown model fails every image
     * the same way; anything else is about this image.
     */
    static CompanionTextException.Kind kindOf(Throwable failure) {
        FailureClass cls = LlmFailureClassifier.classify(failure).cls();
        return switch (cls) {
            case TRANSIENT, TIMEOUT, RATE_LIMITED -> CompanionTextException.Kind.TRANSIENT;
            case AUTH, MODEL_NOT_FOUND, QUOTA_EXHAUSTED -> CompanionTextException.Kind.CONFIGURATION;
            default -> CompanionTextException.Kind.CONTENT;
        };
    }
}
