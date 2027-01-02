/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.memory.AttachmentContextExtractor;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.MemberShare;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Materializes, re-hydrates and grants a group discussion's shared attachments.
 * Extracted from {@code GroupConversationService} (Wave R, R1 step 1) as a pure
 * move — no behavior change.
 *
 * @author ginccc
 */
public class GroupAttachmentBinder {

    private static final Logger LOGGER = Logger.getLogger(GroupAttachmentBinder.class);

    private final IAttachmentStore attachmentStore;
    private final String defaultTenantId;
    private final AttachmentShareService shareService;

    /**
     * A binder whose capability check runs on an {@link AttachmentShareService}
     * built over the same store, without metrics or audit.
     */
    public GroupAttachmentBinder(IAttachmentStore attachmentStore, String defaultTenantId) {
        this(attachmentStore, defaultTenantId, new AttachmentShareService(attachmentStore, null, null));
    }

    /**
     * @param shareService
     *            decides whether a passed-through reference may be shared — the
     *            rule every agent-to-agent path uses; must be built over the same
     *            store as {@code attachmentStore}
     */
    public GroupAttachmentBinder(IAttachmentStore attachmentStore, String defaultTenantId, AttachmentShareService shareService) {
        this.attachmentStore = attachmentStore;
        this.defaultTenantId = defaultTenantId;
        this.shareService = Objects.requireNonNull(shareService, "shareService");
    }

    /**
     * Materialize discussion attachments that arrived from a client. Equivalent to
     * {@link #materializeAttachments(GroupConversation, List, String)} with no
     * trusted source conversation, so every {@code storageRef}-only attachment is
     * refused.
     */
    public void materializeAttachments(GroupConversation gc, List<Attachment> incoming)
            throws AttachmentQuotaExceededException {
        materializeAttachments(gc, incoming, null);
    }

