/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.engine.mail.MailSendException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Every {@link MailTransport}, chosen per integration by
 * {@code platformConfig.transport}. The poller and the reply sender hold
 * {@link #routing()}, so neither needs to know which transports exist.
 */
@ApplicationScoped
public class MailTransports {

    private final Map<String, MailTransport> byId;

    @Inject
    public MailTransports(ImapMailTransport imap, GraphMailTransport graph) {
        this(List.of(imap, graph));
    }

    /** For tests: any transports. */
    public MailTransports(List<MailTransport> transports) {
        this.byId = transports.stream().collect(Collectors.toUnmodifiableMap(MailTransport::id, Function.identity()));
    }

    /**
     * The transport for these settings; an integration that names none (stored
     * before {@code transport} was required) is IMAP.
     *
     * @throws IllegalArgumentException
     *             for a transport this deployment does not have
     */
    public MailTransport forSettings(EmailChannelSettings settings) {
        String id = settings == null || settings.transport() == null ? EmailChannelSettings.TRANSPORT_IMAP : settings.transport();
        MailTransport transport = byId.get(id);
        if (transport == null) {
            throw new IllegalArgumentException("No mail transport '" + id + "'.");
        }
        return transport;
    }

    /** A transport that hands every call to {@link #forSettings}. */
    public MailTransport routing() {
        return new MailTransport() {
            @Override
            public String id() {
                return "routing";
            }

            @Override
            public MailboxSession open(String integrationId, EmailChannelSettings settings) throws MailboxException {
                MailTransport transport;
                try {
                    transport = forSettings(settings);
                } catch (IllegalArgumentException e) {
                    throw new MailboxException(MailboxException.Category.CONNECTION, e.getMessage(), e);
                }
                return transport.open(integrationId, settings);
            }

            @Override
            public String send(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
                MailTransport transport;
                try {
                    transport = forSettings(settings);
                } catch (IllegalArgumentException e) {
                    throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, e.getMessage(), e);
                }
                return transport.send(integrationId, settings, mime, recipient);
            }

            // sendMail and sendSelfTest are forwarded too: their defaults would call send
            // and lose what the transport reports (whether it S/MIME-signed).
            @Override
            public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
                return sendTransport(settings).sendMail(integrationId, settings, mime, recipient);
            }

            // The list forms too: the reply sender sends to its envelope (To, then a thread
            // audience's Cc), and their defaults allow one recipient and cannot sign.
            @Override
            public String send(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients)
                    throws MailSendException {
                return sendTransport(settings).send(integrationId, settings, mime, envelopeRecipients);
            }

            @Override
            public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients)
                    throws MailSendException {
                return sendTransport(settings).sendMail(integrationId, settings, mime, envelopeRecipients);
            }

            @Override
            public Sent sendSelfTest(String integrationId, EmailChannelSettings settings, byte[] mime) throws MailSendException {
                return sendTransport(settings).sendSelfTest(integrationId, settings, mime);
            }

            private MailTransport sendTransport(EmailChannelSettings settings) throws MailSendException {
                try {
                    return forSettings(settings);
                } catch (IllegalArgumentException e) {
                    throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, e.getMessage(), e);
                }
            }
        };
    }
}
