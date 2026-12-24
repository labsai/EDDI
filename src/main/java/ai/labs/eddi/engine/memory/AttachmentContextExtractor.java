/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.StoredFileProblem;
import ai.labs.eddi.engine.documents.SelectorException;
import ai.labs.eddi.engine.documents.job.DocumentProcessing;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.utils.StringUtilities;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BinaryOperator;

/**
 * Extracts {@link Attachment} objects from the conversation context map.
 * <p>
 * Supports three input paths from the client, checked in this order:
 * <ul>
 * <li><strong>Stored reference</strong>: {@code {"attachment_0":
 * Context(type=object, value={"storageRef":"...","fileName":"a.pdf"})}} — an
 * uploaded blob; the MIME type and size are resolved from the attachment store
 * (see {@link #resolveAndGuard}), and any client-sent MIME type is
 * ignored.</li>
 * <li><strong>URL reference</strong>: {@code {"attachment_0":
 * Context(type=object,
 * value={"mimeType":"image/png","url":"https://..."})}}</li>
 * <li><strong>Base64 inline</strong>: {@code {"attachment_0":
 * Context(type=object,
 * value={"mimeType":"image/png","data":"iVBOR...","fileName":"icon.png"})}}</li>
 * </ul>
 * <p>
 * The {@link Context#getValue()} is expected to be a
 * {@code Map<String, Object>} containing the attachment fields directly
 * (storageRef, or mimeType with url/data, plus an optional fileName). An entry
 * that is not a map, or has no usable field, is skipped with a log line.
 * <p>
 * Context keys matching {@code attachment_*} are extracted. Other context keys
 * are ignored.
 * <p>
 * A stored reference may name a <strong>part</strong> of a PDF with the string
 * fields {@code pages} ({@code "<from>-<to>"}, authoritative), {@code unit} (a
 * chapter label such as {@code u3}) and {@code split} (the hash of the split
 * configuration the label belongs to). They are kept in
 * {@link Attachment#getMetadata()} under the {@link AttachmentSelector}
 * constants and resolved by
 * {@link #resolveAndGuard(List, IAttachmentStore, String, int, PartResolver)}.
 * Nothing else is read into the metadata: a client cannot mark its attachment
 * as a derived view.
 *
 * @since 6.0.0
 */
public final class AttachmentContextExtractor {

    private static final Logger LOGGER = Logger.getLogger(AttachmentContextExtractor.class);

    /**
     * Context keys with this prefix carry attachment references (attachment_0,
     * attachment_1, …).
     */
    public static final String ATTACHMENT_PREFIX = "attachment_";

    /** Inline base64 payload field inside an attachment context value map. */
    public static final String FIELD_DATA = "data";

    /** Uploaded-blob reference field inside an attachment context value map. */
    public static final String FIELD_STORAGE_REF = "storageRef";

    /** Page-range field of a stored reference: {@code "<from>-<to>"}. */
    public static final String FIELD_PAGES = "pages";

    /** Unit-label field of a stored reference, e.g. {@code u3}. */
    public static final String FIELD_UNIT = "unit";

    /** Split-hash field of a stored reference. */
    public static final String FIELD_SPLIT = "split";

    /** Longest part field read from a client; anything longer is cut. */
    static final int MAX_PART_FIELD_CHARS = 64;

    /**
     * Field of the persisted map form that holds {@link Attachment#getMetadata()}.
     */
    private static final String FIELD_METADATA = "metadata";

    /** Default per-turn cap on the number of attachments forwarded. */
    public static final int DEFAULT_MAX_ATTACHMENTS_PER_TURN = 5;

    /**
     * The only reason given for a stored attachment that cannot be read: the same
     * words whether it is missing or belongs to another conversation, so no
     * attachment id can be probed for existence.
     */
    public static final String UNRESOLVABLE_STORED_ATTACHMENT = "it does not exist or is not part of this conversation.";

    private AttachmentContextExtractor() {
        // non-instantiable utility
    }

    /**
     * Extract attachments from the context map. Returns an empty list if no
     * attachment context variables are present.
     *
     * @param contexts
     *            the context map from the conversation input
     * @return list of parsed Attachment objects (never null)
     */
    public static List<Attachment> extractAttachments(Map<String, Context> contexts) {
        if (contexts == null || contexts.isEmpty()) {
            return Collections.emptyList();
        }

        List<Attachment> attachments = new ArrayList<>();

        for (Map.Entry<String, Context> entry : contexts.entrySet()) {
            if (!entry.getKey().startsWith(ATTACHMENT_PREFIX)) {
                continue;
            }

            Context ctx = entry.getValue();
            if (ctx == null || ctx.getValue() == null) {
                continue;
            }

            try {
                Attachment attachment = parseAttachment(ctx);
                if (attachment != null) {
                    attachments.add(attachment);
                }
            } catch (Exception e) {
                LOGGER.warnv("Failed to parse an attachment context entry: {0}",
                        e.getClass().getSimpleName());
            }
        }

        return attachments;
    }

