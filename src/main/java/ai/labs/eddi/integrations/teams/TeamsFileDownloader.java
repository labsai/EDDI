/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.attachments.MimeValidator;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.engine.mail.AttachmentClassifier;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Downloads the files a user sends a Teams bot in a personal chat.
 * <p>
 * Teams delivers such a file as an attachment of content type
 * {@value #FILE_DOWNLOAD_INFO} whose {@code content.downloadUrl} points into
 * the sender's OneDrive ({@code <tenant>-my.sharepoint.com}). This class
 * fetches that URL and nothing else:
 * <ul>
 * <li>only {@code https}, only a single-label host directly under
 * {@code sharepoint.com} ({@link TeamsChannelType#isSharePointHost}), no user
 * info, the default port;</li>
 * <li>the URL is used exactly as received, never re-encoded;</li>
 * <li>{@link SsrfPolicy#STRICT}, no redirects (a 3xx is a failure), the body
 * capped and refused whole when larger, never truncated;</li>
 * <li>a bearer token only when the integration's {@code fileConnection} may be
 * sent to that very host (its {@code baseUrlAllowlist}) and is the bot's own
 * certificate credential for it;</li>
 * <li>without a token only when the URL still carries a {@code tempauth}
 * parameter, which SharePoint accepts until 2027-03-01;</li>
 * <li>the URL is never logged or stored, since {@code tempauth} is itself a
 * credential; only its host is.</li>
 * </ul>
 * Executables are refused by name before the download and by content after it.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsFileDownloader {

    private static final Logger LOGGER = Logger.getLogger(TeamsFileDownloader.class);

    /** The attachment content type of a file sent in a personal chat. */
    public static final String FILE_DOWNLOAD_INFO = "application/vnd.microsoft.teams.file.download.info";

    /** Files taken from one message; the rest are reported as skipped. */
    public static final int MAX_FILES = 5;

    static final Duration TIMEOUT = Duration.ofSeconds(30);

    /**
     * Downloads held at once on this node, each until its {@link Outcome} is
     * closed, that is once the file is stored. Each takes up to
     * {@code eddi.teams.max-file-bytes} of memory, so this bounds the heap that
     * downloads can take whatever {@code eddi.teams.max-in-flight} allows. Not
     * counted: moving stored files to the replacement of an ended conversation,
     * which loads one file at a time per message.
     */
    static final int MAX_CONCURRENT_DOWNLOADS = 8;

    /** Less time than this left before the message's deadline: not started. */
    static final long MIN_TIME_LEFT_MS = 2_000;

    private final OutboundHttp http;
    private final Instance<ConnectionResolver> connectionResolver;
    private final long maxBytes;
    private final LongSupplier clock;
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT_DOWNLOADS);

    @Inject
    public TeamsFileDownloader(OutboundHttp http, Instance<ConnectionResolver> connectionResolver,
            @ConfigProperty(name = "eddi.teams.max-file-bytes", defaultValue = "10485760") long maxBytes) {
        this(http, connectionResolver, maxBytes, System::currentTimeMillis);
    }

    TeamsFileDownloader(OutboundHttp http, Instance<ConnectionResolver> connectionResolver, long maxBytes, LongSupplier clock) {
        this.http = http;
        this.connectionResolver = connectionResolver;
        this.maxBytes = maxBytes;
        this.clock = clock;
    }

    /** A file attachment of an activity, as Teams describes it. */
    public record FileRef(String name, String fileType, String downloadUrl, String tenantId) {
        @Override
        public String toString() {
            // The download URL carries a tempauth credential.
            return "FileRef[name=" + name + ", fileType=" + fileType + "]";
        }
    }

    /**
     * The result of one download: the bytes, or why there are none
     * ({@code refused}: {@code bad_url}, {@code host_not_allowed},
     * {@code executable}, {@code no_token}, {@code too_large},
     * {@code http_<status>}, {@code network}, {@code timeout} (the message's
     * deadline left too little time), {@code busy} (every download slot stayed
     * taken until then)). Close it when the bytes are no longer needed: a
     * downloaded file keeps its download slot until then.
     */
    public record Outcome(String name, byte[] bytes, String refused, Runnable release) implements AutoCloseable {
        Outcome(String name, byte[] bytes, String refused) {
            this(name, bytes, refused, () -> {
            });
        }

        @Override
        public void close() {
            release.run();
        }

        public boolean ok() {
            return refused == null;
        }

        static Outcome refused(String name, String reason) {
            return new Outcome(name, null, reason);
        }
    }

    /**
     * The file attachments of an activity, in order. Other attachments (cards,
     * inline images, the HTML copy of the message) are left out.
     */
    public static List<FileRef> fileAttachments(JsonNode activity) {
        List<FileRef> files = new ArrayList<>();
        if (activity == null) {
            return files;
        }
        for (JsonNode attachment : activity.path("attachments")) {
            if (!FILE_DOWNLOAD_INFO.equals(text(attachment, "contentType"))) {
                continue;
            }
            JsonNode content = attachment.path("content");
            files.add(new FileRef(text(attachment, "name"), text(content, "fileType"), text(content, "downloadUrl"),
                    text(content, "tenantId")));
        }
        return files;
    }

    /**
     * Downloads one file for {@code integration}, finishing before
     * {@code givesUpAt} (epoch milliseconds, the message's deadline). The caller
     * closes the result.
     */
    public Outcome download(ChannelIntegrationConfiguration integration, FileRef file, long givesUpAt) {
        String name = file.name() == null || file.name().isBlank() ? "file" : file.name();
        if (AttachmentClassifier.isExecutable(name, null, null)) {
            return Outcome.refused(name, "executable");
        }
        URI uri;
        try {
            uri = file.downloadUrl() == null ? null : URI.create(file.downloadUrl());
        } catch (IllegalArgumentException e) {
            uri = null;
        }
        if (uri == null) {
            return Outcome.refused(name, "bad_url");
        }
        if (!allowedTarget(uri)) {
            return Outcome.refused(name, "host_not_allowed");
        }
        Map<String, String> pc = integration.getPlatformConfig() == null ? Map.of() : integration.getPlatformConfig();
        Optional<ResolvedCredential> credential = token(integration.getName(), pc, uri, file.tenantId());
        if (credential.isEmpty() && !hasTempauth(uri)) {
            LOGGER.infof("[TEAMS] Integration '%s': no download token for host %s and the link carries no tempauth — file skipped",
                    sanitize(integration.getName()), uri.getHost());
            return Outcome.refused(name, "no_token");
        }
        long left = givesUpAt - clock.getAsLong();
        if (left < MIN_TIME_LEFT_MS) {
            return Outcome.refused(name, "timeout");
        }
        try {
            if (!slots.tryAcquire(left - MIN_TIME_LEFT_MS / 2, TimeUnit.MILLISECONDS)) {
                return Outcome.refused(name, "busy");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.refused(name, "network");
        }
        boolean held = false;
        try {
            Outcome outcome = fetch(integration.getName(), name, uri, credential, givesUpAt);
            if (!outcome.ok()) {
                return outcome;
            }
            held = true;
            var open = new AtomicBoolean(true);
            return new Outcome(name, outcome.bytes(), null, () -> {
                if (open.getAndSet(false)) {
                    slots.release();
                }
            });
        } finally {
            if (!held) {
                slots.release();
            }
        }
    }

    private Outcome fetch(String integrationName, String name, URI uri, Optional<ResolvedCredential> credential, long givesUpAt) {
        OutboundResponse<byte[]> response;
        try {
            response = get(uri, credential, givesUpAt);
            if (credential.isPresent() && (response.status() == 401 || response.status() == 403) && hasTempauth(uri)) {
                // The token was refused (the permission not granted yet, a wrong
                // credential) while the link still carries tempauth: SharePoint takes that
                // on its own until 2027-03-01.
                LOGGER.warnf("[TEAMS] Integration '%s': %s refused the file token with HTTP %d — retrying with the link alone",
                        sanitize(integrationName), uri.getHost(), response.status());
                if (givesUpAt - clock.getAsLong() < MIN_TIME_LEFT_MS) {
                    return Outcome.refused(name, "timeout");
                }
                response = get(uri, Optional.empty(), givesUpAt);
            }
        } catch (BodyTooLargeException e) {
            return Outcome.refused(name, "too_large");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.refused(name, "network");
        } catch (IOException | OutboundBlockedException e) {
            LOGGER.infof("[TEAMS] Integration '%s': download from %s failed: %s", sanitize(integrationName), uri.getHost(),
                    e.getClass().getSimpleName());
            return Outcome.refused(name, "network");
        }
        if (response.status() != 200) {
            LOGGER.infof("[TEAMS] Integration '%s': %s answered HTTP %d to a file download", sanitize(integrationName), uri.getHost(),
                    response.status());
            return Outcome.refused(name, "http_" + response.status());
        }
        byte[] bytes = response.body();
        if (bytes == null) {
            return Outcome.refused(name, "network");
        }
        if (AttachmentClassifier.isExecutable(name, null, head(bytes))) {
            return Outcome.refused(name, "executable");
        }
        return new Outcome(name, bytes, null);
    }

    private OutboundResponse<byte[]> get(URI uri, Optional<ResolvedCredential> credential, long givesUpAt)
            throws IOException, InterruptedException {
        long left = Math.max(1, givesUpAt - clock.getAsLong());
        var request = OutboundRequest.get(Profile.DEFAULT, uri)
                .ssrf(SsrfPolicy.STRICT)
                .redirects(RedirectPolicy.NEVER)
                .timeout(Duration.ofMillis(Math.min(TIMEOUT.toMillis(), left)));
        credential.ifPresent(c -> request.header(c.headerName(), c.headerValue()));
        return http.send(request.build(), BodyMode.bytes(maxBytes, BodyMode.OnOverflow.FAIL));
    }

    /**
     * The bearer for {@code uri}, when the integration names a file connection for
     * exactly that host, the file belongs to the integration's own tenant, and the
     * connection still is the bot's certificate credential for that host. Empty
     * otherwise, or when no token can be obtained.
     */
    Optional<ResolvedCredential> token(String integrationName, Map<String, String> pc, URI uri, String fileTenantId) {
        Optional<ConnectionReference> connection = ChannelConnectionCredentials.parseConnection(pc.get(TeamsChannelType.KEY_FILE_CONNECTION));
        Optional<String> host = TeamsChannelType.fileHost(pc);
        String tenantId = pc.get(TeamsChannelType.KEY_TENANT_ID);
        String appId = pc.get(TeamsChannelType.KEY_APP_ID);
        if (connection.isEmpty() || host.isEmpty() || !TeamsChannelType.isGuid(tenantId) || !TeamsChannelType.isGuid(appId)
                || !host.get().equalsIgnoreCase(uri.getHost()) || connectionResolver == null || !connectionResolver.isResolvable()) {
            return Optional.empty();
        }
        if (fileTenantId != null && !fileTenantId.equalsIgnoreCase(tenantId)) {
            // A token of the bot's tenant is worthless for another tenant's OneDrive.
            return Optional.empty();
        }
        if (!isPersonalPath(uri)) {
            // A file sent in a chat lives in the sender's OneDrive (/personal/<user>/).
            // An app-only token must not fetch anything else on the host, should the
            // app registration hold wider permissions than the file RSC.
            return Optional.empty();
        }
        String reference = connection.get().toReferenceString();
        ConnectionResolver resolver = connectionResolver.get();
        try {
            // Re-checked on every download: a ZIP import or a later edit skips the save
            // checks.
            if (!resolver.oauthClientAuthMethodOf(reference).filter(OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT::equals).isPresent()) {
                LOGGER.warnf("[TEAMS] Integration '%s': fileConnection does not sign in with a certificate — no download token",
                        sanitize(integrationName));
                return Optional.empty();
            }
            resolver.requireServiceIdentity(reference, appId.toLowerCase(Locale.ROOT), TeamsChannelType.tokenUrl(tenantId),
                    TeamsChannelType.fileScope(host.get()));
            return Optional.of(resolver.resolveService(reference, uri, Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS)));
        } catch (ConnectionException e) {
            LOGGER.warnf("[TEAMS] Integration '%s': no download token for %s: %s", sanitize(integrationName), uri.getHost(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * https, a SharePoint Online host, no user info, the default port.
     */
    static boolean allowedTarget(URI uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443) && TeamsChannelType.isSharePointHost(uri.getHost());
    }

    /**
     * Whether the path is below {@code /personal/} and stays there: a {@code .} or
     * {@code ..} segment, encoded or not, is refused rather than resolved.
     */
    static boolean isPersonalPath(URI uri) {
        String path = uri.getPath();
        if (path == null || !path.startsWith("/personal/")) {
            return false;
        }
        for (String segment : path.split("[/\\\\]")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    /** Whether the query has a {@code tempauth} parameter, ignoring case. */
    static boolean hasTempauth(URI uri) {
        String query = uri.getRawQuery();
        if (query == null) {
            return false;
        }
        for (String parameter : query.split("&")) {
            int eq = parameter.indexOf('=');
            String parameterName = eq < 0 ? parameter : parameter.substring(0, eq);
            if ("tempauth".equalsIgnoreCase(parameterName)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] head(byte[] bytes) {
        int length = Math.min(bytes.length, 64);
        byte[] head = new byte[length];
        System.arraycopy(bytes, 0, head, 0, length);
        return head;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    /**
     * The type to store a file under. Teams names none and SharePoint answers
     * {@code application/octet-stream}, while only formats with a signature can be
     * told from their content: without this a text file was stored as unknown, so
     * the agent never got its text, and an Office document as a ZIP. The name's
     * claim counts only where the content agrees with it.
     *
     * @return the type, or {@code null} to leave it to the store's own detection
     */
    static String mimeTypeOf(String name, byte[] bytes) {
        String claimed = DocumentExtractors.claimedMimeType(name);
        String detected = MimeValidator.detectMime(bytes);
        boolean signature = !MimeValidator.isUndeclared(detected);
        if (claimed == null) {
            return !signature && MimeValidator.looksLikeText(bytes) ? "text/plain" : null;
        }
        if (MimeValidator.isTextual(claimed)) {
            return MimeValidator.looksLikeText(bytes) ? claimed : null;
        }
        return signature && MimeValidator.isCompatible(claimed, detected) ? claimed : null;
    }
}
