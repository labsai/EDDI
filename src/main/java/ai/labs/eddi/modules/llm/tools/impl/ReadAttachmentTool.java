/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.utils.LogSanitizer;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Built-in LLM tool for reading the current conversation's uploaded attachments
 * on demand — the multi-turn recall path for content that was forwarded on an
 * earlier turn, is too large to inline, or needs a specific PDF page.
 * <p>
 * The conversation is implicit: the tool is constructed with the conversation
 * id by {@code ContextualToolsProvider}, so the LLM never supplies a
 * userId/conversationId — it can only see attachments belonging to (or granted
 * to) its own conversation, enforced by {@link IAttachmentStore}. Files of a
 * turn an input guardrail refused are left out (the {@code withheldRefs} the
 * provider passes): the store still holds them, but their content must not come
 * back to a model as an unscreened tool result.
 * <p>
 * Constructed per-invocation — NOT a CDI bean.
 *
 * @since 6.1.0
 */
@Vetoed
public class ReadAttachmentTool {

    private static final Logger LOGGER = Logger.getLogger(ReadAttachmentTool.class);
    /**
     * The most one read holds in memory: a file above the store's memory guard (a
     * guard lowered after it was stored) is still read, as a stream, up to this.
     */
    static final long MAX_READ_BYTES = 32L * 1024 * 1024;

    private final IAttachmentStore attachmentStore;
    private final AttachmentTextExtractor textExtractor;
    private final String conversationId;
    private final Set<String> withheldRefs;
    private final Supplier<ConversationListing> listing;
    private BooleanSupplier filesCanBeHandedOn = () -> false;

    public ReadAttachmentTool(IAttachmentStore attachmentStore, AttachmentTextExtractor textExtractor,
            String conversationId) {
        this(attachmentStore, textExtractor, conversationId, Set.of());
    }

    /**
     * @param withheldRefs
     *            storage references never listed nor read — the files of turns an
     *            input guardrail refused
     */
    public ReadAttachmentTool(IAttachmentStore attachmentStore, AttachmentTextExtractor textExtractor,
            String conversationId, Set<String> withheldRefs) {
        this(attachmentStore, textExtractor, conversationId, withheldRefs, null);
    }

    /**
     * @param withheldRefs
     *            storage references never listed nor read — the files of turns an
     *            input guardrail refused
     * @param listing
     *            builds the conversation's {@link ConversationListing} on each
     *            {@code listAttachments} call, so that parts recorded earlier in
     *            the turn ({@code readDocumentUnit}) are listed; {@code null} lists
     *            the roots only
     */
    public ReadAttachmentTool(IAttachmentStore attachmentStore, AttachmentTextExtractor textExtractor,
            String conversationId, Set<String> withheldRefs, Supplier<ConversationListing> listing) {
        this.attachmentStore = attachmentStore;
        this.textExtractor = textExtractor;
        this.conversationId = conversationId;
        this.withheldRefs = withheldRefs != null ? Set.copyOf(withheldRefs) : Set.of();
        this.listing = listing != null
                ? listing
                : () -> ConversationListing.of(this.conversationId, this.attachmentStore, this.withheldRefs, List.of());
    }

    /**
     * Whether this task can hand a file to another agent this turn
     * ({@code FileHandOn}): only then does {@code listAttachments} offer it. Read
     * at each call. Returns this tool.
     */
    public ReadAttachmentTool withFileHandOn(BooleanSupplier filesCanBeHandedOn) {
        this.filesCanBeHandedOn = filesCanBeHandedOn != null ? filesCanBeHandedOn : () -> false;
        return this;
    }

    /** The conversation's attachments, minus the withheld ones. */
    private List<Attachment> accessible() {
        List<Attachment> attachments = attachmentStore.listAccessible(conversationId);
        if (withheldRefs.isEmpty()) {
            return attachments;
        }
        return attachments.stream().filter(a -> !withheldRefs.contains(a.storageRef())).toList();
    }

    @Tool("Lists the files attached to this conversation. Returns each attachment's name, type and size. "
            + "Use this to discover what is available before calling readAttachment.")
    public String listAttachments() {
        // The conversation's listing: its files (owned or granted, minus withheld
        // ones) and the parts of them recorded on its steps, numbered as every tool
        // that takes a file name or number counts them.
        List<ConversationListing.Entry> entries = listing.get().entries();
        if (entries.isEmpty()) {
            return "No attachments are available in this conversation.";
        }
        StringBuilder sb = new StringBuilder("Attachments in this conversation:\n");
        // Handing on is offered only when this task has converseWithAgent with files.
        boolean handOn = filesCanBeHandedOn.getAsBoolean();
        int number = 0;
        for (ConversationListing.Entry e : entries) {
            sb.append(++number).append(". ").append(e.displayName());
            if (e.derived() && isImage(e.mimeType())) {
                // A figure extractDocumentImages recorded: no tool reads it as text. It is
                // shown to a model on a delegate's turn or a later turn of this one.
                sb.append(" [image from a file of this conversation (").append(e.mimeType()).append("); no tool reads it as text")
                        .append(handOn ? ": hand it to another agent by this name; it" : "; it")
                        .append(" may be shown to you on a later turn]\n");
            } else if (e.derived()) {
                // A recorded part: its label and pages are in its name. No reference: it
                // is the source file's, which has its own line.
                sb.append(" [part of a file of this conversation (").append(e.mimeType())
                        .append("); read it with readDocumentUnit").append(handOn ? ", or hand it to another agent by this name" : "")
                        .append("]\n");
            } else {
                // No reference: a model names files (share rule 1); the number resolves a
                // name two files share.
                sb.append(" [").append(e.mimeType()).append(", ").append(e.sizeBytes()).append(" bytes]\n");
            }
        }
        return sb.toString();
    }