    @SuppressWarnings("unchecked")
    private static Attachment parseAttachment(Context ctx) {
        Object value = ctx.getValue();

        if (!(value instanceof Map<?, ?> map)) {
            LOGGER.debug("Attachment context value is not a Map, skipping");
            return null;
        }

        Map<String, Object> attachMap = (Map<String, Object>) map;

        // Stored-reference path (highest precedence). The client sends only
        // {storageRef} (+ an optional fileName display hint); the authoritative
        // MIME type and size are resolved from validated store metadata later
        // (see resolveAndGuard), so no client-supplied MIME is trusted for
        // stored blobs.
        String storageRef = getStringField(attachMap, FIELD_STORAGE_REF);
        if (storageRef != null && !storageRef.isBlank()) {
            Attachment attachment = new Attachment();
            attachment.setStorageRef(storageRef);
            attachment.setFileName(getStringField(attachMap, "fileName"));
            // A part of the file: only these three fields, so a client can neither mark
            // its attachment derived nor name a root for it.
            copyPartField(attachMap, FIELD_PAGES, attachment, AttachmentSelector.META_PAGES);
            copyPartField(attachMap, FIELD_UNIT, attachment, AttachmentSelector.META_UNIT);
            copyPartField(attachMap, FIELD_SPLIT, attachment, AttachmentSelector.META_SPLIT);
            return attachment;
        }

        String mimeType = getStringField(attachMap, "mimeType");
        if (mimeType == null || mimeType.isBlank()) {
            LOGGER.warn("Attachment context is missing the required 'mimeType' field");
            return null;
        }

        Attachment attachment = new Attachment();
        attachment.setMimeType(mimeType);
        attachment.setFileName(getStringField(attachMap, "fileName"));

        // URL reference path
        String url = getStringField(attachMap, "url");
        if (url != null && !url.isBlank()) {
            attachment.setUrl(url);
            return attachment;
        }

        // Base64 inline path
        String data = getStringField(attachMap, FIELD_DATA);
        if (data != null && !data.isBlank()) {
            attachment.setBase64Data(data);
            // Estimate size from base64 length (3/4 of encoded length)
            attachment.setSizeBytes((long) (data.length() * 3.0 / 4.0));
            return attachment;
        }

        LOGGER.warn("Attachment context has no 'url' or 'data' field");
        return null;
    }

    private static String getStringField(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String s ? s : null;
    }

    private static void copyPartField(Map<String, Object> map, String field, Attachment attachment, String metadataKey) {
        Object raw = map.get(field);
        String stripped;
        if (raw == null) {
            return;
        } else if (raw instanceof String value) {
            if (value.isBlank()) {
                return;
            }
            stripped = value.strip();
        } else {
            // A part was asked for, but not as a string (e.g. "pages": 4). Kept and
            // marked like an overlong value so it can never parse: the part is refused,
            // never widened to the whole file by being ignored.
            String shown = String.valueOf(raw).strip();
            stripped = shown.substring(0, Math.min(shown.length(), MAX_PART_FIELD_CHARS - 1)) + "…";
        }
        if (stripped.length() > MAX_PART_FIELD_CHARS) {
            // Too long to be a page range, unit or split. Kept, cut and marked so it can
            // never parse, so the part is refused rather than silently widened to the
            // whole file or narrowed to a shorter range.
            stripped = stripped.substring(0, MAX_PART_FIELD_CHARS - 1) + "…";
        }
        if (attachment.getMetadata() == null) {
            attachment.setMetadata(new LinkedHashMap<>());
        }
        attachment.getMetadata().put(metadataKey, stripped);
    }

    /** Whether an attachment names a part of its file. */
    static boolean hasPart(Attachment att) {
        Map<String, String> m = att.getMetadata();
        return m != null && (m.get(AttachmentSelector.META_PAGES) != null || m.get(AttachmentSelector.META_UNIT) != null
                || m.get(AttachmentSelector.META_SPLIT) != null);
    }

    /**
     * Resolves the part of a stored file an incoming attachment names into a
     * pages-authoritative selector. Implemented by
     * {@code DocumentStructureService#partResolver}.
     */
    @FunctionalInterface
    public interface PartResolver {
        /**
         * @return the selector, with {@code pages} set
         * @throws SelectorException
         *             with a model-safe message when the part cannot be resolved
         */
        AttachmentSelector resolve(String storageRef, String conversationId, String unit, String pages, String split);

        /**
         * This resolver, naming why the background job that reads a file ended without
         * a result, where a part cannot be resolved because the file is too large to
         * load. The store has handed out neither that size nor this reason to a
         * conversation that may not read the file.
         *
         * @param endedJob
         *            how the reading job of the file ended, or {@code null}
         *            ({@code DocumentProcessing#ended}); gets the reference as it was
         *            sent and the conversation
         */
        default PartResolver namingEndedJob(BinaryOperator<String> endedJob) {
            return (storageRef, conversationId, unit, pages, split) -> {
                try {
                    return resolve(storageRef, conversationId, unit, pages, split);
                } catch (SelectorException e) {
                    String ended = e.getCause() instanceof IAttachmentStore.AttachmentTooLargeForMemoryException
                            ? endedJob.apply(storageRef, conversationId)
                            : null;
                    if (ended == null) {
                        throw e;
                    }
                    throw new SelectorException(e.reason(), DocumentProcessing.ENDED + ended, e);
                }
            };
        }
    }

