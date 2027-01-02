/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

import java.util.List;
import java.util.Locale;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * What a provider's own token counts are trusted for. They are multiplied with
 * a price and charged to the budget the whole tenant shares, and whoever writes
 * an agent can name the endpoint that reports them. So a count is held to what
 * the call can plausibly have used:
 * <ul>
 * <li><b>input</b> of a text-only request: twice its UTF-8 bytes plus
 * {@value #MARGIN} (a token is rarely shorter than a byte; the margin is for
 * prompts a provider adds);</li>
 * <li><b>output</b>: twice the call's output limit plus {@value #MARGIN}, when
 * it sets one (some providers leave reasoning out of that limit);</li>
 * <li><b>always</b> the operator's absolute maximum per call, the only cap for
 * a request with images, audio or files, or without an output limit.</li>
 * </ul>
 * A count above its cap is charged <em>at</em> the cap, logged and counted. The
 * call never fails over it: the provider has been paid. A wrong cap undercounts
 * real spend, which is why each one is visible.
 */
public final class ReportedUsage {

    private static final Logger LOGGER = Logger.getLogger(ReportedUsage.class);

    /** Calls whose reported count, or named model, was above its cap. */
    public static final String CAPPED_COUNTER = "eddi.llm.usage.capped";
    /** Calls that reported no usage and were charged for an estimate. */
    public static final String ESTIMATED_COUNTER = "eddi.llm.usage.estimated";

    public static final int DEFAULT_MAX_INPUT_TOKENS = 2_000_000;
    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 200_000;

    static final int MARGIN = 10_000;
    /**
     * UTF-8 bytes per token of an estimate. Low for English, so that it errs high,
     * and about one token a character for Chinese, Japanese and Korean.
     */
    static final int BYTES_PER_TOKEN = 3;

    private static volatile int maxInputTokens = DEFAULT_MAX_INPUT_TOKENS;
    private static volatile int maxOutputTokens = DEFAULT_MAX_OUTPUT_TOKENS;

    private ReportedUsage() {
    }

    /**
     * Sets the absolute maximums; one that is not positive means its default and is
     * logged.
     */
    public static void setMaximums(int inputTokens, int outputTokens) {
        maxInputTokens = maximum("eddi.llm.pricing.max-input-tokens-per-call", inputTokens, DEFAULT_MAX_INPUT_TOKENS);
        maxOutputTokens = maximum("eddi.llm.pricing.max-output-tokens-per-call", outputTokens, DEFAULT_MAX_OUTPUT_TOKENS);
    }

    private static int maximum(String property, int value, int fallback) {
        if (value > 0) {
            return value;
        }
        LOGGER.warnf("%s=%d is not a positive number; the default %d is used", property, value, fallback);
        return fallback;
    }

    /** {@code raw} held to the absolute maximums, without looking at the call. */
    static TokenUsage atMostTheMaximums(TokenUsage raw) {
        return new TokenUsage(atMost(raw.inputTokenCount(), maxInputTokens), atMost(raw.outputTokenCount(), maxOutputTokens));
    }

    private static Integer atMost(Integer count, int maximum) {
        return count == null ? null : Math.min(count, maximum);
    }

    /**
     * Counts a call whose endpoint named a model that is dearer in the catalog than
     * the one configured. The configured one's price was charged: either the
     * endpoint overstated it, or a dearer model really answered.
     */
    static void countDearerModel(String provider) {
        Metrics.counter(CAPPED_COUNTER, "provider", tag(provider), "kind", "model").increment();
    }

    /**
     * Who made a call, for the log line. Read on the thread that makes the call: a
     * streamed answer completes on the HTTP client's.
     */
    public record Origin(String agentId, String conversationId) {

        public static Origin current() {
            return new Origin(text(MDC.get("agentId")), text(MDC.get("conversationId")));
        }

        private static String text(Object value) {
            return value == null ? "unknown" : value.toString();
        }
    }

    /** The most one call is charged for. */
    record Caps(int input, int output, Origin origin) {

        static Caps of(ChatRequest request, Origin origin) {
            long input = maxInputTokens;
            long output = maxOutputTokens;
            if (request != null) {
                RequestSize size = RequestSize.of(request);
                if (!size.media()) {
                    input = Math.min(input, 2 * size.bytes() + MARGIN);
                }
                Integer limit = outputLimit(request);
                if (limit != null && limit > 0) {
                    output = Math.min(output, 2L * limit + MARGIN);
                }
            }
            return new Caps((int) input, (int) output, origin);
        }

