/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.mail.SmtpSubmitter;
import ai.labs.eddi.engine.net.SafeSocketConnector;
import ai.labs.eddi.engine.net.SocketPolicyException;
import ai.labs.eddi.integrations.email.EmailSmimeSigning;
import ai.labs.eddi.secrets.SecretAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.search.HeaderTerm;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPMessage;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * IMAP over Angus Mail, with every socket from {@link SafeSocketConnector}
 * under the <b>author</b> policy ({@link SafeSocketConnector#resolve}): DNS
 * names only, 993 (TLS) or 143 (STARTTLS, required), no private address, the
 * address pinned, certificates verified, {@code eddi.email.allowed-hosts}
 * honoured. Never {@code resolveOperator}: the host is the channel author's
 * choice.
 * <p>
 * <b>Credentials</b> come only from the EDDI connection the integration names:
 * a {@code BASIC} connection logs in with its username and vault-backed
 * password (an app password); an OAuth connection authenticates with
 * {@code XOAUTH2}, the mailbox address as the user. Either way the connection's
 * {@code baseUrlAllowlist} must name {@code imaps://<host>} (or
 * {@code imap://<host>:143}).
 * <p>
 * <b>Reading never marks.</b> Bodies are fetched with {@code BODY.PEEK[]}
 * ({@code mail.imap.peek}), so {@code \Seen} is never set by EDDI; the size is
 * checked from {@code RFC822.SIZE} before the body is fetched, and again while
 * it is read. {@link MailboxSession#markProcessed} sets a keyword and
 * optionally moves; nothing is ever deleted or expunged.
 * <p>
 * <b>Sending (conversation mode only).</b> {@link #send} submits a reply over
 * SMTP to {@code smtpHost}/{@code smtpPort} — 587 with STARTTLS required, or
 * 465 with TLS — on an endpoint from the same author policy
 * ({@code SafeSocketConnector.resolve} for {@code Protocol.SMTP}), never the
 * operator policy of the system mailer; the login is the integration's
 * connection, whose allowlist must name the SMTP origin
 * ({@link EmailChannelSettings#smtpOrigin()}). An integration in trigger mode
 * is refused before any socket is opened. This is the one place under
 * {@code integrations/email/} that speaks SMTP.
 */
@ApplicationScoped
public class ImapMailTransport implements MailTransport {

    private static final Logger LOGGER = Logger.getLogger(ImapMailTransport.class);

    /**
     * Resolves the endpoint a poll may connect to. Production: the author policy.
     */
    @FunctionalInterface
    public interface EndpointResolver {
        SafeSocketConnector.Endpoint resolve(String host, int port) throws SocketPolicyException;
    }

    private final SafeSocketConnector connector;
    private final EndpointResolver endpoints;
    private final EndpointResolver smtpEndpoints;
    private final Instance<ConnectionResolver> connectionResolver;

    @Inject
    public ImapMailTransport(SafeSocketConnector connector, Instance<ConnectionResolver> connectionResolver) {
        this(connector, (host, port) -> connector.resolve(host, port, SafeSocketConnector.Protocol.IMAP),
                (host, port) -> connector.resolve(host, port, SafeSocketConnector.Protocol.SMTP), connectionResolver);
    }

    /**
     * For tests: an endpoint resolver that can stand a loopback test server in for
     * the mail host. An {@code Endpoint} can only be minted inside
     * {@code engine.net}, so production code has no way to build one that skipped
     * the policy.
     */
    public ImapMailTransport(SafeSocketConnector connector, EndpointResolver endpoints, Instance<ConnectionResolver> connectionResolver) {
        this(connector, endpoints, (host, port) -> connector.resolve(host, port, SafeSocketConnector.Protocol.SMTP), connectionResolver);
    }

    /** For tests: resolvers for both the IMAP and the SMTP side. */
    public ImapMailTransport(SafeSocketConnector connector, EndpointResolver endpoints, EndpointResolver smtpEndpoints,
            Instance<ConnectionResolver> connectionResolver) {
        this.connector = connector;
        this.endpoints = endpoints;
        this.smtpEndpoints = smtpEndpoints;
        this.connectionResolver = connectionResolver;
    }

    /**
     * Signs outgoing mail as {@code emailControl.smime} says. Field-injected so the
     * test constructors stay as they are; a transport built without it sends
     * unsigned, except under {@code sign: required}, where it sends nothing.
     */
    @Inject
    Instance<EmailSmimeSigning> smimeSigning;

    @Override
    public String send(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        return sendMail(integrationId, settings, mime, recipient == null ? List.of() : List.of(recipient)).providerResponse();
    }

    @Override
    public String send(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients) throws MailSendException {
        return sendMail(integrationId, settings, mime, envelopeRecipients).providerResponse();
    }

    @Override
    public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        return sendMail(integrationId, settings, mime, recipient == null ? List.of() : List.of(recipient));
    }

    @Override
    public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients) throws MailSendException {
        if (settings == null || !settings.replies()) {
            // Trigger mode sends nothing, whoever asks.
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true,
                    "Email integration " + integrationId + " is not in conversation mode and never sends mail.", null);
        }
        return submit(integrationId, settings, mime, envelopeRecipients);
    }

    @Override
    public Sent sendSelfTest(String integrationId, EmailChannelSettings settings, byte[] mime) throws MailSendException {
        if (settings == null || !settings.hasSmtp() || settings.address() == null) {
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true,
                    "Email integration " + integrationId + " has no smtpHost, so it has no relay to test.", null);
        }
        // Always to the mailbox itself, never to an address a caller chose.
        return submit(integrationId, settings, mime, List.of(settings.address()));
    }

    /**
     * Signs (right before submission, after the body is final) and submits.
     */
    private Sent submit(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients)
            throws MailSendException {
        EmailSmimeSigning.Prepared prepared;
        if (smimeSigning != null && smimeSigning.isResolvable()) {
            prepared = smimeSigning.get().prepare(integrationId, settings, mime);
        } else if (settings.smimeSign() == EmailControl.SignMode.REQUIRED) {
            throw new MailSendException(MailSendException.Category.SIGNING, false,
                    "smime_unavailable: S/MIME signing is not available on this node, and emailControl.smime.sign is required.", null);
        } else {
            prepared = new EmailSmimeSigning.Prepared(mime, false);
        }
        SafeSocketConnector.Endpoint endpoint;
        try {
            endpoint = smtpEndpoints.resolve(settings.smtpHost(), settings.smtpPort());
        } catch (SocketPolicyException e) {
            boolean transientDns = e.getReason() == SocketPolicyException.Reason.UNRESOLVABLE;
            throw new MailSendException(MailSendException.Category.SOCKET_POLICY, !transientDns, e.getMessage(), e);
        }
        if (endpoint.policy() != SafeSocketConnector.Policy.AUTHOR || endpoint.protocol() != SafeSocketConnector.Protocol.SMTP) {
            // The relay is the channel author's choice: an operator endpoint (private
            // addresses, plaintext) must never carry a channel's reply.
            throw new MailSendException(MailSendException.Category.SOCKET_POLICY, true, "A channel reply needs an author-policy SMTP endpoint.",
                    null);
        }
        SmtpSubmitter.Login login = smtpLogin(settings, endpoint);
        if (envelopeRecipients == null || envelopeRecipients.isEmpty()) {
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, "A reply needs a recipient.", null);
        }
        String provider = SmtpSubmitter.submit(connector, endpoint, settings.address(), login, prepared.mime(),
                envelopeRecipients.stream().map(address -> new MailAddress(address, null)).toList());
        return new Sent(provider, prepared.signed());
    }

    /**
     * An email channel integration's mailbox login is the channel's, not the
     * agent's it routes to; the agent grant has never governed channel credentials
     * (see {@link SecretAccess}).
     */
    private static final SecretAccess EMAIL_CHANNEL = SecretAccess.outsideAgentGrants("email channel integration");

    /** The SMTP login from the integration's connection, for the SMTP origin. */
    private SmtpSubmitter.Login smtpLogin(EmailChannelSettings settings, SafeSocketConnector.Endpoint endpoint) throws MailSendException {
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            throw new MailSendException(MailSendException.Category.AUTHENTICATION, false, "Connections are not available in this deployment.",
                    null);
        }
        String reference = "${connection:" + settings.connection() + "}";
        URI target = URI.create(settings.smtpOrigin());
        ConnectionResolver resolver = connectionResolver.get();
        try {
            if (resolver.authTypeOf(reference).orElse(null) == AuthType.BASIC) {
                ConnectionResolver.BasicLogin basic = resolver.resolveBasicLogin(reference, target, EMAIL_CHANNEL);
                return new SmtpSubmitter.Login(basic.username(), basic.password(), "PLAIN LOGIN");
            }
            // XOAUTH2: the mailbox as the user, the token as the secret.
            return new SmtpSubmitter.Login(settings.address(), xoauth2Token(resolver, reference, target, settings), "XOAUTH2");
        } catch (ConnectionException e) {
            throw new MailSendException(MailSendException.Category.AUTHENTICATION, false,
                    "The SMTP credential of connection '" + settings.connection() + "' could not be resolved for " + endpoint.host() + ": "
                            + e.getMessage(),
                    e);
        }
    }

    @Override
    public String id() {
        return EmailChannelSettings.TRANSPORT_IMAP;
    }

    @Override
    public MailboxSession open(String integrationId, EmailChannelSettings settings) throws MailboxException {
        SafeSocketConnector.Endpoint endpoint;
        try {
            endpoint = endpoints.resolve(settings.host(), settings.port());
        } catch (SocketPolicyException e) {
            throw new MailboxException(MailboxException.Category.POLICY, e.getMessage(), e);
        }
        String[] login = login(settings);
        Properties properties = connector.angusProperties(endpoint);
        properties.setProperty("mail.imap.peek", "true");
        properties.setProperty("mail.imap.auth.mechanisms", login[2]);
        properties.setProperty("mail.imap.fetchsize", "65536");
        Session session = Session.getInstance(properties);
        IMAPStore store = null;
        try {
            store = (IMAPStore) session.getStore("imap");
            store.connect(endpoint.host(), endpoint.port(), login[0], login[1]);
        } catch (AuthenticationFailedException e) {
            closeQuietly(store);
            throw loginRefused(endpoint.host(), settings.connection(), login[2], e);
        } catch (MessagingException e) {
            closeQuietly(store);
            throw new MailboxException(MailboxException.Category.CONNECTION,
                    "Could not connect to the IMAP server " + endpoint.host() + ":" + endpoint.port() + ": " + rootMessage(e), e);
        }
        IMAPFolder folder;
        try {
            folder = (IMAPFolder) store.getFolder(settings.folder());
            folder.open(Folder.READ_WRITE);
        } catch (MessagingException e) {
            closeQuietly(store);
            throw new MailboxException(MailboxException.Category.FOLDER, "The folder '" + settings.folder() + "' cannot be opened for writing: "
                    + rootMessage(e), e);
        }
        return new ImapSession(integrationId, store, folder);
    }

    /**
     * {@code [user, secret, mechanisms]}. Package-private for the login-choice
     * test.
     */
    String[] login(EmailChannelSettings settings) throws MailboxException {
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            throw new MailboxException(MailboxException.Category.CREDENTIAL, "Connections are not available in this deployment.", null);
        }
        String reference = "${connection:" + settings.connection() + "}";
        URI target = URI.create(settings.imapOrigin());
        ConnectionResolver resolver = connectionResolver.get();
        try {
            if (resolver.authTypeOf(reference).orElse(null) == AuthType.BASIC) {
                ConnectionResolver.BasicLogin basic = resolver.resolveBasicLogin(reference, target, EMAIL_CHANNEL);
                return new String[]{basic.username(), basic.password(), "PLAIN LOGIN"};
            }
            // XOAUTH2 carries the mailbox as the user and the token as the secret; for a
            // client-credentials grant on Exchange Online that is the shared mailbox.
            String token = xoauth2Token(resolver, reference, target, settings);
            return new String[]{settings.address(), token, "XOAUTH2"};
        } catch (ConnectionException e) {
            // NOT_CONNECTED on a MAILBOX connection is the one an administrator fixes by
            // linking the mailbox; its own category lets the poller tell the owners
            // exactly that. On any other binding it stays a credential failure, or the
            // owners would be told to link a mailbox that has no grant to link.
            MailboxException.Category category = e.getReason() == ConnectionException.Reason.NOT_CONNECTED && isMailboxBound(resolver, reference)
                    ? MailboxException.Category.NOT_CONNECTED
                    : MailboxException.Category.CREDENTIAL;
            throw new MailboxException(category,
                    "The IMAP credential of connection '" + settings.connection() + "' could not be resolved: " + e.getMessage(), e);
        }
    }

    /**
     * The XOAUTH2 token: a {@code MAILBOX}-bound connection's grant for this
     * integration's own address, any other OAuth connection's token as before.
     * <p>
     * A mailbox grant is resolved only through
     * {@link ConnectionResolver#resolveMailboxAccessToken}, which is why the
     * binding is read first: {@link ConnectionResolver#resolveAccessToken} refuses
     * it, so that no other caller can ever spend it.
     */
    /** Whether the connection is MAILBOX-bound; false when that cannot be told. */
    private static boolean isMailboxBound(ConnectionResolver resolver, String reference) {
        try {
            return resolver.bindingOf(reference).orElse(null) == Binding.MAILBOX;
        } catch (ConnectionException e) {
            return false;
        }
    }

    private static String xoauth2Token(ConnectionResolver resolver, String reference, URI target, EmailChannelSettings settings) {
        if (resolver.bindingOf(reference).orElse(null) == Binding.MAILBOX) {
            return resolver.resolveMailboxAccessToken(reference, target, settings.address(), EMAIL_CHANNEL);
        }
        return resolver.resolveAccessToken(reference, target, null, EMAIL_CHANNEL);
    }

    /**
     * The IMAP response codes of RFC 5530 that classify a refused login. Only these
     * are copied out of the server's reply.
     */
    private static final Set<String> LOGIN_RESPONSE_CODES = Set.of("AUTHENTICATIONFAILED", "AUTHORIZATIONFAILED", "EXPIRED", "PRIVACYREQUIRED",
            "CONTACTADMIN", "UNAVAILABLE");

    private static final Pattern RESPONSE_CODE = Pattern.compile("\\[([A-Za-z]+)[\\] ]");

    /**
     * The failure of a refused IMAP login: a fixed sentence naming the host, the
     * connection and the mechanisms EDDI offered, plus the RFC 5530 response code
     * of the server's reply when it carries one of {@link #LOGIN_RESPONSE_CODES}.
     * <p>
     * The server's own text is never copied: the poller stores this message in the
     * mailbox state and writes it to the log, and a server's reply to a failed
     * login can echo what it was sent, the password or token included. The
     * exception keeps it only as its cause, which neither sink reads.
     */
    public static MailboxException loginRefused(String host, String connection, String mechanisms, AuthenticationFailedException e) {
        StringBuilder message = new StringBuilder("The IMAP server ").append(host).append(" refused the login of connection '").append(connection)
                .append("' (").append(mechanisms).append(")");
        responseCode(e).ifPresent(code -> message.append(": [").append(code).append("]"));
        return new MailboxException(MailboxException.Category.AUTHENTICATION, message.append('.').toString(), e);
    }

    /** The first allow-listed response code anywhere in the cause chain. */
    private static Optional<String> responseCode(Throwable e) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable cause = e; cause != null && seen.add(cause); cause = cause.getCause()) {
            String text = cause.getMessage();
            if (text == null) {
                continue;
            }
            Matcher matcher = RESPONSE_CODE.matcher(text);
            while (matcher.find()) {
                String code = matcher.group(1).toUpperCase(Locale.ROOT);
                if (LOGIN_RESPONSE_CODES.contains(code)) {
                    return Optional.of(code);
                }
            }
        }
        return Optional.empty();
    }

    private static String rootMessage(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        return message.length() > 200 ? message.substring(0, 200) + "…" : message;
    }

    private static void closeQuietly(IMAPStore store) {
        if (store == null) {
            return;
        }
        try {
            store.close();
        } catch (MessagingException e) {
            LOGGER.debugf("Closing the IMAP store failed: %s", e.getMessage());
        }
    }

    /**
     * Integrations already warned, per node, that their server takes no keywords /
     * has no MOVE — one WARN per integration, not one per poll.
     */
    static final Set<String> WARNED_NO_KEYWORDS = ConcurrentHashMap.newKeySet();
    static final Set<String> WARNED_NO_MOVE = ConcurrentHashMap.newKeySet();

    /**
     * Whether a folder's {@code PERMANENTFLAGS} let EDDI store its keyword:
     * {@code \*} (any keyword), or the keyword named explicitly. Exchange Online
     * and some hosters allow neither.
     */
    static boolean keywordAllowed(Flags permanent) {
        return permanent != null && (permanent.contains(Flags.Flag.USER) || permanent.contains(PROCESSED_KEYWORD));
    }

    /** One open folder. */
    static final class ImapSession extends UidFolderSession {
        private final String integrationId;
        private final IMAPStore store;
        private final IMAPFolder folder;

        /** One open folder; its cursor is {@link ImapCursor}. */
        ImapSession(String integrationId, IMAPStore store, IMAPFolder folder) {
            this.integrationId = integrationId;
            this.store = store;
            this.folder = folder;
        }

        @Override
        public long uidValidity() throws MailboxException {
            try {
                return folder.getUIDValidity();
            } catch (MessagingException e) {
                throw new MailboxException(MailboxException.Category.FOLDER, "UIDVALIDITY unavailable: " + rootMessage(e), e);
            }
        }

        @Override
        public long uidNext() throws MailboxException {
            try {
                return folder.getUIDNext();
            } catch (MessagingException e) {
                throw new MailboxException(MailboxException.Category.FOLDER, "UIDNEXT unavailable: " + rootMessage(e), e);
            }
        }

        @Override
        public List<MailboxMessage> messagesAfter(long lastUid, int max) throws MailboxException {
            try {
                Message[] range = folder.getMessagesByUID(lastUid + 1, UIDFolder.LASTUID);
                List<Message> candidates = new ArrayList<>();
                for (Message message : range) {
                    // "UID n:*" always includes the last message, even when its UID is below n.
                    if (message != null && folder.getUID(message) > lastUid) {
                        candidates.add(message);
                    }
                }
                candidates.sort(Comparator.comparingLong(this::uidOf));
                if (candidates.size() > max) {
                    candidates = new ArrayList<>(candidates.subList(0, max));
                }
                FetchProfile profile = new FetchProfile();
                profile.add(FetchProfile.Item.ENVELOPE);
                profile.add(FetchProfile.Item.FLAGS);
                profile.add(FetchProfile.Item.SIZE);
                profile.add(UIDFolder.FetchProfileItem.UID);
                folder.fetch(candidates.toArray(Message[]::new), profile);
                long uidValidity = folder.getUIDValidity();
                List<MailboxMessage> result = new ArrayList<>(candidates.size());
                for (Message message : candidates) {
                    result.add(new ImapMessage((IMAPMessage) message, folder.getUID(message), uidValidity, folder.getFullName()));
                }
                return result;
            } catch (MessagingException e) {
                throw new MailboxException(MailboxException.Category.CONNECTION, "Listing the folder failed: " + rootMessage(e), e);
            }
        }

        private long uidOf(Message message) {
            try {
                return folder.getUID(message);
            } catch (MessagingException e) {
                return Long.MAX_VALUE;
            }
        }

        @Override
        public MarkResult markProcessed(MailboxMessage message, EmailChannelSettings settings) throws MailboxException {
            return mark(message, settings, settings.moveToFolder());
        }

        @Override
        public MarkResult markHeld(MailboxMessage message, EmailChannelSettings settings) throws MailboxException {
            return mark(message, settings, settings.heldFolder());
        }

        private MarkResult mark(MailboxMessage message, EmailChannelSettings settings, String moveTo) throws MailboxException {
            IMAPMessage imap = ((ImapMessage) message).message;
            try {
                boolean flagged = false;
                if (keywordAllowed(folder.getPermanentFlags())) {
                    try {
                        folder.setFlags(new Message[]{imap}, new Flags(PROCESSED_KEYWORD), true);
                        flagged = true;
                    } catch (MessagingException refused) {
                        // A server that advertises keywords and still refuses the STORE: the
                        // same degradation as one that does not advertise them.
                        warnNoKeywords(settings);
                    }
                } else {
                    // Degrade, never fail the poll: the UID cursor and the message ledger keep
                    // a mail from running twice; the keyword only spares a re-download.
                    warnNoKeywords(settings);
                }
                if (moveTo == null) {
                    return flagged ? MarkResult.FLAGGED : MarkResult.NOTHING;
                }
                if (!store.hasCapability("MOVE")) {
                    if (WARNED_NO_MOVE.add(integrationId)) {
                        LOGGER.warnf("Email integration %s: the IMAP server does not support MOVE, so processed mail stays in '%s' "
                                + "(EDDI never copies and deletes).", sanitize(integrationId), sanitize(settings.folder()));
                    }
                    return flagged ? MarkResult.FLAGGED_NOT_MOVED : MarkResult.NOTHING;
                }
                Folder destination = store.getFolder(moveTo);
                if (!destination.exists()) {
                    destination.create(Folder.HOLDS_MESSAGES);
                }
                folder.moveMessages(new Message[]{imap}, destination);
                return MarkResult.MOVED;
            } catch (MessagingException e) {
                throw new MailboxException(MailboxException.Category.CONNECTION, "Marking a message processed failed: " + rootMessage(e), e);
            }
        }

        private void warnNoKeywords(EmailChannelSettings settings) {
            if (WARNED_NO_KEYWORDS.add(integrationId)) {
                LOGGER.warnf("Email integration %s: the IMAP server does not accept the keyword %s on folder '%s' (PERMANENTFLAGS), so processed "
                        + "mail cannot be flagged. Polling goes on: the cursor and the message ledger keep every mail from running twice. Use "
                        + "processedAction 'move:<folder>' (recommended for Exchange Online) to see processed mail leave the folder.",
                        sanitize(integrationId), PROCESSED_KEYWORD, sanitize(settings.folder()));
            }
        }

        @Override
        public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings settings, long maxBytes) throws MailboxException {
            return findByMessageId(messageId, settings, maxBytes, null, null);
        }

        @Override
        public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings settings, long maxBytes, String preferredSourceRef,
                                                      String expectedSha256)
                throws MailboxException {
            if (messageId == null || messageId.isBlank()) {
                return Optional.empty();
            }
            try {
                MailboxException[] oversized = new MailboxException[1];
                Predicate<FoundMessage> stopAt = stopAt(preferredSourceRef, expectedSha256);
                boolean[] truncated = new boolean[1];
                List<FoundMessage> candidates = new ArrayList<>(
                        search(folder, messageId, maxBytes, preferredSourceRef, stopAt, oversized, truncated));
                if (!isSettled(candidates, preferredSourceRef, expectedSha256) && settings.movesProcessed()) {
                    // The mail may have been moved since: B in the polled folder must not
                    // shadow the approved A in the move folder — or, for held mail, in the
                    // Held folder (v3 plan §7.3). Once the copy asked for is in hand the
                    // later folders are not opened at all.
                    for (String name : new LinkedHashSet<>(List.of(settings.moveToFolder(), settings.heldFolder()))) {
                        Folder moved = store.getFolder(name);
                        if (moved.exists()) {
                            moved.open(Folder.READ_ONLY);
                            try {
                                candidates.addAll(search((IMAPFolder) moved, messageId, maxBytes, preferredSourceRef, stopAt, oversized, truncated));
                            } finally {
                                moved.close(false);
                            }
                        }
                        if (isSettled(candidates, preferredSourceRef, expectedSha256)) {
                            break;
                        }
                    }
                }
                if (truncated[0] && !isSettled(candidates, preferredSourceRef, expectedSha256)) {
                    // The fetch budget ran out before the copy asked for was seen: that says
                    // nothing about whether it exists, so it is not reported as absent.
                    throw new MailboxException(MailboxException.Category.INCOMPLETE,
                            "The search for the message stopped before it had read all copies of its Message-ID.", null);
                }
                Optional<FoundMessage> chosen = FoundMessage.choose(candidates, preferredSourceRef, expectedSha256);
                if (chosen.isEmpty() && oversized[0] != null) {
                    // Nothing else matched: the oversized one may be the mail asked for.
                    throw oversized[0];
                }
                return chosen;
            } catch (MessagingException e) {
                throw new MailboxException(MailboxException.Category.CONNECTION, "Searching the mailbox failed: " + rootMessage(e), e);
            }
        }

        /**
         * Fetches the messages that carry the id, so the caller can choose. The scan
         * stops at the first one {@code stopAt} accepts, and when it has read as much
         * as {@link #MAX_FULL_COPIES_FETCHED} messages of the largest size allowed, or
         * {@link #MAX_COPIES_FETCHED} messages: the Message-ID is the sender's to
         * choose, so any number of copies of it can sit in a mailbox, and each fetched
         * one is a raw array in memory. The one at {@code preferredSourceRef} comes
         * first, then the smallest.
         */
        private static List<FoundMessage> search(IMAPFolder in, String messageId, long maxBytes, String preferredSourceRef,
                                                 Predicate<FoundMessage> stopAt, MailboxException[] oversized, boolean[] truncated)
                throws MessagingException, MailboxException {
            List<ImapMessage> copies = exactCopies(in, messageId, preferredSourceRef, truncated);
            copies.sort(
                    Comparator.comparing((ImapMessage copy) -> !copy.sourceRef().equals(preferredSourceRef)).thenComparingLong(ImapMessage::size));
            List<FoundMessage> found = new ArrayList<>();
            long bytesLeft = MAX_FULL_COPIES_FETCHED * maxBytes;
            int fetched = 0;
            for (ImapMessage message : copies) {
                // An oversized copy spends its share too.
                if (bytesLeft <= 0 || fetched >= MAX_COPIES_FETCHED) {
                    truncated[0] = true;
                    break;
                }
                fetched++;
                long limit = Math.min(maxBytes, bytesLeft);
                try {
                    byte[] raw = message.fetchRaw(limit);
                    bytesLeft -= raw.length;
                    found.add(new FoundMessage(raw, message.internalDate(), message.sourceRef()));
                } catch (MailboxException e) {
                    if (e.getCategory() != MailboxException.Category.TOO_LARGE) {
                        throw e;
                    }
                    bytesLeft -= limit;
                    if (limit < maxBytes) {
                        // Too large for what is left, which says nothing about the mail.
                        truncated[0] = true;
                        break;
                    }
                    // An oversized twin must not hide an in-limit candidate: keep looking.
                    if (oversized[0] == null) {
                        oversized[0] = e;
                    }
                    continue;
                }
                if (stopAt.test(found.get(found.size() - 1))) {
                    break;
                }
            }
            return found;
        }

        /**
         * {@code SEARCH HEADER Message-ID} is a substring match, so every hit is
         * compared with the id exactly. Ids and sizes are asked for in batches, of at
         * most {@link #MAX_HITS_READ} hits, the one at {@code preferredSourceRef} among
         * them; {@code truncated} says that there were more.
         */
        private static List<ImapMessage> exactCopies(IMAPFolder in, String messageId, String preferredSourceRef, boolean[] truncated)
                throws MessagingException {
            Message[] all = in.search(new HeaderTerm("Message-ID", messageId));
            Message[] hits = all;
            if (all.length > MAX_HITS_READ) {
                truncated[0] = true;
                Set<Message> read = new LinkedHashSet<>(Arrays.asList(all).subList(0, MAX_HITS_READ));
                Message preferred = preferred(in, preferredSourceRef);
                if (preferred != null) {
                    read.add(preferred);
                }
                hits = read.toArray(Message[]::new);
            }
            FetchProfile profile = new FetchProfile();
            profile.add("Message-ID");
            profile.add(FetchProfile.Item.SIZE);
            profile.add(UIDFolder.FetchProfileItem.UID);
            for (int from = 0; from < hits.length; from += HITS_PER_REQUEST) {
                in.fetch(Arrays.copyOfRange(hits, from, Math.min(hits.length, from + HITS_PER_REQUEST)), profile);
            }
            List<ImapMessage> copies = new ArrayList<>();
            for (Message hit : hits) {
                String[] ids = hit.getHeader("Message-ID");
                if (ids != null && Arrays.stream(ids).anyMatch(id -> id != null && id.strip().equalsIgnoreCase(messageId))) {
                    copies.add(new ImapMessage((IMAPMessage) hit, in.getUID(hit), in.getUIDValidity(), in.getFullName()));
                }
            }
            return copies;
        }

        /** The message at {@code sourceRef}, null when that is not in this folder. */
        private static Message preferred(IMAPFolder in, String sourceRef) throws MessagingException {
            String prefix = ImapMessage.sourcePrefix(in.getFullName(), in.getUIDValidity());
            if (sourceRef == null || !sourceRef.startsWith(prefix)) {
                return null;
            }
            try {
                return in.getMessageByUID(Long.parseLong(sourceRef.substring(prefix.length())));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        /** Whether the copy the caller asked for is among the candidates. */
        private static boolean isSettled(List<FoundMessage> candidates, String preferredSourceRef, String expectedSha256) {
            return expectedSha256 != null
                    ? candidates.stream().anyMatch(c -> expectedSha256.equalsIgnoreCase(c.sha256()))
                    : !candidates.isEmpty()
                            && (preferredSourceRef == null || candidates.stream().anyMatch(c -> preferredSourceRef.equals(c.sourceRef())));
        }

        /** How many messages of the largest size allowed one search reads. */
        static final int MAX_FULL_COPIES_FETCHED = 8;

        /** Most messages one search fetches, however small they are. */
        static final int MAX_COPIES_FETCHED = 200;

        /** Most hits of one search whose Message-ID and size are asked for. */
        static final int MAX_HITS_READ = 1_000;

        private static final int HITS_PER_REQUEST = 100;

        /**
         * When the scan can stop: at the first message when the caller named no mail;
         * at the one whose content hash is the one asked for; else at the one whose
         * source reference is.
         */
        static Predicate<FoundMessage> stopAt(String preferredSourceRef, String expectedSha256) {
            if (expectedSha256 != null) {
                return m -> expectedSha256.equalsIgnoreCase(m.sha256());
            }
            if (preferredSourceRef != null) {
                return m -> preferredSourceRef.equals(m.sourceRef());
            }
            return m -> true;
        }

        @Override
        public void close() {
            try {
                if (folder.isOpen()) {
                    // false: never expunge — EDDI deletes nothing, and an expunge would also
                    // remove whatever a person had marked deleted.
                    folder.close(false);
                }
            } catch (MessagingException e) {
                LOGGER.debugf("Closing the IMAP folder failed: %s", e.getMessage());
            }
            closeQuietly(store);
        }
    }

    static final class ImapMessage implements MailboxMessage {
        final IMAPMessage message;
        private final long uid;
        private final long uidValidity;
        private final String folderName;

        ImapMessage(IMAPMessage message, long uid, long uidValidity, String folderName) {
            this.message = message;
            this.uid = uid;
            this.uidValidity = uidValidity;
            this.folderName = folderName;
        }

        @Override
        public long uid() {
            return uid;
        }

        @Override
        public String envelopeMessageId() {
            try {
                return message.getMessageID();
            } catch (MessagingException e) {
                return null;
            }
        }

        @Override
        public long size() {
            try {
                return message.getSizeLong();
            } catch (MessagingException e) {
                return -1;
            }
        }

        @Override
        public Instant internalDate() {
            try {
                return message.getReceivedDate() == null ? null : message.getReceivedDate().toInstant();
            } catch (MessagingException e) {
                return null;
            }
        }

        @Override
        public boolean alreadyProcessed() {
            try {
                Flags flags = message.getFlags();
                return flags != null && Arrays.asList(flags.getUserFlags()).contains(PROCESSED_KEYWORD);
            } catch (MessagingException e) {
                return false;
            }
        }

        @Override
        public String sourceRef() {
            return sourcePrefix(folderName, uidValidity) + uid;
        }

        static String sourcePrefix(String folderName, long uidValidity) {
            return "imap:" + folderName + ":" + uidValidity + ":";
        }

        @Override
        public byte[] fetchRaw(long maxBytes) throws MailboxException {
            BoundedBuffer buffer = new BoundedBuffer(maxBytes);
            try {
                message.writeTo(buffer);
                return buffer.toByteArray();
            } catch (TooLarge e) {
                throw new MailboxException(MailboxException.Category.TOO_LARGE, "The message is larger than " + maxBytes + " bytes.", e);
            } catch (IOException | MessagingException e) {
                throw new MailboxException(MailboxException.Category.FETCH, "Fetching the message failed: " + rootMessage(e), e);
            }
        }
    }

    private static final class TooLarge extends IOException {
        TooLarge() {
            super("over the size limit");
        }
    }

    /** Collects at most {@code max} bytes and refuses the rest. */
    private static final class BoundedBuffer extends OutputStream {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final long max;

        BoundedBuffer(long max) {
            this.max = max;
        }

        @Override
        public void write(int b) throws IOException {
            if (bytes.size() + 1L > max) {
                throw new TooLarge();
            }
            bytes.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (bytes.size() + (long) len > max) {
                throw new TooLarge();
            }
            bytes.write(b, off, len);
        }

        byte[] toByteArray() {
            return bytes.toByteArray();
        }
    }
}
