/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.configs.channels.model.EmailSelfTestResult;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.MessageIds;
import ai.labs.eddi.engine.mail.SmimeCertificateCheck;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.reply.EmailReplySender;
import ai.labs.eddi.integrations.email.transport.GraphMailTransport;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * What the channel store needs to know about an email integration beyond its
 * own document (email plan §10): the checks against the deployment, the
 * save-time warnings, and keeping the poll schedule in step with the saved
 * configuration.
 */
@ApplicationScoped
public class EmailChannelSupport {

    private static final Logger LOGGER = Logger.getLogger(EmailChannelSupport.class);

    private final SafeSocketConnector connector;
    private final Instance<ConnectionResolver> connectionResolver;
    private final EmailIntegrationDirectory directory;
    private final EmailPollScheduler scheduler;
    private final EmailAgentToolsInspector toolsInspector;

    /**
     * Conversation mode's suppression list. Field-injected so the constructor stays
     * the one the tests use.
     */
    @Inject
    Instance<IEmailSuppressionStore> suppressions;

    /** Confirms what an unproven delivery report said; field-injected too. */
    @Inject
    Instance<EmailReplySender> replies;

    /** The message ledger, for the mail log. Field-injected like the above. */
    @Inject
    Instance<IEmailMessageLedger> ledger;

    /** The sender-list audit; field-injected for the same reason. */
    @Inject
    Instance<EmailSenderListAudit> senderListAudit;

    /**
     * The grants of {@code MAILBOX} connections, read for the
     * {@link EmailChannelSettings#WARNING_MAILBOX_NOT_LINKED} warning.
     * Field-injected for the same reason as {@link #suppressions}.
     */
    @Inject
    Instance<MailboxGrants> mailboxGrants;

    /**
     * Names an address in the log without disclosing it. Field-injected for the
     * same reason as {@link #suppressions}.
     */
    @Inject
    Instance<GdprPseudonymizer> pseudonymizer;

    /**
     * The Graph transport, for a Graph integration's save-time read and canary
     * check. Field-injected for the same reason as {@link #suppressions}.
     */
    @Inject
    Instance<GraphMailTransport> graphTransport;

    /** S/MIME signing (v3 phase C2); field-injected like {@link #suppressions}. */
    @Inject
    Instance<EmailSmimeSigning> smimeSigning;

    /** The sending-health self-test (v3 plan §6.5). */
    @Inject
    Instance<EmailSelfTest> selfTest;

    /**
     * Whether the saving caller may use a connection it names; field-injected like
     * {@link #suppressions}.
     */
    @Inject
    Instance<ChannelConnectionCredentials> connectionCredentials;

    /**
     * The refusal when the caller may not use the connection {@code value} names in
     * {@code field}, else null. Fails closed when the check is not available on a
     * running node; a support built by hand in a unit test has none to ask.
     */
    private String useRefusal(String field, String value) {
        if (connectionCredentials == null) {
            return null;
        }
        if (!connectionCredentials.isResolvable()) {
            return field + " could not be checked right now. Please retry.";
        }
        return connectionCredentials.get().useRefusal(field, value);
    }

    /**
     * The ledger retention: held mail cannot wait longer than its row lives
     * ({@code emailControl.review.expiry}, plan §7.1).
     */
    @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d")
    Duration ledgerRetention = Duration.ofDays(30);

    @Inject
    public EmailChannelSupport(SafeSocketConnector connector, Instance<ConnectionResolver> connectionResolver, EmailIntegrationDirectory directory,
            EmailPollScheduler scheduler, EmailAgentToolsInspector toolsInspector) {
        this.connector = connector;
        this.connectionResolver = connectionResolver;
        this.directory = directory;
        this.scheduler = scheduler;
        this.toolsInspector = toolsInspector;
    }

    /**
     * The checks that need the deployment: the IMAP host (and, in conversation
     * mode, the SMTP host) passes the author socket policy and resolves, the
     * connection exists and may log in to exactly those origins, and no other email
     * integration polls the same address.
     *
     * @param excludeId
     *            the integration being updated (null on create)
     * @throws BadRequestException
     *             naming every rule that failed
     */
    public void validateAgainstDeployment(ChannelIntegrationConfiguration configuration, String excludeId) {
        validateAgainstDeployment(configuration, excludeId, null);
    }

