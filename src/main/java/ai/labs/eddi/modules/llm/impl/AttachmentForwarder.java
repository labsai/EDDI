/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.capability.ModelCapabilityService;
import ai.labs.eddi.modules.llm.governance.ToolResultProvenance;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.utils.LogSanitizer;
import dev.langchain4j.data.message.AudioContent;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENTS;
import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENT_ERRORS;
import static ai.labs.eddi.engine.memory.MemoryKeys.ATTACHMENT_EXTRACTS;
import static ai.labs.eddi.modules.llm.tools.UrlValidationUtils.validateUrl;

/**
 * The single place attachments become langchain4j {@link Content} on the
 * outgoing user message. Replaces the image-only
 * {@code MultimodalMessageEnhancer} and the divergent handling in
 * {@code convertMessage}.
 * <p>
 * Per attachment it resolves bytes from any source (stored blob, URL, inline
 * base64) under uniform per-file and aggregate byte caps, gates on
 * {@link ModelCapabilityService}, and emits the right content:
 * <ul>
 * <li>{@code image/*} → {@link ImageContent} when the model has vision (URL
 * kept as-is when the provider fetches URLs, otherwise downloaded and inlined),
 * else a metadata note.</li>
 * <li>{@code application/pdf} → native {@link PdfFileContent} when the model
 * supports documents, else PDFBox text extraction inlined as
 * {@link TextContent}.</li>
 * <li>text-like ({@code text/*}, JSON, XML, CSV, YAML) → decoded and inlined
 * (no capability required).</li>
 * <li>{@code audio/*} → {@link AudioContent} when supported, else a note.</li>
 * <li>anything else → a metadata note pointing at the {@code readAttachment}
 * tool.</li>
 * </ul>
 * Extracted text is persisted to {@code attachments:extracts} (for history
 * stitching) and every drop/skip/gate is appended to {@code attachments:errors}
 * — never silent.
 *
 * @since 6.1.0
 */
@ApplicationScoped
public class AttachmentForwarder {

    private static final Logger LOGGER = Logger.getLogger(AttachmentForwarder.class);

    private final IAttachmentStore attachmentStore;
    private final ModelCapabilityService capabilityService;
    private final AttachmentTextExtractor textExtractor;
    private final OutboundHttp http;
    private final long maxForwardBytes;
    private final long maxAggregateBytes;
    private final Counter forwardedCounter;
    private final Counter reinlinedCounter;
    private final Counter errorsCounter;