    /**
     * Materialize discussion attachments and bind them to the group conversation.
     * Inline base64 files are stored in the blob store owned by {@code gc.getId()}
     * (so they can be granted to members and reaped with the conversation) and
     * counted against {@code gc.getUserId()}, so the per-user quotas
     * ({@code eddi.attachments.max-per-user}, {@code max-total-bytes-per-user})
     * apply to a group upload exactly as to a 1:1 one. Hosted {@code url}
     * references pass through. The resulting list is stashed on the
     * {@link GroupConversation} for fan-out.
     * <p>
     * <strong>A {@code storageRef} is a capability, not a name.</strong> Passed
     * through unchecked, {@link #grantAndInjectAttachments} would grant every
     * member conversation read access to whatever blob the reference names. One is
     * therefore accepted only when {@code trustedSourceConversationId} — the
     * conversation server code took the reference from (the parent discussion, for
     * a nested group) — can read that blob, and {@code gc} is then granted access
     * too, so the next nesting level can make the same check against it. A
     * reference that arrived any other way is dropped with a warning.
     *
     * @param trustedSourceConversationId
     *            the conversation server code took the references from, or
     *            {@code null} when the attachments came from a client
     * @throws AttachmentQuotaExceededException
     *             when an inline file would exceed a per-conversation or per-user
     *             quota. Blobs this call had already stored are removed first, so a
     *             refused request leaves nothing behind. Should one of those
     *             deletes fail, the blob stays owned by {@code gc} — which the
     *             caller marks FAILED and keeps, so the discussion's delete and the
     *             user's erasure both still reach it — and the leftover is logged
     *             at ERROR
     */
    public void materializeAttachments(GroupConversation gc, List<Attachment> incoming, String trustedSourceConversationId)
            throws AttachmentQuotaExceededException {
        if (incoming == null || incoming.isEmpty()) {
            return;
        }
        List<Attachment> materialized = new ArrayList<>();
        List<String> storedByThisCall = new ArrayList<>();
        for (Attachment a : incoming) {
            try {
                if (a.getUrl() != null && !a.getUrl().isBlank()) {
                    // Hosted URL — forwarded as-is; no blob store required.
                    materialized.add(a);
                } else if (a.getBase64Data() != null && !a.getBase64Data().isBlank()) {
                    if (attachmentStore == null) {
                        LOGGER.warn("Inline group attachment provided but no attachment store is configured; skipping it.");
                        continue;
                    }
                    byte[] bytes = Base64.getDecoder().decode(a.getBase64Data());
                    // The 6-argument overload: with the 5-argument one the blob had no
                    // owning user, so no per-user quota counted it and nothing keyed on
                    // the user (erasure, export) could find it.
                    var stored = attachmentStore.store(bytes, a.getMimeType(), a.getFileName(), gc.getId(), defaultTenantId,
                            gc.getUserId());
                    storedByThisCall.add(stored.storageRef());
                    materialized.add(new Attachment(stored.mimeType(), stored.filename(), stored.sizeBytes(), stored.storageRef()));
                } else if (a.getStorageRef() != null && !a.getStorageRef().isBlank()
                        && mayPassThrough(a.getStorageRef(), gc, trustedSourceConversationId)) {
                    materialized.add(a);
                }
            } catch (AttachmentQuotaExceededException e) {
                List<String> leftBehind = rollBack(storedByThisCall, gc.getId());
                LOGGER.warnf("Group attachment '%s' refused for group conversation '%s': the %s quota is exhausted",
                        sanitize(a.getFileName()), gc.getId(), e.getScope());
                if (!leftBehind.isEmpty()) {
                    LOGGER.errorf("Group conversation '%s' was refused but %d of its stored attachment(s) could not be removed "
                            + "and still count against the user's quota: %s. The failed discussion keeps them reachable; "
                            + "deleting it (or erasing the user) removes them.", gc.getId(), leftBehind.size(),
                            sanitize(String.join(", ", leftBehind)));
                }
                throw e;
            } catch (Exception e) {
                LOGGER.warnf("Failed to materialize group attachment '%s': %s", sanitize(a.getFileName()),
                        sanitize(e.getMessage()));
            }
        }
        if (!materialized.isEmpty()) {
            gc.setAttachments(materialized);
            gc.setAttachmentSelectors(selectorsOf(materialized));
            LOGGER.infof("Group conversation '%s' has %d shared attachment(s)", gc.getId(), materialized.size());
        }
    }

    /**
     * The stored files of {@code attachments} with their parts, persisted on the
     * group conversation so a resume can rebuild them (see
     * {@link #rehydrateAttachmentsFromStore}).
     */
    private static List<AttachmentSelector> selectorsOf(List<Attachment> attachments) {
        List<AttachmentSelector> selectors = new ArrayList<>();
        for (Attachment a : attachments) {
            if (a.getStorageRef() != null && !a.getStorageRef().isBlank()) {
                selectors.add(AttachmentSelector.fromAttachment(a));
            }
        }
        return selectors;
    }

