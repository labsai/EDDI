/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.modules.llm.impl.ProviderThrottledException;

import java.util.regex.Pattern;

/**
 * Writes a media segment's companion text — a caption for an image, and in
 * later phases OCR for a PDF page or a transcript for audio and video — with
 * the knowledge base's configured chat model.
 *
 * <p>
 * The media is data, never template input, and the call has no tools: what an
 * image shows is attacker-writable, like any crawled page, and is treated as
 * retrieved content from then on ({@link #capped} neutralises it).
 */
public interface CompanionTextGenerator {

    /**
     * @return the text, at most {@link MultimodalSettings#MAX_COMPANION_CHARACTERS}
     *         characters; never null, possibly blank
     * @throws ProviderThrottledException
     *             when the companion model's provider refused for its quota — the
     *             caption is owed, nothing has failed
     * @throws CompanionTextException
     *             when the model could not describe the segment; its
     *             {@link CompanionTextException#kind()} says whether a later
     *             attempt can help
     */
    String describe(MediaSegment segment, MultimodalSettings.CompanionText settings);

    /** The companion model could not describe a segment. */
    class CompanionTextException extends RuntimeException {

        /** What a failure says about trying again. */
        public enum Kind {
            /** A 5xx, a timeout, a dropped connection: the next run may succeed. */
            TRANSIENT,
            /**
             * The model, its key or its parameters are wrong — a 401, a 403, an unknown
             * model, an unbuildable client. Every segment would fail the same way: the run
             * stops with the reason.
             */
            CONFIGURATION,
            /** This segment, not the setup: an empty answer, a refusal, a bad request. */
            CONTENT
        }

        private final Kind kind;

        public CompanionTextException(String message, Throwable cause) {
            this(Kind.CONTENT, message, cause);
        }

        public CompanionTextException(String message) {
            this(Kind.CONTENT, message, null);
        }

        public CompanionTextException(Kind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind == null ? Kind.CONTENT : kind;
        }

        public Kind kind() {
            return kind;
        }
    }

    /**
     * A companion model's quota stopped a caption that is all a segment would be
     * stored as ({@code CAPTION}): the document waits for {@code notBefore}, but
     * the run — and its text documents — carry on. Not a
     * {@link ProviderThrottledException}, which stops the whole run.
     */
    final class CompanionThrottledException extends RuntimeException {
        private final transient ProviderThrottledException throttle;

        public CompanionThrottledException(ProviderThrottledException throttle) {
            super(throttle.getMessage(), throttle);
            this.throttle = throttle;
        }

        public ProviderThrottledException throttle() {
            return throttle;
        }
    }

    /**
     * A line that would read as a new retrieved-source block in the agent's
     * context.
     */
    Pattern SOURCE_HEADER_LINE = Pattern.compile("(?m)^([ \\t]*)(#{1,6}[ \\t]*Source[ \\t]*:)",
            Pattern.CASE_INSENSITIVE);

    /** Control characters, except tab and newline. */
    Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");

    /**
     * What the model answered, made safe to store: control characters removed, a
     * line that would open a new {@code ### Source:} block in the agent's context
     * quoted, and capped at {@link MultimodalSettings#MAX_COMPANION_CHARACTERS}.
     */
    static String capped(String text) {
        if (text == null) {
            return "";
        }
        String cleaned = CONTROL.matcher(text.replace("\r\n", "\n").replace('\r', '\n')).replaceAll("").strip();
        cleaned = SOURCE_HEADER_LINE.matcher(cleaned).replaceAll("$1> $2");
        return cleaned.length() <= MultimodalSettings.MAX_COMPANION_CHARACTERS
                ? cleaned
                : cleaned.substring(0, MultimodalSettings.MAX_COMPANION_CHARACTERS);
    }
}
