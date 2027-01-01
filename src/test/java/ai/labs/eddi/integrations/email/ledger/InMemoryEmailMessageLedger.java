/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import java.util.stream.Collectors;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * {@link IEmailMessageLedger} in memory, for unit tests of its users. Same
 * semantics as the stores (both unique keys, claim by lease, token-guarded
 * changes), synchronized instead of conditional updates; the real stores are
 * held to the same contract by {@link EmailMessageLedgerContract}.
 */
public class InMemoryEmailMessageLedger implements IEmailMessageLedger {

    private final Map<String, LedgerEntry> rows = new LinkedHashMap<>();
    private final Map<String, ReplyRecipient> recipients = new LinkedHashMap<>();

    /**
     * Writes a row the way the stores do: the free-text fields capped at their
     * column width.
     */
    private void store(LedgerEntry r) {
        rows.put(r.id(), new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), r.nextAttemptAt(), r.claimToken(),
                IEmailMessageLedger.cap(r.providerId(), MAX_PROVIDER_ID), IEmailMessageLedger.cap(r.lastError(), MAX_LAST_ERROR), r.createdAt(),
                r.updatedAt(), r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
    }

    @Override
    public synchronized boolean insertIfAbsent(LedgerEntry entry) {
        entry.storedKind();
        for (LedgerEntry existing : rows.values()) {
            if (existing.idempotencyKey().equals(entry.idempotencyKey()) || (existing.integrationId().equals(entry.integrationId())
                    && existing.direction() == entry.direction() && existing.messageId().equals(entry.messageId()))) {
                return false;
            }
        }
        store(entry);
        return true;
    }

    @Override
    public synchronized Optional<LedgerEntry> findById(String id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public synchronized Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey) {
        return rows.values().stream().filter(r -> r.idempotencyKey().equals(idempotencyKey)).findFirst();
    }