    /**
     * {@link #validateAgainstDeployment(ChannelIntegrationConfiguration, String)}
     * for an update: the refusal of targets whose agent holds a guarded tool looks
     * only at the targets this save adds or repoints, not at those that already
     * pointed at the same agent in {@code previous}. An edit that changes no
     * target, such as tightening the sender lists, therefore stays possible for
     * exactly the integration whose agent gained such a tool since it was saved;
     * the runtime refusal is the boundary either way.
     * <p>
     * The same holds for the connections: one the stored version already used the
     * same way (the mailbox login for the same address to the same origins, the
     * signing connection for the same address with signing on and through the same
     * relay, the same folder, and neither replies nor send-out newly switched on or
     * send-out widened) is not checked for USE again, so an editor without USE on
     * it can still change the sender lists or the sender roles, or allow a held
     * mail's sender. A connection the save names anew, or puts to a new use, is
     * checked.
     *
     * @param previous
     *            the stored version this save replaces; null on create or when it
     *            could not be read, and then every target and connection is
     *            inspected
     */
    public void validateAgainstDeployment(ChannelIntegrationConfiguration configuration, String excludeId, ChannelIntegrationConfiguration previous) {
        EmailChannelSettings settings = EmailChannelSettings.from(configuration);
        EmailChannelSettings before = previous == null ? null : EmailChannelSettings.from(previous);
        List<String> errors = new ArrayList<>();
        // Naming a connection is using it, as for every connection-backed channel type:
        // checked first, with the one answer a missing and a forbidden connection
        // share, so no later error describes a connection this caller may not use.
        if (before != null && sendOutWidened(configuration, previous)) {
            // Another agent, role or sender may send as the mailbox: a new use of its
            // connections.
            before = null;
        }
        String loginRefusal = mailLoginKept(settings, before) ? null : useRefusal("platformConfig.connection", settings.connection());
        if (settings.usesGraph()) {
            validateGraph(settings, loginRefusal, errors);
        } else {
            validateImap(settings, loginRefusal, errors);
        }
        validateSmime(settings, before, errors);
        validateReviewExpiry(configuration, errors);
        List<EmailIntegration> others;
        try {
            others = directory.scan();
        } catch (RuntimeException e) {
            // Fail closed: two integrations polling one mailbox would each run every mail.
            LOGGER.warn("Could not list email integrations to check address uniqueness", e);
            throw new ServiceUnavailableException("Could not verify that the mailbox address is unique. Please retry.");
        }
        Set<String> mine = mailboxesOf(settings);
        // Not for a connection the caller may not use: the auth type of a forbidden
        // connection must not
        // show up as a duplicate-login error (it would tell a caller without USE that
        // it exists).
        boolean passwordLogin = loginRefusal == null && isPasswordLogin(settings);
        for (EmailIntegration other : others) {
            if (other.id().equals(excludeId)) {
                continue;
            }
            if (!Collections.disjoint(mine, mailboxesOf(other.settings()))) {
                // Not naming the other integration: no enumeration oracle.
                errors.add("Another email integration already polls this mailbox (platformConfig.address, or a Graph integration's "
                        + "platformConfig.mailbox). A mailbox is unique per deployment, or every mail would be processed twice.");
                break;
            }
            if (passwordLogin && sameLogin(settings, other.settings())) {
                // A password connection logs in as its own user name, whatever
                // platformConfig.address says: another address on the same connection and
                // host is the same mailbox (o30-1).
                errors.add("Another email integration already polls this folder through the connection in platformConfig.connection "
                        + "and the same host. A folder is polled by one integration, or every mail would be processed twice.");
                break;
            }
        }
        for (EmailIntegration other : others) {
            if (other.id().equals(excludeId)) {
                continue;
            }
            // An address is one integration's own: mail from it is refused as a loop, and
            // mail to it addresses that integration. Two claiming it would each treat the
            // other's mail as their own. Checked both ways: this integration's aliases
            // against the other's address and aliases, and its address against the other's
            // aliases. A plus-address of a mailbox address addresses that integration too
            // (EmailAddressing), so an alias that is one claims it as well.
            boolean clash = settings.aliases().stream()
                    .anyMatch(alias -> other.settings().isOwnAddress(alias)
                            || EmailChannelSettings.isPlusAddressOf(alias, other.settings().address()))
                    || (settings.address() != null && other.settings().aliases().contains(settings.address()))
                    || other.settings().aliases().stream().anyMatch(alias -> EmailChannelSettings.isPlusAddressOf(alias, settings.address()));
            if (clash) {
                errors.add("An address in platformConfig.aliases (or platformConfig.address) is already the address or an alias of "
                        + "another email integration. Each address belongs to one integration.");
                break;
            }
        }
        // Email plan v3 §5.3, best effort: an agent a mail can reach must not hold a
        // tool that changes channel integrations or decides approvals. The runtime
        // refusal is the boundary; this tells the author at save time.
        List<String> guarded = toolsInspector.targetsHoldingGuardedTools(targetsNotIn(configuration.getTargets(), previous));
        if (!guarded.isEmpty()) {
            errors.add("A mail-started turn may never change channel integrations, their senders or spending limits, nor decide approvals, and these "
                    + "targets give their agent such a tool: " + String.join("; ", guarded) + ". Remove the tool from that agent, or "
                    + "point the target at an agent without it.");
        }
        if (!errors.isEmpty()) {
            throw new BadRequestException(String.join(" ", errors));
        }
    }

