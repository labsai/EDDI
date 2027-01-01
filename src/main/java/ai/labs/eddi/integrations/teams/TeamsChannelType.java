/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.integrations.channels.ChannelTypeDescriptor;
import ai.labs.eddi.integrations.channels.ConnectionIdentityRequirement;
import jakarta.enterprise.context.ApplicationScoped;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Microsoft Teams, through an Azure Bot. Connection-backed: the integration
 * holds ids only, and the bot's credential (a client secret or, preferably, a
 * certificate with {@code clientAuthMethod=private_key_jwt}) lives in the EDDI
 * connection named by {@code platformConfig.connection}.
 * <p>
 * Keys:
 * <ul>
 * <li>{@code appId} (required): the bot's Microsoft App ID, the {@code aud} of
 * every inbound Bot Connector token.</li>
 * <li>{@code tenantId} (required): the Entra tenant of the single-tenant app
 * registration. Its token endpoint is pinned from it.</li>
 * <li>{@code allowedTenantIds}: further tenants whose activities are accepted,
 * comma-separated. Activities from {@code tenantId} are always accepted; an
 * empty list means that tenant only, never "every tenant".</li>
 * <li>{@code conversationId}: a Teams channel or group chat
 * ({@code 19:…@thread…}) this integration answers in. Without one the
 * integration serves the app's personal chats and every conversation no other
 * integration claims, and is routed by its application key.</li>
 * <li>{@code hitlApprovalConversationId}, {@code hitlApproverAadObjectIds}:
 * reserved for approval cards, validated but not used yet.</li>
 * <li>{@code files}: {@code true} to accept files sent in personal chats
 * ({@link TeamsFileDownloader}). Off by default.</li>
 * <li>{@code fileHost}, {@code fileConnection}: the tenant's OneDrive host and
 * the certificate connection that obtains download tokens for it. Optional
 * until SharePoint stops accepting {@code tempauth} download links
 * (2027-03-01), required after.</li>
 * </ul>
 * <p>
 * Who may declare an {@code appId}: the connection's {@code oauth.clientId}
 * must be that app id, its token endpoint must be the tenant's Entra endpoint,
 * and at save time it must obtain a token there. Only someone holding the app's
 * secret or certificate can therefore claim the app's traffic.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsChannelType implements ChannelTypeDescriptor {

    public static final String ID = "teams";

    public static final String KEY_APP_ID = "appId";
    public static final String KEY_TENANT_ID = "tenantId";
    public static final String KEY_ALLOWED_TENANT_IDS = "allowedTenantIds";
    public static final String KEY_CONVERSATION_ID = "conversationId";
    public static final String KEY_HITL_CONVERSATION_ID = "hitlApprovalConversationId";
    public static final String KEY_HITL_APPROVERS = "hitlApproverAadObjectIds";
    /**
     * {@code "true"} to accept files users send in personal chats. Off by default.
     */
    public static final String KEY_FILES = "files";
    /**
     * The tenant's OneDrive host ({@code contoso-my.sharepoint.com}) that
     * {@link #KEY_FILE_CONNECTION} obtains download tokens for.
     */
    public static final String KEY_FILE_HOST = "fileHost";
    /**
     * The connection that obtains app-only tokens for {@link #KEY_FILE_HOST}: the
     * bot's own app registration with a certificate credential.
     */
    public static final String KEY_FILE_CONNECTION = "fileConnection";

    /** The scope of a Bot Connector token. */
    public static final String BOT_CONNECTOR_SCOPE = "https://api.botframework.com/.default";

    private static final Set<String> ALLOWED_KEYS = Set.of(KEY_APP_ID, KEY_TENANT_ID, KEY_CONNECTION, KEY_ALLOWED_TENANT_IDS,
            KEY_CONVERSATION_ID, KEY_HITL_CONVERSATION_ID, KEY_HITL_APPROVERS, KEY_FILES, KEY_FILE_HOST, KEY_FILE_CONNECTION);

    /**
     * One SharePoint Online host: a single label under {@code sharepoint.com}
     * ({@code contoso.sharepoint.com}, {@code contoso-my.sharepoint.com}).
     */
    private static final Pattern SHAREPOINT_HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.sharepoint\\.com$");

    private static final Pattern GUID = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /**
     * A channel or group-chat conversation id, without the {@code ;messageid=}
     * suffix of a channel thread.
     */
    private static final Pattern CONVERSATION_ID = Pattern.compile("^19:[A-Za-z0-9._@\\-]{1,250}$");

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean connectionBacked() {
        return true;
    }

    @Override
    public Optional<Set<String>> allowedPlatformConfigKeys() {
        return Optional.of(ALLOWED_KEYS);
    }

    /**
     * Client credentials only, with a secret or, preferably, a certificate
     * ({@code clientAuthMethod=private_key_jwt}). {@code OAUTH2_JWT_BEARER} is the
     * RFC 7523 §2.1 grant (Google service accounts), for which Entra issues no app
     * token.
     */
    @Override
    public Set<AuthType> acceptedConnectionAuthTypes() {
        return Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS);
    }

    @Override
    public boolean supportsObserveMode() {
        return false;
    }

    @Override
    public Optional<String> applicationId(Map<String, String> platformConfig) {
        String appId = platformConfig == null ? null : platformConfig.get(KEY_APP_ID);
        return isGuid(appId) ? Optional.of(appId.toLowerCase(Locale.ROOT)) : Optional.empty();
    }

    /** {@code conversationId} when set, otherwise the application key. */
    @Override
    public List<String> routingKeys(String resourceId, Map<String, String> platformConfig) {
        String conversationId = platformConfig == null ? null : platformConfig.get(KEY_CONVERSATION_ID);
        if (conversationId != null && !conversationId.isBlank()) {
            return List.of(conversationId);
        }
        return applicationId(platformConfig).map(id -> List.of(ChannelTypeDescriptor.applicationKey(id))).orElse(List.of());
    }

    /** A Teams bot's app id is its Entra client id. */
    @Override
    public boolean applicationIdIsConnectionClientId() {
        return true;
    }

    @Override
    public Optional<ConnectionIdentityRequirement> requiredConnectionIdentity(Map<String, String> platformConfig) {
        Optional<String> appId = applicationId(platformConfig);
        String tenantId = platformConfig == null ? null : platformConfig.get(KEY_TENANT_ID);
        if (appId.isEmpty() || !isGuid(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(new ConnectionIdentityRequirement(appId.get(), tokenUrl(tenantId), BOT_CONNECTOR_SCOPE));
    }

    /** The Entra token endpoint of a single-tenant app registration. */
    public static String tokenUrl(String tenantId) {
        return "https://login.microsoftonline.com/" + tenantId.toLowerCase(Locale.ROOT) + "/oauth2/v2.0/token";
    }

    @Override
    public List<String> validate(Map<String, String> platformConfig) {
        Map<String, String> pc = platformConfig == null ? Map.of() : platformConfig;
        List<String> errors = new ArrayList<>();
        if (!isGuid(pc.get(KEY_APP_ID))) {
            errors.add("platformConfig.appId is required: the bot's Microsoft App ID (a GUID).");
        }
        if (!isGuid(pc.get(KEY_TENANT_ID))) {
            errors.add("platformConfig.tenantId is required: the Entra tenant id (a GUID) of the bot's single-tenant app registration.");
        }
        if (!guidList(pc.get(KEY_ALLOWED_TENANT_IDS)).valid()) {
            errors.add("platformConfig.allowedTenantIds must be a comma-separated list of tenant ids (GUIDs).");
        }
        if (!guidList(pc.get(KEY_HITL_APPROVERS)).valid()) {
            errors.add("platformConfig.hitlApproverAadObjectIds must be a comma-separated list of Entra object ids (GUIDs).");
        }
        for (String key : List.of(KEY_CONVERSATION_ID, KEY_HITL_CONVERSATION_ID)) {
            String value = pc.get(key);
            if (value != null && !value.isBlank() && !CONVERSATION_ID.matcher(value).matches()) {
                errors.add("platformConfig." + key + " must be a Teams channel or group chat id (19:…), without ';messageid='.");
            }
        }
        String files = pc.get(KEY_FILES);
        if (files != null && !files.isBlank() && !"true".equalsIgnoreCase(files.trim()) && !"false".equalsIgnoreCase(files.trim())) {
            errors.add("platformConfig.files must be true or false.");
        }
        String fileHost = pc.get(KEY_FILE_HOST);
        boolean hasHost = fileHost != null && !fileHost.isBlank();
        boolean hasConnection = pc.get(KEY_FILE_CONNECTION) != null && !pc.get(KEY_FILE_CONNECTION).isBlank();
        if (hasHost && !isOneDriveHost(fileHost.trim())) {
            errors.add("platformConfig.fileHost must be the tenant's OneDrive host, such as contoso-my.sharepoint.com (no scheme, "
                    + "path or port).");
        }
        if (hasHost != hasConnection) {
            errors.add("platformConfig.fileHost and platformConfig.fileConnection go together: the connection obtains download tokens "
                    + "for that host.");
        }
        if (hasConnection && !filesEnabled(pc)) {
            errors.add("platformConfig.fileConnection is only used when platformConfig.files is true.");
        }
        return errors;
    }

    @Override
    public Set<String> additionalConnectionKeys() {
        return Set.of(KEY_FILE_CONNECTION);
    }

    /**
     * The file connection must be the bot's own app registration (its client id,
     * the tenant's pinned token endpoint), sign in with a certificate (a token a
     * client secret obtained is refused by SharePoint from 2027-03-01), be allowed
     * to send to {@link #KEY_FILE_HOST}, carry that host's {@code .default} scope,
     * and obtain a token right now.
     */
    @Override
    public List<String> validateAdditionalConnection(String key, Map<String, String> platformConfig, String reference,
                                                     ConnectionResolver resolver) {
        Optional<String> appId = applicationId(platformConfig);
        String tenantId = platformConfig.get(KEY_TENANT_ID);
        Optional<String> fileHost = fileHost(platformConfig);
        if (!KEY_FILE_CONNECTION.equals(key) || appId.isEmpty() || !isGuid(tenantId) || fileHost.isEmpty()) {
            // validate() reports the missing or malformed keys.
            return List.of();
        }
        try {
            if (!resolver.oauthClientAuthMethodOf(reference).filter(OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT::equals).isPresent()) {
                return List.of("platformConfig.fileConnection must sign in with a certificate (oauth.clientAuthMethod "
                        + OAuthConfig.CLIENT_AUTH_PRIVATE_KEY_JWT + "): SharePoint refuses file tokens a client secret obtained.");
            }
            resolver.requireServiceTarget(reference, URI.create("https://" + fileHost.get()), Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS));
            resolver.proveServiceIdentity(reference, appId.get(), tokenUrl(tenantId), fileScope(fileHost.get()));
        } catch (ConnectionException e) {
            return List.of("platformConfig.fileConnection: " + e.getMessage());
        }
        return List.of();
    }

    /** Whether the integration accepts files ({@code files=true}). */
    public static boolean filesEnabled(Map<String, String> platformConfig) {
        String files = platformConfig == null ? null : platformConfig.get(KEY_FILES);
        return files != null && "true".equalsIgnoreCase(files.trim());
    }

    /** The configured {@link #KEY_FILE_HOST}, lower-case, when valid. */
    public static Optional<String> fileHost(Map<String, String> platformConfig) {
        String host = platformConfig == null ? null : platformConfig.get(KEY_FILE_HOST);
        if (host == null) {
            return Optional.empty();
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        return isSharePointHost(lower) ? Optional.of(lower) : Optional.empty();
    }

    /** The app-only scope of a token for one SharePoint host. */
    public static String fileScope(String host) {
        return "https://" + host.toLowerCase(Locale.ROOT) + "/.default";
    }

    /**
     * Whether {@code host} is one SharePoint Online host: a single label directly
     * under {@code sharepoint.com}, compared ignoring case. {@code sharepoint.com}
     * itself, deeper names and look-alikes such as {@code evilsharepoint.com} are
     * not.
     */
    public static boolean isSharePointHost(String host) {
        return host != null && SHAREPOINT_HOST.matcher(host.toLowerCase(Locale.ROOT)).matches();
    }

    /** Whether {@code host} is a tenant's OneDrive host, {@code <tenant>-my}. */
    static boolean isOneDriveHost(String host) {
        return isSharePointHost(host) && host.toLowerCase(Locale.ROOT).endsWith("-my.sharepoint.com");
    }

    /**
     * The tenants whose activities an integration accepts: its own {@code tenantId}
     * plus {@code allowedTenantIds}, lower-case. Empty when the configuration is
     * invalid, so nothing is accepted.
     */
    public static Set<String> acceptedTenants(Map<String, String> platformConfig) {
        Map<String, String> pc = platformConfig == null ? Map.of() : platformConfig;
        String own = pc.get(KEY_TENANT_ID);
        GuidList extra = guidList(pc.get(KEY_ALLOWED_TENANT_IDS));
        if (!isGuid(own) || !extra.valid()) {
            return Set.of();
        }
        Set<String> tenants = new LinkedHashSet<>();
        tenants.add(own.toLowerCase(Locale.ROOT));
        tenants.addAll(extra.values());
        return tenants;
    }

    public static boolean isGuid(String value) {
        return value != null && GUID.matcher(value).matches();
    }

    record GuidList(boolean valid, List<String> values) {
    }

    static GuidList guidList(String raw) {
        if (raw == null || raw.isBlank()) {
            return new GuidList(true, List.of());
        }
        List<String> values = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!isGuid(trimmed)) {
                return new GuidList(false, List.of());
            }
            values.add(trimmed.toLowerCase(Locale.ROOT));
        }
        return new GuidList(true, values);
    }
}