        long input(long reported, String provider) {
            return cap(reported, input, "input", provider, origin);
        }

        long output(long reported, String provider) {
            return cap(reported, output, "output", provider, origin);
        }
    }

    /**
     * The embedding tokens to charge: the provider's count, held to what the text
     * can have used, or {@code estimated} (four characters a token) when it reports
     * none.
     *
     * @param where
     *            the knowledge base, for the log line
     */
    public static long embeddingTokens(Integer reported, long estimated, String provider, String where) {
        if (reported == null || reported <= 0) {
            return estimated;
        }
        // Two tokens a character: what the byte rule gives for plain text.
        long cap = saturatedLong(Math.max(0, estimated) * 8.0) + MARGIN;
        return cap(reported, cap, "embedding", provider, new Origin(where, "none"));
    }

    private static long cap(long reported, long cap, String kind, String provider, Origin origin) {
        if (reported <= cap) {
            return reported;
        }
        Metrics.counter(CAPPED_COUNTER, "provider", tag(provider), "kind", kind).increment();
        LOGGER.warnf("The provider '%s' reported %d %s tokens for one call, more than it can plausibly have used; %d are charged "
                + "(agent or knowledge base %s, conversation %s)", sanitize(provider), reported, kind, cap,
                sanitize(origin == null ? null : origin.agentId()), sanitize(origin == null ? null : origin.conversationId()));
        return cap;
    }

    /**
     * The usage of a call whose provider reported none, from its text. A call
     * without usage would otherwise cost nothing and not even count as unpriced.
     */
    static TokenUsage estimate(ChatRequest request, AiMessage answer, String provider) {
        long in = request == null ? 0 : RequestSize.of(request).bytes() / BYTES_PER_TOKEN + 1;
        long out = answer == null ? 0 : utf8Length(textOf(answer)) / BYTES_PER_TOKEN + 1;
        Metrics.counter(ESTIMATED_COUNTER, "provider", tag(provider)).increment();
        return new TokenUsage(MeteredTokenUsage.saturated(in), MeteredTokenUsage.saturated(out));
    }

    private static String tag(String provider) {
        return provider == null || provider.isBlank() ? "unknown" : provider.toLowerCase(Locale.ROOT);
    }

    private static Integer outputLimit(ChatRequest request) {
        ChatRequestParameters parameters = request.parameters();
        if (parameters instanceof OpenAiChatRequestParameters openAi && openAi.maxCompletionTokens() != null) {
            return openAi.maxCompletionTokens();
        }
        return parameters == null ? null : parameters.maxOutputTokens();
    }

    /** What EDDI sent: its text, and whether there was anything but text. */
    private record RequestSize(long bytes, boolean media) {

        static RequestSize of(ChatRequest request) {
            long bytes = 0;
            boolean media = false;
            for (ChatMessage message : request.messages()) {
                List<Content> contents = contents(message);
                if (contents == null) {
                    bytes += utf8Length(text(message));
                    continue;
                }
                for (Content content : contents) {
                    if (content instanceof TextContent part && part.text() != null) {
                        bytes += utf8Length(part.text());
                    } else {
                        media = true;
                    }
                }
            }
            String schema = (request.toolSpecifications() == null ? "" : request.toolSpecifications().toString())
                    + (request.responseFormat() == null ? "" : request.responseFormat().toString());
            return new RequestSize(bytes + utf8Length(schema), media);
        }

        private static List<Content> contents(ChatMessage message) {
            if (message instanceof UserMessage user) {
                return user.contents();
            }
            return message instanceof ToolExecutionResultMessage result ? result.contents() : null;
        }

        private static String text(ChatMessage message) {
            if (message instanceof SystemMessage system) {
                return system.text();
            }
            return message instanceof AiMessage ai ? textOf(ai) : String.valueOf(message);
        }
    }

    private static String textOf(AiMessage message) {
        StringBuilder text = new StringBuilder();
        text.append(message.text() == null ? "" : message.text());
        text.append(message.thinking() == null ? "" : message.thinking());
        if (message.hasToolExecutionRequests()) {
            message.toolExecutionRequests().forEach(call -> text.append(call));
        }
        return text.toString();
    }

    /** The UTF-8 length of {@code text}, without encoding it. */
    static long utf8Length(String text) {
        long bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // A surrogate is half of a four-byte character.
            bytes += c < 0x80 ? 1 : c < 0x800 || Character.isSurrogate(c) ? 2 : 3;
        }
        return bytes;
    }

    private static long saturatedLong(double value) {
        return (long) Math.min(value, Long.MAX_VALUE / 2.0);
    }
}