    @Tool("Reads the text content of one attachment in this conversation. Identify it by file name or by the "
            + "number listAttachments shows. For PDFs, pass a 1-based page number to read just that page, or 0 for the whole "
            + "document. Returns extracted text, or a note if the attachment has no extractable text.")
    public String readAttachment(
                                 @P("The attachment's file name, or the number listAttachments shows for it") String nameOrRef,
                                 @P("For PDFs: 1-based page to read, or 0 for the whole document. Ignored for other types.") int page) {

        Attachment match = resolve(nameOrRef);
        if (match == null) {
            return "No attachment named '" + nameOrRef + "' was found in this conversation. "
                    + "Call listAttachments to see what is available.";
        }
        try {
            byte[] bytes = IAttachmentStore.loadUpTo(attachmentStore, match.storageRef(), conversationId, MAX_READ_BYTES);
            String mime = match.mimeType() == null ? "" : match.mimeType().toLowerCase(Locale.ROOT);

            String text;
            if (mime.startsWith("application/pdf") && page > 0) {
                text = textExtractor.extractPdfText(bytes, page, page, textExtractor.getDefaultMaxChars());
            } else if (textExtractor.canExtractText(match.mimeType())) {
                text = textExtractor.extractText(bytes, match.mimeType());
            } else if (mime.startsWith("image/")) {
                // Dead-ending in "no extractable text" made models tell users that
                // OCR was missing. Say what actually works — carefully: recent
                // images are re-sent only on turns WITHOUT new attachments, so
                // claiming "you already see it" would invite a vision model to
                // describe an image it was never shown (on a mixed turn, or past
                // the re-inline cap). Never assert visibility; state the rule.
                return "Attachment '" + display(match) + "' is an image (" + match.mimeType()
                        + ") — there is no OCR, so it cannot be read as text. Recent images are re-sent to "
                        + "vision-capable models on turns that carry no new attachments; if you cannot currently "
                        + "see this image, do not describe it from memory — ask the user to re-attach it to their "
                        + "next message.";
            } else {
                return "Attachment '" + display(match) + "' is a " + match.mimeType()
                        + " and has no extractable text.";
            }
            if (text == null || text.isBlank()) {
                return "Attachment '" + display(match) + "' contains no extractable text.";
            }
            return "Content of '" + display(match) + "' (" + match.mimeType() + "):\n" + text;
        } catch (IAttachmentStore.AttachmentStoreException e) {
            LOGGER.debugf("readAttachment load failed for '%s': %s", LogSanitizer.sanitize(nameOrRef), LogSanitizer.sanitize(e.getMessage()));
            return "Could not read attachment '" + nameOrRef + "': " + e.getMessage();
        } catch (AttachmentExtractionException e) {
            LOGGER.debugf("readAttachment extraction failed for '%s': %s", LogSanitizer.sanitize(nameOrRef), LogSanitizer.sanitize(e.getMessage()));
            return "Could not extract text from '" + display(match) + "': " + e.getMessage();
        }
    }

    private Attachment resolve(String nameOrRef) {
        if (nameOrRef == null || nameOrRef.isBlank()) {
            return null;
        }
        List<Attachment> attachments = accessible();
        // Prefer an exact storageRef match, then an exact file-name match, then
        // case-insensitive name.
        for (Attachment a : attachments) {
            if (nameOrRef.equals(a.storageRef())) {
                return a;
            }
        }
        for (Attachment a : attachments) {
            if (nameOrRef.equals(a.filename())) {
                return a;
            }
        }
        for (Attachment a : attachments) {
            if (a.filename() != null && a.filename().equalsIgnoreCase(nameOrRef)) {
                return a;
            }
        }
        // The number listAttachments shows; a recorded part's number reads its file.
        String number = nameOrRef.strip();
        if (!number.isEmpty() && number.length() <= 9 && number.chars().allMatch(Character::isDigit)) {
            List<ConversationListing.Entry> entries = listing.get().entries();
            int n = Integer.parseInt(number);
            if (n >= 1 && n <= entries.size()) {
                String root = entries.get(n - 1).rootRef();
                for (Attachment a : attachments) {
                    if (a.storageRef().equals(root)) {
                        return a;
                    }
                }
            }
        }
        return null;
    }

    private static String display(Attachment a) {
        return a.filename() != null ? a.filename() : a.storageRef();
    }

    private static boolean isImage(String mimeType) {
        return mimeType != null && mimeType.strip().toLowerCase(Locale.ROOT).startsWith("image/");
    }
}
