/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.attachments.ConversationListing;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.StoredFileProblem;
import ai.labs.eddi.utils.StringUtilities;
import ai.labs.eddi.engine.documents.DocumentCard;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor.WithheldFiles;
import ai.labs.eddi.engine.memory.AttachmentListings;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor.AttachmentExtractionException;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.UnicodeText;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import jakarta.enterprise.inject.Vetoed;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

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

    /** The answer while the store cannot say which files are withheld. */
    static final String WITHHELD_UNKNOWN = "Which files of this conversation may be read could not be checked just now, "
            + "so none was listed or read. Try again.";

    private static final String AWAY = StringUtilities.endSentence(StoredFileProblem.UNREACHABLE.sentence());

    private final IAttachmentStore attachmentStore;
    private final AttachmentTextExtractor textExtractor;
    private final String conversationId;
    private final Supplier<WithheldFiles> withheldFiles;
    private final IConversationMemory memory;
    /**
     * {@code eddi.attachments.max-size-bytes}: a PDF larger than this is answered
     * with its card instead of being loaded.
     */
    private long memoryGuardBytes = DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
    /** Whether the agent has the document tools, which the card then names. */
    private boolean documentTools;
    private UnaryOperator<String> endedJob = root -> null;
    private BooleanSupplier filesCanBeHandedOn = () -> false;

    /** For a conversation of which nothing is recorded or withheld (tests). */
    public ReadAttachmentTool(IAttachmentStore attachmentStore, AttachmentTextExtractor textExtractor,
            String conversationId) {
        this(attachmentStore, textExtractor, new ConversationMemory(conversationId, null, null, null), () -> new WithheldFiles(Set.of(), false));
    }

    /**
     * @param memory
     *            the conversation: its listing ({@link AttachmentListings}) has the
     *            parts recorded on its steps, and keeps the conversation's numbers
     * @param withheldFiles
     *            the storage references never listed nor read — the files of turns
     *            an input guardrail refused. Asked on every call; while it is
     *            {@link WithheldFiles#unresolved}, nothing is listed or read
     */
    public ReadAttachmentTool(IAttachmentStore attachmentStore, AttachmentTextExtractor textExtractor,
            IConversationMemory memory, Supplier<WithheldFiles> withheldFiles) {
        this.attachmentStore = attachmentStore;
        this.textExtractor = textExtractor;
        this.memory = Objects.requireNonNull(memory, "memory");
        this.conversationId = memory.getConversationId();
        this.withheldFiles = Objects.requireNonNull(withheldFiles, "withheldFiles");
    }

    /**
     * How a file too large to load is answered: its card, naming the document tools
     * when the agent has them, else the fixed "too large" note. Returns this tool.
     *
     * @param memoryGuardBytes
     *            {@code eddi.attachments.max-size-bytes}; not positive keeps the
     *            default
     */
    public ReadAttachmentTool withLargeDocuments(long memoryGuardBytes, boolean documentTools) {
        if (memoryGuardBytes > 0) {
            this.memoryGuardBytes = memoryGuardBytes;
        }
        this.documentTools = documentTools;
        return this;
    }

    /**
     * How the background job that reads a PDF too large to load ended when it
     * brought no result ({@code DocumentProcessing#ended}), else {@code null}: the
     * card says it. Returns this tool.
     */
    public ReadAttachmentTool withEndedJobs(UnaryOperator<String> endedJob) {
        this.endedJob = endedJob != null ? endedJob : root -> null;
        return this;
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
    private List<Attachment> accessible(Set<String> withheldRefs) {
        List<Attachment> attachments = attachmentStore.listAccessible(conversationId);
        if (withheldRefs.isEmpty()) {
            return attachments;
        }
        return attachments.stream().filter(a -> !withheldRefs.contains(a.storageRef())).toList();
    }

    @Tool("Lists the files attached to this conversation. Returns each attachment's number, name, type and size; a file keeps "
            + "its number for the whole conversation. "
            + "Use this to discover what is available before calling readAttachment.")
    public String listAttachments() {
        // The conversation's listing: its files (owned or granted, minus withheld
        // ones) and the parts of them recorded on its steps, numbered as every tool
        // that takes a file name or number counts them.
        WithheldFiles withheld = withheldFiles.get();
        if (withheld.unresolved()) {
            return WITHHELD_UNKNOWN;
        }
        ConversationListing listed = AttachmentListings.current(memory, attachmentStore, withheld.refs());
        SortedMap<Integer, ConversationListing.Entry> entries = listed.numbered();
        if (entries.isEmpty()) {
            return listed.incomplete()
                    ? "Could not list the attachments of this conversation: " + AWAY
                    : "No attachments are available in this conversation.";
        }
        StringBuilder sb = new StringBuilder("Attachments in this conversation:\n");
        // Handing on is offered only when this task has converseWithAgent with files.
        boolean handOn = filesCanBeHandedOn.getAsBoolean();
        for (Map.Entry<Integer, ConversationListing.Entry> numbered : entries.entrySet()) {
            ConversationListing.Entry e = numbered.getValue();
            sb.append(numbered.getKey()).append(". ").append(e.displayName());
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
        if (listed.incomplete()) {
            sb.append("Parts recorded earlier are missing from this list: ").append(AWAY).append('\n');
        }
        return sb.toString();
    }

    @Tool("Reads the text content of one attachment in this conversation. Identify it by file name or by the "
            + "number listAttachments shows. For PDFs, pass a 1-based page number to read just that page, or 0 for the whole "
            + "document. Returns extracted text, or a note if the attachment has no extractable text.")
    public String readAttachment(
                                 @P("The attachment's file name, or the number listAttachments shows for it") String nameOrRef,
                                 @P("For PDFs: 1-based page to read, or 0 for the whole document. Ignored for other types.") int page) {

        WithheldFiles withheld = withheldFiles.get();
        if (withheld.unresolved()) {
            // The root of a refused view is unknown, so no file is known to be clear of
            // it: none is read.
            return WITHHELD_UNKNOWN;
        }
        Lookup lookup = resolve(nameOrRef, withheld.refs());
        if (lookup.refusal() != null) {
            return lookup.refusal();
        }
        Attachment match = lookup.match();
        if (match == null) {
            return "No attachment named '" + nameOrRef + "' was found in this conversation. "
                    + "Call listAttachments to see what is available.";
        }
        String mime = match.mimeType() == null ? "" : match.mimeType().toLowerCase(Locale.ROOT);
        boolean pdf = mime.startsWith("application/pdf");
        if (pdf && match.sizeBytes() > memoryGuardBytes) {
            // A PDF too large to load: the card, without reading a byte of the file — the
            // same answer the forwarder gives it. Other files keep the streamed read up
            // to MAX_READ_BYTES below.
            return largeCard(match, mime);
        }
        try {
            byte[] bytes = IAttachmentStore.loadUpTo(attachmentStore, match.storageRef(), conversationId, MAX_READ_BYTES);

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
        } catch (IAttachmentStore.AttachmentTooLargeForMemoryException e) {
            // Too large to read whole after all: above this tool's own read cap
            // (MAX_READ_BYTES), as the store measures it. A PDF gets its card; any other
            // file the refusal below.
            if (pdf) {
                return largeCard(match, mime);
            }
            LOGGER.debugf("readAttachment load failed for '%s': %s", LogSanitizer.sanitize(nameOrRef), LogSanitizer.sanitize(e.getMessage()));
            return "Could not read attachment '" + nameOrRef + "': " + e.getMessage();
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            Optional<StoredFileProblem> known = StoredFileProblem.of(e);
            if (known.isEmpty() && e instanceof RuntimeException) {
                LOGGER.warnf("readAttachment could not read a file in conversation '%s': %s", LogSanitizer.sanitize(conversationId),
                        e.getClass().getSimpleName());
            } else {
                LOGGER.debugf("readAttachment load failed for '%s': %s", LogSanitizer.sanitize(nameOrRef), LogSanitizer.sanitize(e.getMessage()));
            }
            return "Could not read attachment '" + nameOrRef + "': "
                    + known.map(problem -> StringUtilities.endSentence(problem.sentence()))
                            .orElseGet(() -> e instanceof IAttachmentStore.AttachmentStoreException ? e.getMessage() : "it could not be read.");
        } catch (AttachmentExtractionException e) {
            LOGGER.debugf("readAttachment extraction failed for '%s': %s", LogSanitizer.sanitize(nameOrRef), LogSanitizer.sanitize(e.getMessage()));
            return "Could not extract text from '" + display(match) + "': " + e.getMessage();
        }
    }

    /**
     * The card of a file too large to load: for a PDF and an agent with the
     * document tools, the card that names them, and why the job that reads the file
     * ended without a result; otherwise the fixed note.
     */
    private String largeCard(Attachment match, String mime) {
        boolean tools = documentTools && mime.startsWith("application/pdf");
        String ended = tools ? endedJob.apply(match.storageRef()) : null;
        return DocumentCard.of(display(match), match.mimeType(), match.sizeBytes()).tools(tools)
                .state(ended != null ? StringUtilities.endSentence(ended) : null).text();
    }

    /**
     * What the model's argument names: a file, or why none was picked
     * ({@code refusal}); both {@code null} when nothing matches.
     */
    private record Lookup(Attachment match, String refusal) {
    }

    /**
     * An exact storage reference, then a file name as the listing shows it (exact,
     * then ignoring case), then a number of the conversation's numbering
     * ({@link AttachmentListings}). A name several files share is refused with
     * their numbers, never answered with the first of them; a number whose file is
     * gone is refused, never answered with another file; a text that names one file
     * and numbers another is refused ({@link ConversationListing#nameNumberClash}).
     */
    private Lookup resolve(String nameOrRef, Set<String> withheldRefs) {
        if (nameOrRef == null || nameOrRef.isBlank()) {
            return new Lookup(null, null);
        }
        List<Attachment> attachments;
        try {
            attachments = accessible(withheldRefs);
        } catch (RuntimeException e) {
            LOGGER.warnf("readAttachment could not list the attachments of conversation '%s': %s", LogSanitizer.sanitize(conversationId),
                    LogSanitizer.sanitize(e.getMessage()));
            return away(nameOrRef);
        }
        for (Attachment a : attachments) {
            if (nameOrRef.equals(a.storageRef())) {
                return new Lookup(a, null);
            }
        }
        // The listing shows a file name with its surrounding white space removed, so
        // both sides are compared the same way.
        String wanted = UnicodeText.asKnown(attachments.stream().map(Attachment::filename).filter(Objects::nonNull).map(String::strip).toList(),
                nameOrRef.strip());
        List<Attachment> named = attachments.stream().filter(a -> a.filename() != null && wanted.equals(a.filename().strip())).toList();
        if (named.isEmpty()) {
            named = attachments.stream().filter(a -> a.filename() != null && UnicodeText.equalsIgnoreCase(a.filename().strip(), wanted)).toList();
        }
        if (!named.isEmpty() && wanted.chars().allMatch(Character::isDigit)) {
            Optional<String> clash = AttachmentListings.current(memory, attachmentStore, withheldRefs)
                    .nameNumberClash(wanted, named.stream().map(Attachment::storageRef).collect(Collectors.toSet()));
            if (clash.isPresent()) {
                return new Lookup(null, "No file was read: " + clash.get());
            }
        }
        if (named.size() > 1) {
            return new Lookup(null, ambiguity(wanted, named, withheldRefs));
        }
        if (named.size() == 1) {
            return new Lookup(named.get(0), null);
        }
        // The number listAttachments shows; a recorded part's number reads its file.
        ConversationListing listed = AttachmentListings.current(memory, attachmentStore, withheldRefs);
        ConversationListing.Numbered numbered = listed.byNumber(wanted).orElse(null);
        boolean number = wanted.length() <= 9 && wanted.chars().allMatch(Character::isDigit);
        if (listed.incomplete() && number && (numbered == null || numbered.entry() == null)) {
            // Not listed is not gone while the store does not answer.
            return away(nameOrRef);
        }
        if (numbered == null) {
            return new Lookup(null, null);
        }
        Attachment file = numbered.entry() == null
                ? null
                : attachments.stream().filter(a -> a.storageRef().equals(numbered.entry().rootRef())).findFirst().orElse(null);
        return file != null ? new Lookup(file, null) : new Lookup(null, "No file was read: " + numbered.gone());
    }

    /** While the store does not say which files there are, none is "not found". */
    private static Lookup away(String nameOrRef) {
        return new Lookup(null, "Could not read attachment '" + nameOrRef + "': " + AWAY);
    }

    /**
     * The refusal for a name several files share. A number that is itself a file
     * name is not offered: it would be refused as unclear.
     */
    private String ambiguity(String wanted, List<Attachment> named, Set<String> withheldRefs) {
        ConversationListing listing = AttachmentListings.current(memory, attachmentStore, withheldRefs);
        List<ConversationListing.Entry> files = listing.entries().stream()
                .filter(e -> !e.derived() && named.stream().anyMatch(a -> a.storageRef().equals(e.rootRef()))).toList();
        String refusal = "'" + wanted + "' is ambiguous: " + named.size() + " files have this name";
        if (listing.numbersOf(files).isEmpty()) {
            return refusal + ". Call listAttachments and use the number of the one you want.";
        }
        List<String> displayNames = listing.displayNames();
        List<String> candidates = files.stream().filter(e -> !displayNames.contains(String.valueOf(listing.numberOf(e))))
                .map(e -> listing.numberOf(e) + ": " + e.mimeType() + ", " + e.sizeBytes() + " bytes").toList();
        return refusal
                + (candidates.isEmpty()
                        ? "; they cannot be told apart here, so ask the user to rename one."
                        : ". Call readAttachment with the number of the one you want (" + String.join("; ", candidates) + ").");
    }

    private static String display(Attachment a) {
        return a.filename() != null ? a.filename() : a.storageRef();
    }

    private static boolean isImage(String mimeType) {
        return mimeType != null && mimeType.strip().toLowerCase(Locale.ROOT).startsWith("image/");
    }
}