    /**
     * Whether a pre-stored reference may be shared with {@code gc}'s members: only
     * when server code took it from {@code trustedSourceConversationId} and that
     * conversation can read the blob (as owner or grantee) — the rule
     * {@link AttachmentShareService#mayRead} holds for every agent-to-agent path
     * (asked through {@link AttachmentShareService#whyNotReadable} for the log). On
     * success {@code gc} is granted read access as well.
     */
    private boolean mayPassThrough(String storageRef, GroupConversation gc, String trustedSourceConversationId) {
        // No store to grant through means nothing can be passed on, whatever the
        // share service's own store says.
        String refusal = attachmentStore == null ? "no store" : shareService.whyNotReadable(storageRef, trustedSourceConversationId);
        if (refusal != null) {
            // The source id is caller-supplied: sanitized (LogSanitizer's rule). The
            // reason is a fixed phrase or an exception class name, never the store's
            // message.
            LOGGER.warnf("Refused an attachment storageRef for group conversation '%s': only references the caller's own "
                    + "conversation can read are shared (source conversation: '%s', reason: %s)", gc.getId(),
                    sanitize(trustedSourceConversationId), refusal);
            return false;
        }
        try {
            attachmentStore.grantAccess(storageRef, gc.getId());
            return true;
        } catch (Exception e) {
            // The store's message may echo the reference it refused.
            LOGGER.warnf("Refused an attachment storageRef for group conversation '%s': it could not be granted (%s)",
                    gc.getId(), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Removes what this request stored before it was refused.
     *
     * @return the references that are still there — a delete that returned false or
     *         threw
     */
    private List<String> rollBack(List<String> storageRefs, String ownerConversationId) {
        List<String> leftBehind = new ArrayList<>();
        for (String ref : storageRefs) {
            try {
                if (!attachmentStore.delete(ref, ownerConversationId)) {
                    leftBehind.add(ref);
                }
            } catch (Exception e) {
                leftBehind.add(ref);
                LOGGER.warnf("Could not remove attachment '%s' of refused group request '%s': %s", sanitize(ref),
                        ownerConversationId, sanitize(e.getMessage()));
            }
        }
        return leftBehind;
    }

    /**
     * Re-hydrate a group conversation's shared attachments from the durable blob
     * store. {@link GroupConversation#getAttachments()} is {@code @JsonIgnore}
     * transient, so a GC reloaded on a HITL resume has lost them; without this, a
     * member whose first turn lands after the resume gets neither the blob grant
     * nor the {@code attachment_*} context from {@link #grantAndInjectAttachments}.
     * <p>
     * No-op when attachments are already present (fresh discussion — set by
     * {@link #materializeAttachments}) or when the store holds none. URL-only
     * attachments are not blob-backed and are intentionally not recovered here.
     * <p>
     * The files are rebuilt from {@link GroupConversation#getAttachmentSelectors()}
     * when the document carries it: every stored file in its order, those passed by
     * reference included, each with its part. A file the discussion can no longer
     * read is left out with a warning, never replaced by another or by the whole
     * file. A document written before the field rebuilds as before it: only the
     * files the discussion owns, as whole files.
     */
    public void rehydrateAttachmentsFromStore(GroupConversation gc) {
        if (attachmentStore == null || gc.getAttachments() != null && !gc.getAttachments().isEmpty()) {
            return;
        }
        if (gc.getAttachmentSelectors() != null) {
            rehydrateFromSelectors(gc);
            return;
        }
        try {
            var storedAttachments = attachmentStore.listByConversation(gc.getId());
            if (storedAttachments.isEmpty()) {
                return;
            }
            List<Attachment> rehydrated = new ArrayList<>();
            for (var stored : storedAttachments) {
                rehydrated.add(new Attachment(stored.mimeType(), stored.filename(),
                        stored.sizeBytes(), stored.storageRef()));
            }
            gc.setAttachments(rehydrated);
            LOGGER.infof("Re-hydrated %d shared attachment(s) for group conversation '%s' from the blob store",
                    rehydrated.size(), sanitize(gc.getId()));
        } catch (Exception e) {
            LOGGER.warnf("Failed to re-hydrate shared attachments for group conversation '%s': %s",
                    sanitize(gc.getId()), sanitize(e.getMessage()));
        }
    }

    private void rehydrateFromSelectors(GroupConversation gc) {
        List<Attachment> rehydrated = new ArrayList<>();
        int unverified = 0;
        for (AttachmentSelector selector : gc.getAttachmentSelectors()) {
            if (selector == null || selector.storageRef() == null || selector.storageRef().isBlank()) {
                continue;
            }
            IAttachmentStore.Attachment stored;
            try {
                // The same check as when the reference was accepted: the discussion must
                // still be able to read the file (as owner or grantee).
                stored = readMetadata(selector.storageRef(), gc.getId());
            } catch (IAttachmentStore.AttachmentNotFoundException | IAttachmentStore.AttachmentAccessDeniedException e) {
                // A refusal is final: the file is gone or no longer the discussion's to
                // read, and the smaller set is the authorized one.
                LOGGER.warnf("A shared attachment of group conversation '%s' was not re-hydrated: %s", sanitize(gc.getId()),
                        e.getClass().getSimpleName());
                continue;
            } catch (Exception e) {
                // Not a refusal: the store could not answer, so whether the discussion
                // may read the file is unknown. It is still left out (never sent
                // unchecked), but told apart from a refusal, and the stored list is
                // kept, so the next resumed leg tries again.
                unverified++;
                LOGGER.errorf("A shared attachment of group conversation '%s' could not be verified and was left out of "
                        + "this leg: %s", sanitize(gc.getId()), e.getClass().getSimpleName());
                continue;
            }
            if (stored == null) {
                continue;
            }
            Attachment attachment = new Attachment(stored.mimeType(), stored.filename(), stored.sizeBytes(),
                    selector.storageRef());
            attachment.getMetadata().putAll(selector.toMetadata());
            rehydrated.add(attachment);
        }
        if (!rehydrated.isEmpty()) {
            gc.setAttachments(rehydrated);
            LOGGER.infof("Re-hydrated %d shared attachment(s) for group conversation '%s' from its stored list",
                    rehydrated.size(), sanitize(gc.getId()));
        }
        if (unverified > 0) {
            LOGGER.errorf("Group conversation '%s' resumes without %d of its shared attachment(s): the attachment store did "
                    + "not answer. The restore is incomplete, not an authorized smaller set.", sanitize(gc.getId()),
                    unverified);
        }
    }

    /**
     * One metadata read, tried a second time when the store fails rather than
     * refuses: a refusal is an answer, a failure is not.
     */
    private IAttachmentStore.Attachment readMetadata(String storageRef, String conversationId) throws Exception {
        try {
            return attachmentStore.getMetadata(storageRef, conversationId);
        } catch (IAttachmentStore.AttachmentNotFoundException | IAttachmentStore.AttachmentAccessDeniedException e) {
            throw e;
        } catch (Exception e) {
            return attachmentStore.getMetadata(storageRef, conversationId);
        }
    }

    /**
     * Grant a member conversation access to the group's stored attachments and
     * inject them as {@code attachment_*} context on the member's first turn. URL
     * references are forwarded as-is (no grant needed).
     */
    public void grantAndInjectAttachments(GroupConversation gc, String memberConvId, Map<String, Context> context) {
        List<Attachment> atts = gc.getAttachments();
        if (atts == null || atts.isEmpty()) {
            return;
        }
        int index = 0;
        for (Attachment a : atts) {
            Map<String, Object> value = new LinkedHashMap<>();
            if (a.getStorageRef() != null) {
                if (attachmentStore != null) {
                    try {
                        attachmentStore.grantAccess(a.getStorageRef(), memberConvId);
                    } catch (Exception e) {
                        LOGGER.warnf("Failed to grant attachment '%s' to member conversation '%s': %s",
                                a.getStorageRef(), memberConvId, e.getMessage());
                        continue;
                    }
                }
                value.put("storageRef", a.getStorageRef());
                if (a.getFileName() != null) {
                    value.put("fileName", a.getFileName());
                }
                // A part of the file travels as one: the member renders these pages,
                // never the whole file, and never re-derives them from the unit label.
                putPart(value, a, AttachmentContextExtractor.FIELD_PAGES, AttachmentSelector.META_PAGES);
                putPart(value, a, AttachmentContextExtractor.FIELD_UNIT, AttachmentSelector.META_UNIT);
                putPart(value, a, AttachmentContextExtractor.FIELD_SPLIT, AttachmentSelector.META_SPLIT);
            } else if (a.getUrl() != null) {
                value.put("mimeType", a.getMimeType());
                value.put("url", a.getUrl());
                if (a.getFileName() != null) {
                    value.put("fileName", a.getFileName());
                }
            } else {
                continue;
            }
            context.put("attachment_" + index, new Context(Context.ContextType.object, value));
            index++;
        }
    }

    /**
     * Grant a member conversation access to <em>only</em> these parts of the
     * discussion's files and inject them as {@code attachment_*} context — a task
     * turn's file parts (WP 3.1), injected on that turn whether or not it is the
     * member's first, in place of the discussion-wide set.
     * <p>
     * Each selector's {@code pages} travel as the attachment's part, with its
     * {@code unit} and {@code split} as labels: the member renders those pages and
     * never re-derives them from the unit under its own split. A selector is
     * injected only when the discussion itself can read its file — the same rule as
     * for a passed-through reference — and when the grant succeeds; one that fails
     * either is left out with a warning, never replaced by another file. Members
     * already hold grants on the discussion's files from their first turn, so the
     * grant here is the same one, not a new path.
     *
     * @param only
     *            the task's resolved selectors; {@code null} or empty injects
     *            nothing
     * @return how many of the selectors were left out; {@code 0} means every part
     *         was delivered. A caller must not run the task turn on a subset of its
     *         parts.
     */
    public int grantAndInjectAttachments(GroupConversation gc, String memberConvId, Map<String, Context> context,
                                         List<AttachmentSelector> only) {
        if (only == null || only.isEmpty()) {
            return 0;
        }
        if (attachmentStore == null) {
            LOGGER.warnf("A task's file parts were not given to member conversation '%s': no attachment store is configured",
                    sanitize(memberConvId));
            return only.size();
        }
        int missing = 0;
        int index = 0;
        for (AttachmentSelector selector : only) {
            if (selector == null || selector.storageRef() == null || selector.storageRef().isBlank()) {
                missing++;
                continue;
            }
            String refusal = shareService.whyNotReadable(selector.storageRef(), gc.getId());
            if (refusal != null) {
                LOGGER.warnf("A task's file part was not given to member conversation '%s': the discussion '%s' cannot read it (%s)",
                        sanitize(memberConvId), sanitize(gc.getId()), refusal);
                missing++;
                continue;
            }
            try {
                attachmentStore.grantAccess(selector.storageRef(), memberConvId);
            } catch (Exception e) {
                LOGGER.warnf("Failed to grant a task's file part to member conversation '%s': %s", sanitize(memberConvId),
                        sanitize(e.getMessage()));
                missing++;
                continue;
            }
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("storageRef", selector.storageRef());
            String fileName = fileNameOf(gc, selector.storageRef());
            if (fileName != null) {
                value.put("fileName", fileName);
            }
            putIfPresent(value, AttachmentContextExtractor.FIELD_PAGES, selector.pages());
            putIfPresent(value, AttachmentContextExtractor.FIELD_UNIT, selector.unit());
            putIfPresent(value, AttachmentContextExtractor.FIELD_SPLIT, selector.split());
            context.put("attachment_" + index, new Context(Context.ContextType.object, value));
            index++;
        }
        return missing;
    }

    // --- WP-3.4: files members share with the discussion ---

    /**
     * How many files members have shared with {@code gc} — what
     * {@code attachmentConfig.maxSharedPerDiscussion} counts. Read under the
     * discussion's monitor.
     */
    public static int memberShareCount(GroupConversation gc) {
        synchronized (gc) {
            return gc.getMemberShares() == null ? 0 : gc.getMemberShares().size();
        }
    }

    /**
     * Whether {@code selector} is already one of the discussion's files — shared by
     * a member, or one it was started with. Read under the discussion's monitor.
     */
    public static boolean isDiscussionFile(GroupConversation gc, AttachmentSelector selector) {
        return selector != null && discussionFiles(gc).contains(selector);
    }

    /**
     * The files of the discussion, each as the part it holds: those a member shared
     * and those it was started with. Read under the discussion's monitor.
     */
    public static Set<AttachmentSelector> discussionFiles(GroupConversation gc) {
        Set<AttachmentSelector> files = new LinkedHashSet<>();
        synchronized (gc) {
            if (gc.getAttachmentSelectors() != null) {
                files.addAll(gc.getAttachmentSelectors());
            }
            if (gc.getMemberShares() != null) {
                gc.getMemberShares().forEach(share -> files.add(share.selector()));
            }
            // A document written before the stored selectors lists its files only here.
            if (gc.getAttachments() != null) {
                gc.getAttachments().forEach(attachment -> files.add(AttachmentSelector.fromAttachment(attachment)));
            }
        }
        files.remove(null);
        return files;
    }

    /**
     * Records a file a member has just shared with the live discussion: appended to
     * its member shares (delivered to the sharer already), to its attachments and
     * to its stored selectors, so a member starting later and a resumed leg get it
     * like any other discussion file. Every list is replaced, never mutated, so a
     * member turn iterating the old one in parallel is unaffected; the loop's next
     * running-discussion write persists the change.
     * <p>
     * A discussion whose stored selectors are still {@code null} (a document
     * written before them, rebuilt from the files it owns) gets them seeded from
     * its current files first: otherwise a resume would rebuild only the shared
     * file and lose its own.
     * <p>
     * The caller holds the discussion's monitor across its cap check and this call.
     *
     * @param shareDepth
     *            the hops the file has travelled when a member receives it
     * @param shareDepthMax
     *            the sharer's effective hop limit
     */
    public static void addMemberShare(GroupConversation gc, AttachmentSelector selector, String fileName, String mimeType, long sizeBytes,
                                      String sharedByConversationId, int shareDepth, int shareDepthMax) {
        synchronized (gc) {
            List<MemberShare> shares = gc.getMemberShares() == null ? new ArrayList<>() : new ArrayList<>(gc.getMemberShares());
            shares.add(new MemberShare(selector, sharedByConversationId,
                    sharedByConversationId != null ? List.of(sharedByConversationId) : List.of(), shareDepth, shareDepthMax));
            gc.setMemberShares(shares);

            List<AttachmentSelector> selectors = gc.getAttachmentSelectors() != null
                    ? new ArrayList<>(gc.getAttachmentSelectors())
                    : new ArrayList<>(selectorsOf(gc.getAttachments() != null ? gc.getAttachments() : List.of()));
            selectors.add(selector);
            gc.setAttachmentSelectors(selectors);

            Attachment attachment = new Attachment(mimeType, fileName, sizeBytes, selector.storageRef());
            attachment.getMetadata().putAll(selector.toMetadata());
            List<Attachment> attachments = gc.getAttachments() != null ? new ArrayList<>(gc.getAttachments()) : new ArrayList<>();
            attachments.add(attachment);
            gc.setAttachments(attachments);
        }
    }

    /**
     * The files members have shared so far, for a member's first turn to mark as
     * delivered once it has been given the discussion's files. Taken
     * <em>before</em> those files are injected: a file is added to the shares and
     * to the discussion's files in one step, so everything in this snapshot is in
     * the files the turn then reads, and a share landing in between is left for the
     * member's next turn instead of being marked without being sent.
     */
    public static List<AttachmentSelector> memberShareSnapshot(GroupConversation gc) {
        synchronized (gc) {
            return gc.getMemberShares() == null ? List.of() : gc.getMemberShares().stream().map(MemberShare::selector).toList();
        }
    }

    /**
     * Marks the given member shares as delivered to {@code memberConvId}: called on
     * a member's first turn, which is given all of the discussion's files
     * ({@link #grantAndInjectAttachments(GroupConversation, String, Map)}), shared
     * ones included, with the {@link #memberShareSnapshot} taken before them.
     */
    public static void markMemberSharesDelivered(GroupConversation gc, String memberConvId, List<AttachmentSelector> given) {
        synchronized (gc) {
            if (gc.getMemberShares() == null || gc.getMemberShares().isEmpty() || memberConvId == null || given == null
                    || given.isEmpty()) {
                return;
            }
            gc.setMemberShares(gc.getMemberShares().stream().map(s -> given.contains(s.selector()) ? s.deliveredTo(memberConvId) : s).toList());
        }
    }

    /**
     * Gives a member whose first turn is over the files other members shared since,
     * each once: granted and injected as {@code attachment_*} context through
     * {@link #grantAndInjectAttachments(GroupConversation, String, Map, List)}, so
     * the discussion must still be able to read each one. At most {@code maxFiles}
     * go into one turn (non-positive: no cap); the rest wait for the next turn. A
     * file that could not be given is not marked and is tried again next turn — it
     * never fails the turn.
     *
     * @return how many files were injected
     */
    public int deliverMemberShares(GroupConversation gc, String memberConvId, Map<String, Context> context, int maxFiles) {
        return deliverMemberShares(gc, memberConvId, context, maxFiles, null);
    }

    /**
     * As {@link #deliverMemberShares(GroupConversation, String, Map, int)}, but
     * when {@code deliveredOut} is given the files are not marked delivered: they
     * are added to it, for the caller to mark with
     * {@link #markMemberSharesDelivered} once the member's conversation has
     * accepted the turn. A turn it rejects therefore leaves them pending.
     */
    public int deliverMemberShares(GroupConversation gc, String memberConvId, Map<String, Context> context, int maxFiles,
                                   List<AttachmentSelector> deliveredOut) {
        List<MemberShare> pending;
        synchronized (gc) {
            if (gc.getMemberShares() == null || memberConvId == null) {
                return 0;
            }
            pending = gc.getMemberShares().stream().filter(s -> s.selector() != null && !s.deliveredTo().contains(memberConvId)).toList();
        }
        if (pending.isEmpty()) {
            return 0;
        }
        List<AttachmentSelector> delivered = new ArrayList<>();
        Map<String, Context> injected = new LinkedHashMap<>();
        for (MemberShare share : pending) {
            // The cap counts files actually given: one that cannot be read stays pending
            // and must not use up a slot a later, readable file could have had.
            if (maxFiles > 0 && delivered.size() >= maxFiles) {
                break;
            }
            Map<String, Context> one = new LinkedHashMap<>();
            if (grantAndInjectAttachments(gc, memberConvId, one, List.of(share.selector())) == 0 && !one.isEmpty()) {
                injected.put("attachment_" + injected.size(), one.values().iterator().next());
                delivered.add(share.selector());
            }
        }
        context.putAll(injected);
        if (deliveredOut != null) {
            deliveredOut.addAll(delivered);
        } else if (!delivered.isEmpty()) {
            synchronized (gc) {
                gc.setMemberShares(gc.getMemberShares().stream()
                        .map(s -> delivered.contains(s.selector()) ? s.deliveredTo(memberConvId) : s).toList());
            }
        }
        return delivered.size();
    }

    /**
     * Makes sure a discussion written before the stored selectors holds its own
     * files before a member's share is added to them: without this, a resume whose
     * restore failed would have a share store a list naming the shared file only,
     * and every earlier file would be lost on later resumes.
     *
     * @return false when the earlier files are unknown because the store did not
     *         answer — nothing may be shared then
     */
    public static boolean restoreEarlierFiles(GroupConversation gc, IAttachmentStore store) {
        synchronized (gc) {
            if (gc.getAttachmentSelectors() != null || gc.getAttachments() != null && !gc.getAttachments().isEmpty()) {
                return true;
            }
            try {
                List<Attachment> earlier = new ArrayList<>();
                for (var stored : store.listByConversation(gc.getId())) {
                    earlier.add(new Attachment(stored.mimeType(), stored.filename(), stored.sizeBytes(), stored.storageRef()));
                }
                if (!earlier.isEmpty()) {
                    gc.setAttachments(earlier);
                }
                return true;
            } catch (Exception e) {
                LOGGER.warnf("The earlier files of group conversation '%s' could not be listed: %s", sanitize(gc.getId()),
                        e.getClass().getSimpleName());
                return false;
            }
        }
    }

    /**
     * The hops a file has travelled when a member receives it from another member's
     * share: one past what the discussion itself was handed. Deliberately not one
     * past the sharer's own count, which already includes its peers' shares: the
     * count would then grow with every exchange until nobody could share.
     */
    public static int sharedFileDepth(GroupConversation gc) {
        Integer inherited = gc.getInheritedShareDepth();
        return (inherited != null ? inherited : 0) + 1;
    }

    /**
     * The hop state of the files of a discussion as one member holds them.
     *
     * @param depth
     *            the hops they have travelled
     * @param max
     *            the hop limit they arrived with
     */
    record ShareHops(int depth, int max) {
    }

    /**
     * The strictest hop state over what the discussion was handed by delegation and
     * what members other than {@code memberConvId} have shared with it: the
     * greatest depth and the lowest limit. {@code null} when neither applies.
     * <p>
     * All member shares count, delivered or not. A file reaches a member by several
     * routes (first turn, a later turn, a task's parts, a sub-group), and shares
     * are only ever added, so the value never loosens from one turn to the next.
     */
    static ShareHops shareHops(GroupConversation gc, String memberConvId) {
        Integer depth = null;
        Integer max = null;
        if (gc.getInheritedShareDepth() != null && gc.getInheritedShareDepthMax() != null) {
            depth = gc.getInheritedShareDepth();
            max = gc.getInheritedShareDepthMax();
        }
        synchronized (gc) {
            if (gc.getMemberShares() != null) {
                for (MemberShare share : gc.getMemberShares()) {
                    if (memberConvId != null && memberConvId.equals(share.sharedByConversationId())) {
                        continue;
                    }
                    // A share that does not say how far it may travel may travel no further.
                    int shareDepth = share.shareDepth() != null ? share.shareDepth() : 1;
                    int shareMax = share.shareDepthMax() != null ? share.shareDepthMax() : 0;
                    depth = depth == null ? shareDepth : Math.max(depth, shareDepth);
                    max = max == null ? shareMax : Math.min(max, shareMax);
                }
            }
        }
        return depth == null ? null : new ShareHops(depth, max);
    }

    /**
     * Puts {@link #shareHops} on a member turn's context, where the member's own
     * share tools read it.
     */
    public static void putShareHops(GroupConversation gc, String memberConvId, Map<String, Context> context) {
        ShareHops hops = shareHops(gc, memberConvId);
        if (hops == null) {
            return;
        }
        context.put(ClientContextGuard.KEY_ATTACHMENT_SHARE_DEPTH,
                new Context(Context.ContextType.string, String.valueOf(hops.depth())));
        context.put(ClientContextGuard.KEY_ATTACHMENT_SHARE_DEPTH + "Max",
                new Context(Context.ContextType.string, String.valueOf(hops.max())));
    }

    // --- end WP-3.4 ---

    private static String fileNameOf(GroupConversation gc, String storageRef) {
        if (gc.getAttachments() == null) {
            return null;
        }
        return gc.getAttachments().stream().filter(a -> a != null && storageRef.equals(a.getStorageRef())).map(Attachment::getFileName)
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static void putIfPresent(Map<String, Object> value, String field, String part) {
        if (part != null && !part.isBlank()) {
            value.put(field, part);
        }
    }

    private static void putPart(Map<String, Object> value, Attachment a, String field, String metadataKey) {
        String part = a.getMetadata() != null ? a.getMetadata().get(metadataKey) : null;
        if (part != null && !part.isBlank()) {
            value.put(field, part);
        }
    }
}
