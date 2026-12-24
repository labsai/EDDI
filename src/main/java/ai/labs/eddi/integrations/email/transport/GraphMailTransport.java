/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.integrations.email.EmailSmimeSigning;
import ai.labs.eddi.integrations.microsoft.graph.GraphCall;
import ai.labs.eddi.integrations.microsoft.graph.GraphClient;
import ai.labs.eddi.integrations.microsoft.graph.GraphException;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.InternetHeaders;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * A mailbox over Microsoft Graph (email plan Phase 4, integrations plan §10):
 * the same mailbox an IMAP integration would read, through the Graph API with
 * an app-only token, so it works where IMAP or SMTP AUTH is switched off.
 * <ul>
 * <li><b>Inbound</b> is message delta on the polled folder,
 * {@code changeType=created}, started with {@code receivedDateTime ge <now>} so
 * connecting a full mailbox processes no old mail (message delta has no
 * "latest" token). {@code @removed} entries (EDDI's own move, a deletion) are
 * skipped; an item Graph lists again is deduplicated by the message ledger. A
 * token Graph no longer accepts ({@code 410}, {@code resyncRequired},
 * {@code syncStateNotFound}) restarts the chain from the cursor's floor with
 * {@code cursorReset}.</li>
 * <li><b>Every request</b> sends {@code Prefer: IdType="ImmutableId"}: moving a
 * processed message would otherwise change its id.</li>
 * <li><b>The raw message</b> is {@code GET /messages/{id}/$value}. Exchange
 * generates that MIME on request; whether it is byte-faithful enough for DKIM
 * verification has not been tested against a real tenant.</li>
 * <li><b>Processed mail is moved</b> ({@code move:<folder>}, the only
 * {@code processedAction} a Graph integration accepts). Never deleted, never
 * marked as read, never flagged.</li>
 * <li><b>Replies</b> are MIME {@code sendMail}, base64 as {@code text/plain},
 * from the polled mailbox. The rendered MIME must name exactly the one
 * recipient in To, Cc and Bcc together, since Graph delivers to the MIME
 * headers.</li>
 * </ul>
 * Credentials: an {@code OAUTH2_CLIENT_CREDENTIALS} connection to Graph
 * (certificate or client secret) whose {@code baseUrlAllowlist} names the Graph
 * origin; scope it to the mailbox with Exchange RBAC for Applications
 * ({@code docs/email-providers.md}).
 */
@ApplicationScoped
public class GraphMailTransport implements MailTransport {

    private static final Logger LOGGER = Logger.getLogger(GraphMailTransport.class);
    private static final String NOT_LISTED = "Email integration %s: not listing mail received before %s (the listing should reach back to %s): "
            + "the ledger may have forgotten it, and it could run twice. Such mail still in the folder is not processed";

    /** Sent on every request: ids survive a move. */
    static final String PREFER_IMMUTABLE_ID = "IdType=\"ImmutableId\"";
    /** Messages per delta page. */
    static final int PAGE_SIZE = 50;
    /** Delta pages one listing follows at most. */
    static final int MAX_PAGES_PER_LISTING = 5;
    /**
     * How far a new delta chain reaches back at most. Never beyond the ledger's
     * retention ({@link #known}), or a message that could not be moved would run
     * again.
     */
    static final Duration RENEWAL_OVERLAP = Duration.ofDays(7);
    /** {@code sendMail} takes a request of at most 4 MB. */
    static final int MAX_SEND_BASE64_BYTES = 4 * 1024 * 1024;
    /** The ledger's sourceRef column holds this many characters. */
    static final int MAX_SOURCE_REF = 255;
    /** Graph's well-known folder names a {@code folder} setting may use. */
    static final Set<String> WELL_KNOWN_FOLDERS = Set.of("inbox", "archive", "junkemail", "deleteditems", "drafts", "sentitems", "outbox");

    private final GraphClient graph;
    private final Supplier<Instant> clock;

    @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d")
    Duration ledgerRetention = Duration.ofDays(30);

    /**
     * Signs outgoing mail as {@code emailControl.smime} says. Field-injected so the
     * test constructor stays as it is; without it mail goes out unsigned, except
     * under {@code sign: required}, where nothing is sent.
     */
    @Inject
    Instance<EmailSmimeSigning> smimeSigning;

    @Inject
    public GraphMailTransport(GraphClient graph) {
        this(graph, Instant::now);
    }

    /** For tests: a fixed clock. */
    GraphMailTransport(GraphClient graph, Supplier<Instant> clock) {
        this.graph = graph;
        this.clock = clock;
    }

    @Override
    public String id() {
        return EmailChannelSettings.TRANSPORT_GRAPH;
    }

    /** The origin the connection's {@code baseUrlAllowlist} has to name. */
    public URI graphOrigin() {
        return graph.origin();
    }

    /** The calls of one integration: app-only, one concurrency key per mailbox. */
    static GraphCall call(EmailChannelSettings settings, String operation) {
        return GraphCall.service(settings.connection(), settings.graphMailbox(), operation).withHeader("Prefer", PREFER_IMMUTABLE_ID);
    }

    static String mailboxPath(EmailChannelSettings settings) {
        return "/users/" + GraphClient.segment(settings.graphMailbox());
    }

    @Override
    public MailboxSession open(String integrationId, EmailChannelSettings settings) throws MailboxException {
        String folderId;
        try {
            folderId = resolveFolder(settings, settings.folder(), false).orElseThrow(() -> new MailboxException(MailboxException.Category.FOLDER,
                    "The folder '" + settings.folder() + "' does not exist in the mailbox.", null));
        } catch (GraphException e) {
            throw mailboxFailure(e, MailboxException.Category.FOLDER, "Opening the folder '" + settings.folder() + "'");
        }
        return new GraphMailboxSession(integrationId, settings, folderId);
    }

    /**
     * Save-time check: the connection's app can read the configured folder of the
     * configured mailbox.
     *
     * @return why not, or empty when it can
     */
    public Optional<String> checkReadable(EmailChannelSettings settings) {
        try {
            if (resolveFolder(settings, settings.folder(), false).isEmpty()) {
                return Optional.of("The folder '" + settings.folder() + "' does not exist in mailbox " + settings.graphMailbox() + ".");
            }
            return Optional.empty();
        } catch (GraphException e) {
            return Optional.of(switch (e.kind()) {
                case FORBIDDEN -> "The app of connection '" + settings.connection() + "' may not read mailbox " + settings.graphMailbox()
                        + " (403). Grant it 'Application Mail.ReadWrite' (and 'Application Mail.Send' for replies) scoped to this mailbox; "
                        + "role changes take up to 2 hours to apply.";
                case NOT_FOUND -> "Mailbox " + settings.graphMailbox() + " was not found in the tenant (404).";
                case UNAUTHORIZED -> "Graph refused the token of connection '" + settings.connection() + "' (401).";
                default -> "Could not read mailbox " + settings.graphMailbox() + ": " + e.getMessage();
            });
        }
    }

    /** What the canary read showed. */
    public enum CanaryResult {
        /** Refused (403): the grant is scoped, as it should be. */
        REFUSED,
        /** Readable: the grant is not scoped to the integration's mailbox. */
        READABLE,
        /** Neither (404, an outage): the scoping was not tested. */
        UNCHECKED
    }

    /**
     * Tries to read {@code settings.canaryMailbox()}, which the app must not be
     * able to read (integrations plan §10). Only a 403 proves the scoping.
     */
    public CanaryResult checkCanary(EmailChannelSettings settings) {
        if (settings.canaryMailbox() == null) {
            return CanaryResult.UNCHECKED;
        }
        GraphCall canary = GraphCall.service(settings.connection(), settings.canaryMailbox(), "mail.canary").withHeader("Prefer",
                PREFER_IMMUTABLE_ID);
        try {
            graph.getJson(canary, "/users/" + GraphClient.segment(settings.canaryMailbox()) + "/mailFolders/inbox?$select=id");
            return CanaryResult.READABLE;
        } catch (GraphException e) {
            return e.kind() == GraphException.Kind.FORBIDDEN ? CanaryResult.REFUSED : CanaryResult.UNCHECKED;
        }
    }

    /**
     * A folder id from a well-known name ({@code INBOX}, {@code archive}, …) or a
     * display-name path ({@code Support/Processed}), optionally creating the
     * missing segments. A path's first segment may be a well-known name
     * ({@code Inbox/Support}), so it resolves whatever the mailbox's language calls
     * the Inbox.
     */
    Optional<String> resolveFolder(EmailChannelSettings settings, String folder, boolean create) throws GraphException {
        String base = mailboxPath(settings) + "/mailFolders";
        String parentId = null;
        boolean first = true;
        for (String segment : folder.split("/")) {
            String name = segment.strip();
            if (name.isEmpty()) {
                continue;
            }
            String wellKnown = name.toLowerCase(Locale.ROOT);
            if (first && WELL_KNOWN_FOLDERS.contains(wellKnown)) {
                first = false;
                parentId = text(graph.getJson(call(settings, "mail.folder"), base + "/" + wellKnown + "?$select=id"), "id");
                if (parentId == null) {
                    return Optional.empty();
                }
                continue;
            }
            first = false;
            String collection = parentId == null ? base : base + "/" + GraphClient.segment(parentId) + "/childFolders";
            String filter = "displayName eq '" + name.replace("'", "''") + "'";
            JsonNode found = graph.getJson(call(settings, "mail.folder"),
                    collection + "?$filter=" + GraphClient.query(filter) + "&$select=id,displayName&$top=10");
            String id = null;
            for (JsonNode candidate : found == null ? List.<JsonNode>of() : iterable(found.path("value"))) {
                if (name.equalsIgnoreCase(text(candidate, "displayName"))) {
                    id = text(candidate, "id");
                    break;
                }
            }
            if (id == null) {
                if (!create) {
                    return Optional.empty();
                }
                JsonNode created = graph.postJson(call(settings, "mail.folder.create"), collection, Map.of("displayName", name));
                id = text(created, "id");
                if (id == null) {
                    return Optional.empty();
                }
            }
            parentId = id;
        }
        return Optional.ofNullable(parentId);
    }

    @Override
    public String send(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        return sendMail(integrationId, settings, mime, recipient).providerResponse();
    }

    @Override
    public String send(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients) throws MailSendException {
        return sendMail(integrationId, settings, mime, envelopeRecipients).providerResponse();
    }

    @Override
    public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        return sendMail(integrationId, settings, mime, recipient == null ? List.of() : List.of(recipient));
    }

    /**
     * Signs (as {@code emailControl.smime} says, right before submission, exactly
     * as the IMAP transport does), checks that the MIME names exactly
     * {@code envelopeRecipients} — its {@code To}, then any {@code Cc} a thread
     * audience allowed — and posts it to {@code sendMail}.
     */
    @Override
    public Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients)
            throws MailSendException {
        if (settings == null || !settings.replies()) {
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true,
                    "Email integration " + integrationId + " is not in conversation mode and never sends mail.", null);
        }
        EmailSmimeSigning.Prepared prepared;
        if (smimeSigning != null && smimeSigning.isResolvable()) {
            prepared = smimeSigning.get().prepare(integrationId, settings, mime);
        } else if (settings.smimeSign() == EmailControl.SignMode.REQUIRED) {
            throw new MailSendException(MailSendException.Category.SIGNING, false,
                    "smime_unavailable: S/MIME signing is not available on this node, and emailControl.smime.sign is required.", null);
        } else {
            prepared = new EmailSmimeSigning.Prepared(mime, false);
        }
        requireOnlyRecipients(prepared.mime(), envelopeRecipients);
        String body = Base64.getEncoder().encodeToString(prepared.mime());
        if (body.length() > MAX_SEND_BASE64_BYTES) {
            throw new MailSendException(MailSendException.Category.REJECTED, true,
                    "The reply is larger than Graph sendMail accepts (4 MB base64).", null);
        }
        try {
            int status = graph.postText(call(settings, "mail.send"), mailboxPath(settings) + "/sendMail", body, "text/plain");
            return new Sent("graph " + status, prepared.signed());
        } catch (GraphException e) {
            throw sendFailure(e);
        }
    }

    /**
     * Graph delivers to the recipients the MIME names, not to an envelope, so the
     * MIME's {@code To}, {@code Cc} and {@code Bcc} together must name exactly
     * {@code envelopeRecipients}, each once: the reply sender's envelope is the
     * only list of who may get it.
     */
    static void requireOnlyRecipients(byte[] mime, List<String> envelopeRecipients) throws MailSendException {
        List<String> named = new ArrayList<>();
        try {
            InternetHeaders headers = new InternetHeaders(new ByteArrayInputStream(mime));
            for (String name : List.of("To", "Cc", "Bcc")) {
                String[] values = headers.getHeader(name);
                if (values == null) {
                    continue;
                }
                for (String value : values) {
                    for (InternetAddress address : InternetAddress.parseHeader(value, false)) {
                        named.add(address.getAddress() == null ? "" : address.getAddress().toLowerCase(Locale.ROOT));
                    }
                }
            }
        } catch (AddressException e) {
            throw new MailSendException(MailSendException.Category.REJECTED, true, "The reply's recipient headers do not parse.", e);
        } catch (MessagingException e) {
            throw new MailSendException(MailSendException.Category.REJECTED, true, "The reply's headers do not parse.", e);
        }
        Set<String> expected = new LinkedHashSet<>();
        for (String recipient : envelopeRecipients == null ? List.<String>of() : envelopeRecipients) {
            if (recipient != null && !recipient.isBlank()) {
                expected.add(recipient.strip().toLowerCase(Locale.ROOT));
            }
        }
        if (expected.isEmpty() || named.size() != expected.size() || !expected.equals(new LinkedHashSet<>(named))) {
            throw new MailSendException(MailSendException.Category.REJECTED, true, "A Graph reply must name exactly its "
                    + expected.size() + " recipient(s) in To, Cc and Bcc; it names " + named.size() + " address(es).", null);
        }
    }

    private static MailSendException sendFailure(GraphException e) {
        return switch (e.kind()) {
            case CREDENTIAL, UNAUTHORIZED, FORBIDDEN -> new MailSendException(MailSendException.Category.AUTHENTICATION, false,
                    "Graph refused to send: " + e.getMessage(), e);
            // Retried, not permanent: OutboundHttp reports a host that does not resolve (a
            // DNS blip) as a
            // policy refusal too, and the Graph host is the operator's configuration, not
            // the author's.
            case POLICY -> new MailSendException(MailSendException.Category.SOCKET_POLICY, false, e.getMessage(), e);
            case BAD_REQUEST, NOT_FOUND, TOO_LARGE -> new MailSendException(MailSendException.Category.REJECTED, true,
                    "Graph rejected the reply: " + e.getMessage(), e);
            case TRANSPORT -> new MailSendException(MailSendException.Category.CONNECT, false, e.getMessage(), e);
            case THROTTLED -> new MailSendException(MailSendException.Category.OTHER, false, e.getMessage(), e)
                    .withRetryAfter(e.retryAfter() == null ? Duration.ZERO : e.retryAfter());
            default -> new MailSendException(MailSendException.Category.OTHER, false, e.getMessage(), e);
        };
    }

    static MailboxException mailboxFailure(GraphException e, MailboxException.Category notFound, String what) {
        MailboxException.Category category = switch (e.kind()) {
            case CREDENTIAL -> MailboxException.Category.CREDENTIAL;
            case UNAUTHORIZED, FORBIDDEN -> MailboxException.Category.AUTHENTICATION;
            case POLICY -> MailboxException.Category.POLICY;
            case NOT_FOUND -> notFound;
            case TOO_LARGE -> MailboxException.Category.TOO_LARGE;
            default -> MailboxException.Category.CONNECTION;
        };
        return new MailboxException(category, what + " failed: " + e.getMessage(), e);
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static Iterable<JsonNode> iterable(JsonNode array) {
        return array.isArray() ? array : List.of();
    }

    /** A message from a delta page. */
    record Listed(String id, String internetMessageId, Instant received) {
    }

    /** One open folder of one mailbox. Holds no connection. */
    final class GraphMailboxSession implements MailboxSession {
        private final String integrationId;
        private final EmailChannelSettings settings;
        private final String folderId;
        private String moveTargetId;
        private String heldTargetId;

        GraphMailboxSession(String integrationId, EmailChannelSettings settings, String folderId) {
            this.integrationId = integrationId;
            this.settings = settings;
            this.folderId = folderId;
        }

        @Override
        public MailboxCursor startCursor() throws MailboxException {
            return GraphCursor.start(settings.graphMailbox(), folderId, clock.get().truncatedTo(ChronoUnit.SECONDS)).toMailboxCursor();
        }

        @Override
        public Batch messagesAfter(MailboxCursor cursor, int max) throws MailboxException {
            Optional<GraphCursor> parsed = GraphCursor.parse(cursor);
            boolean reset = false;
            GraphCursor current;
            if (parsed.isPresent() && parsed.get().mailbox().equals(settings.graphMailbox()) && parsed.get().folderId().equals(folderId)) {
                current = parsed.get();
            } else {
                // Another transport's cursor, another mailbox or a rebuilt folder: start over.
                // Only this mailbox's own floor is kept (a rebuilt folder); anything else
                // rescans
                // the last day, which the poller's "older than the integration" rule and the
                // ledger keep safe.
                long floor = parsed.filter(p -> p.mailbox().equals(settings.graphMailbox()))
                        .map(GraphCursor::floor)
                        .orElse(clock.get().minus(1, ChronoUnit.DAYS).getEpochSecond());
                current = new GraphCursor(settings.graphMailbox(), folderId, floor, Set.of(), null, 0, 0, -1, 0);
                reset = true;
            }
            try {
                return list(current, cursor, Math.max(1, max), reset);
            } catch (GraphException e) {
                // No expiry signal for a message delta token is documented: besides 410 and the
                // resync codes, a 400 on a stored link (never on the initial request, which
                // EDDI
                // builds) is taken as a link Graph no longer accepts, or the poll would fail on
                // the same link forever.
                boolean staleLink = e.kind() == GraphException.Kind.CURSOR_INVALID
                        || (e.kind() == GraphException.Kind.BAD_REQUEST && current.link() != null);
                if (!staleLink || (current.link() == null && current.settled().isEmpty())) {
                    throw mailboxFailure(e, MailboxException.Category.FOLDER, "Listing the folder");
                }
                LOGGER.infof("Email integration %s: Graph no longer accepts the delta token (%s); restarting from the cursor's floor",
                        sanitize(integrationId), sanitize(e.graphCode() == null ? Integer.toString(e.status()) : e.graphCode()));
                GraphCursor restart = current.restarted();
                try {
                    return list(restart, restart.toMailboxCursor(), Math.max(1, max), true);
                } catch (GraphException again) {
                    throw mailboxFailure(again, MailboxException.Category.FOLDER, "Listing the folder");
                }
            }
        }

        private Batch list(GraphCursor from, MailboxCursor asked, int max, boolean reset) throws GraphException, MailboxException {
            List<Entry> entries = new ArrayList<>();
            GraphCursor position = from;
            MailboxCursor start = reset ? from.toMailboxCursor() : asked;
            MailboxCursor end = start;
            for (int page = 0; page < MAX_PAGES_PER_LISTING && entries.size() < max; page++) {
                if (position.link() == null) {
                    position = withinLedger(position);
                }
                String request = position.link() != null ? position.link() : initialRequest(position);
                Instant asOf = clock.get();
                JsonNode body;
                try {
                    body = graph.getJson(
                            call(settings, "mail.delta").withHeader("Prefer", PREFER_IMMUTABLE_ID + ", odata.maxpagesize=" + PAGE_SIZE),
                            request);
                } catch (GraphException e) {
                    if (page > 0 && e.kind() == GraphException.Kind.BAD_REQUEST) {
                        // A link Graph handed back in this very listing, not a stored one: not stale.
                        throw mailboxFailure(e, MailboxException.Category.FOLDER, "Listing the folder");
                    }
                    throw e;
                }
                String nextLink = text(body, "@odata.nextLink");
                String deltaLink = text(body, "@odata.deltaLink");
                String following = nextLink != null ? nextLink : deltaLink;
                if (following == null) {
                    throw new MailboxException(MailboxException.Category.CONNECTION, "Graph returned a delta page without a next or delta link.",
                            null);
                }
                // What an earlier poll settled of this very page is skipped, by key: the page
                // may come back in another order, or with other messages, and none is lost.
                Set<String> done = new LinkedHashSet<>(position.settled());
                GraphCursor after = position.counting(body.path("value").size()).at(following, Set.of());
                if (nextLink == null) {
                    after = after.atEnd(asOf);
                    if (after.dueForRenewal(asOf)) {
                        after = renewed(after, position.endedAt(), asOf);
                    }
                }
                List<Listed> listed = listed(body).stream().filter(l -> !done.contains(GraphCursor.key(l.id()))).toList();
                // This page's own link: what a stop inside the page keeps.
                String pageLink = position.link();
                for (int i = 0; i < listed.size(); i++) {
                    Listed message = listed.get(i);
                    boolean lastOfPage = i == listed.size() - 1;
                    done.add(GraphCursor.key(message.id()));
                    GraphCursor settles = lastOfPage ? after : position.at(pageLink, done);
                    entries.add(new Entry(new GraphMessage(settings, message), settles.toMailboxCursor()));
                    if (entries.size() >= max && !lastOfPage) {
                        return new Batch(entries, start, settles.toMailboxCursor(), reset);
                    }
                }
                position = after;
                end = position.toMailboxCursor();
                if (nextLink == null) {
                    // A delta link: this round is done until new mail arrives.
                    break;
                }
            }
            return new Batch(entries, start, end, reset);
        }

        /**
         * The chain that follows one which has caught up after many messages. Microsoft
         * caps a filtered delta at 5,000 messages without saying whether per round or
         * per chain; under the second reading an old chain would go silent for good.
         * The new chain reaches {@link #RENEWAL_OVERLAP} back, not just to
         * {@code asOf}: a message released from quarantine or moved into the folder
         * keeps its old received time. What was processed has been moved away, and the
         * ledger deduplicates the rest. After a pause in polling the reach counts from
         * {@code endedBefore}, the last time the old chain was at its end: the round
         * that ended the pause may have been cut short.
         * <p>
         * A chain that reached the cap before it caught up (a long outage) may have
         * been cut short. The same floor then lists what has not been moved yet, as far
         * back as the ledger remembers.
         */
        private GraphCursor renewed(GraphCursor chain, long endedBefore, Instant asOf) {
            if (!chain.cutShort()) {
                Instant complete = endedBefore == 0 ? asOf : Instant.ofEpochSecond(endedBefore);
                Instant oldest = asOf.minus(known());
                if (complete.isBefore(oldest)) {
                    // The round that ended the pause may have left mail out from before that.
                    LOGGER.warnf(NOT_LISTED, sanitize(integrationId), oldest, complete);
                }
                long reach = Math.max(complete.minus(RENEWAL_OVERLAP).getEpochSecond(), oldest.getEpochSecond());
                return chain.renewed(Math.max(chain.floor(), reach), asOf);
            }
            long floor = Math.max(chain.floor(), asOf.minus(known()).getEpochSecond());
            LOGGER.warnf("Email integration %s: one Graph delta returned %d messages, the most Microsoft documents; listing again from %s for "
                    + "any it left out", sanitize(integrationId), chain.listed(), Instant.ofEpochSecond(floor));
            return chain.renewed(floor, asOf);
        }

        /**
         * The floor of a chain that is about to be listed from its start, raised to
         * what the ledger still knows: a renewal or a reset may run long after the
         * floor was chosen, and a message the ledger forgot would run again. Older mail
         * stays in the folder, unprocessed.
         */
        private GraphCursor withinLedger(GraphCursor chain) {
            // Cut only what is older than the retention itself: a floor set to the window
            // a poll ago is a moment older than the window now, and nothing is forgotten.
            Instant now = clock.get().truncatedTo(ChronoUnit.SECONDS);
            if (chain.floor() >= now.minus(retention()).getEpochSecond()) {
                return chain;
            }
            Instant oldest = now.minus(known());
            LOGGER.warnf(NOT_LISTED, sanitize(integrationId), oldest, Instant.ofEpochSecond(chain.floor()));
            return chain.floored(oldest.getEpochSecond());
        }

        /** The ledger's retention: zero or negative means the default, as there. */
        private Duration retention() {
            return ledgerRetention == null || !ledgerRetention.isPositive() ? Duration.ofDays(30) : ledgerRetention;
        }

        /** How long the ledger surely still knows a processed message. */
        private Duration known() {
            Duration retention = retention();
            Duration known = retention.minusDays(1);
            known = known.compareTo(Duration.ofHours(1)) < 0 ? Duration.ofHours(1) : known;
            return known.compareTo(retention) > 0 ? retention : known;
        }

        private String initialRequest(GraphCursor position) {
            String since = Instant.ofEpochSecond(position.floor()).toString();
            return mailboxPath(settings) + "/mailFolders/" + GraphClient.segment(position.folderId()) + "/messages/delta?changeType=created"
                    + "&$filter=" + GraphClient.query("receivedDateTime ge " + since) + "&$select=id,internetMessageId,receivedDateTime";
        }

        /**
         * The page's messages, {@code @removed} entries dropped, in a stable order
         * (Graph does not order a delta page).
         */
        private List<Listed> listed(JsonNode body) {
            List<Listed> listed = new ArrayList<>();
            for (JsonNode item : iterable(body.path("value"))) {
                String id = text(item, "id");
                if (id == null || item.has("@removed")) {
                    continue;
                }
                listed.add(new Listed(id, text(item, "internetMessageId"), instant(text(item, "receivedDateTime"))));
            }
            listed.sort(Comparator.comparing((Listed l) -> l.received() == null ? Instant.MIN : l.received()).thenComparing(Listed::id));
            return listed;
        }

        @Override
        public MarkResult markProcessed(MailboxMessage message, EmailChannelSettings markSettings) throws MailboxException {
            if (!markSettings.movesProcessed()) {
                return MarkResult.NOTHING;
            }
            if (moveTargetId == null) {
                moveTargetId = createdFolder(markSettings, markSettings.moveToFolder());
            }
            return move(message, markSettings, moveTargetId, "Moving a processed message");
        }

        /**
         * Held for review (email channel v3 plan §7.2): moved to the Held folder
         * ({@link EmailChannelSettings#heldFolder()}, created when missing) rather than
         * the processed one, so a reviewer sees what waits and a release finds it
         * there.
         */
        @Override
        public MarkResult markHeld(MailboxMessage message, EmailChannelSettings markSettings) throws MailboxException {
            if (!markSettings.movesProcessed()) {
                return MarkResult.NOTHING;
            }
            if (heldTargetId == null) {
                heldTargetId = createdFolder(markSettings, markSettings.heldFolder());
            }
            return move(message, markSettings, heldTargetId, "Moving a held message");
        }

        private String createdFolder(EmailChannelSettings markSettings, String name) throws MailboxException {
            try {
                return resolveFolder(markSettings, name, true)
                        .orElseThrow(() -> new MailboxException(MailboxException.Category.FOLDER, "The folder '" + name + "' could not be created.",
                                null));
            } catch (GraphException e) {
                throw mailboxFailure(e, MailboxException.Category.FOLDER, "Creating the folder '" + name + "'");
            }
        }

        private MarkResult move(MailboxMessage message, EmailChannelSettings markSettings, String targetId, String what) throws MailboxException {
            String id = ((GraphMessage) message).listed.id();
            try {
                graph.postJson(call(markSettings, "mail.move"), mailboxPath(markSettings) + "/messages/" + GraphClient.segment(id) + "/move",
                        Map.of("destinationId", targetId));
                return MarkResult.MOVED;
            } catch (GraphException e) {
                throw mailboxFailure(e, MailboxException.Category.FETCH, what);
            }
        }

        @Override
        public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings findSettings, long maxBytes) throws MailboxException {
            return findByMessageId(messageId, findSettings, maxBytes, null, null);
        }

        /**
         * The message a release or a retry asks for. First by its Graph id, when
         * {@code preferredSourceRef} carries one: ids are immutable, so the mail is
         * found wherever it was moved, and only if its Message-ID is the one asked for.
         * Else (or when that copy does not hash to {@code expectedSha256}) by
         * Message-ID in the polled folder, then the processed and the Held folder,
         * stopping once the copy asked for is in hand. A Message-ID is the sender's to
         * choose, so several mails can carry it: {@link FoundMessage#choose} takes the
         * one hashing to {@code expectedSha256}, else the one at
         * {@code preferredSourceRef}, else the first, and the caller compares the hash
         * again.
         */
        @Override
        public Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings findSettings, long maxBytes, String preferredSourceRef,
                                                      String expectedSha256)
                throws MailboxException {
            if (messageId == null || messageId.isBlank()) {
                return Optional.empty();
            }
            Search search = new Search(messageId.strip(), maxBytes, preferredSourceRef, expectedSha256);
            try {
                search.byGraphId();
                if (!search.settled()) {
                    search.inFolder(folderId);
                }
                if (!search.settled() && findSettings.movesProcessed()) {
                    for (String name : new LinkedHashSet<>(List.of(findSettings.moveToFolder(), findSettings.heldFolder()))) {
                        Optional<String> id = knownFolder(findSettings, name);
                        if (id.isPresent()) {
                            search.inFolder(id.get());
                        }
                        if (search.settled()) {
                            break;
                        }
                    }
                }
            } catch (GraphException e) {
                throw mailboxFailure(e, MailboxException.Category.FETCH, "Searching the mailbox");
            }
            if (search.truncated && !search.settled()) {
                // The fetch budget ran out before the copy asked for was seen: that says
                // nothing about whether it exists, so it is not reported as absent.
                throw new MailboxException(MailboxException.Category.INCOMPLETE,
                        "The search for the message stopped at " + MAX_EXACT_HITS_FETCHED + " copies of its Message-ID.", null);
            }
            Optional<FoundMessage> chosen = FoundMessage.choose(search.candidates, preferredSourceRef, expectedSha256);
            if (chosen.isEmpty() && search.oversized != null) {
                // Nothing else matched: the oversized one may be the mail asked for.
                throw search.oversized;
            }
            return chosen;
        }

        /** The processed or Held folder's id, never creating it. */
        private Optional<String> knownFolder(EmailChannelSettings findSettings, String name) throws GraphException {
            if (name.equals(findSettings.moveToFolder()) && moveTargetId != null) {
                return Optional.of(moveTargetId);
            }
            if (name.equals(findSettings.heldFolder()) && heldTargetId != null) {
                return Optional.of(heldTargetId);
            }
            return resolveFolder(findSettings, name, false);
        }

        /** One lookup's candidates and its fetch budget. */
        private final class Search {
            private final String messageId;
            private final long maxBytes;
            private final String preferredSourceRef;
            private final String expectedSha256;
            final List<FoundMessage> candidates = new ArrayList<>();
            MailboxException oversized;
            boolean truncated;
            private int fetched;

            Search(String messageId, long maxBytes, String preferredSourceRef, String expectedSha256) {
                this.messageId = messageId;
                this.maxBytes = maxBytes;
                this.preferredSourceRef = preferredSourceRef;
                this.expectedSha256 = expectedSha256;
            }

            /** Whether the copy asked for is among the candidates. */
            boolean settled() {
                return expectedSha256 != null
                        ? candidates.stream().anyMatch(c -> expectedSha256.equalsIgnoreCase(c.sha256()))
                        : !candidates.isEmpty()
                                && (preferredSourceRef == null || candidates.stream().anyMatch(c -> preferredSourceRef.equals(c.sourceRef())));
            }

            /**
             * {@code graph:<id>} names the message itself; a hashed ref
             * ({@code graph:sha256:…}) or another transport's does not.
             */
            void byGraphId() throws GraphException {
                if (preferredSourceRef == null || !preferredSourceRef.startsWith("graph:") || preferredSourceRef.startsWith("graph:sha256:")) {
                    return;
                }
                String id = preferredSourceRef.substring("graph:".length());
                if (id.isBlank()) {
                    return;
                }
                JsonNode item;
                try {
                    item = graph.getJson(call(settings, "mail.get"), mailboxPath(settings) + "/messages/" + GraphClient.segment(id)
                            + "?$select=id,internetMessageId,receivedDateTime");
                } catch (GraphException e) {
                    if (e.kind() != GraphException.Kind.NOT_FOUND && e.kind() != GraphException.Kind.BAD_REQUEST) {
                        throw e;
                    }
                    // Gone, or an id Graph no longer accepts: the Message-ID search below
                    // decides.
                    return;
                }
                // The same property the search compares, and the received time the
                // authenticator reads.
                String candidate = text(item, "internetMessageId");
                if (candidate == null || !candidate.strip().equalsIgnoreCase(messageId)) {
                    return;
                }
                fetch(new Listed(id, candidate, instant(text(item, "receivedDateTime"))));
            }

            /** {@code internetMessageId eq '<id>'}, then an exact comparison. */
            void inFolder(String inFolder) throws GraphException, MailboxException {
                String filter = "internetMessageId eq '" + messageId.replace("'", "''") + "'";
                JsonNode body = graph.getJson(call(settings, "mail.find"), mailboxPath(settings) + "/mailFolders/" + GraphClient.segment(inFolder)
                        + "/messages?$filter=" + GraphClient.query(filter) + "&$select=id,internetMessageId,receivedDateTime&$top="
                        + (MAX_EXACT_HITS_FETCHED + 1));
                for (JsonNode item : body == null ? List.<JsonNode>of() : iterable(body.path("value"))) {
                    String candidate = text(item, "internetMessageId");
                    String id = text(item, "id");
                    if (id == null || candidate == null || !candidate.strip().equalsIgnoreCase(messageId)) {
                        continue;
                    }
                    if (candidates.stream().anyMatch(c -> sourceRefOf(id).equals(c.sourceRef()))) {
                        continue;
                    }
                    if (fetched >= MAX_EXACT_HITS_FETCHED) {
                        truncated = true;
                        return;
                    }
                    if (fetch(new Listed(id, candidate, instant(text(item, "receivedDateTime")))) && settled()) {
                        return;
                    }
                }
                if (body != null && text(body, "@odata.nextLink") != null && !settled()) {
                    // More copies than one page holds; the budget would have run out anyway.
                    truncated = true;
                }
            }

            /**
             * Fetches one message into the candidates; false when it is gone or too large.
             */
            private boolean fetch(Listed listed) throws GraphException {
                GraphMessage message = new GraphMessage(settings, listed);
                fetched++;
                byte[] raw;
                try {
                    raw = message.fetchRaw(maxBytes);
                } catch (MailboxException e) {
                    if (e.getCategory() == MailboxException.Category.TOO_LARGE) {
                        // An oversized twin must not hide an in-limit candidate: keep looking.
                        if (oversized == null) {
                            oversized = e;
                        }
                        return false;
                    }
                    if (e.getCategory() == MailboxException.Category.GONE) {
                        // Deleted (or never in this mailbox): as if not found.
                        return false;
                    }
                    if (e.getCause() instanceof GraphException graphFailure) {
                        throw graphFailure;
                    }
                    throw new GraphException(GraphException.Kind.TRANSPORT, e.getMessage(), e);
                }
                candidates.add(new FoundMessage(raw, listed.received(), message.sourceRef()));
                return true;
            }
        }

        @Override
        public void close() {
            // Nothing is held open between requests.
        }
    }

    /** Most exact Message-ID matches one lookup fetches (as the IMAP transport). */
    static final int MAX_EXACT_HITS_FETCHED = 8;

    private static Instant instant(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** One listed message; the body is fetched on demand. */
    final class GraphMessage implements MailboxMessage {
        private final EmailChannelSettings settings;
        final Listed listed;

        GraphMessage(EmailChannelSettings settings, Listed listed) {
            this.settings = settings;
            this.listed = listed;
        }

        @Override
        public String envelopeMessageId() {
            return listed.internetMessageId();
        }

        @Override
        public long size() {
            // Delta does not return the size; fetchRaw enforces the limit while reading.
            return -1;
        }

        @Override
        public Instant internalDate() {
            return listed.received();
        }

        @Override
        public boolean alreadyProcessed() {
            // Processed mail is moved out of the folder; there is no keyword to read.
            return false;
        }

        @Override
        public String sourceRef() {
            return sourceRefOf(listed.id());
        }

        @Override
        public byte[] fetchRaw(long maxBytes) throws MailboxException {
            try {
                return graph.getBytes(call(settings, "mail.mime"),
                        mailboxPath(settings) + "/messages/" + GraphClient.segment(listed.id()) + "/$value",
                        maxBytes);
            } catch (GraphException e) {
                // 404: deleted (hard) after it was listed. No later poll can fetch it, and a
                // deferred entry would hold the delta page, so it is settled as gone.
                throw mailboxFailure(e, MailboxException.Category.GONE, "Fetching the message");
            }
        }
    }

    /**
     * {@code graph:<immutable id>}, or {@code graph:sha256:<hex>} when that is
     * longer than the ledger column.
     */
    static String sourceRefOf(String id) {
        String plain = "graph:" + id;
        if (plain.length() <= MAX_SOURCE_REF) {
            return plain;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            return "graph:sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
