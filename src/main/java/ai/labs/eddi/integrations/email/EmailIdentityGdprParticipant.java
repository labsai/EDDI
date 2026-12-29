/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.GdprDeletionResult;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.EmailLedgerGdprParticipant;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.ReplyRecipient;
import ai.labs.eddi.integrations.email.reply.EmailReplyThread;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Erasure and export of what the email channel holds about a mail address
 * (email plan §17).
 * <p>
 * An email correspondent's conversations, memories and properties are stored
 * under {@code email:<integrationId>:<address>} — one user id per integration
 * they wrote to. An erasure request for the <em>address</em> (the person knows
 * their address, not EDDI's ids) therefore runs the full erasure cascade once
 * for every such id: the email integrations that exist now, plus every
 * integration an inbound ledger row of that address names (covering
 * integrations deleted since, within the ledger's retention). The inbound
 * ledger rows themselves (the address is their {@code recipient}) are erased by
 * {@code EmailLedgerGdprParticipant}.
 * <p>
 * The agents a mail consulted ran as
 * {@code email-consult:<integrationId>:<hash of the address>}, which is derived
 * from the address the same way, so their conversations are erased and exported
 * too — no conversation needs reading first, so the order of the cascades does
 * not matter.
 * <p>
 * Nothing is expanded for an id that already is an email identity, so the
 * nested cascades do not recurse, nor for an address-shaped id that a user
 * account holds without being verified for that address
 * ({@link EmailLedgerGdprParticipant#ownsUserIdAddress}): such an account may
 * be named after somebody else's address. The one-off {@code email-anon:} ids
 * of unauthenticated senders hold no memory and are not linked to an address at
 * all; their conversations are reached by conversation id, like any anonymous
 * conversation.
 * <p>
 * <b>Thread conversations</b> ({@code replyAudience: thread}, email v2 plan
 * §9.5) run as {@code email-thread:} identities, which name no address and are
 * shared by everyone in the thread. They are reached <em>per conversation
 * id</em>, never through that identity: the ids the address's own ledger rows
 * name (its mails, the replies sent to it, the replies it was copied on), and
 * only where the conversation runs as that integration's thread identity
 * ({@link EmailThreadConversations}).
 * <ul>
 * <li><b>Export</b> lists, per such conversation, only the address's own mails
 * (their rendered input) and the text of the replies it was sent — not what
 * other people wrote (GDPR Art. 15(4)).</li>
 * <li><b>Erasure</b> permanently deletes each such conversation whole
 * ({@code ConversationPurgeService}) and writes one audit entry per deleted
 * conversation id: one person's turns cannot be cut out of a shared
 * conversation the agent keeps reasoning over, and the thread's other readers
 * still have the mails themselves. <i>Provisional</i> (v2 plan §13 Q4 is the
 * product owner's): it never touches another conversation of that identity, nor
 * the identity's audit entries.</li>
 * </ul>
 * A conversation store that cannot be read fails the step, and
 * {@code EmailLedgerGdprParticipant} keeps the ledger rows while any such
 * conversation remains, so a retried erasure still finds them.
 */
@ApplicationScoped
public class EmailIdentityGdprParticipant implements IGdprParticipant {

    private static final Logger LOGGER = Logger.getLogger(EmailIdentityGdprParticipant.class);

    private final Instance<GdprComplianceService> gdpr;
    private final EmailIntegrationDirectory directory;
    private final IEmailMessageLedger ledger;
    private final EmailLedgerGdprParticipant addresses;
    private final Instance<IConversationMemoryStore> conversations;
    private final Instance<ConversationPurgeService> purge;
    private final Instance<IConversationService> conversationService;
    private final Instance<AuditLedgerService> auditLedger;

    @Inject
    public EmailIdentityGdprParticipant(Instance<GdprComplianceService> gdpr, EmailIntegrationDirectory directory, IEmailMessageLedger ledger,
            EmailLedgerGdprParticipant addresses, Instance<IConversationMemoryStore> conversations, Instance<ConversationPurgeService> purge,
            Instance<IConversationService> conversationService, Instance<AuditLedgerService> auditLedger) {
        this.gdpr = gdpr;
        this.directory = directory;
        this.ledger = ledger;
        this.addresses = addresses;
        this.conversations = conversations;
        this.purge = purge;
        this.conversationService = conversationService;
        this.auditLedger = auditLedger;
    }

    /**
     * Without the conversation services: an address whose ledger rows name a
     * conversation cannot be erased or exported here (the step fails).
     */
    public EmailIdentityGdprParticipant(Instance<GdprComplianceService> gdpr, EmailIntegrationDirectory directory, IEmailMessageLedger ledger,
            EmailLedgerGdprParticipant addresses) {
        this(gdpr, directory, ledger, addresses, null, null, null, null);
    }

    @Override
    public String name() {
        return "emailIdentities";
    }

    @Override
    public long erase(String userId) {
        return eraseReporting(userId).removed();
    }

    /**
     * What the nested erasure of an email identity left outstanding is outstanding
     * in this one too: the outer result must not read complete before it is gone.
     */
    @Override
    public Erased eraseReporting(String userId) {
        long removed = 0;
        int incomplete = 0;
        RuntimeException failure = null;
        Set<String> outstanding = new LinkedHashSet<>();
        // The shared thread conversations first: the ledger step of the nested
        // erasures below refuses to delete an address's rows while a thread
        // conversation they lead to still exists, so purging after them would fail
        // every erasure of an address with a live thread once, for nothing.
        for (var conversation : threadConversationsOf(userId).entrySet()) {
            if (purge == null || !purge.isResolvable()) {
                throw new IllegalStateException("Thread conversations of this address cannot be deleted here");
            }
            try {
                purge.get().purge(conversation.getKey());
            } catch (IResourceStore.ResourceNotFoundException gone) {
                continue;
            } catch (IResourceStore.ResourceStoreException e) {
                // The ledger rows that lead here stay, so the retry finds it again.
                throw new IllegalStateException("A thread conversation of this address could not be deleted", e);
            }
            removed++;
            auditErased(conversation.getKey(), conversation.getValue());
        }
        for (String emailUserId : emailUserIdsOf(userId)) {
            GdprDeletionResult result;
            try {
                result = gdpr.get().deleteUserData(emailUserId);
            } catch (RuntimeException e) {
                // The other identities are erased all the same, and what they leave
                // outstanding is still said.
                incomplete++;
                failure = e;
                continue;
            }
            removed += result == null ? 0 : total(result);
            if (result != null && result.failedSteps() != null && !result.failedSteps().isEmpty()) {
                incomplete++;
            }
            if (result != null && result.outstanding() != null) {
                outstanding.addAll(result.outstanding());
            }
        }
        if (incomplete > 0) {
            // Surfaces as this step's failure in the outer result, so the erasure is not
            // reported complete while an email identity's data is still there.
            throw new PartlyErasedException("The erasure of " + incomplete + " email identities of this address was incomplete", outstanding,
                    failure);
        }
        return new Erased(removed, List.copyOf(outstanding));
    }

    @Override
    public Object export(String userId) {
        Map<String, Object> exports = new LinkedHashMap<>();
        for (String emailUserId : emailUserIdsOf(userId)) {
            exports.put(emailUserId, gdpr.get().exportUserData(emailUserId));
        }
        List<Map<String, Object>> exported = new ArrayList<>();
        for (String address : ownedAddressesOf(userId)) {
            for (var conversation : threadConversationsAt(address).entrySet()) {
                exported.add(exportOwnPart(address, conversation.getKey(), conversation.getValue()));
            }
        }
        if (!exported.isEmpty()) {
            exports.put("threadConversations", exported);
        }
        return exports.isEmpty() ? null : exports;
    }

    /**
     * The email user ids of the address {@code userId} names; empty when it is not
     * an address, is itself an email identity, or is an address a user account
     * holds without being verified for it. Thread identities are never among them:
     * they are shared ({@link #threadConversationsOf}).
     */
    Set<String> emailUserIdsOf(String userId) {
        Set<String> ids = new LinkedHashSet<>();
        if (!isOwnAddress(userId)) {
            return ids;
        }
        // Every id is a full cascade: a spelling in quotes counts when the request uses
        // quotes itself, or when mail came in under it.
        boolean quoted = userId.strip().startsWith("\"");
        Set<String> spellings = new LinkedHashSet<>();
        Set<String> integrations = new LinkedHashSet<>();
        for (EmailIntegration integration : directory.scan()) {
            integrations.add(integration.id());
        }
        for (String address : ownedAddressesOf(userId)) {
            if (quoted || !address.startsWith("\"")) {
                spellings.add(address);
            }
            for (LedgerEntry row : ledger.findByRecipient(address)) {
                if (row.direction() == IEmailMessageLedger.Direction.IN) {
                    integrations.add(row.integrationId());
                    spellings.add(address);
                }
            }
        }
        for (String integrationId : integrations) {
            for (String address : spellings) {
                ids.add(EmailUserIdentity.perSender(integrationId, address));
                // The conversations of agents this address's mail consulted (email v2 plan
                // §10.3): memory-less, but they hold what the consulting agent told them.
                ids.add(EmailUserIdentity.consult(integrationId, address));
            }
        }
        return ids;
    }

    /**
     * The thread conversations the address took part in, by id, with the
     * integration that names each.
     */
    Map<String, String> threadConversationsOf(String userId) {
        Map<String, String> found = new LinkedHashMap<>();
        for (String address : ownedAddressesOf(userId)) {
            found.putAll(threadConversationsAt(address));
        }
        return found;
    }

    private Map<String, String> threadConversationsAt(String address) {
        return EmailThreadConversations.threadConversations(conversations, EmailThreadConversations.namedBy(ledger, address));
    }

    /**
     * Every address {@code userId} is the person of, the one the ledger step
     * resolves too: a directory principal (such as {@code carol}) reaches the
     * thread conversations of its verified directory address, so an erasure of the
     * principal is not refused by the ledger step for a thread this step never
     * looked for. An email identity names nothing here; the address's own request
     * reaches its threads.
     */
    private Set<String> ownedAddressesOf(String userId) {
        if (userId == null || EmailUserIdentity.isEmailIdentity(userId) || gdpr == null || !gdpr.isResolvable() || addresses == null) {
            return Set.of();
        }
        return addresses.ownedAddresses(userId);
    }

    /**
     * Whether {@code userId} is an address, and not one a user account holds
     * without being verified for it.
     */
    private boolean isOwnAddress(String userId) {
        return userId != null && !EmailUserIdentity.isEmailIdentity(userId) && gdpr != null && gdpr.isResolvable() && addresses != null
                && addresses.ownsUserIdAddress(userId);
    }

    /**
     * What one thread conversation holds of the address: its own mails (the
     * rendered input of each) and the replies it was sent (To or Cc), by Message-ID
     * — nothing anyone else wrote.
     */
    private Map<String, Object> exportOwnPart(String address, String conversationId, String integrationId) {
        if (conversationService == null || !conversationService.isResolvable()) {
            throw new IllegalStateException("Thread conversations of this address cannot be exported here");
        }
        SimpleConversationMemorySnapshot snapshot;
        try {
            snapshot = conversationService.get().readConversation(conversationId, true, false, List.of());
        } catch (Exception e) {
            throw new IllegalStateException("A thread conversation of this address could not be read for export", e);
        }
        List<? extends Map<String, Object>> outputs = snapshot == null ? List.of() : snapshot.getConversationOutputs();
        List<Map<String, Object>> mails = new ArrayList<>();
        List<Map<String, Object>> replies = new ArrayList<>();
        Set<String> replyRows = new LinkedHashSet<>();
        for (LedgerEntry row : ledger.findByRecipient(address)) {
            if (!conversationId.equals(row.conversationId())) {
                continue;
            }
            if (row.direction() == IEmailMessageLedger.Direction.IN && row.kind() == IEmailMessageLedger.Kind.TRIGGER) {
                int step = EmailReplyThread.mailStep(outputs, row.messageId());
                Map<String, Object> mail = new LinkedHashMap<>();
                mail.put("messageId", row.wireMessageId());
                mail.put("receivedAt", row.createdAt().toString());
                mail.put("input", step < 0 ? null : outputs.get(step).get("input"));
                mails.add(mail);
            } else if (row.kind() == IEmailMessageLedger.Kind.REPLY) {
                replyRows.add(row.id());
            }
        }
        for (ReplyRecipient copy : ledger.findReplyRecipientsByAddress(address)) {
            // A bounced copy was never delivered: it links the thread, it is not a reply
            // the address received.
            if (conversationId.equals(copy.conversationId()) && copy.role() != IEmailMessageLedger.RecipientRole.BOUNCED) {
                replyRows.add(copy.rowId());
            }
        }
        for (String rowId : replyRows) {
            ledger.findById(rowId).filter(row -> deliveredTo(row, address) && stillCopied(row, address)).ifPresent(row -> {
                Map<String, Object> reply = new LinkedHashMap<>();
                reply.put("messageId", row.messageId());
                reply.put("role", AddressNormalizer.isSame(row.recipient(), address) ? "TO" : "CC");
                reply.put("sentAt", row.updatedAt() == null ? null : row.updatedAt().toString());
                reply.put("text", replyText(outputs, row.sourceRef()));
                replies.add(reply);
            });
        }
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("conversationId", conversationId);
        part.put("integrationId", integrationId);
        part.put("mails", mails);
        part.put("replies", replies);
        return part;
    }

    /**
     * Whether {@code address} is, after {@code row} was read, still its To or a
     * copy that is not {@link IEmailMessageLedger.RecipientRole#BOUNCED}: a copy
     * can be bounced between the recipient read and the parent read of an export,
     * and then the reply must not be exported for it.
     */
    private boolean stillCopied(LedgerEntry row, String address) {
        return AddressNormalizer.isSame(row.recipient(), address) || ledger.findReplyRecipients(row.id()).stream()
                .anyMatch(r -> address.equals(r.address()) && r.role() != IEmailMessageLedger.RecipientRole.BOUNCED);
    }

    /**
     * Whether the relay accepted {@code row} for {@code address}. A reply a later
     * permanent bounce of its {@code To} turned {@code FAILED} was still delivered
     * to the copies the relay accepted with it; a {@code FAILED} row that never
     * went out (rendering, retries exhausted, refused) is not exportable, and
     * neither is the bounced {@code To} itself.
     */
    private static boolean deliveredTo(LedgerEntry row, String address) {
        if (row.state() == IEmailMessageLedger.State.SENT) {
            return true;
        }
        return row.state() == IEmailMessageLedger.State.FAILED && row.lastError() != null && row.lastError().startsWith("BOUNCED:")
                && !AddressNormalizer.isSame(row.recipient(), address);
    }

    /**
     * The text of a reply rebuilt from its step; null for notices, a step gone, or
     * a step that no longer holds the mail the reply answered.
     */
    private String replyText(List<? extends Map<String, Object>> outputs, String sourceRef) {
        // A rebuilt view, not a stored copy of what was sent: a rerun of the step
        // regenerates its output and keeps the mail, so the text shown can differ from
        // the text sent. The ledger keeps no sent text; the reply's Message-ID, time
        // and role above are what the ledger itself proves.
        String[] ref = sourceRef == null ? new String[0] : sourceRef.split("\\|", 3);
        if (ref.length != 3 || !"reply".equals(ref[1])) {
            return null;
        }
        try {
            int step = Integer.parseInt(ref[2]);
            if (step < 0 || step >= outputs.size()) {
                return null;
            }
            // The index is a position. History can be rewritten after a reply was sent
            // (an undo, then new turns in the same places), so the text is exported only
            // when the output there still carries the mail this reply answered.
            String answeredMessageId = ledger.findById(ref[0]).map(LedgerEntry::messageId).orElse(null);
            return answeredMessageId != null && EmailReplyThread.mailStep(outputs, answeredMessageId) == step
                    ? EmailReplyThread.replyText(outputs, step)
                    : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * One audit entry per deleted shared conversation: which, of which integration
     * — no address.
     */
    private void auditErased(String conversationId, String integrationId) {
        if (auditLedger == null || !auditLedger.isResolvable()) {
            return;
        }
        try {
            AuditLedgerService service = auditLedger.get();
            if (!service.isEnabled()) {
                return;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("integrationId", integrationId);
            detail.put("outcome", "thread_conversation_erased");
            detail.put("reason", "gdpr_erasure");
            boolean queued = service.submit(new AuditEntry(UUID.randomUUID().toString(), conversationId, null, null, null, null, -1, "email.gdpr",
                    "email", -1, 0L, Map.of(), detail, null, null, List.of(), 0.0, Instant.now(), null, null));
            if (!queued) {
                // The conversation is already gone and a retry would skip it, so the entry
                // cannot be regenerated: say so loudly rather than let the gap go unseen.
                LOGGER.warnf("The audit ledger dropped the erasure entry of thread conversation %s (queue full); the erasure itself succeeded",
                        conversationId);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not audit an erased thread conversation: %s", e.getMessage());
        }
    }

    private static long total(GdprDeletionResult result) {
        return result.memoriesDeleted() + result.conversationsDeleted();
    }

    @Override
    public int order() {
        // Before the email ledger participant (0) reads the rows that name the
        // integrations and conversations, and before the user directory (LAST).
        return -10;
    }
}
