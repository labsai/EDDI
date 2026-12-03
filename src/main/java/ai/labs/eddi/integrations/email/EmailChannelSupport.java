/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.engine.mail.AddressNormalizer;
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
        EmailChannelSettings settings = EmailChannelSettings.from(configuration.getPlatformConfig());
        List<String> errors = new ArrayList<>();
        if (settings.usesGraph()) {
            validateGraph(settings, errors);
        } else {
            validateImap(settings, errors);
        }
        requireUniqueAddress(settings, excludeId, errors);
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
        boolean replies = settings.replies();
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

    private void requireUniqueAddress(EmailChannelSettings settings, String excludeId, List<String> errors) {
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

    /** Stable warning codes for a saved email integration (never a refusal). */
    public List<String> warnings(ChannelIntegrationConfiguration configuration) {
        EmailChannelSettings settings = EmailChannelSettings.from(configuration.getPlatformConfig());
        List<String> warnings = new ArrayList<>(EmailChannelSettings.warnings(settings));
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
     * Brings the poll schedule in line with the saved configuration. Never throws.
     */
    public void afterSave(String integrationId, ChannelIntegrationConfiguration configuration) {
        directory.invalidate();
        try {
            scheduler.sync(integrationId, EmailChannelSettings.from(configuration.getPlatformConfig()));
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