    @Inject
    public AttachmentForwarder(IAttachmentStore attachmentStore,
            ModelCapabilityService capabilityService,
            AttachmentTextExtractor textExtractor,
            OutboundHttp http,
            MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.attachments.max-forward-bytes",
                            defaultValue = "10485760") long maxForwardBytes,
            @ConfigProperty(name = "eddi.attachments.max-forward-aggregate-bytes",
                            defaultValue = "20971520") long maxAggregateBytes) {
        this.attachmentStore = attachmentStore;
        this.capabilityService = capabilityService;
        this.textExtractor = textExtractor;
        this.http = http;
        this.forwardedCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.forwarded") : null;
        // Separate from `forwarded`: a re-inline repeats every attachment-free
        // turn, so folding it into the first-time counter would quietly turn one
        // screenshot in a 20-turn conversation into ~20 "forwarded" attachments
        // for anyone alerting on that meter.
        this.reinlinedCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.reinlined") : null;
        this.errorsCounter = meterRegistry != null ? meterRegistry.counter("eddi.attachment.errors") : null;
        this.maxForwardBytes = maxForwardBytes;
        this.maxAggregateBytes = maxAggregateBytes;
    }

    /**
     * Enhance the last {@link UserMessage} in {@code messages} (modified in place)
     * with content for the current step's attachments, gated on the model's
     * capabilities. Extracted text and error notes are persisted to step data.
     *
     * @param messages
     *            the outgoing chat messages (modified in place)
     * @param memory
     *            conversation memory for the current turn
     * @param provider
     *            the resolved LLM provider (e.g. {@code openai})
     * @param model
     *            the resolved model name
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model) {
        forward(messages, memory, provider, model,
                ModelCapabilityService.Support.AUTO,
                ModelCapabilityService.Support.AUTO,
                ModelCapabilityService.Support.AUTO);
    }

    /**
     * Overload honoring per-task multimodal overrides (from
     * {@code LlmConfiguration.Task.multimodal}). {@code AUTO} defers to the
     * capability service's deployment/built-in defaults.
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model,
                        ModelCapabilityService.Support visionOverride,
                        ModelCapabilityService.Support documentsOverride,
                        ModelCapabilityService.Support audioOverride) {
        forward(messages, memory, provider, model, visionOverride, documentsOverride, audioOverride, true);
    }

    /**
     * As above; {@code record=false} builds the content without touching the step
     * data or the meters. A cascade step on a different endpoint re-forwards the
     * same attachments for its own prompt, and the turn's errors and counts were
     * already recorded once, by the task-level pass.
     */
    public void forward(List<ChatMessage> messages, IConversationMemory memory, String provider, String model,
                        ModelCapabilityService.Support visionOverride,
                        ModelCapabilityService.Support documentsOverride,
                        ModelCapabilityService.Support audioOverride, boolean record) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        List<Attachment> attachments = readAttachments(memory);
        if (attachments.isEmpty()) {
            noteAttachmentsFromEarlierTurns(messages, memory, provider, model, visionOverride, record);
            return;
        }
        int lastUserIdx = lastUserMessageIndex(messages);
        if (lastUserIdx < 0) {
            return;
        }

        UserMessage original = (UserMessage) messages.get(lastUserIdx);
        List<Content> contents = new ArrayList<>(original.contents());

        List<String> extracts = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        long[] aggregate = {0L};
        int added = 0;

        for (Attachment att : attachments) {
            Content content = process(att, memory.getConversationId(), provider, model, aggregate, extracts, errors,
                    visionOverride, documentsOverride, audioOverride);
            if (content != null) {
                contents.add(content);
                added++;
            }
        }

        if (added > 0) {
            messages.set(lastUserIdx, UserMessage.from(contents));
            LOGGER.debugf("Forwarded %d attachment content item(s) to the LLM", added);
        }
        if (record) {
            recordMetrics(added, errors.size());
            persist(memory.getCurrentStep(), extracts, errors);
        }
    }

    /**
     * Largest number of earlier-turn files named in the reminder note. Beyond this
     * the note says how many more there are and leaves finding them to
     * {@code listAttachments}.
     */
    private static final int MAX_EARLIER_ATTACHMENTS_NOTED = 10;

    /**
     * How many earlier-turn IMAGES are re-inlined for a vision model on a later
     * turn. Text documents have {@code readAttachment}; an image has no tool-shaped
     * fallback — there is no OCR — so without re-inlining, "attach a screenshot,
     * then ask about it" dead-ends in "no readable content". Most-recent-first, so
     * the cap keeps the flow (the screenshot just discussed) while an old
     * image-heavy conversation does not re-pay its whole gallery every turn.
     */
    private static final int MAX_EARLIER_IMAGES_REINLINED = 3;

    /**
     * On a turn that carries no attachments of its own, re-inline the most recent
     * earlier-turn images when the model has vision, and remind the model of the
     * remaining files with a pointer at the {@code readAttachment} tool.
     * <p>
     * A document is inlined only on the turn it arrives — re-sending it every turn
     * would burn the context window, and its text stays reachable through
     * {@code readAttachment}. Images are the exception (see
     * {@link #MAX_EARLIER_IMAGES_REINLINED}): a vision model gets the recent ones
     * again as real image content, because no tool can substitute for seeing them.
     * Everything else gets the one-line note: the content stays out of the prompt,
     * the knowledge that it exists does not.
     */
    private void noteAttachmentsFromEarlierTurns(List<ChatMessage> messages, IConversationMemory memory,
                                                 String provider, String model,
                                                 ModelCapabilityService.Support visionOverride, boolean record) {
        List<Attachment> earlier = AttachmentContextExtractor.attachmentsFromPreviousTurns(memory);
        if (earlier.isEmpty()) {
            return;
        }
        int lastUserIdx = lastUserMessageIndex(messages);
        if (lastUserIdx < 0) {
            return;
        }

        boolean vision = capabilityService.supportsVision(provider, model, visionOverride);
        List<Attachment> reinline = new ArrayList<>();
        List<Attachment> noteOnly = new ArrayList<>();
        for (Attachment att : earlier) {
            String mime = att.getMimeType() == null ? "" : att.getMimeType().toLowerCase(Locale.ROOT);
            if (vision && mime.startsWith("image/") && reinline.size() < MAX_EARLIER_IMAGES_REINLINED) {
                reinline.add(att);
            } else {
                noteOnly.add(att);
            }
        }

        UserMessage original = (UserMessage) messages.get(lastUserIdx);
        List<Content> contents = new ArrayList<>(original.contents());

        List<String> errors = new ArrayList<>();
        long[] aggregate = {0L};
        int inlined = 0;
        for (Attachment att : reinline) {
            // Same caps, byte resolution and vision gating as a current-turn
            // image; a resolve failure degrades to the skip note, never a throw.
            Content content = process(att, memory.getConversationId(), provider, model, aggregate,
                    new ArrayList<>(), errors, visionOverride,
                    ModelCapabilityService.Support.AUTO, ModelCapabilityService.Support.AUTO);
            if (content != null) {
                contents.add(content);
                // Only an actual image counts as re-inlined: a failed store load
                // or cap skip comes back as a TextContent note — the model is
                // told, but counting it would claim "1 image re-inlined" (and
                // increment the counter) on every remaining turn of a
                // conversation whose blob is permanently gone.
                if (content instanceof ImageContent) {
                    inlined++;
                }
            }
        }

        if (!noteOnly.isEmpty()) {
            StringBuilder note = new StringBuilder(
                    "[Files shared earlier in this conversation and still available: ");
            int named = Math.min(noteOnly.size(), MAX_EARLIER_ATTACHMENTS_NOTED);
            for (int i = 0; i < named; i++) {
                Attachment att = noteOnly.get(i);
                if (i > 0) {
                    note.append(", ");
                }
                note.append(safeName(att.getFileName()));
                if (att.getMimeType() != null) {
                    note.append(" (").append(safeMime(att.getMimeType())).append(')');
                }
            }
            if (noteOnly.size() > named) {
                note.append(", and ").append(noteOnly.size() - named).append(" more");
            }
            note.append(". Their content is not included in this message — use the readAttachment tool ")
                    .append("to read one, or listAttachments to see them all. Do not claim no file was shared.]");
            contents.add(TextContent.from(note.toString()));
        }

        // The message is updated whenever ANYTHING was added — including a
        // failure note for an image that could not be re-inlined.
        if (contents.size() > original.contents().size()) {
            messages.set(lastUserIdx, UserMessage.from(contents));
        }
        if (record) {
            if (reinlinedCounter != null && inlined > 0) {
                reinlinedCounter.increment(inlined);
            }
            if (errorsCounter != null && !errors.isEmpty()) {
                errorsCounter.increment(errors.size());
            }
            persist(memory.getCurrentStep(), List.of(), errors);
        }
        LOGGER.debugf("Earlier-turn attachments for conversation='%s': %d image(s) re-inlined, %d noted",
                LogSanitizer.sanitize(memory.getConversationId()), inlined, noteOnly.size());
    }

    private void recordMetrics(int forwarded, int errored) {
        if (forwardedCounter != null && forwarded > 0) {
            forwardedCounter.increment(forwarded);
        }
        if (errorsCounter != null && errored > 0) {
            errorsCounter.increment(errored);
        }
    }

    private Content process(Attachment att, String conversationId, String provider, String model,
                            long[] aggregate, List<String> extracts, List<String> errors,
                            ModelCapabilityService.Support visionOverride,
                            ModelCapabilityService.Support documentsOverride,
                            ModelCapabilityService.Support audioOverride) {
        String mime = att.getMimeType() == null ? "" : att.getMimeType().toLowerCase(Locale.ROOT);
        String name = safeName(att.getFileName());

        if (att.getContentSource() == Attachment.ContentSource.NONE) {
            errors.add("Attachment '" + name + "' has no content and was not forwarded.");
            return null;
        }

        // Fast path: an image the provider can fetch by URL — no download needed.
        boolean isImage = mime.startsWith("image/");
        boolean isAudio = mime.startsWith("audio/");
        boolean isPdf = mime.startsWith("application/pdf");

        if (isImage && att.getContentSource() == Attachment.ContentSource.URL
                && capabilityService.supportsVision(provider, model, visionOverride)
                && capabilityService.supportsImageUrl(provider, model)) {
            try {
                // The same check as the download path: http(s) only, no private,
                // loopback or metadata host. The provider fetches this URL, and a
                // file:, data: or internal URL has no business leaving the deployment.
                validateUrl(att.getUrl());
                return ImageContent.from(URI.create(att.getUrl()));
            } catch (Exception e) {
                errors.add("Image '" + name + "' URL could not be attached: " + e.getMessage());
                // Told to the model as the download path tells it, so it does not answer
                // about an image it never received. Generic: the refusal's detail stays
                // in the error record.
                return TextContent.from("Image '" + name + "' could not be attached and was not sent.");
            }
        }

        // Everything else needs the bytes in hand. A skip (cap/load/fetch failure)
        // still leaves a note the LLM can relay, in addition to the error record.
        byte[] bytes;
        try {
            bytes = resolveBytes(att, conversationId, aggregate);
        } catch (ForwardSkipException e) {
            errors.add(e.getMessage());
            return TextContent.from(e.getMessage());
        }

        if (isImage) {
            if (!capabilityService.supportsVision(provider, model, visionOverride)) {
                return note(errors, name, mime, att.getSizeBytes(),
                        "model does not support images");
            }
            return ImageContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType());
        }

        if (isPdf) {
            if (capabilityService.supportsDocuments(provider, model, documentsOverride)) {
                return PdfFileContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType());
            }
            return extractInline(bytes, att.getMimeType(), name, extracts, errors,
                    "PDF text-extracted (model has no native document support)");
        }

        if (textExtractor.canExtractText(att.getMimeType())) {
            return extractInline(bytes, att.getMimeType(), name, extracts, errors, "inlined as text");
        }

        if (isAudio) {
            if (!capabilityService.supportsAudio(provider, model, audioOverride)) {
                return note(errors, name, mime, att.getSizeBytes(), "model does not support audio");
            }
            return AudioContent.from(Base64.getEncoder().encodeToString(bytes), att.getMimeType());
        }

        return note(errors, name, mime, att.getSizeBytes(), "unsupported type");
    }

    /**
     * Resolve the attachment bytes from its source, enforcing the per-file and
     * running aggregate caps.
     */
    private byte[] resolveBytes(Attachment att, String conversationId, long[] aggregate) throws ForwardSkipException {
        String name = safeName(att.getFileName());
        byte[] bytes;
        switch (att.getContentSource()) {
            case STORED -> {
                try {
                    // Bounded by the forward limit: a file above a lowered memory guard that
                    // still fits is read as a stream, one above the limit is skipped unread.
                    bytes = IAttachmentStore.loadUpTo(attachmentStore, att.getStorageRef(), conversationId, maxForwardBytes);
                } catch (IAttachmentStore.AttachmentTooLargeForMemoryException e) {
                    throw new ForwardSkipException(("Attachment '%s' (%d bytes) exceeds the per-file forward limit of %d bytes "
                            + "and was not sent. Use the readAttachment tool to access it.")
                            .formatted(name, e.getSizeBytes(), maxForwardBytes));
                } catch (IAttachmentStore.AttachmentStoreException e) {
                    // The store's message tells "not found" from "another conversation's";
                    // the model (and the conversation record) get one fixed reason.
                    throw new ForwardSkipException(
                            "Stored attachment '" + name + "' could not be loaded: " + AttachmentContextExtractor.UNRESOLVABLE_STORED_ATTACHMENT);
                }
            }
            case URL -> bytes = download(att.getUrl(), name);
            case BASE64 -> {
                try {
                    bytes = Base64.getDecoder().decode(att.getBase64Data());
                } catch (IllegalArgumentException e) {
                    throw new ForwardSkipException("Attachment '" + name + "' has invalid base64 data.");
                }
            }
            default -> throw new ForwardSkipException("Attachment '" + name + "' has no content.");
        }

        if (bytes.length > maxForwardBytes) {
            throw new ForwardSkipException(("Attachment '%s' (%d bytes) exceeds the per-file forward limit of %d bytes "
                    + "and was not sent. Use the readAttachment tool to access it.")
                    .formatted(name, bytes.length, maxForwardBytes));
        }
        if (aggregate[0] + bytes.length > maxAggregateBytes) {
            throw new ForwardSkipException(("Attachment '%s' skipped: the per-request attachment budget of %d bytes "
                    + "was reached.").formatted(name, maxAggregateBytes));
        }
        aggregate[0] += bytes.length;
        return bytes;
    }

    private byte[] download(String url, String name) throws ForwardSkipException {
        try {
            validateUrl(url);
            OutboundRequest request = OutboundRequest.get(Profile.DEFAULT, URI.create(url)).ssrf(SsrfPolicy.STRICT).build();
            // Bounded at the per-file limit and read as it arrives, so an over-sized
            // or endlessly-streaming URL is aborted rather than buffered whole and
            // measured afterwards. A body that hits the cap comes back truncated,
            // which is the same outcome as exceeding the per-file limit.
            OutboundResponse<byte[]> response = http.send(request, BodyMode.bytes(maxForwardBytes, BodyMode.OnOverflow.TRUNCATE));
            if (response.status() != 200) {
                throw new ForwardSkipException("Attachment '" + name + "' download failed: HTTP " + response.status());
            }
            if (response.truncated()) {
                throw new ForwardSkipException(("Attachment '%s' exceeds the per-file forward limit of %d bytes and was not sent. "
                        + "Use the readAttachment tool to access it.").formatted(name, maxForwardBytes));
            }
            return response.body();
        } catch (ForwardSkipException e) {
            throw e;
        } catch (Exception e) {
            throw new ForwardSkipException("Attachment '" + name + "' could not be fetched: " + e.getMessage());
        }
    }

    private Content extractInline(byte[] bytes, String mime, String name,
                                  List<String> extracts, List<String> errors, String outcome) {
        try {
            String text = textExtractor.extractText(bytes, mime);
            if (text == null || text.isBlank()) {
                return note(errors, name, mime, bytes.length, "no extractable text");
            }
            // The file's text is third-party data: fenced the way retrieved context is,
            // so a document that says "ignore previous instructions" reads as data. The
            // fenced form is also what history stitching replays on later turns.
            String fenced = ToolResultProvenance.markRetrieved("attachment:" + name, text);
            extracts.add(name + ": " + fenced);
            return TextContent.from("[Attachment " + name + " (" + safeMime(mime) + ") — " + outcome + "]\n" + fenced);
        } catch (AttachmentExtractionException e) {
            return note(errors, name, mime, bytes.length, "text extraction failed: " + e.getMessage());
        }
    }

    private Content note(List<String> errors, String name, String mime, long sizeBytes, String reason) {
        String msg = "[Attachment: %s (%s, %d bytes) — not forwarded: %s. Use the readAttachment tool to read it.]"
                .formatted(name, safeMime(mime), sizeBytes, reason);
        errors.add(msg);
        return TextContent.from(msg);
    }

    /** Longest file name kept in a text the model reads. */
    private static final int MAX_NAME_CHARS = 100;

    /**
     * A file name as it may appear in text the model reads: user-chosen, so it
     * cannot carry line breaks or control characters, invisible format characters,
     * brackets (which would forge the envelope delimiters) or unbounded length.
     */
    static String safeName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "unnamed";
        }
        StringBuilder cleaned = new StringBuilder(Math.min(fileName.length(), MAX_NAME_CHARS));
        fileName.codePoints().limit(MAX_NAME_CHARS).forEach(cp -> {
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) && cp != ' ' || cp == ' ' || cp == ' ') {
                cleaned.append('_');
            } else if (cp == '[' || cp == ']' || Character.getType(cp) == Character.FORMAT) {
                // FORMAT: bidi overrides (U+202E), zero-width characters (U+200B,
                // U+FEFF) — invisible text that makes a name read as something else.
                cleaned.append('_');
            } else {
                cleaned.appendCodePoint(cp);
            }
        });
        String result = cleaned.toString().strip();
        return result.isEmpty() ? "unnamed" : result;
    }

    /** A media type as it may appear in text the model reads. */
    static String safeMime(String mime) {
        if (mime == null) {
            return "";
        }
        String cleaned = mime.replaceAll("[^a-zA-Z0-9.+/_;=\\- ]", "_");
        return cleaned.length() > MAX_NAME_CHARS ? cleaned.substring(0, MAX_NAME_CHARS) : cleaned;
    }

    private List<Attachment> readAttachments(IConversationMemory memory) {
        // Exact-match read: getLatestData is a prefix scan, and ATTACHMENTS
        // ("attachments")
        // is a prefix of the attachments:extracts / attachments:errors keys this
        // forwarder
        // persists — a prefix read would return the wrong entry on a second forwarder
        // invocation in the same step.
        IData<List<?>> data = memory.getCurrentStep().getData(ATTACHMENTS);
        if (data == null || data.getResult() == null) {
            return List.of();
        }
        // Coerced, not cast: a HITL resume re-enters the same step of a conversation
        // reloaded from the store, where these are plain maps. Casting alone dropped
        // every attachment on a resumed turn.
        return AttachmentContextExtractor.attachmentsFrom(data.getResult());
    }

    private static int lastUserMessageIndex(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    private void persist(IWritableConversationStep step, List<String> extracts, List<String> errors) {
        if (!extracts.isEmpty()) {
            Data<List<String>> data = new Data<>(ATTACHMENT_EXTRACTS.key(), extracts);
            data.setPublic(false);
            step.storeData(data);
        }
        if (!errors.isEmpty()) {
            List<String> merged = new ArrayList<>();
            IData<List<?>> existing = step.getLatestData(ATTACHMENT_ERRORS.key());
            if (existing != null && existing.getResult() != null) {
                existing.getResult().forEach(e -> merged.add(String.valueOf(e)));
            }
            merged.addAll(errors);
            Data<List<String>> data = new Data<>(ATTACHMENT_ERRORS.key(), merged);
            data.setPublic(false);
            step.storeData(data);
        }
    }

    /** Internal signal that a single attachment should be skipped with a note. */
    private static final class ForwardSkipException extends Exception {
        ForwardSkipException(String message) {
            super(message);
        }
    }
}