    /**
     * Result of resolving parsed attachments against the store and per-turn cap.
     *
     * @param attachments
     *            the forwardable attachments (stored refs resolved)
     * @param errors
     *            human-readable notes for dropped/failed attachments (never silent)
     */
    public record ExtractionResult(List<Attachment> attachments, List<String> errors) {
    }

    /**
     * Resolve server-side metadata for {@link Attachment.ContentSource#STORED}
     * attachments and enforce the per-turn count cap.
     * <p>
     * For each stored reference, {@link IAttachmentStore#getMetadata} supplies the
     * authoritative MIME type / size (owner-or-grant authorized), so behavior rules
     * and the forwarder see the truth rather than client-declared values. URL and
     * inline attachments pass through unchanged. Anything dropped — an unresolvable
     * reference, a missing store, or an attachment beyond the per-turn cap — is
     * reported in {@link ExtractionResult#errors()} and never silently discarded.
     *
     * @param parsed
     *            attachments from {@link #extractAttachments(Map)}
     * @param store
     *            the attachment store (may be null if none configured)
     * @param conversationId
     *            the requesting conversation (authorization boundary)
     * @param maxPerTurn
     *            per-turn cap; non-positive means unlimited
     * @return resolved attachments plus error notes
     */
    public static ExtractionResult resolveAndGuard(List<Attachment> parsed, IAttachmentStore store,
                                                   String conversationId, int maxPerTurn) {
        return resolveAndGuard(parsed, store, conversationId, maxPerTurn, null);
    }

