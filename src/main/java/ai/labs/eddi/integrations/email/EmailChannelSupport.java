/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.channels.model.EmailSelfTestResult;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.SmimeCertificateCheck;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.transport.GraphMailTransport;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ServiceUnavailableException;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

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
     *
     * @param previous
     *            the stored version this save replaces; null on create or when it
     *            could not be read, and then every target is inspected
     */
    public void validateAgainstDeployment(ChannelIntegrationConfiguration configuration, String excludeId, ChannelIntegrationConfiguration previous) {
        EmailChannelSettings settings = EmailChannelSettings.from(configuration);
        List<String> errors = new ArrayList<>();
        if (settings.usesGraph()) {
            validateGraph(settings, errors);
        } else {
            validateImap(settings, errors);
        }
        // S/MIME signs the reply's MIME before any transport sends it, so it applies to
        // Graph as well.
        validateSmime(settings, errors);
        List<EmailIntegration> others;
        try {
            others = directory.scan();
        } catch (RuntimeException e) {
            // Fail closed: two integrations polling one mailbox would each run every mail.
            LOGGER.warn("Could not list email integrations to check address uniqueness", e);
            throw new ServiceUnavailableException("Could not verify that the mailbox address is unique. Please retry.");
        }
        Set<String> mine = mailboxesOf(settings);
        for (EmailIntegration other : others) {
            if (!other.id().equals(excludeId) && !Collections.disjoint(mine, mailboxesOf(other.settings()))) {
                // Not naming the other integration: no enumeration oracle.
                errors.add("Another email integration already polls this mailbox (platformConfig.address, or a Graph integration's "
                        + "platformConfig.mailbox). A mailbox is unique per deployment, or every mail would be processed twice.");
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
            errors.add("A mail-started turn may never change channel integrations or their senders, nor decide approvals, and these "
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
     */
    private void validateGraph(EmailChannelSettings settings, List<String> errors) {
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

    private void validateImap(EmailChannelSettings settings, List<String> errors) {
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
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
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
            mailboxes.add(settings.address().toLowerCase(Locale.ROOT));
        }
        if (settings.usesGraph() && settings.graphMailbox() != null) {
            mailboxes.add(settings.graphMailbox().toLowerCase(Locale.ROOT));
        }
        return mailboxes;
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
     * {@code emailControl.smime} against the deployment: the named connection
     * exists, is {@code SMIME_SIGNING} and may sign for the SMTP relay; under
     * {@code sign: required} its certificate must also be usable for the mailbox
     * address (SAN, key usage, validity, chain) — otherwise the save is refused,
     * because every outgoing mail would be held. Under {@code sign: true} a
     * certificate problem is a warning ({@link #warnings}).
     */
    void validateSmime(EmailChannelSettings settings, List<String> errors) {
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
            errors.add("emailControl.smime.sign is 'required', but " + outcome.result().describe());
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
        List<String> ungated = toolsInspector.targetsWithUngatedTools(configuration.getTargets());
        if (!ungated.isEmpty()) {
            warnings.add(EmailChannelSettings.WARNING_TOOLS_WITHOUT_APPROVALS);
            LOGGER.warnf("Email integration '%s': target(s) %s run an agent with tools but no toolApprovals. Mail is untrusted input; "
                    + "consider hitlConfig.toolApprovals for tools that change things.", sanitize(configuration.getName()),
                    sanitize(String.join(", ", ungated)));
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
        boolean removed = requireSuppressions().remove(integrationId, normalized);
        LOGGER.infof("Email integration %s: suppression of %s %s by an administrator", sanitize(integrationId), addressPseudonym(normalized),
                removed ? "cleared" : "not found");
        return removed;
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
        return pseudonymizer.get().pseudonymFor(normalized.toLowerCase(Locale.ROOT));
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