    @Override
    public synchronized List<LedgerEntry> claimDue(Kind kind, Instant now, Instant leaseUntil, int limit) {
        List<LedgerEntry> due = rows.values().stream()
                .filter(r -> r.state() == State.PENDING && r.kind() == kind && r.nextAttemptAt() != null && !r.nextAttemptAt().isAfter(now))
                .sorted(Comparator.comparing(LedgerEntry::nextAttemptAt)).limit(limit).toList();
        List<LedgerEntry> claimed = new ArrayList<>();
        for (LedgerEntry r : due) {
            LedgerEntry next = new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                    r.idempotencyKey(), r.recipient(), r.state(), r.attempts() + 1, leaseUntil, UUID.randomUUID().toString(), r.providerId(),
                    r.lastError(), r.createdAt(), now, r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester());
            rows.put(r.id(), next);
            claimed.add(next);
        }
        return claimed;
    }

    @Override
    public synchronized boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Instant now) {
        return complete(id, claimToken, terminal, providerId, lastError, null, now);
    }

    @Override
    public synchronized boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Boolean signed,
                                         Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != State.PENDING || claimToken == null || !claimToken.equals(r.claimToken())) {
            return false;
        }
        store(new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), terminal, r.attempts(), r.nextAttemptAt(), null, providerId, lastError, r.createdAt(), now,
                r.expiresAt(), r.threadKey(), signed != null ? signed : r.signed()).withApprovalOf(r).withRequester(r.requester()));
        return true;
    }

    @Override
    public synchronized boolean reschedule(String id, String claimToken, Instant nextAttemptAt, String lastError, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != State.PENDING || claimToken == null || !claimToken.equals(r.claimToken())) {
            return false;
        }
        store(new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), nextAttemptAt, null, r.providerId(), lastError, r.createdAt(), now,
                r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
        return true;
    }

    @Override
    public synchronized boolean beginSend(String id, String claimToken, Instant leaseUntil, String note, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != State.PENDING || claimToken == null || !claimToken.equals(r.claimToken())) {
            return false;
        }
        store(new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), leaseUntil, r.claimToken(), r.providerId(), note, r.createdAt(), now,
                r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
        return true;
    }

    @Override
    public synchronized boolean hold(String id, String claimToken, Instant nextAttemptAt, String reason, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != State.PENDING || claimToken == null || !claimToken.equals(r.claimToken())) {
            return false;
        }
        rows.put(id, new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), Math.max(0, r.attempts() - 1), nextAttemptAt, null, r.providerId(), reason,
                r.createdAt(), now, r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
        return true;
    }

    @Override
    public synchronized long countCreatedSince(String recipient, Kind kind, Instant since) {
        return rows.values().stream().filter(r -> recipient.equals(r.recipient()) && r.kind() == kind && !r.createdAt().isBefore(since)
                && r.state() != State.SUPPRESSED).count();
    }

    @Override
    public synchronized long countPending() {
        return rows.values().stream().filter(r -> r.state() == State.PENDING).count();
    }

    @Override
    public synchronized long deleteExpired(Instant now) {
        recipients.values().removeIf(r -> !r.expiresAt().isAfter(now));
        int before = rows.size();
        rows.values().removeIf(r -> !r.expiresAt().isAfter(now));
        return before - rows.size();
    }

    @Override
    public synchronized Optional<LedgerEntry> findByMessage(String integrationId, Direction direction, String messageId) {
        return rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && r.direction() == direction && r.messageId().equals(messageId)).findFirst();
    }

    @Override
    public synchronized Optional<LedgerEntry> findOutboundByMessageId(String messageId) {
        return rows.values().stream().filter(r -> r.direction() == Direction.OUT && r.messageId().equals(messageId)).findFirst();
    }

    @Override
    public synchronized boolean transition(String id, State from, State to, String conversationId, Instant nextAttemptAt, String lastError,
                                           boolean countAttempt, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != from) {
            return false;
        }
        store(new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(),
                conversationId != null ? conversationId : r.conversationId(), r.sourceRef(), r.idempotencyKey(), r.recipient(), to,
                r.attempts() + (countAttempt ? 1 : 0), nextAttemptAt, r.claimToken(), r.providerId(), lastError, r.createdAt(), now, r.expiresAt(),
                r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
        if (to == State.TURN_SUBMITTED && from != State.TURN_SUBMITTED) {
            LedgerEntry moved = rows.get(id);
            rows.put(id, copy(moved, moved.messageId(), now, moved.notice()));
        }
        return true;
    }

    private static LedgerEntry copy(LedgerEntry r, String messageId, Instant submittedAt, String notice) {
        return new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), messageId, r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), r.nextAttemptAt(), r.claimToken(), r.providerId(), r.lastError(),
                r.createdAt(), r.updatedAt(), r.expiresAt(), r.threadKey(), r.approvalState(), r.contentHash(), r.signed(), r.authVerdict(),
                r.review(), r.heldAt(), r.requester(), submittedAt, r.claimedMessageId(), notice);
    }

    /**
     * The inbound row of the mail that carries {@code messageId}, however it is
     * keyed.
     */
    public Optional<LedgerEntry> mail(String integrationId, String messageId) {
        return findByMessage(integrationId, Direction.IN, messageId)
                .or(() -> findByClaimedMessageId(integrationId, messageId, 1).stream().findFirst());
    }

    @Override
    public synchronized List<LedgerEntry> findByClaimedMessageId(String integrationId, String messageId, int limit) {
        return rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && r.direction() == Direction.IN && messageId.equals(r.claimedMessageId()))
                .sorted(Comparator.comparing(LedgerEntry::createdAt).thenComparing(LedgerEntry::id).reversed()).limit(limit).toList();
    }

    @Override
    public synchronized boolean hasAcceptedMail(String integrationId, String messageId) {
        return rows.values().stream().anyMatch(r -> r.integrationId().equals(integrationId) && r.direction() == Direction.IN
                && messageId.equals(r.claimedMessageId())
                && (r.state() == State.DONE || r.state() == State.TURN_SUBMITTED || REASON_NOT_ADDRESSED.equals(r.lastError())));
    }

    @Override
    public synchronized boolean rekeyMessage(String id, String messageId, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != State.RECEIVED || r.direction() != Direction.IN || r.review() != null || r.approvalState() != null
                || findByMessage(r.integrationId(), Direction.IN, messageId).filter(other -> !other.id().equals(id)).isPresent()) {
            return false;
        }
        rows.put(id, copy(r, messageId, r.submittedAt(), r.notice()));
        return true;
    }

    @Override
    public synchronized void setNotice(String id, String notice, Instant now) {
        rows.computeIfPresent(id, (key, r) -> copy(r, r.messageId(), r.submittedAt(), IEmailMessageLedger.cap(notice, MAX_NOTICE)));
    }

    @Override
    public synchronized List<LedgerEntry> findDue(Kind kind, State state, Instant now, int limit) {
        return rows.values().stream()
                .filter(r -> r.state() == state && r.kind() == kind && r.nextAttemptAt() != null && !r.nextAttemptAt().isAfter(now))
                .sorted(Comparator.comparing(LedgerEntry::nextAttemptAt)).limit(limit).toList();
    }

    @Override
    public synchronized List<LedgerEntry> findDueResubmissions(String integrationId, Instant now, int limit) {
        return rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && r.state() == State.RECEIVED && r.kind() == Kind.TRIGGER
                        && (r.conversationId() != null || EmailReviewState.isReleased(r.review())) && r.nextAttemptAt() != null
                        && !r.nextAttemptAt().isAfter(now))
                .sorted(Comparator.comparing(LedgerEntry::nextAttemptAt)).limit(limit).toList();
    }

    @Override
    public synchronized boolean postponeSearch(LedgerEntry row, Instant now) {
        LedgerEntry r = rows.get(row.id());
        return r != null && Objects.equals(r.nextAttemptAt(), row.nextAttemptAt()) && transition(r.id(), State.RECEIVED, State.RECEIVED, null,
                IEmailMessageLedger.nextSearch(row, now), r.lastError(), false, now);
    }

    @Override
    public synchronized boolean transitionApproval(String id, String from, String to, String contentHash, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || !Objects.equals(r.approvalState(), from)) {
            return false;
        }
        rows.put(id, new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), r.nextAttemptAt(), r.claimToken(), r.providerId(), r.lastError(),
                r.createdAt(), now, r.expiresAt(), r.threadKey(), to, contentHash != null ? contentHash : r.contentHash(), r.signed(),
                r.authVerdict(), r.review(), r.heldAt(), r.requester(), r.submittedAt(), r.claimedMessageId(), r.notice()));
        return true;
    }

    @Override
    public synchronized boolean transitionReview(String id, State from, State to, String review, String authVerdict, String contentHash,
                                                 Instant nextAttemptAt, String lastError, Instant expiresAt, Instant now) {
        LedgerEntry r = rows.get(id);
        if (r == null || r.state() != from) {
            return false;
        }
        rows.put(id, new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), to, r.attempts(), nextAttemptAt, r.claimToken(), r.providerId(), lastError, r.createdAt(), now,
                expiresAt != null && expiresAt.isAfter(r.expiresAt()) ? expiresAt : r.expiresAt(), r.threadKey(), r.approvalState(),
                contentHash != null ? contentHash : r.contentHash(), r.signed(), authVerdict != null ? authVerdict : r.authVerdict(), review,
                to == State.HELD ? now : r.heldAt(), r.requester(), r.submittedAt(), r.claimedMessageId(), r.notice()));
        return true;
    }

    @Override
    public synchronized List<LedgerEntry> findHeld(String integrationId, int limit) {
        return rows.values().stream().filter(r -> r.integrationId().equals(integrationId) && r.state() == State.HELD && r.kind() == Kind.TRIGGER)
                .sorted(Comparator.comparing(LedgerEntry::createdAt).thenComparing(LedgerEntry::id)).limit(limit).toList();
    }

    @Override
    public synchronized long countHeldSince(String integrationId, String senderDomain, Boolean aligned, Instant since) {
        return rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && r.kind() == Kind.TRIGGER && r.heldAt() != null && !r.heldAt().isBefore(since))
                .filter(r -> aligned == null || aligned == EmailReviewState.alignedPass(r.authVerdict()))
                .filter(r -> !Boolean.TRUE.equals(aligned) || senderDomain == null
                        || r.recipient() != null && r.recipient().endsWith("@" + senderDomain))
                .count();
    }

    @Override
    public synchronized List<LedgerEntry> findByApprovalState(String approvalState, Instant now, int limit) {
        return rows.values().stream()
                .filter(r -> approvalState.equals(r.approvalState()) && r.kind() == Kind.TRIGGER
                        && (r.nextAttemptAt() == null || !r.nextAttemptAt().isAfter(now)))
                .sorted(Comparator.comparing(LedgerEntry::nextAttemptAt, Comparator.nullsFirst(Comparator.naturalOrder()))).limit(limit).toList();
    }

    @Override
    public synchronized long countInboundTurns(String integrationId, String sender, Instant since) {
        return rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && (sender == null || sender.equals(r.recipient())) && r.kind() == Kind.TRIGGER
                        && !(r.submittedAt() != null ? r.submittedAt() : r.createdAt()).isBefore(since)
                        && (r.state() == State.TURN_SUBMITTED || r.state() == State.DONE))
                .count();
    }

    @Override
    public synchronized Optional<LedgerEntry> findInboundTurn(String conversationId, boolean latest) {
        List<LedgerEntry> turns = rows.values().stream()
                .filter(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.TRIGGER && r.direction() == Direction.IN
                        && (r.state() == State.TURN_SUBMITTED || r.state() == State.DONE))
                .sorted(Comparator.comparing(LedgerEntry::createdAt)).toList();
        return turns.isEmpty() ? Optional.empty() : Optional.of(turns.get(latest ? turns.size() - 1 : 0));
    }

    @Override
    public synchronized boolean hasSentOut(String integrationId, String recipient) {
        return rows.values().stream().anyMatch(r -> integrationId.equals(r.integrationId()) && r.kind() == Kind.SENDOUT
                && r.direction() == Direction.OUT && r.state() == State.SENT && recipient.equals(r.recipient()));
    }

    @Override
    public synchronized boolean hasSentReply(String conversationId, String recipient) {
        return rows.values().stream()
                .anyMatch(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.REPLY && r.direction() == Direction.OUT
                        && r.state() == State.SENT && !isPauseNotice(r) && (recipient.equals(r.recipient()) || recipients.values().stream()
                                .anyMatch(c -> c.rowId().equals(r.id()) && c.role() == RecipientRole.CC && recipient.equals(c.address()))));
    }

    @Override
    public synchronized long countSentReplies(String conversationId) {
        return rows.values().stream()
                .filter(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.REPLY && r.direction() == Direction.OUT
                        && r.state() == State.SENT && !isPauseNotice(r))
                .count();
    }

    @Override
    public synchronized long countSentRepliesTo(String conversationId, String recipient) {
        return rows.values().stream()
                .filter(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.REPLY && r.direction() == Direction.OUT
                        && r.state() == State.SENT && !isPauseNotice(r) && (recipient.equals(r.recipient()) || recipients.values().stream()
                                .anyMatch(c -> c.rowId().equals(r.id()) && c.role() == RecipientRole.CC && recipient.equals(c.address()))))
                .count();
    }

    @Override
    public synchronized Set<String> turnMailIds(String conversationId) {
        Set<String> ids = new LinkedHashSet<>();
        rows.values().stream().filter(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.TRIGGER && r.direction() == Direction.IN
                && (r.state() == State.TURN_SUBMITTED || r.state() == State.DONE)).forEach(r -> ids.add(r.id()));
        return ids;
    }

    @Override
    public synchronized Set<String> answeredMailIdsSentTo(String conversationId, String recipient) {
        Set<String> ids = new LinkedHashSet<>();
        rows.values().stream()
                .filter(r -> conversationId.equals(r.conversationId()) && r.kind() == Kind.REPLY && r.direction() == Direction.OUT
                        && r.state() == State.SENT && !isPauseNotice(r) && (recipient.equals(r.recipient()) || recipients.values().stream()
                                .anyMatch(c -> c.rowId().equals(r.id()) && c.role() == RecipientRole.CC && recipient.equals(c.address()))))
                .forEach(r -> ids.add(IEmailMessageLedger.inboundIdOf(r.sourceRef())));
        return ids;
    }

    @Override
    public synchronized void addReplyRecipients(List<ReplyRecipient> entries) {
        for (ReplyRecipient entry : entries) {
            recipients.putIfAbsent(entry.rowId() + "\n" + entry.address(), entry);
        }
    }

    @Override
    public synchronized List<ReplyRecipient> findReplyRecipients(String rowId) {
        List<ReplyRecipient> found = new ArrayList<>(recipients.values().stream().filter(r -> r.rowId().equals(rowId)).toList());
        found.sort(Comparator.comparing(r -> r.role() == RecipientRole.CC));
        return found;
    }

    @Override
    public synchronized long removeReplyRecipients(String rowId, Collection<String> addresses) {
        int before = recipients.size();
        recipients.values().removeIf(r -> r.rowId().equals(rowId) && addresses.contains(r.address()));
        return before - recipients.size();
    }

    @Override
    public synchronized long markReplyRecipientBounced(String rowId, String address) {
        String key = rowId + "\n" + address;
        ReplyRecipient found = recipients.get(key);
        if (found == null || found.role() != RecipientRole.CC) {
            return 0;
        }
        recipients.put(key, new ReplyRecipient(found.rowId(), found.integrationId(), found.conversationId(), found.address(),
                RecipientRole.BOUNCED, found.createdAt(), found.expiresAt(), found.pendingBounce()));
        return 1;
    }

    @Override
    public synchronized boolean notePendingBounce(String rowId, String address, String status) {
        ReplyRecipient found = recipients.get(rowId + "\n" + address);
        return found != null && found.pendingBounce() == null && setPending(found, IEmailMessageLedger.cap(status, MAX_PENDING_BOUNCE));
    }

    @Override
    public synchronized boolean clearPendingBounce(String rowId, String address) {
        ReplyRecipient found = recipients.get(rowId + "\n" + address);
        return found != null && found.pendingBounce() != null && setPending(found, null);
    }

    private boolean setPending(ReplyRecipient r, String status) {
        recipients.put(r.rowId() + "\n" + r.address(), new ReplyRecipient(r.rowId(), r.integrationId(), r.conversationId(), r.address(), r.role(),
                r.createdAt(), r.expiresAt(), status));
        return true;
    }

    @Override
    public synchronized List<ReplyRecipient> findPendingBounces(Collection<String> rowIds) {
        return recipients.values().stream().filter(r -> rowIds.contains(r.rowId()) && r.pendingBounce() != null).toList();
    }

    @Override
    public synchronized List<ReplyRecipient> findReplyRecipientsByAddress(String address) {
        return recipients.values().stream().filter(r -> address.equals(r.address())).toList();
    }

    @Override
    public synchronized long countByConversationSince(String conversationId, Kind kind, Instant since) {
        return rows.values().stream().filter(r -> conversationId.equals(r.conversationId()) && r.kind() == kind && !r.createdAt().isBefore(since)
                && r.state() != State.SUPPRESSED).count();
    }

    @Override
    public synchronized long countByThreadSince(String integrationId, String threadKey, Kind kind, Instant since) {
        if (threadKey == null) {
            return 0;
        }
        return rows.values().stream().filter(r -> integrationId.equals(r.integrationId()) && threadKey.equals(r.threadKey()) && r.kind() == kind
                && !r.createdAt().isBefore(since) && r.state() != State.SUPPRESSED).count();
    }

    /** Test hook: empties this ledger; whoever holds it sees it empty. */
    public synchronized void clear() {
        rows.clear();
        recipients.clear();
    }

    /**
     * Test hook: replaces a row as it is (to simulate an earlier state or a crash).
     */
    public synchronized void put(LedgerEntry entry) {
        rows.put(entry.id(), entry);
    }

    @Override
    public synchronized List<LedgerEntry> findByRecipient(String recipient) {
        return rows.values().stream().filter(r -> recipient.equals(r.recipient()) || recipient.equals(r.requester())).toList();
    }

    @Override
    public synchronized boolean hasErasedSendOut(String integrationId, String callDigest) {
        return rows.values().stream().anyMatch(r -> integrationId.equals(r.integrationId())
                && r.idempotencyKey().startsWith(ERASED_SENDOUT_KEY + callDigest + ":"));
    }

    @Override
    public synchronized Set<String> sendOutRunsOtherThan(String integrationId, String mailRowId, String run, String recipient) {
        String mail = IEmailMessageLedger.sendOutMail(mailRowId);
        return rows.values().stream()
                .filter(r -> integrationId.equals(r.integrationId()) && r.kind() == Kind.SENDOUT && r.sourceRef() != null
                        && r.sourceRef().contains(mail) && !r.sourceRef().endsWith(mail + run) && r.state() != State.SUPPRESSED
                        && (r.recipient() == null || r.recipient().equals(recipient)))
                .map(r -> IEmailMessageLedger.sendOutRunOf(r.sourceRef())).collect(Collectors.toSet());
    }

    @Override
    public synchronized boolean noteSendOutUnconfirmed(String id, String note, Instant now) {
        LedgerEntry r = rows.get(id);
        return r != null && r.kind() == Kind.SENDOUT && r.nextAttemptAt() != null
                && transition(id, State.PENDING, State.PENDING, null, null, note, false, now);
    }

    @Override
    public synchronized long deleteByRecipient(String recipient) {
        List<LedgerEntry> sendOuts = rows.values().stream()
                .filter(r -> (recipient.equals(r.recipient()) || recipient.equals(r.requester())) && r.kind() == Kind.SENDOUT).toList();
        for (LedgerEntry r : sendOuts) {
            store(new LedgerEntry(r.id(), r.integrationId(), r.kind(), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                    IEmailMessageLedger.erasedSendOutKey(r.idempotencyKey(), r.id()), null, r.state(), r.attempts(), r.nextAttemptAt(),
                    ERASED_CLAIM, null, IEmailMessageLedger.reasonCategory(r.lastError()), r.createdAt(), r.updatedAt(), r.expiresAt(),
                    r.threadKey(), r.signed()));
        }
        List<String> rowIds = rows.values().stream().filter(r -> recipient.equals(r.recipient()) || recipient.equals(r.requester()))
                .map(LedgerEntry::id).toList();
        recipients.values().removeIf(r -> recipient.equals(r.address()) || rowIds.contains(r.rowId()));
        int before = rows.size();
        rows.values().removeIf(r -> recipient.equals(r.recipient()) || recipient.equals(r.requester()));
        return sendOuts.size() + before - rows.size();
    }

    /** Gives a row another stored kind, read back as the stores read it. */
    synchronized void storeKind(String id, String kind) {
        LedgerEntry r = rows.get(id);
        store(new LedgerEntry(r.id(), r.integrationId(), Kind.of(kind), r.direction(), r.messageId(), r.conversationId(), r.sourceRef(),
                r.idempotencyKey(), r.recipient(), r.state(), r.attempts(), r.nextAttemptAt(), r.claimToken(), r.providerId(), r.lastError(),
                r.createdAt(), r.updatedAt(), r.expiresAt(), r.threadKey(), r.signed()).withApprovalOf(r).withRequester(r.requester()));
    }

    /** Every row, for assertions. */
    public synchronized List<LedgerEntry> all() {
        return List.copyOf(rows.values());
    }

    /** Newest first, ties by id descending — the stores' keyset order. */
    private static final Comparator<LedgerEntry> NEWEST_FIRST = Comparator.comparing(LedgerEntry::createdAt).thenComparing(LedgerEntry::id)
            .reversed();

    @Override
    public synchronized LedgerPage findByIntegration(String integrationId, LedgerQuery query) {
        Cursor after = query.after();
        List<LedgerEntry> readAhead = rows.values().stream().filter(r -> r.integrationId().equals(integrationId)).filter(query::matches)
                .filter(r -> after == null || r.createdAt().isBefore(after.createdAt())
                        || (r.createdAt().equals(after.createdAt()) && r.id().compareTo(after.id()) < 0))
                .sorted(NEWEST_FIRST).limit(query.limit() + 1L).toList();
        return LedgerPage.of(readAhead, query.limit());
    }

    @Override
    public synchronized Map<String, Long> countInboundByOutcome(String integrationId, Instant since, Instant until) {
        Map<String, Long> counts = new TreeMap<>();
        rows.values().stream()
                .filter(r -> r.integrationId().equals(integrationId) && r.kind() == Kind.TRIGGER && !r.createdAt().isBefore(since)
                        && r.createdAt().isBefore(until) && !MARKER_REASON.equals(r.lastError()))
                .forEach(r -> counts.merge(IEmailMessageLedger.outcomeKey(r.state(), r.lastError()), 1L, Long::sum));
        return counts;
    }

    /** A pause notice: its source reference names the {@code pause} kind. */
    private static boolean isPauseNotice(LedgerEntry r) {
        String[] ref = r.sourceRef() == null ? new String[0] : r.sourceRef().split("\\|", 3);
        return ref.length == 3 && "pause".equals(ref[1]);
    }
}