    /**
     * {@link #resolveAndGuard(List, IAttachmentStore, String, int)}, resolving the
     * part a stored reference names ({@code pages}, {@code unit}, {@code split}).
     * <p>
     * Pages win: a part with {@code pages} keeps them (checked against the
     * document); a {@code unit} without pages becomes that unit's pages under the
     * receiving split, once, here — from then on it carries pages and split. A unit
     * with another split's hash and no pages, an unknown unit, or pages outside the
     * document is reported in {@link ExtractionResult#errors()} and the attachment
     * is dropped; it never falls back to the whole file. Without a resolver, any
     * part is dropped the same way. A part counts as one attachment against
     * {@code maxPerTurn} whether or not it resolves: resolving one may load and
     * parse the whole file, so a refused part uses its slot too.
     *
     * @param partResolver
     *            resolves parts; {@code null} refuses every part
     */
    public static ExtractionResult resolveAndGuard(List<Attachment> parsed, IAttachmentStore store,
                                                   String conversationId, int maxPerTurn, PartResolver partResolver) {
        List<Attachment> out = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int cap = maxPerTurn > 0 ? maxPerTurn : Integer.MAX_VALUE;
        // Slots used: every attachment passed on, and every part that was tried and
        // refused. Resolving a part can load and parse the whole file, so a refused
        // part must cost a slot too, or one request naming the same broken file fifty
        // thousand times would parse it fifty thousand times.
        int used = 0;
        int skipped = 0;

        for (Attachment att : parsed) {
            if (used >= cap) {
                if (skipped++ < MAX_SKIP_NOTES) {
                    errors.add("Attachment '" + displayName(att) + "' skipped: per-turn limit of "
                            + maxPerTurn + " attachment(s) reached.");
                }
                continue;
            }
            if (att.getContentSource() == Attachment.ContentSource.STORED) {
                if (store == null) {
                    errors.add("Stored attachment '" + att.getStorageRef()
                            + "' could not be resolved: no attachment store is configured.");
                    continue;
                }
                try {
                    IAttachmentStore.Attachment meta = store.getMetadata(att.getStorageRef(), conversationId);
                    att.setMimeType(meta.mimeType());
                    if (att.getFileName() == null) {
                        att.setFileName(meta.filename());
                    }
                    att.setSizeBytes(meta.sizeBytes());
                    recordLineage(att, store, conversationId);
                    if (hasPart(att)) {
                        String refusal = resolvePart(att, conversationId, partResolver);
                        if (refusal != null) {
                            used++;
                            errors.add("Stored attachment '" + att.getStorageRef() + "': the requested part was not sent: "
                                    + StringUtilities.endSentence(refusal));
                            continue;
                        }
                    }
                    out.add(att);
                    used++;
                } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                    errors.add("Stored attachment '" + att.getStorageRef() + "' could not be resolved: " + unresolvable(e));
                }
            } else {
                out.add(att);
                used++;
            }
        }
        if (skipped > MAX_SKIP_NOTES) {
            errors.add((skipped - MAX_SKIP_NOTES) + " more attachment(s) skipped: per-turn limit of " + maxPerTurn
                    + " attachment(s) reached.");
        }
        return new ExtractionResult(out, errors);
    }

    /**
     * Why the store did not hand out a stored attachment: never its own words,
     * which tell "not found" from "belongs to another conversation", and this is
     * conversation data a caller can read back ({@code attachments:errors}). Lost
     * bytes and a store that does not answer are named ({@link StoredFileProblem}).
     */
    public static String unresolvable(Exception failure) {
        return StoredFileProblem.orThrow(failure).map(problem -> StringUtilities.endSentence(problem.sentence()))
                .orElse(UNRESOLVABLE_STORED_ATTACHMENT);
    }

    /**
     * Records what the store says the blob is
     * ({@link AttachmentSelector#META_STORE_ROOT},
     * {@link AttachmentSelector#META_STORE_VIEW}) on the attachment the step keeps.
     * A turn refused later then withholds by the root verified here, without asking
     * the store again and whether or not the blob still exists by then.
     * <p>
     * A store that names no root records nothing, and the rule asks it again when
     * it needs to. So does a store that fails here: the attachment is kept without
     * a record. Dropping it would also drop it from the step, and a refused turn
     * withholds only what its step holds; the file would then stay in the store,
     * readable on a later turn, with nothing left to withhold it by. A blob that is
     * gone or not this conversation's by now is still refused.
     */
    private static void recordLineage(Attachment att, IAttachmentStore store, String conversationId)
            throws IAttachmentStore.AttachmentStoreException {
        Map<String, String> metadata = att.getMetadata();
        if (metadata != null) {
            metadata.remove(AttachmentSelector.META_STORE_ROOT);
            metadata.remove(AttachmentSelector.META_STORE_VIEW);
        }
        String root;
        Optional<?> derivation;
        try {
            root = store.rootOf(att.getStorageRef(), conversationId);
            if (root == null || root.isBlank()) {
                return;
            }
            derivation = store.getDerivation(att.getStorageRef(), conversationId);
        } catch (IAttachmentStore.AttachmentNotFoundException | IAttachmentStore.AttachmentAccessDeniedException e) {
            throw e;
        } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
            LOGGER.warnf("Could not record the lineage of a stored attachment of conversation '%s' (%s); it is kept without one",
                    LogSanitizer.sanitize(conversationId), e.getClass().getSimpleName());
            return;
        }
        if (metadata == null) {
            metadata = new LinkedHashMap<>();
            att.setMetadata(metadata);
        }
        metadata.put(AttachmentSelector.META_STORE_ROOT, root);
        if (derivation != null && derivation.isPresent()) {
            metadata.put(AttachmentSelector.META_STORE_VIEW, "true");
        }
    }

    /**
     * The lineage intake recorded on an attachment, or {@code null} when it
     * recorded none (a step written before it did, or a store that named no root).
     */
    public static StoredIdentity recordedIdentity(Attachment attachment) {
        Map<String, String> metadata = attachment != null ? attachment.getMetadata() : null;
        String root = metadata != null ? metadata.get(AttachmentSelector.META_STORE_ROOT) : null;
        if (root == null || root.isBlank()) {
            return null;
        }
        return new StoredIdentity(root, "true".equals(metadata.get(AttachmentSelector.META_STORE_VIEW)));
    }

    /**
     * Skipped attachments named one by one before the rest are counted in one note.
     */
    private static final int MAX_SKIP_NOTES = 20;

    /**
     * Replaces the part fields of {@code att} with the resolved selector's.
     *
     * @return {@code null} on success, else a model-safe reason
     */
    private static String resolvePart(Attachment att, String conversationId, PartResolver resolver) {
        Map<String, String> metadata = att.getMetadata();
        if (resolver == null) {
            return "parts of a file cannot be sent here";
        }
        AttachmentSelector selector;
        try {
            selector = resolver.resolve(att.getStorageRef(), conversationId, metadata.get(AttachmentSelector.META_UNIT),
                    metadata.get(AttachmentSelector.META_PAGES), metadata.get(AttachmentSelector.META_SPLIT));
        } catch (SelectorException e) {
            return e.getMessage();
        } catch (RuntimeException e) {
            LOGGER.warnv("Could not resolve the part of a stored attachment: {0}", e.getClass().getSimpleName());
            return "it could not be resolved";
        }
        if (selector == null || selector.pages() == null) {
            return "it could not be resolved";
        }
        metadata.remove(AttachmentSelector.META_PAGES);
        metadata.remove(AttachmentSelector.META_UNIT);
        metadata.remove(AttachmentSelector.META_SPLIT);
        metadata.putAll(selector.toMetadata());
        att.setStorageRef(selector.storageRef());
        return null;
    }

    /**
     * Attachments from the <em>earlier</em> turns of this conversation that can
     * still be fetched, most recent first and de-duplicated by storage reference.
     * <p>
     * An attachment is inlined into the LLM message only on the turn it arrives —
     * re-sending a document on every subsequent turn would burn the context window.
     * Without this lookup, though, a follow-up question about a file uploaded two
     * turns ago reaches a model that has no trace of it, and the
     * {@code readAttachment} tool — which reads per <em>conversation</em>, not per
     * turn — is never even offered. Callers use this to keep an uploaded file
     * reachable for the rest of the conversation.
     * <p>
     * Only blob-backed attachments (a {@code storageRef}) are returned: that is
     * exactly what {@link ai.labs.eddi.engine.attachments.IAttachmentStore} can
     * serve later. An inline base64 payload is deliberately never persisted, and a
     * URL reference is not in the store either, so neither can be re-read on a
     * later turn — listing them would only advertise a file the tool then fails to
     * fetch.
     * <p>
     * Read straight from conversation memory (no attachment-store round trip), so
     * this is safe to call on every turn.
     *
     * @param memory
     *            the conversation memory for the current turn (may be null)
     * @return earlier turns' still-retrievable attachments, newest turn first
     *         (never null)
     */
    public static List<Attachment> attachmentsFromPreviousTurns(IConversationMemory memory) {
        if (memory == null) {
            return Collections.emptyList();
        }
        IConversationMemory.IConversationStepStack previousSteps = memory.getPreviousSteps();
        if (previousSteps == null || previousSteps.size() == 0) {
            return Collections.emptyList();
        }

        // Keyed by identity so the same file re-sent across turns is listed once,
        // insertion-ordered so the most recent turn's attachments come first.
        Map<String, Attachment> unique = new LinkedHashMap<>();
        for (int i = 0; i < previousSteps.size(); i++) {
            // A turn an input guardrail refused keeps its files out of every later
            // prompt: no re-inlined image, no "shared earlier" note, no readAttachment.
            if (ConversationLogGenerator.isInputWithheld(previousSteps.get(i))) {
                continue;
            }
            // Exact-match read: "attachments" is a prefix of the
            // attachments:extracts / attachments:errors keys the forwarder persists,
            // so a prefix scan would return the wrong entry.
            IData<List<?>> data = previousSteps.get(i).getData(MemoryKeys.ATTACHMENTS);
            if (data == null || data.getResult() == null) {
                continue;
            }
            for (Object value : data.getResult()) {
                Attachment attachment = asAttachment(value);
                // Retrievable only: see the note on inline/URL attachments above.
                if (attachment != null && attachment.getStorageRef() != null) {
                    unique.putIfAbsent(identity(attachment), attachment);
                }
            }
        }
        return List.copyOf(unique.values());
    }

    /**
     * The storage references the forwarder and the tools of this turn must not
     * send, serve or share, although the attachment store still holds them for the
     * conversation: the files of earlier turns an input guardrail withheld
     * ({@link ConversationLogGenerator#isInputWithheld}), and the files of the
     * current step when its input was withheld within the turn
     * ({@link ConversationLogGenerator#isInputWithheldWithinTurn}) — a later LLM
     * task of the same step can still run tools after an earlier one refused the
     * input. A current step whose input was only rewritten withholds nothing: the
     * model was given its files this turn.
     * <p>
     * The turns are read oldest first, and the first turn a file appears on
     * decides: a file the model was given on an accepted turn stays readable when
     * it is attached again on a refused one, and a file withheld on its first turn
     * stays withheld however it is named again later — as the whole file, as a part
     * or as a page range. The current step never releases a file; it can only add
     * its own.
     * <p>
     * One rule for forwarding a part, for reading ({@code readAttachment}) and for
     * sharing with a delegate, so they can never disagree about a file.
     * <p>
     * Decided on roots: a recorded view of a file
     * ({@link AttachmentSelector#META_ROOT}) counts for its root, so a child of a
     * withheld file is withheld too. The set holds the roots, and a view's own
     * reference where it differs.
     * <p>
     * From the memory alone: a refused view recorded without its lineage does not
     * withhold its root here. Whoever lists, reads, shares or sends a file asks
     * {@link #withheldFiles}, which resolves such a view through the store and says
     * when it could not.
     */
    static Set<String> withheldStorageRefs(IConversationMemory memory) {
        return withheldStorageRefs(memory, ref -> null, Set.of(), new boolean[1]);
    }

    /**
     * What the attachment store says a stored reference is: the root of its
     * lineage, in the store's own spelling, and whether the reference is a view of
     * that root (a slice, a split part) rather than the root itself.
     */
    public record StoredIdentity(String root, boolean view) {
    }

    /**
     * The withheld references of a conversation, and whether the store failed to
     * resolve a reference a refused turn recorded. A failed lookup for a reference
     * only accepted turns recorded does not count: it can only withhold more.
     * <p>
     * Unresolved, the set may hold a refused view under its own reference only,
     * without its root. A file that is not in the set is then not known to be clear
     * of it: its root or a sibling view may be what was refused. A caller that
     * lists, reads, shares or sends files on a miss must not do so on one made
     * against an unresolved set.
     */
    public record WithheldFiles(Set<String> refs, boolean unresolved) {
    }

    /**
     * {@link #withheldStorageRefs(IConversationMemory)}, with every recorded
     * reference also resolved through the store, and whether each could be. What a
     * step records is what the client sent: a derived blob named by its bare
     * reference carries no {@link AttachmentSelector#META_ROOT}, and one blob can
     * be spelled in more than one way. Resolved, a refused view withholds its root
     * and so its siblings, and a refused spelling withholds the others. The store
     * is asked only when a turn of the conversation was refused at all, once per
     * reference. A reference it cannot resolve counts as recorded, and one of a
     * refused turn makes the answer {@link WithheldFiles#unresolved}.
     * <p>
     * An attachment that carries the lineage intake wrote on it
     * ({@link #recordedIdentity}) is not looked up at all. That is every stored
     * attachment taken in since intake writes it, so the lookups are for older
     * steps only.
     */
    public static WithheldFiles withheldFiles(IConversationMemory memory, IAttachmentStore store) {
        if (memory == null) {
            return new WithheldFiles(Set.of(), false);
        }
        if (store == null || !anyInputWithheld(memory)) {
            return new WithheldFiles(withheldStorageRefs(memory), false);
        }
        String conversationId = memory.getConversationId();
        Map<String, Optional<StoredIdentity>> known = new HashMap<>();
        // Kept per reference: a lookup is asked once and cached, and only a refused
        // occurrence of a reference it failed for makes the set unresolved.
        Set<String> failed = new HashSet<>();
        boolean[] unresolved = {false};
        Set<String> refs = withheldStorageRefs(memory,
                ref -> known.computeIfAbsent(ref, r -> lookUp(store, r, conversationId, failed)).orElse(null), failed, unresolved);
        return new WithheldFiles(refs, unresolved[0]);
    }

    private static boolean anyInputWithheld(IConversationMemory memory) {
        IConversationMemory.IConversationStepStack previousSteps = memory.getPreviousSteps();
        if (previousSteps != null) {
            for (int i = 0; i < previousSteps.size(); i++) {
                if (ConversationLogGenerator.isInputWithheld(previousSteps.get(i))) {
                    return true;
                }
            }
        }
        return ConversationLogGenerator.isInputWithheldWithinTurn(memory.getCurrentStep());
    }

    private static Optional<StoredIdentity> lookUp(IAttachmentStore store, String ref, String conversationId, Set<String> failed) {
        // Asked a second time when the store did not answer: a reference left as
        // recorded withholds less than it should, if it is a view of a file.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String root = store.rootOf(ref, conversationId);
                if (root == null || root.isBlank()) {
                    return Optional.empty();
                }
                Optional<?> derivation = store.getDerivation(ref, conversationId);
                return Optional.of(new StoredIdentity(root, derivation != null && derivation.isPresent()));
            } catch (IAttachmentStore.AttachmentNotFoundException | IAttachmentStore.AttachmentAccessDeniedException e) {
                // Gone, or not readable by this conversation: nothing to resolve, and
                // nothing of it left to send.
                return Optional.empty();
            } catch (Exception e) {
                if (attempt == 1) {
                    LOGGER.warnf("Could not resolve a withheld-history attachment of conversation '%s' through the store (%s); "
                            + "it counts as recorded", LogSanitizer.sanitize(conversationId), e.getClass().getSimpleName());
                }
            }
        }
        failed.add(ref);
        return Optional.empty();
    }

    private static Set<String> withheldStorageRefs(IConversationMemory memory, Function<String, StoredIdentity> store, Set<String> failed,
                                                   boolean[] unresolved) {
        if (memory == null) {
            return Set.of();
        }
        Set<String> withheld = new HashSet<>();
        Set<String> accepted = new HashSet<>();
        IConversationMemory.IConversationStepStack previousSteps = memory.getPreviousSteps();
        if (previousSteps != null) {
            // Index 0 is the most recent step: from the last index down is oldest first.
            for (int i = previousSteps.size() - 1; i >= 0; i--) {
                IConversationMemory.IConversationStep step = previousSteps.get(i);
                if (ConversationLogGenerator.isInputWithheld(step)) {
                    withhold(step, withheld, accepted, store, failed, unresolved);
                } else {
                    accept(step, withheld, accepted, store);
                }
            }
        }
        IConversationMemory.IConversationStep current = memory.getCurrentStep();
        if (ConversationLogGenerator.isInputWithheldWithinTurn(current)) {
            withhold(current, withheld, accepted, store, failed, unresolved);
        }
        return withheld;
    }

    /**
     * The names a recorded attachment goes by: its own reference as recorded and as
     * the store spells it, and the roots it is a view of — the recorded one, which
     * the client supplied, and the store's.
     */
    private record Names(Set<String> own, Set<String> roots) {

        static Names of(Attachment attachment, Function<String, StoredIdentity> store) {
            String ref = attachment.getStorageRef();
            Set<String> own = new HashSet<>();
            Set<String> roots = new HashSet<>();
            own.add(ref);
            String recordedRoot = rootRefOf(attachment);
            if (recordedRoot != null) {
                roots.add(recordedRoot);
            }
            // What intake recorded stands; the store is asked only for a step that
            // carries no record.
            StoredIdentity stored = recordedIdentity(attachment);
            if (stored == null) {
                stored = store.apply(ref);
            }
            if (stored != null && stored.root() != null) {
                if (stored.view()) {
                    roots.add(stored.root());
                } else {
                    // The root itself, under the store's spelling of it.
                    own.add(stored.root());
                }
            }
            roots.removeAll(own);
            return new Names(own, roots);
        }
    }

    /** The files of a refused step, unless an earlier turn accepted them. */
    private static void withhold(IConversationMemory.IConversationStep step, Set<String> withheld, Set<String> accepted,
                                 Function<String, StoredIdentity> store, Set<String> failed, boolean[] unresolved) {
        for (Attachment attachment : storedAttachmentsOf(step)) {
            Names names = Names.of(attachment, store);
            if (recordedIdentity(attachment) == null && failed.contains(attachment.getStorageRef())) {
                // Refused, and the store could not say what it is a view of: its
                // root is unknown, whether or not its own reference ends up withheld.
                unresolved[0] = true;
            }
            if (Collections.disjoint(accepted, names.own())) {
                withheld.addAll(names.own());
            }
            for (String root : names.roots()) {
                if (!accepted.contains(root)) {
                    withheld.add(root);
                }
            }
        }
    }

    /**
     * The files of an accepted step, unless an earlier turn withheld them or their
     * root. A view accepts itself only, never its root: the root itself must have
     * been attached on an accepted turn for that.
     */
    private static void accept(IConversationMemory.IConversationStep step, Set<String> withheld, Set<String> accepted,
                               Function<String, StoredIdentity> store) {
        for (Attachment attachment : storedAttachmentsOf(step)) {
            if (isRecordedDerived(attachment)) {
                // A part a tool recorded is not an attachment of the step: it never
                // releases a root an input guardrail withheld.
                continue;
            }
            Names names = Names.of(attachment, store);
            if (Collections.disjoint(withheld, names.own()) && Collections.disjoint(withheld, names.roots())) {
                accepted.addAll(names.own());
            }
        }
    }

    private static List<Attachment> storedAttachmentsOf(IConversationMemory.IConversationStep step) {
        IData<List<?>> data = step.getData(MemoryKeys.ATTACHMENTS);
        if (data == null || data.getResult() == null) {
            return List.of();
        }
        List<Attachment> stored = new ArrayList<>();
        for (Object value : data.getResult()) {
            Attachment attachment = asAttachment(value);
            if (attachment != null && attachment.getStorageRef() != null) {
                stored.add(attachment);
            }
        }
        return stored;
    }

    /**
     * Read an ATTACHMENTS memory entry into {@link Attachment}s, accepting both the
     * live objects and the map form a step comes back as once it has been through
     * the conversation store.
     * <p>
     * Use this for <em>every</em> read of {@link MemoryKeys#ATTACHMENTS}, including
     * the current step: a HITL resume re-enters the same step of a conversation
     * reloaded from the store, so "current step" does not imply "live objects". A
     * bare {@code instanceof Attachment} filter silently drops everything there.
     * <p>
     * No retrievability filter — a current-turn attachment may legitimately be an
     * inline or URL payload, both of which are forwardable on the turn they arrive.
     *
     * @param rawStepData
     *            the value of an ATTACHMENTS data entry (may be null)
     * @return the attachments it holds, in order (never null)
     */
    public static List<Attachment> attachmentsFrom(List<?> rawStepData) {
        if (rawStepData == null || rawStepData.isEmpty()) {
            return Collections.emptyList();
        }
        List<Attachment> attachments = new ArrayList<>();
        for (Object value : rawStepData) {
            Attachment attachment = asAttachment(value);
            if (attachment != null) {
                attachments.add(attachment);
            }
        }
        return attachments;
    }

    /**
     * Coerce one stored ATTACHMENTS entry back into an {@link Attachment}.
     * <p>
     * The current turn's entries are the live objects, but every earlier turn has
     * been through the conversation store, and
     * {@code ConversationMemorySnapshot.ResultSnapshot#getResult()} is a bare
     * {@code Object} — so Jackson hands those back as plain maps, not
     * {@code Attachment}s. Both the Mongo and Postgres stores repair only
     * {@code context*} entries on load ({@code fixContextTypes}); everything else,
     * this key included, stays a map. An {@code instanceof Attachment} test alone
     * therefore matches nothing from turn two onwards, which is exactly when this
     * lookup matters.
     * <p>
     * {@code base64Data} is {@code @JsonIgnore}d and never persisted, so a
     * recovered attachment is a stored/URL reference — which is all the
     * readAttachment tool needs.
     *
     * @param value
     *            a live Attachment, or the map form read back from the store
     * @return the attachment, or {@code null} if the entry is neither
     */
    private static Attachment asAttachment(Object value) {
        if (value instanceof Attachment attachment) {
            return attachment;
        }
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }

        String storageRef = stringValue(map, FIELD_STORAGE_REF);
        String url = stringValue(map, "url");
        String mimeType = stringValue(map, "mimeType");
        if (storageRef == null && url == null && mimeType == null) {
            // Not an attachment shape — leave it alone rather than inventing one.
            return null;
        }

        Attachment attachment = new Attachment();
        attachment.setStorageRef(storageRef);
        attachment.setUrl(url);
        attachment.setMimeType(mimeType);
        attachment.setFileName(stringValue(map, "fileName"));
        if (map.get("sizeBytes") instanceof Number sizeBytes) {
            attachment.setSizeBytes(sizeBytes.longValue());
        }
        // The part a selector names, and a recorded view's marks: a resumed turn
        // must not turn "pages 12-19" into the whole file.
        if (map.get(FIELD_METADATA) instanceof Map<?, ?> metadata) {
            Map<String, String> copy = new LinkedHashMap<>();
            metadata.forEach((k, v) -> {
                if (k instanceof String key && v instanceof String text) {
                    copy.put(key, text);
                }
            });
            attachment.setMetadata(copy);
        }
        return attachment;
    }

    /**
     * The root a recorded derived view names
     * ({@link AttachmentSelector#META_ROOT}), or {@code null}.
     */
    private static String rootRefOf(Attachment attachment) {
        Map<String, String> metadata = attachment.getMetadata();
        String root = metadata != null ? metadata.get(AttachmentSelector.META_ROOT) : null;
        return root != null && !root.isBlank() ? root : null;
    }

    /**
     * The derived selectors recorded on this conversation's steps — the current
     * step and every earlier one, skipping turns an input guardrail refused:
     * {@link MemoryKeys#ATTACHMENTS} entries marked
     * {@link AttachmentSelector#META_DERIVED}. Memory only; what
     * {@code ConversationListing.of} lists beside the roots, after checking each
     * against the store.
     */
    public static List<Attachment> recordedDerived(IConversationMemory memory) {
        if (memory == null) {
            return Collections.emptyList();
        }
        List<IConversationMemory.IConversationStep> steps = new ArrayList<>();
        if (memory.getCurrentStep() != null) {
            steps.add(memory.getCurrentStep());
        }
        IConversationMemory.IConversationStepStack previous = memory.getPreviousSteps();
        for (int i = 0; previous != null && i < previous.size(); i++) {
            steps.add(previous.get(i));
        }
        Map<String, Attachment> unique = new LinkedHashMap<>();
        for (IConversationMemory.IConversationStep step : steps) {
            if (ConversationLogGenerator.isInputWithheld(step)) {
                continue;
            }
            IData<List<?>> data = step.getData(MemoryKeys.ATTACHMENTS);
            if (data == null || data.getResult() == null) {
                continue;
            }
            for (Object value : data.getResult()) {
                Attachment attachment = asAttachment(value);
                if (attachment != null && attachment.getStorageRef() != null && isRecordedDerived(attachment)) {
                    unique.putIfAbsent(identity(attachment), attachment);
                }
            }
        }
        return List.copyOf(unique.values());
    }

    /**
     * Whether an {@link MemoryKeys#ATTACHMENTS} entry is a selector a tool recorded
     * ({@link AttachmentSelector#META_DERIVED}) — a part the agent read, a view it
     * extracted — rather than a file that arrived with the turn's input. Such an
     * entry makes the part nameable later (the listing, a share); it is not new
     * input of the step it was recorded on, so it is never forwarded or matched as
     * one there.
     */
    public static boolean isRecordedDerived(Attachment attachment) {
        return attachment != null && attachment.getMetadata() != null
                && "true".equals(attachment.getMetadata().get(AttachmentSelector.META_DERIVED));
    }

    /** Non-blank string field from a map of unknown key/value types. */
    private static String stringValue(Map<?, ?> map, String key) {
        return map.get(key) instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * Stable de-duplication key: the storage ref and the part it names if there is
     * one (two parts of one file are two attachments), else the URL or the name.
     */
    static String identity(Attachment att) {
        if (att.getStorageRef() != null) {
            Map<String, String> m = att.getMetadata();
            String pages = m != null ? m.get(AttachmentSelector.META_PAGES) : null;
            String unit = m != null ? m.get(AttachmentSelector.META_UNIT) : null;
            if (pages != null) {
                return "ref:" + att.getStorageRef() + "#p" + pages;
            }
            if (unit != null) {
                return "ref:" + att.getStorageRef() + "#u" + unit;
            }
            return "ref:" + att.getStorageRef();
        }
        if (att.getUrl() != null) {
            return "url:" + att.getUrl();
        }
        return "name:" + displayName(att);
    }

    private static String displayName(Attachment att) {
        if (att.getFileName() != null) {
            return att.getFileName();
        }
        if (att.getStorageRef() != null) {
            return att.getStorageRef();
        }
        return att.getMimeType() != null ? att.getMimeType() : "attachment";
    }

    /**
     * Return a metadata-only copy of an {@code attachment_*} context whose value
     * map carries an inline base64 {@link #FIELD_DATA} payload; every other context
     * — and payload-free attachment contexts such as URL references — is returned
     * unchanged.
     * <p>
     * Callers use this to build the <em>persisted</em> copy of the context (step
     * data and {@code context.*} conversation output) so the raw base64 never lands
     * in the Mongo conversation document (~1.33&times; file size per turn against
     * the 16&nbsp;MB limit) and is never exposed via
     * {@code {context.attachment_*.data}} templates. The live payload has already
     * been captured into ATTACHMENTS memory for the turn by
     * {@link #extractAttachments(Map)} reading the original context map, so LLM
     * forwarding is unaffected. Mirrors the secret-input scrubbing pattern.
     *
     * @param contextKey
     *            the context key (only {@code attachment_*} keys are scrubbed)
     * @param ctx
     *            the original context (may be null)
     * @return a scrubbed copy when a payload is present, otherwise {@code ctx}
     *         unchanged
     */
    public static Context scrubInlinePayload(String contextKey, Context ctx) {
        if (contextKey == null || !contextKey.startsWith(ATTACHMENT_PREFIX) || ctx == null) {
            return ctx;
        }
        if (!(ctx.getValue() instanceof Map<?, ?> value) || !value.containsKey(FIELD_DATA)) {
            return ctx;
        }
        Map<Object, Object> scrubbed = new LinkedHashMap<>(value);
        scrubbed.remove(FIELD_DATA);
        return new Context(ctx.getType(), scrubbed);
    }
}
