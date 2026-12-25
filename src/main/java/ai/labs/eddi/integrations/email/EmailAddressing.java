/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MentionExtractor.MentionHit;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.RecipientRole;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Whether a mail <em>addresses</em> the integration (email v2 plan §7.2) — what
 * {@code actWhen: addressed} runs on. A mail is addressed when any of:
 * <ol>
 * <li><b>Reply to EDDI</b>: its {@code In-Reply-To} (that header only, not
 * {@code References}) is the Message-ID of a reply this integration sent to
 * this sender, directly or as a copy.</li>
 * <li><b>Mention</b>: the sender's own text mentions a target's handle
 * ({@code MentionExtractor}).</li>
 * <li><b>EDDI in To, newly</b>: one of the integration's own addresses is in
 * {@code To} (not {@code Cc}) and the mail starts a thread (no
 * {@code In-Reply-To}) or its parent never reached this integration. An Outlook
 * reply-all keeps every To recipient in To, so on a thread EDDI already
 * received a human-to-human reply-all is <em>not</em> addressed by this
 * rule.</li>
 * </ol>
 * <b>A noise filter, not a security boundary.</b> Rules 1 and 3 read
 * {@code In-Reply-To}, which Gmail does not sign, so an authenticated, allowed
 * sender can make a mail look addressed. Who may make an agent act at all is
 * decided by authentication, the sender lists and per-target
 * {@code allowedSenders}; addressing only keeps EDDI quiet on threads it was
 * not asked into. The mail it reads is the signed view
 * ({@link InboundMail#signedView()}): a {@code To} instance the signature does
 * not cover is not there.
 * <p>
 * Ledger rows expire after {@code eddi.email.ledger-retention}: a parent older
 * than that looks new, and a reply-all to it counts as addressed.
 */
public final class EmailAddressing {

    /** Why a mail counts as addressed, as the mail context and docs name it. */
    public enum Why {
        REPLY_TO_EDDI("reply_to_eddi"), MENTION("mention"), TO_NEW("to_new"), TO_THREAD_START("to_thread_start"), NONE("none");

        private final String id;

        Why(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }
    }

    /** The verdict. */
    public record Addressing(boolean addressed, Why why) {

        /** {@code mail.addressing} of the agent's context. */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("addressed", addressed);
            map.put("why", why.id());
            return map;
        }
    }

    /**
     * The addresses that are the integration's own for addressing: its
     * {@code address} and every plus-address of it, its {@code aliases}, and the
     * targets' {@code addresses} (all normalised).
     */
    public record OwnAddresses(String address, Set<String> exact) {

        public OwnAddresses {
            exact = exact == null ? Set.of() : Set.copyOf(exact);
        }

        public static OwnAddresses of(EmailChannelSettings settings, ChannelIntegrationConfiguration integration) {
            Set<String> exact = new LinkedHashSet<>();
            if (settings.address() != null) {
                exact.add(settings.address());
            }
            exact.addAll(settings.aliases());
            if (integration != null && integration.getTargets() != null) {
                for (ChannelTarget target : integration.getTargets()) {
                    if (target != null && target.getAddresses() != null) {
                        for (String value : target.getAddresses()) {
                            AddressNormalizer.tryNormalize(value).ifPresent(exact::add);
                        }
                    }
                }
            }
            return new OwnAddresses(settings.address(), exact);
        }

        /** Whether {@code recipient} is one of them. */
        public boolean contains(MailAddress recipient) {
            if (recipient == null || recipient.address() == null) {
                return false;
            }
            String normalized = AddressNormalizer.tryNormalize(recipient.address()).orElse(null);
            return normalized != null && (exact.contains(normalized) || EmailChannelSettings.isPlusAddressOf(normalized, address));
        }
    }

    private EmailAddressing() {
    }

    /**
     * Evaluates the three rules in order; the first that holds is the reason.
     *
     * @param mail
     *            the signed view of the mail
     * @param mentions
     *            the mentions the extractor found in it
     */
    public static Addressing evaluate(String integrationId, InboundMail mail, OwnAddresses own, IEmailMessageLedger ledger,
                                      List<MentionHit> mentions) {
        String parent = mail.inReplyTo();
        if (parent != null && ledger.findByMessage(integrationId, Direction.OUT, parent)
                .filter(row -> row.kind() == Kind.REPLY && wasSentTo(row, mail.from(), ledger)).isPresent()) {
            return new Addressing(true, Why.REPLY_TO_EDDI);
        }
        if (mentions != null && !mentions.isEmpty()) {
            return new Addressing(true, Why.MENTION);
        }
        if (mail.to().stream().anyMatch(own::contains)) {
            if (parent == null) {
                return new Addressing(true, Why.TO_THREAD_START);
            }
            if (!known(integrationId, parent, ledger)) {
                return new Addressing(true, Why.TO_NEW);
            }
        }
        return new Addressing(false, Why.NONE);
    }

    /** Whether {@code reply} went to {@code sender}, directly or as a copy. */
    private static boolean wasSentTo(LedgerEntry reply, MailAddress sender, IEmailMessageLedger ledger) {
        String address = sender == null ? null : AddressNormalizer.tryNormalize(sender.address()).orElse(null);
        return address != null && (address.equals(reply.recipient()) || ledger.findReplyRecipients(reply.id()).stream()
                .anyMatch(copy -> address.equals(copy.address()) && copy.role() != RecipientRole.BOUNCED));
    }

    /**
     * Whether a mail names this integration in its {@code To} or {@code Cc}: one of
     * its own addresses, or one of its {@code acceptedRecipients}.
     *
     * @param mail
     *            the signed view, so a recipient the signature does not cover does
     *            not count
     */
    public static boolean namesIntegration(InboundMail mail, OwnAddresses own, List<String> acceptedRecipients) {
        return Stream.concat(mail.to().stream(), mail.cc().stream()).anyMatch(recipient -> own.contains(recipient)
                || recipient != null && AddressNormalizer.tryNormalize(recipient.address()).filter(acceptedRecipients::contains).isPresent());
    }

    /**
     * Whether the integration received the mail {@code messageId} before. A mail
     * that only names that id counts once its sender was accepted: it ran, or was
     * left alone as not addressed.
     */
    private static boolean known(String integrationId, String messageId, IEmailMessageLedger ledger) {
        return ledger.findByMessage(integrationId, Direction.IN, messageId).isPresent()
                || ledger.findByClaimedMessageId(integrationId, messageId, 20).stream()
                        .anyMatch(row -> row.state() == State.DONE || row.state() == State.TURN_SUBMITTED || NOT_ADDRESSED.equals(row.lastError()));
    }

    /** Why a mail EDDI was not asked into is left alone. */
    static final String NOT_ADDRESSED = "not_addressed";
}