    /**
     * Graph: the connection is a SERVICE client-credentials connection allowed to
     * reach the Graph origin, and its app can read the configured folder of the
     * mailbox (one live read).
     *
     * @param loginRefusal
     *            why the caller may not use the connection, or null; reported
     *            alone, and then nothing is read with it
     */
    private void validateGraph(EmailChannelSettings settings, String loginRefusal, List<String> errors) {
        if (loginRefusal != null) {
            errors.add(loginRefusal);
            return;
        }
        if (graphTransport == null || !graphTransport.isResolvable()) {
            errors.add("The Graph mail transport is not available in this deployment.");
            return;
        }
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            errors.add("Connections are not available in this deployment, so platformConfig.connection cannot be checked.");
            return;
        }
        GraphMailTransport transport = graphTransport.get();
        URI origin = transport.graphOrigin();
        try {
            connectionResolver.get().requireServiceTarget("${connection:" + settings.connection() + "}", origin, GraphClient.SERVICE_AUTH_TYPES);
        } catch (ConnectionException e) {
            errors.add("platformConfig.connection: " + e.getMessage() + " A Graph mailbox needs a SERVICE-bound OAUTH2_CLIENT_CREDENTIALS "
                    + "connection whose baseUrlAllowlist contains " + origin + ".");
            return;
        } catch (IllegalArgumentException e) {
            errors.add("platformConfig.connection: " + e.getMessage());
            return;
        }
        transport.checkReadable(settings).ifPresent(problem -> errors.add("platformConfig.mailbox: " + problem));
    }

    private void validateImap(EmailChannelSettings settings, String loginRefusal, List<String> errors) {
        try {
            connector.resolve(settings.host(), settings.port(), SafeSocketConnector.Protocol.IMAP);
        } catch (SocketPolicyException e) {
            errors.add("platformConfig.host: " + e.getMessage());
        }
        // Conversation mode replies over SMTP; a trigger-mode integration with an
        // smtpHost uses it for the self-test. Either way the relay and the login to it
        // are checked here.
        boolean replies = settings.replies() || settings.hasSmtp();
        if (replies) {
            // The reply relay is the author's choice exactly as the IMAP host is: the
            // author policy, never the operator one the system mailer uses.
            try {
                connector.resolve(settings.smtpHost(), settings.smtpPort(), SafeSocketConnector.Protocol.SMTP);
            } catch (SocketPolicyException e) {
                errors.add("platformConfig.smtpHost: " + e.getMessage());
            }
        }
        if (loginRefusal != null) {
            errors.add(loginRefusal);
        } else if (connectionResolver == null || !connectionResolver.isResolvable()) {
            errors.add("Connections are not available in this deployment, so platformConfig.connection cannot be checked.");
        } else {
            List<String> origins = replies ? List.of(settings.imapOrigin(), settings.smtpOrigin()) : List.of(settings.imapOrigin());
            for (String origin : origins) {
                try {
                    connectionResolver.get().requireMailLoginTarget("${connection:" + settings.connection() + "}", URI.create(origin));
                } catch (ConnectionException e) {
                    errors.add("platformConfig.connection: " + e.getMessage() + " The connection's baseUrlAllowlist must contain " + origin + ".");
                } catch (IllegalArgumentException e) {
                    errors.add("platformConfig.connection: " + e.getMessage());
                }
            }
        }
    }

    /**
     * What an integration polls, as compared for uniqueness: its address, and for
     * Graph also the mailbox it reads (an object id that aliases an address cannot
     * be told apart without a lookup).
     */
    static Set<String> mailboxesOf(EmailChannelSettings settings) {
        Set<String> mailboxes = new HashSet<>();
        if (settings == null) {
            return mailboxes;
        }
        if (settings.address() != null) {
            mailboxes.add(AddressNormalizer.lowerCase(settings.address()));
        }
        if (settings.usesGraph() && settings.graphMailbox() != null) {
            mailboxes.add(AddressNormalizer.lowerCase(settings.graphMailbox()));
        }
        return mailboxes;
    }

    /**
     * Whether {@code before} (the stored version, or null) already logged in with
     * the connection {@code settings} names, for the same mailbox address and to
     * the same IMAP and SMTP origins. The address counts for every auth type: an
     * OAuth login opens the mailbox it names. A {@code BASIC} connection logs in as
     * its own user name, but still sends as the address, and it may become an OAuth
     * one after the save, so it is no exception. Switching replies on is a new use
     * even when the SMTP relay was already named (for the self-test): the mailbox
     * then starts sending what the agent writes. A Graph integration has no such
     * origins: there the connection's app reads whatever mailbox the settings name,
     * so the mailbox must be the same as well, and a canary mailbox (which the save
     * reads with the connection) must not be new. Another folder, or another way to
     * mark processed mail, reads or changes other parts of the mailbox, and a
     * send-out setting decides whom the mailbox writes to: each is a new use.
     */
    static boolean mailLoginKept(EmailChannelSettings settings, EmailChannelSettings before) {
        if (before == null || settings.connection() == null || !settings.connection().equals(before.connection())
                || settings.usesGraph() != before.usesGraph() || !sendingKept(settings, before)
                || !Objects.equals(settings.folder(), before.folder())
                || !Objects.equals(settings.processedAction(), before.processedAction())) {
            return false;
        }
        if (settings.usesGraph()) {
            return sameMailbox(settings.graphMailbox(), before.graphMailbox())
                    && (settings.canaryMailbox() == null || sameMailbox(settings.canaryMailbox(), before.canaryMailbox()));
        }
        return Objects.equals(settings.imapOrigin(), before.imapOrigin());
    }

    private static boolean sameMailbox(String one, String other) {
        return one != null && other != null && AddressNormalizer.lowerCase(one).equals(AddressNormalizer.lowerCase(other));
    }

    /**
     * Whether {@code before} (the stored version, or null) already signed with the
     * signing connection {@code settings} names, for the same mailbox address and
     * through the same relay, with replies not newly switched on. A connection
     * stored while signing was off was never checked, so switching signing on is a
     * new use.
     */
    static boolean signingKept(EmailChannelSettings settings, EmailChannelSettings before) {
        return before != null && before.smimeSign() != EmailControl.SignMode.FALSE && settings.smimeConnection() != null
                && settings.smimeConnection().equals(before.smimeConnection()) && sendingKept(settings, before);
    }

    /**
     * Whether {@code settings} sends as the same mailbox address (both are
     * normalised, so another spelling is the same one) through the same relay, with
     * replies not newly switched on and send-out off, unchanged or narrower.
     */
    private static boolean sendingKept(EmailChannelSettings settings, EmailChannelSettings before) {
        EmailSendOut.Effective sendOut = EmailSendOut.of(settings.emailControl());
        if (sendOut.enabled() && !withinSendOut(sendOut, EmailSendOut.of(before.emailControl()))) {
            return false;
        }
        return settings.address() != null && settings.address().equals(before.address()) && (before.replies() || !settings.replies())
                && Objects.equals(settings.smtpOrigin(), before.smtpOrigin());
    }

    /**
     * Whether {@code now} differs from {@code was} at most by fewer recipients or a
     * lower daily limit.
     */
    private static boolean withinSendOut(EmailSendOut.Effective now, EmailSendOut.Effective was) {
        return was.enabled() && was.outboundRecipients().containsAll(now.outboundRecipients()) && now.maxPerDay() <= was.maxPerDay()
                && now.equals(new EmailSendOut.Effective(true, now.outboundRecipients(), was.approveInternal(), now.maxPerDay(),
                        was.copyRequester(), was.allowReplies(), was.replyWindow(), was.internalDomains()));
    }

    /**
     * Whether, with send-out on, {@code now} lets an agent, a sender role or a
     * sender send mail that {@code was} did not.
     */
    private static boolean sendOutWidened(ChannelIntegrationConfiguration now, ChannelIntegrationConfiguration was) {
        return EmailSendOut.of(now.getEmailControl()).enabled()
                && (!sendOutAgents(was).containsAll(sendOutAgents(now)) || !sendOutRoles(was).containsAll(sendOutRoles(now))
                        || SendOutReach.widened(now, was));
    }

    private static Set<String> sendOutAgents(ChannelIntegrationConfiguration configuration) {
        Set<String> agents = new HashSet<>();
        if (configuration.getTargets() != null) {
            for (ChannelTarget target : configuration.getTargets()) {
                if (target != null && target.sendsOut()) {
                    agents.add(target.getTargetId());
                }
            }
        }
        return agents;
    }

    private static Set<String> sendOutRoles(ChannelIntegrationConfiguration configuration) {
        Set<String> roles = new HashSet<>();
        EmailControl control = configuration.getEmailControl();
        if (control != null && control.getRolePolicies() != null) {
            control.getRolePolicies().forEach((role, policy) -> {
                if (policy != null && Boolean.TRUE.equals(policy.sendOut())) {
                    roles.add(role);
                }
            });
        }
        return roles;
    }

    /**
     * Whether the integration's connection logs in with a user name and password
     * (BASIC), so its login is the connection's user, not
     * {@code platformConfig.address}. An OAuth connection logs in as the address,
     * and one connection may legitimately open several mailboxes. Unknown (no
     * resolver, a lookup failure) counts as not, and the address check alone
     * applies — as before.
     */
    private boolean isPasswordLogin(EmailChannelSettings settings) {
        if (settings.connection() == null || connectionResolver == null || !connectionResolver.isResolvable()) {
            return false;
        }
        try {
            return connectionResolver.get().authTypeOf("${connection:" + settings.connection() + "}").filter(AuthType.BASIC::equals).isPresent();
        } catch (RuntimeException e) {
            // Fail closed: an unknown auth type must not pass as non-BASIC, or the
            // duplicate-login refusal is skipped.
            LOGGER.warn("Could not look up the email connection's auth type to check mailbox uniqueness", e);
            throw new ServiceUnavailableException("Could not verify that the mailbox login is unique. Please retry.");
        }
    }

    private static boolean sameLogin(EmailChannelSettings settings, EmailChannelSettings other) {
        // The folder too: two integrations polling different folders of one account
        // never see the same mail.
        return settings.connection() != null && settings.connection().equals(other.connection()) && settings.host() != null
                && settings.host().equalsIgnoreCase(other.host()) && canonicalFolder(settings.folder()).equals(canonicalFolder(other.folder()));
    }

    /**
     * IMAP defines {@code INBOX} as case-insensitive (RFC 9051); other folder names
     * depend on the server and stay case-sensitive. An absent folder is the INBOX.
     */
    private static String canonicalFolder(String folder) {
        return folder == null || "INBOX".equalsIgnoreCase(folder) ? "INBOX" : folder;
    }

    /**
     * The targets of {@code targets} whose type and target id {@code previous} did
     * not already have.
     */
    static List<ChannelTarget> targetsNotIn(List<ChannelTarget> targets, ChannelIntegrationConfiguration previous) {
        if (targets == null || previous == null || previous.getTargets() == null) {
            return targets;
        }
        Set<String> known = new HashSet<>();
        for (ChannelTarget target : previous.getTargets()) {
            if (target != null && target.getTargetId() != null) {
                known.add(target.getType() + ":" + target.getTargetId());
            }
        }
        List<ChannelTarget> added = new ArrayList<>();
        for (ChannelTarget target : targets) {
            if (target == null || target.getTargetId() == null || !known.contains(target.getType() + ":" + target.getTargetId())) {
                added.add(target);
            }
        }
        return added;
    }

    /**
     * Records a change of the integration's sender lists in the audit ledger
     * ({@link EmailSenderListAudit}). Never throws.
     */
    public void auditSenderListChange(String integrationId, Integer previousVersion, Integer newVersion, List<String> added,
                                      List<String> removed, String reason, boolean allowlistEmptied) {
        if (senderListAudit != null && senderListAudit.isResolvable()) {
            senderListAudit.get().changed(integrationId, previousVersion, newVersion, added, removed, reason, allowlistEmptied);
        }
    }

    /**
     * Records a change of the integration's send-out settings in the audit ledger
     * ({@link EmailSenderListAudit#sendOutChanged}). Never throws.
     */
    public void auditSendOutChange(String integrationId, Integer previousVersion, Integer newVersion, List<String> changes, String reason) {
        if (senderListAudit != null && senderListAudit.isResolvable()) {
            senderListAudit.get().sendOutChanged(integrationId, previousVersion, newVersion, changes, reason);
        }
    }

    /**
     * A pattern made only of wildcards ({@code *}, {@code **}) matches every tool
     * name. A prefix such as {@code eddi*} does not: it is restricted, so it is not
     * reported as universal.
     */
    static boolean isUniversalPattern(String pattern) {
        return !pattern.isEmpty() && pattern.chars().allMatch(c -> c == '*');
    }

    /**
     * Names of the gated targets whose {@code readOnlyTools} hold a pattern that
     * matches every tool — {@code *} and the like — which leaves the gate nothing
     * to gate.
     */
    static List<String> targetsWithEverythingReadOnly(List<ChannelTarget> targets) {
        List<String> names = new ArrayList<>();
        if (targets == null) {
            return names;
        }
        for (ChannelTarget target : targets) {
            if (target == null || target.getType() == ChannelTarget.TargetType.GROUP || !target.effectiveApprovalPolicy().gatesTools()
                    || target.getReadOnlyTools() == null) {
                continue;
            }
            for (String pattern : target.getReadOnlyTools()) {
                if (pattern != null && isUniversalPattern(pattern.trim())) {
                    names.add(target.getName());
                    break;
                }
            }
        }
        return names;
    }

    /**
     * {@code emailControl.smime} against the deployment: the named connection
     * exists, is {@code SMIME_SIGNING} and may sign for the SMTP relay; under
     * {@code sign: required} its certificate must also be usable for the mailbox
     * address (SAN, key usage, validity, chain) — otherwise the save is refused,
     * because every outgoing mail would be held. Under {@code sign: true} a
     * certificate problem is a warning ({@link #warnings}).
     */
    void validateSmime(EmailChannelSettings settings, List<String> errors) {
        validateSmime(settings, null, errors);
    }

    /**
     * {@link #validateSmime(EmailChannelSettings, List)} for an update:
     * {@code before} holds the stored version's settings, or null. A signing
     * connection it already used the same way is not checked for USE again
     * ({@link #signingKept}).
     */
    void validateSmime(EmailChannelSettings settings, EmailChannelSettings before, List<String> errors) {
        String connection = settings.smimeConnection();
        if (connection == null || settings.smimeSign() == EmailControl.SignMode.FALSE) {
            return;
        }
        if (settings.usesGraph()) {
            // A signing connection is bound to the SMTP relay's origin, and a Graph
            // integration has no relay: refused here rather than told to set smtpHost.
            errors.add("emailControl.smime: S/MIME signing is not available for transport 'graph' yet (a signing connection is bound to "
                    + "an SMTP relay's origin). Remove emailControl.smime.connection, or use transport 'imap'.");
            return;
        }
        String refusal = signingKept(settings, before) ? null : useRefusal("emailControl.smime.connection", connection);
        if (refusal != null) {
            errors.add(refusal);
            return;
        }
        if (settings.smtpOrigin() == null) {
            errors.add("emailControl.smime.connection needs platformConfig.smtpHost: signing applies to mail sent through the "
                    + "integration's SMTP relay.");
            return;
        }
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            return; // already reported for platformConfig.connection
        }
        try {
            connectionResolver.get().requireSmimeSigningTarget("${connection:" + connection + "}", URI.create(settings.smtpOrigin()));
        } catch (ConnectionException e) {
            errors.add("emailControl.smime.connection: " + e.getMessage() + " An SMIME_SIGNING connection's baseUrlAllowlist must contain "
                    + settings.smtpOrigin() + ".");
            return;
        } catch (IllegalArgumentException e) {
            errors.add("emailControl.smime.connection: " + e.getMessage());
            return;
        }
        if (settings.smimeSign() != EmailControl.SignMode.REQUIRED) {
            return;
        }
        SmimeOutcome outcome = smimeOutcome(settings);
        if (outcome.unavailable() != null) {
            errors.add("emailControl.smime.sign is 'required', but the signing certificate cannot be used: " + outcome.unavailable() + ".");
        } else if (outcome.result() != null && !outcome.result().usable()) {
            errors.add("emailControl.smime.sign is 'required', but " + lowerFirst(outcome.result().describe()));
        }
    }

    /**
     * {@code text} with its first letter in lower case, to continue a sentence ("…,
     * but the signing certificate …"); an acronym such as {@code RSA} is kept.
     */
    static String lowerFirst(String text) {
        if (text == null || text.length() < 2 || !Character.isUpperCase(text.charAt(0)) || Character.isUpperCase(text.charAt(1))) {
            return text;
        }
        return Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }

    /**
     * {@code emailControl.review.expiry} at most the ledger retention minus one
     * day: a held row must outlive its review.
     */
    void validateReviewExpiry(ChannelIntegrationConfiguration configuration, List<String> errors) {
        var control = configuration.getEmailControl();
        if (control == null || control.getReview() == null || control.getReview().getExpiry() == null) {
            return;
        }
        Duration max = ledgerRetention == null || !ledgerRetention.isPositive() ? Duration.ofDays(29) : ledgerRetention.minusDays(1);
        if (EmailChannelSettings.from(configuration).reviewExpiry().compareTo(max) > 0) {
            errors.add("emailControl.review.expiry must be at most the ledger retention (eddi.email.ledger-retention) minus one day: "
                    + max + ".");
        }
    }

    /** A certificate check, or why there is no certificate to check. */
    record SmimeOutcome(SmimeCertificateCheck.Result result, String unavailable) {
    }

    /** The certificate check of {@code settings}, never throwing. */
    SmimeOutcome smimeOutcome(EmailChannelSettings settings) {
        if (smimeSigning == null || !smimeSigning.isResolvable()) {
            return new SmimeOutcome(null, "S/MIME signing is not available on this node");
        }
        try {
            return new SmimeOutcome(smimeSigning.get().check(settings), null);
        } catch (EmailSmimeSigning.Unavailable e) {
            return new SmimeOutcome(null, e.getMessage());
        } catch (RuntimeException e) {
            LOGGER.debugf("S/MIME certificate check failed: %s", e.getMessage());
            return new SmimeOutcome(null, "the certificate could not be checked (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The S/MIME warning codes of {@code settings}. */
    List<String> smimeWarnings(EmailChannelSettings settings) {
        List<String> warnings = new ArrayList<>();
        if (settings.smimeConnection() == null || settings.smimeSign() == EmailControl.SignMode.FALSE || !settings.hasSmtp()) {
            return warnings;
        }
        SmimeOutcome outcome = smimeOutcome(settings);
        if (outcome.unavailable() != null || (outcome.result() != null && !outcome.result().usable())) {
            warnings.add(EmailChannelSettings.WARNING_SMIME_CERTIFICATE_UNUSABLE);
            return warnings;
        }
        if (outcome.result() != null) {
            if (outcome.result().expiresSoon()) {
                warnings.add(EmailChannelSettings.WARNING_SMIME_CERTIFICATE_EXPIRING);
            }
            if (outcome.result().chain().untrusted()) {
                warnings.add(EmailChannelSettings.WARNING_SMIME_UNTRUSTED_CHAIN);
            }
            if (outcome.result().key() != null && outcome.result().key().belowRecommended()) {
                warnings.add(EmailChannelSettings.WARNING_SMIME_WEAK_KEY);
            }
        }
        return warnings;
    }

    /**
     * Starts the self-test of a saved integration.
     *
     * @throws EmailSelfTest.Refused
     *             no SMTP relay, or the hourly limit
     */
    public EmailSelfTestResult startSelfTest(String integrationId, ChannelIntegrationConfiguration configuration) {
        return requireSelfTest().start(integrationId, EmailChannelSettings.from(configuration));
    }

    /** The state of a self-test of {@code integrationId}. */
    public Optional<EmailSelfTestResult> readSelfTest(String integrationId, String token) {
        return requireSelfTest().read(integrationId, token);
    }

    private EmailSelfTest requireSelfTest() {
        if (selfTest == null || !selfTest.isResolvable()) {
            throw new ServiceUnavailableException("The email self-test is not available on this node.");
        }
        return selfTest.get();
    }

    /**
     * Records a change of the integration's sender roles in the audit ledger
     * ({@link EmailSenderListAudit#rolesChanged}). Never throws.
     */
    public void auditSenderRolesChange(String integrationId, Integer previousVersion, Integer newVersion, List<String> changes,
                                       String reason) {
        if (senderListAudit != null && senderListAudit.isResolvable()) {
            senderListAudit.get().rolesChanged(integrationId, previousVersion, newVersion, changes, reason);
        }
    }

    /** Stable warning codes for a saved email integration (never a refusal). */
    public List<String> warnings(ChannelIntegrationConfiguration configuration) {
        EmailChannelSettings settings = EmailChannelSettings.from(configuration);
        List<String> warnings = new ArrayList<>(EmailChannelSettings.warnings(settings));
        warnings.addAll(smimeWarnings(settings));
        if (warnings.contains(EmailChannelSettings.WARNING_OPEN_TRIGGER)) {
            LOGGER.warnf("Email integration '%s' accepts unauthenticated mail from any sender: anyone on the internet can make its agent "
                    + "run. Set a senderAllowlist, or requireAuthentication: true.", sanitize(configuration.getName()));
        }
        if (settings.usesGraph() && settings.canaryMailbox() != null && graphTransport != null && graphTransport.isResolvable()) {
            switch (graphTransport.get().checkCanary(settings)) {
                case READABLE -> {
                    warnings.add(EmailChannelSettings.WARNING_GRAPH_CANARY_READABLE);
                    LOGGER.warnf("Email integration '%s': the app of connection '%s' can read the canary mailbox, so its mail permission is "
                            + "not scoped to this mailbox. Remove any Entra Mail.* consent (it overrides Exchange RBAC for Applications) and "
                            + "scope the Exchange role to the mailbox; role changes take up to 2 hours to apply.",
                            sanitize(configuration.getName()), sanitize(settings.connection()));
                }
                case UNCHECKED -> warnings.add(EmailChannelSettings.WARNING_GRAPH_CANARY_UNCHECKED);
                case REFUSED -> {
                    // The scoping holds: nothing to say.
                }
            }
        }
        if (mailboxNotLinked(settings)) {
            warnings.add(EmailChannelSettings.WARNING_MAILBOX_NOT_LINKED);
            LOGGER.warnf("Email integration '%s' uses a MAILBOX connection, and its mailbox is not linked yet: polling fails as not "
                    + "connected until an administrator links it under Connections → Mailbox grants.", sanitize(configuration.getName()));
        }
        EmailSendOut.Effective sendOut = EmailSendOut.of(configuration.getEmailControl());
        if (sendOut.enabled() && sendOut.allowReplies() && ledgerRetention != null && ledgerRetention.isPositive()
                && sendOut.replyWindow().compareTo(ledgerRetention) > 0) {
            warnings.add(EmailChannelSettings.WARNING_REPLY_WINDOW_EXCEEDS_RETENTION);
            LOGGER.warnf("Email integration '%s': sendOut.replyWindow (%s) is longer than eddi.email.ledger-retention (%s); a later answer is "
                    + "treated as an ordinary mail.", sanitize(configuration.getName()), sendOut.replyWindow(), ledgerRetention);
        }
        List<String> ungated = toolsInspector.targetsWithUngatedTools(configuration.getTargets());
        if (!ungated.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_TOOLS_WITHOUT_APPROVALS);
            LOGGER.warnf("Email integration '%s': target(s) %s run an agent with tools but no toolApprovals. Mail is untrusted input; "
                    + "consider hitlConfig.toolApprovals for tools that change things.", sanitize(configuration.getName()),
                    sanitize(String.join(", ", ungated)));
        }
        List<String> foreign = toolsInspector.targetsWithGuardedPathsOnForeignHosts(configuration.getTargets());
        if (foreign != null && !foreign.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_GUARDED_PATH_FOREIGN_HOST);
            LOGGER.warnf("Email integration '%s': %s write(s) to a path the email escalation guard protects, on a host that is not this "
                    + "deployment. A turn a mail started is refused that call at run time, whatever the host.",
                    sanitize(configuration.getName()), sanitize(String.join("; ", foreign)));
        }
        List<String> noConsult = toolsInspector.targetsWithoutConsultTool(configuration.getTargets());
        if (!noConsult.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_CONSULT_NOT_ENABLED);
            LOGGER.warnf("Email integration '%s': target(s) %s name consultable targets, but their agent has no LLM task with "
                    + "enableBuiltInTools and converse_with_agent in builtInToolsWhitelist, so it can never consult them.",
                    sanitize(configuration.getName()), sanitize(String.join(", ", noConsult)));
        }
        // Email plan v3 §8.1: a target that can act but has no email approval gate,
        // and a gated target whose rule-driven calls a mail turn will refuse.
        List<String> noPolicy = toolsInspector.targetsActingWithoutApprovalPolicy(configuration.getTargets());
        if (!noPolicy.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_APPROVAL_POLICY_NONE);
        }
        List<String> everything = targetsWithEverythingReadOnly(configuration.getTargets());
        if (!everything.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_READ_ONLY_EVERYTHING);
            LOGGER.warnf("Email integration '%s': target(s) %s have an approvalPolicy, but a readOnlyTools pattern matches every tool, so no tool "
                    + "call of a mail turn waits for approval. Name the read-only tools instead.", sanitize(configuration.getName()),
                    sanitize(String.join(", ", everything)));
        }
        List<String> ruleCalls = toolsInspector.targetsWithRefusedRuleCalls(configuration.getTargets());
        if (!ruleCalls.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_RULE_CALLS_REFUSED);
            LOGGER.infof("Email integration '%s': target(s) %s have an approvalPolicy and rule-driven httpcalls/mcpcalls; a mail turn refuses "
                    + "those calls unless readOnlyTools names them.", sanitize(configuration.getName()), sanitize(String.join(", ", ruleCalls)));
        }
        return warnings;
    }

    /**
     * Whether the integration's connection is {@code MAILBOX}-bound and holds no
     * usable grant for its address. A save is never refused for it — the connection
     * may be saved before the mailbox is linked, and polling backs off as
     * {@code NOT_CONNECTED} until it is — so the answer is a warning, and any
     * failure to tell is no warning rather than a failed save.
     */
    private boolean mailboxNotLinked(EmailChannelSettings settings) {
        if (connectionResolver == null || !connectionResolver.isResolvable() || mailboxGrants == null || !mailboxGrants.isResolvable()
                || settings.connection() == null) {
            return false;
        }
        try {
            if (connectionResolver.get().bindingOf("${connection:" + settings.connection() + "}").orElse(null) != Binding.MAILBOX) {
                return false;
            }
            return !mailboxGrants.get().isLinked(settings.connection(), settings.address());
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not tell whether the mailbox of connection '%s' is linked: %s", sanitize(settings.connection()),
                    e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Brings the poll schedule in line with the saved configuration. Never throws.
     */
    public void afterSave(String integrationId, ChannelIntegrationConfiguration configuration) {
        directory.invalidate();
        try {
            scheduler.sync(integrationId, EmailChannelSettings.from(configuration));
        } catch (Exception e) {
            // The integration is stored; the sweep re-creates a missing schedule.
            LOGGER.errorf(e, "Email integration %s: its poll schedule could not be written; the inbound sweep will retry",
                    sanitize(integrationId));
        }
    }

    /**
     * Stops polling a deleted integration and drops its suppression list. Never
     * throws.
     */
    public void afterDelete(String integrationId) {
        directory.invalidate();
        scheduler.remove(integrationId);
        if (suppressions != null && suppressions.isResolvable()) {
            try {
                suppressions.get().removeAll(integrationId);
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: its suppression list could not be removed: %s", sanitize(integrationId), e.getMessage());
            }
        }
    }

    /**
     * The integration's suppressed addresses, newest first (hashes, no addresses).
     */
    public List<IEmailSuppressionStore.Suppression> suppressions(String integrationId, int limit) {
        return requireSuppressions().list(integrationId, Math.max(1, Math.min(limit, MAX_LISTED_SUPPRESSIONS)));
    }

    /**
     * Clears the suppression of {@code address} for {@code integrationId}, so
     * replies to it are sent again.
     *
     * @return whether there was an entry
     * @throws BadRequestException
     *             when {@code address} is not a plain email address
     */
    public boolean clearSuppression(String integrationId, String address) {
        String normalized = address == null ? null : AddressNormalizer.tryNormalize(address).orElse(null);
        if (normalized == null) {
            throw new BadRequestException("'address' must be a plain email address.");
        }
        boolean removed = requireSuppressions().remove(integrationId, address);
        LOGGER.infof("Email integration %s: suppression of %s %s by an administrator", sanitize(integrationId), addressPseudonym(normalized),
                removed ? "cleared" : "not found");
        return removed;
    }

    /**
     * Stops mail from {@code integrationId} to {@code address}: with
     * {@code logRowId}, only while an unproven delivery report on that reply calls
     * that very address undeliverable.
     *
     * @return the suppressed address, or empty when that row waits for no decision
     *         about that address
     */
    public Optional<String> suppress(String integrationId, String logRowId, String address) {
        String normalized = address == null ? null : AddressNormalizer.tryNormalize(address).orElse(null);
        if (normalized == null) {
            throw new BadRequestException("The body must name the plain email address to stop mail to: {\"address\": \"...\"}, with "
                    + "\"logRowId\" to confirm what a delivery report in the mail log says about it.");
        }
        if (logRowId != null && !logRowId.isBlank()) {
            if (replies == null || !replies.isResolvable()) {
                throw new ServiceUnavailableException("Replies are not available on this node.");
            }
            return replies.get().confirmBounce(integrationId, logRowId.trim(), normalized, Instant.now());
        }
        boolean added = requireSuppressions().suppress(integrationId, normalized, IEmailSuppressionStore.REASON_MANUAL, Instant.now());
        LOGGER.infof("Email integration %s: mail to %s %s by an administrator", sanitize(integrationId), addressPseudonym(normalized),
                added ? "stopped" : "was already stopped, asked again");
        return Optional.of(normalized);
    }

    /**
     * One page of the integration's mail log (its ledger rows, newest first).
     */
    public IEmailMessageLedger.LedgerPage mailLog(String integrationId, IEmailMessageLedger.LedgerQuery query) {
        return requireLedger().findByIntegration(integrationId, query);
    }

    /**
     * What unproven delivery reports say about the recipients of {@code rows}, by
     * row id: the failures an administrator can still decide about.
     */
    public Map<String, List<IEmailMessageLedger.ReplyRecipient>> pendingBounces(List<IEmailMessageLedger.LedgerEntry> rows) {
        List<String> replyIds = rows.stream().filter(row -> row.kind() == IEmailMessageLedger.Kind.REPLY).map(IEmailMessageLedger.LedgerEntry::id)
                .toList();
        return replyIds.isEmpty()
                ? Map.of()
                : requireLedger().findPendingBounces(replyIds).stream().collect(Collectors.groupingBy(IEmailMessageLedger.ReplyRecipient::rowId));
    }

    /**
     * The integration's ledger rows of one Message-ID, inbound first: a mail it
     * received, or a reply or notice it sent (EDDI mints its own Message-IDs, so
     * the two directions rarely share one; {@code conversationId} links a mail to
     * its reply). {@code <left@right>}, a bare {@code left@right}, and the
     * synthetic keys the ledger gives a mail without a Message-ID are accepted.
     * Signature marker rows ({@link IEmailMessageLedger#MARKER_REASON}) are never
     * returned.
     *
     * @throws BadRequestException
     *             when {@code messageId} is blank, too long or contains a NUL
     *             (which PostgreSQL refuses in a text parameter)
     */
    public List<IEmailMessageLedger.LedgerEntry> lookup(String integrationId, String messageId) {
        if (messageId == null || messageId.isBlank() || messageId.length() > 2 * MessageIds.MAX_ID_LENGTH) {
            throw new BadRequestException("The body must name the Message-ID to look up: {\"messageId\": \"<...@...>\"}.");
        }
        if (messageId.indexOf('\0') >= 0) {
            throw new BadRequestException("'messageId' must not contain a NUL character.");
        }
        String trimmed = messageId.trim();
        String key = MessageIds.parseFirst(trimmed).orElse(trimmed);
        IEmailMessageLedger ledger = requireLedger();
        List<IEmailMessageLedger.LedgerEntry> rows = new ArrayList<>();
        // A signature marker row (a replay guard's dedup record keyed by the DKIM
        // signature) is not a mail: hidden here as in the list, so its key finds
        // nothing.
        ledger.findByMessage(integrationId, IEmailMessageLedger.Direction.IN, key).filter(row -> !isMarker(row)).ifPresent(rows::add);
        // Mail that names the id without proof that it is its own, newest first.
        ledger.findByClaimedMessageId(integrationId, key, MAX_LOOKUP_CLAIMED).stream()
                .filter(row -> rows.stream().noneMatch(found -> found.id().equals(row.id()))).forEach(rows::add);
        ledger.findByMessage(integrationId, IEmailMessageLedger.Direction.OUT, key).filter(row -> !isMarker(row)).ifPresent(rows::add);
        return rows;
    }

    /** Mails one lookup returns at most that name the id without proof. */
    private static final int MAX_LOOKUP_CLAIMED = 20;

    private static boolean isMarker(IEmailMessageLedger.LedgerEntry row) {
        // Signature markers and self-test slots: bookkeeping rows, not mail.
        return IEmailMessageLedger.isBookkeeping(row);
    }

    private IEmailMessageLedger requireLedger() {
        if (ledger == null || !ledger.isResolvable()) {
            throw new ServiceUnavailableException("The email message ledger is not available on this node.");
        }
        return ledger.get();
    }

    /**
     * The address as the log may name it: its {@link GdprPseudonymizer} pseudonym,
     * the token the bounce line in {@code EmailReplySender} logs. Never the address
     * and never {@link IEmailSuppressionStore#hash}, an unkeyed SHA-256 that anyone
     * reading the log could confirm a guessed address against. Without a
     * pseudonymizer the line names no address at all.
     */
    private String addressPseudonym(String normalized) {
        if (pseudonymizer == null || !pseudonymizer.isResolvable()) {
            return "an address";
        }
        return pseudonymizer.get().pseudonymFor(AddressNormalizer.lowerCase(normalized));
    }

    private IEmailSuppressionStore requireSuppressions() {
        if (suppressions == null || !suppressions.isResolvable()) {
            throw new ServiceUnavailableException("The email suppression store is not available on this node.");
        }
        return suppressions.get();
    }

    /** Entries one listing returns at most. */
    static final int MAX_LISTED_SUPPRESSIONS = 500;
}
