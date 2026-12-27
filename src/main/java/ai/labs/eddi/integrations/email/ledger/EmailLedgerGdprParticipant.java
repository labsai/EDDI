/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.integrations.email.EmailThreadConversations;
import ai.labs.eddi.integrations.email.EmailUserIdentity;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Erases and exports the email ledger rows addressed to a person.
 * <p>
 * A ledger row names its counterpart by address — the recipient of an outbound
 * row, the sender of an inbound one — and an erasure request names a user id.
 * The addresses taken to be the person's are the user id itself when it is an
 * address that no user account claims without having verified it, the address
 * of an email channel identity ({@code email:<integrationId>:<address>}), and
 * the email the user directory recorded for that principal when the identity
 * provider marked it verified — which is why the directory participant runs
 * after this one ({@link IGdprParticipant#LAST}). A row whose recipient is an
 * address that belongs to nobody in the directory (a shared mailbox an agent
 * designer typed) is not personal data of this user and is left to retention
 * ({@code eddi.email.ledger-retention}).
 * <p>
 * The export lists what a row says about the person — when, which message, its
 * state — and leaves out the claim token and idempotency digest, which are
 * mechanics, not data about them. A reply the person was copied on
 * ({@code replyAudience: thread}) is listed with {@code role: CC}; erasure
 * removes those entries with the rows
 * ({@link IEmailMessageLedger#deleteByRecipient}).
 */
@ApplicationScoped
public class EmailLedgerGdprParticipant implements IGdprParticipant {

    private final IEmailMessageLedger ledger;
    private final Instance<IUserDirectoryStore> directory;
    private final Instance<IConversationMemoryStore> conversations;

    @Inject
    public EmailLedgerGdprParticipant(IEmailMessageLedger ledger, Instance<IUserDirectoryStore> directory,
            Instance<IConversationMemoryStore> conversations) {
        this.ledger = ledger;
        this.directory = directory;
        this.conversations = conversations;
    }

    /**
     * Without the conversation store: rows naming a conversation are never erased
     * here (the step fails), since it cannot tell whether they still lead to a
     * thread conversation.
     */
    public EmailLedgerGdprParticipant(IEmailMessageLedger ledger, Instance<IUserDirectoryStore> directory) {
        this(ledger, directory, null);
    }

    @Override
    public String name() {
        return "emailLedger";
    }

    @Override
    public long erase(String userId) {
        Set<String> addresses = addressesOf(userId);
        // The rows are the only link to the thread conversations an address took part
        // in (email v2 plan §9.5): while one is still there — the identity step that
        // deletes them failed — the rows stay, so a retried erasure still reaches it.
        for (String address : addresses) {
            if (!EmailThreadConversations.threadConversations(conversations, EmailThreadConversations.namedBy(ledger, address)).isEmpty()) {
                throw new IllegalStateException("Thread conversations of this address are still stored; its email ledger rows are kept for the "
                        + "retry that erases them. A thread is shared with the other people in it, so only a request for "
                        + "the address itself, or for the principal that owns it, purges it - not one for a per-sender identity");
            }
        }
        long removed = 0;
        for (String address : addresses) {
            removed += ledger.deleteByRecipient(address);
        }
        return removed;
    }

    @Override
    public Object export(String userId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        // One row can name the person twice, in two spellings.
        Set<String> exported = new HashSet<>();
        for (String address : addressesOf(userId)) {
            // A reply the address was copied on (email v2 plan §9.5): which reply, when.
            for (var copy : ledger.findReplyRecipientsByAddress(address)) {
                if (copy.role() == IEmailMessageLedger.RecipientRole.TO) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("recipient", copy.address());
                row.put("kind", IEmailMessageLedger.Kind.REPLY.name());
                row.put("direction", IEmailMessageLedger.Direction.OUT.name());
                row.put("role", copy.role().name());
                ledger.findById(copy.rowId()).ifPresent(reply -> {
                    row.put("state", reply.state().name());
                    row.put("messageId", reply.messageId());
                });
                row.put("conversationId", copy.conversationId());
                row.put("createdAt", text(copy.createdAt()));
                row.put("expiresAt", text(copy.expiresAt()));
                rows.add(row);
            }
            for (LedgerEntry entry : ledger.findByRecipient(address)) {
                if (!exported.add(entry.id())) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("recipient", entry.recipient());
                row.put("kind", entry.kind().name());
                row.put("direction", entry.direction().name());
                row.put("state", entry.state().name());
                row.put("messageId", entry.wireMessageId());
                row.put("conversationId", entry.conversationId());
                row.put("attempts", entry.attempts());
                row.put("createdAt", text(entry.createdAt()));
                row.put("updatedAt", text(entry.updatedAt()));
                row.put("expiresAt", text(entry.expiresAt()));
                rows.add(row);
            }
        }
        return rows.isEmpty() ? null : rows;
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    /**
     * The addresses that identify {@code userId}, in every spelling a record of
     * them can be stored under ({@link AddressNormalizer#storedSpellings}).
     */
    Set<String> addressesOf(String userId) {
        return resolve(userId).spellings();
    }

    /**
     * Where each address of {@code userId} came from, for the compliance record —
     * the sources and counts only, never the addresses, which the ledger must not
     * hold for an erased person.
     */
    @Override
    public Map<String, Object> auditBasis(String userId) {
        Resolution resolution = resolve(userId);
        if (resolution.addresses().isEmpty() && !resolution.unverifiedDirectoryEmailSkipped() && !resolution.unverifiedUserIdAddressSkipped()) {
            return Map.of();
        }
        Map<String, Object> basis = new LinkedHashMap<>();
        basis.put("emailAddresses", resolution.addresses().size());
        basis.put("emailAddressSources", List.copyOf(new LinkedHashSet<>(resolution.addresses().values())));
        basis.put("unverifiedDirectoryEmailSkipped", resolution.unverifiedDirectoryEmailSkipped());
        basis.put("unverifiedUserIdAddressSkipped", resolution.unverifiedUserIdAddressSkipped());
        return basis;
    }

    /**
     * Tells the caller that an unverified directory address was skipped — without
     * the address, which the response must not carry. Many identity providers never
     * set {@code email_verified}, so for a genuine user this is the case where
     * their ledger and suppression rows are still there after the erasure; left to
     * the audit ledger alone it was a silent gap.
     */
    @Override
    public List<String> notices(String userId, Operation operation) {
        Resolution resolution = resolve(userId);
        List<String> notices = new ArrayList<>();
        if (resolution.unverifiedUserIdAddressSkipped()) {
            notices.add(userIdAddressNotice(operation));
        }
        if (resolution.unverifiedDirectoryEmailSkipped()) {
            notices.add(directoryEmailNotice(operation));
        }
        return notices;
    }

    private static String directoryEmailNotice(Operation operation) {
        // A request under the bare address as user id is the full cascade for whatever
        // principal that string names, so the notice spells out what it would reach.
        // The email identities (email:<integrationId>:<address>) are the path that
        // leaves such an account alone: they resolve the address without reading it.
        if (operation == Operation.EXPORT) {
            return UNVERIFIED_DIRECTORY_EMAIL + ": the user directory records an e-mail address for this user that the identity "
                    + "provider has not marked verified, so the email ledger rows, the email suppression entries and the email "
                    + "channel identities (email:<integrationId>:<address>, with their conversations and memories) recorded under "
                    + "that address were not exported. Before exporting under the address, confirm out of band that it belongs to "
                    + "this person and that no user account uses the address itself as its user id: an export under the address "
                    + "returns everything EDDI keys by that user id, which would be that account's data.";
        }
        return UNVERIFIED_DIRECTORY_EMAIL + ": the user directory records an e-mail address for this user that the identity "
                + "provider has not marked verified, so the email ledger rows, the email suppression entries and the email "
                + "channel identities (email:<integrationId>:<address>, with their conversations and memories) recorded under "
                + "that address were not erased. Before any re-run, confirm out of band that the address belongs to this person "
                + "and that no user account uses the address itself as its user id: an erasure under the address deletes "
                + "everything EDDI keys by that user id, that account included. If one does, erase under the address's email "
                + "identities instead, once per email integration (DELETE /admin/gdpr/email:<integrationId>:<address>): that "
                + "reaches their conversations and memories and every email ledger row and suppression entry of the address, "
                + "without that account. Suppression entries alone can be cleared per email integration "
                + "(POST /channelstore/channels/{id}/email-suppressions/clear).";
    }

    /**
     * The user id is itself an address, and the user account under that id has not
     * been verified for it. Second-erasure caveat: this erasure removes the
     * account's directory entry (the directory participant runs last), so a later
     * request under the same id finds no account and does reach the address.
     */
    private static String userIdAddressNotice(Operation operation) {
        String verb = operation == Operation.EXPORT ? "exported" : "erased";
        String notice = UNVERIFIED_USER_ID_ADDRESS + ": this user id is an e-mail address, but the user account under it has no "
                + "address the identity provider marked verified that matches it, so the email ledger rows, the email suppression "
                + "entries and the email channel identities (email:<integrationId>:<address>, with their conversations and "
                + "memories) recorded under that address were not " + verb + ": they may be another person's.";
        if (operation == Operation.EXPORT) {
            return notice + " Export them only after confirming out of band that the address belongs to this person.";
        }
        return notice + " This erasure removes the account's directory entry, so a second erasure under the same user id no "
                + "longer finds an account and does reach that address: run one only after confirming out of band that the "
                + "address belongs to this person.";
    }

    /**
     * Leading code of the unverified-address notice, stable for clients to match
     * on.
     */
    public static final String UNVERIFIED_DIRECTORY_EMAIL = "unverifiedDirectoryEmail";

    /**
     * Leading code of the notice for a user id that is an address its account has
     * not been verified for; stable for clients to match on.
     */
    public static final String UNVERIFIED_USER_ID_ADDRESS = "unverifiedUserIdAddress";

    /**
     * The addresses of {@code userId}, each with its source:
     * {@value #SOURCE_USER_ID} (the id the operator named is itself an address),
     * {@value #SOURCE_EMAIL_IDENTITY} (an email channel identity, which an
     * integration mints only for a DKIM-aligned sender) or
     * {@value #SOURCE_DIRECTORY_VERIFIED}.
     * <p>
     * The directory's address counts only when the identity provider said it was
     * verified ({@code email_verified}). An unverified claim is whatever the
     * account holder typed into their profile, so honouring it let one user's
     * erasure delete, and their export disclose, the ledger and suppression rows of
     * an address that belongs to someone else. Such an address is skipped (fail
     * closed) and the skip is reported, so the operator can handle that address as
     * its own request.
     * <p>
     * A user id that is itself an address owns that address only when no user
     * account has that id (the operator named an address, the procedure for a
     * skipped address) or when the account's directory entry records the same
     * address as verified. An account id is whatever the identity provider used as
     * the principal — often a username the account holder chose — so an account
     * named after somebody else's address would otherwise erase, and export, that
     * person's ledger rows, suppression entries and email channel identities. A
     * directory that cannot be read fails the step rather than being taken as "no
     * account".
     */
    Resolution resolve(String userId) {
        Map<String, String> addresses = new LinkedHashMap<>();
        Set<String> spellings = new LinkedHashSet<>();
        if (userId == null || userId.isBlank()) {
            return new Resolution(addresses, spellings, false, false);
        }
        Optional<String> userIdAddress = AddressNormalizer.tryNormalize(userId);
        Optional<DirectoryUser> entry = directory != null && directory.isResolvable() ? directory.get().find(userId) : Optional.empty();
        if (entry.isEmpty()) {
            // No account under this id: the operator named an address.
            userIdAddress.ifPresent(address -> addresses.putIfAbsent(address, SOURCE_USER_ID));
            userIdAddress.ifPresent(address -> spellings.addAll(AddressNormalizer.storedSpellings(userId)));
        }
        // An email channel identity (email:<integrationId>:<address>) names its
        // address.
        EmailUserIdentity.addressOf(userId).ifPresent(named -> AddressNormalizer.tryNormalize(named).ifPresent(address -> {
            addresses.putIfAbsent(address, SOURCE_EMAIL_IDENTITY);
            spellings.addAll(AddressNormalizer.storedSpellings(named));
        }));
        boolean unverifiedSkipped = false;
        Optional<String> recorded = entry.map(DirectoryUser::email).flatMap(AddressNormalizer::tryNormalize);
        if (recorded.isPresent()) {
            if (entry.get().emailVerified()) {
                addresses.putIfAbsent(recorded.get(), SOURCE_DIRECTORY_VERIFIED);
                spellings.addAll(AddressNormalizer.storedSpellings(entry.get().email()));
                if (recorded.equals(userIdAddress)) {
                    spellings.addAll(AddressNormalizer.storedSpellings(userId));
                }
            } else {
                // The same address as the user id is reported once, as the user id's.
                unverifiedSkipped = !addresses.containsKey(recorded.get()) && !recorded.equals(userIdAddress);
            }
        }
        // An account under an address-shaped id that is not verified for that address.
        boolean userIdAddressSkipped = userIdAddress.isPresent() && !addresses.containsKey(userIdAddress.get());
        return new Resolution(addresses, spellings, unverifiedSkipped, userIdAddressSkipped);
    }

    /**
     * Every address this person owns, by the rule of {@link #resolve}: the user id
     * itself when it is an address no other account holds, an email identity's
     * address, and the directory's address when the identity provider verified it.
     * The thread conversations of all of them belong to one erasure or export. In
     * every spelling a record can be stored under, as {@link #addressesOf}.
     */
    public Set<String> ownedAddresses(String userId) {
        return new LinkedHashSet<>(resolve(userId).spellings());
    }

    /**
     * Whether {@code userId} is an address that this person owns, by the rule of
     * {@link #resolve}: the email identity participant expands only such an id.
     */
    public boolean ownsUserIdAddress(String userId) {
        Optional<String> address = AddressNormalizer.tryNormalize(userId);
        return address.isPresent() && resolve(userId).addresses().containsKey(address.get());
    }

    static final String SOURCE_USER_ID = "userId";
    static final String SOURCE_EMAIL_IDENTITY = "emailIdentity";
    static final String SOURCE_DIRECTORY_VERIFIED = "directoryVerified";

    /**
     * @param addresses
     *            normalised address to its source, in resolution order
     * @param spellings
     *            what records of these addresses can be stored under
     * @param unverifiedDirectoryEmailSkipped
     *            the directory recorded an address not otherwise named, and it was
     *            not verified
     * @param unverifiedUserIdAddressSkipped
     *            the user id is an address, a user account has that id, and its
     *            directory entry does not record that address as verified
     */
    record Resolution(Map<String, String> addresses, Set<String> spellings, boolean unverifiedDirectoryEmailSkipped,
            boolean unverifiedUserIdAddressSkipped) {
    }

    @Override
    public int order() {
        return 0;
    }
}
