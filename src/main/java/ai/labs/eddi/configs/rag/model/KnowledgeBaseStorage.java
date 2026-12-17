/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Where a knowledge base's vectors live, and how its chunks are told apart from
 * everyone else's.
 *
 * <h2>Why this is decided in one place</h2>
 * <p>
 * Up to 6.5.0 the vector store was addressed by the knowledge base's
 * <em>name</em>, and by whatever {@code ?kbId=} an ingestion request carried.
 * Names are not unique — {@code duplicateRag} copies them, and nothing stops
 * two teams from choosing the same one — so two knowledge bases could share one
 * store, and any editor of one knowledge base could ingest into, or with
 * {@code replace=true} delete from, another's store by naming it. Ingestion,
 * retrieval, the source pipeline and the cache key each derived the address on
 * their own, which is how they could disagree.
 *
 * <h2>The two layouts</h2>
 * <ul>
 * <li>{@link #NAMESPACE_ID} — every knowledge base created from 6.6 on. The
 * store is addressed by the RAG configuration's <strong>id</strong>, which is
 * stable across versions and unique. The default physical location is
 * {@code eddi_kbid_<id>}, every chunk is tagged {@code kbId=<id>}, and
 * retrieval filters on that tag — so even two knowledge bases that deliberately
 * share one physical table see only their own chunks.</li>
 * <li>{@link #NAMESPACE_NAME} (or no value at all) — the 6.5.0 layout, kept so
 * that a knowledge base created before the upgrade keeps reading the table it
 * has always read. Its default physical location is derived from the name
 * exactly as 6.5.0 derived it, chunks are tagged {@code kbId=<name>}, and
 * retrieval is not filtered, because chunks written by 6.5.0 carry no id tag.
 * Switching such a knowledge base to {@code "id"} is the migration; renaming it
 * does the same automatically.</li>
 * </ul>
 */
public final class KnowledgeBaseStorage {

    /** Store addressed by the RAG configuration's id — stamped on every new KB. */
    public static final String NAMESPACE_ID = "id";

    /** Store addressed by the knowledge base's name — the 6.5.0 layout. */
    public static final String NAMESPACE_NAME = "name";

    /** Chunk metadata: the knowledge base a chunk belongs to. */
    public static final String METADATA_KB_ID = "kbId";

    /**
     * Every default physical name EDDI derives starts with this. An explicitly
     * configured name may not, or it could address another knowledge base's default
     * store.
     */
    public static final String RESERVED_PREFIX = "eddi_kb";

    static final String LEGACY_PREFIX = "eddi_kb_";
    static final String ID_PREFIX = "eddi_kbid_";

    private static final int MAX_PG_IDENTIFIER_LENGTH = 63;
    private static final Pattern UNSAFE_IDENTIFIER_CHARS = Pattern.compile("[^a-z0-9_]");
    private static final Pattern PG_QUALIFIED_IDENTIFIER = Pattern
            .compile("[A-Za-z_][A-Za-z0-9_$]{0,62}(?:\\.[A-Za-z_][A-Za-z0-9_$]{0,62})?");

    /**
     * One concrete Elasticsearch index: lower case, no wildcard ({@code *},
     * {@code ?}), no list ({@code ,}), no exclusion or leading {@code -}/{@code _}/
     * {@code +}, no cross-cluster {@code :} and no date-math {@code <...>}.
     */
    private static final Pattern PLAIN_ES_INDEX = Pattern.compile("[a-z0-9][a-z0-9_.\\-]{0,254}");

    private KnowledgeBaseStorage() {
    }

    /**
     * Per store type, the storeParameters that say which server, database or tenant
     * the store lives on — what, besides the store type, decides which store a
     * location name opens — with the value {@code EmbeddingStoreFactory} uses when
     * one is omitted ({@code ""} where there is none and the parameter is
     * required). Keep in step with the factory: an omitted parameter and its
     * default name the same server, and treating them as different would move a
     * knowledge base onto an empty store.
     */
    static final Map<String, Map<String, String>> SERVER_PARAMETERS = Map.of(
            "pgvector", Map.of("host", "localhost", "port", "5432", "database", "eddi"),
            "mongodb-atlas", Map.of("connectionString", "", "databaseName", "eddi"),
            "elasticsearch", Map.of("serverUrl", "http://localhost:9200"),
            "qdrant", Map.of("host", "localhost", "port", "6334"),
            "chroma", Map.of("baseUrl", "http://localhost:8000", "tenantName", "default_tenant", "databaseName", "default_database"));

    /**
     * The storeParameters keys that say which server, database or tenant a store of
     * this type lives on — empty for a store without one ({@code in-memory}) or an
     * unknown type.
     */
    public static Set<String> serverParameterNames(String storeType) {
        return storeType == null ? Set.of() : SERVER_PARAMETERS.getOrDefault(storeType, Map.of()).keySet();
    }

    /**
     * Whether an update points the knowledge base at another backend or another
     * server, database or tenant of it.
     */
    public static boolean movesServer(RagConfiguration previous, RagConfiguration updated) {
        if (previous == null || updated == null) {
            return false;
        }
        if (!Objects.equals(previous.getStoreType(), updated.getStoreType())) {
            return true;
        }
        Map<String, String> before = previous.getStoreParameters() == null ? Map.of() : previous.getStoreParameters();
        Map<String, String> after = updated.getStoreParameters() == null ? Map.of() : updated.getStoreParameters();
        // Compared as the factory resolves them: present, or else its default.
        for (Map.Entry<String, String> parameter : SERVER_PARAMETERS.getOrDefault(updated.getStoreType(), Map.of()).entrySet()) {
            String key = parameter.getKey();
            if (!Objects.equals(before.getOrDefault(key, parameter.getValue()), after.getOrDefault(key, parameter.getValue()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The server parameters of {@link #SERVER_PARAMETERS} as the factory resolves
     * them - present, or else its default, and a port as the number it is - in a
     * fixed order, so that an omitted parameter and its spelled-out default give
     * the same text. Empty for a store type without any ({@code in-memory}).
     * <p>
     * A password inside a URL is left out: rotating a credential does not move the
     * vectors, and reading it as a move would embed every document again.
     */
    private static String serverKey(RagConfiguration config) {
        Map<String, String> defaults = config.getStoreType() == null ? null : SERVER_PARAMETERS.get(config.getStoreType());
        if (defaults == null) {
            return "";
        }
        Map<String, String> given = config.getStoreParameters() == null ? Map.of() : config.getStoreParameters();
        StringBuilder key = new StringBuilder();
        for (String name : defaults.keySet().stream().sorted().toList()) {
            // As vectorSpaceLocation reads it: blank is the default, a port is a number.
            String value = given.get(name);
            value = normalizedServerValue(name, value == null || value.isBlank() ? defaults.get(name) : value, false);
            key.append('|').append(name).append('=').append(withoutUserInfo(value));
        }
        return key.toString();
    }

    /**
     * {@code scheme://user:password@host/...} without {@code user:password@}.
     * Anything else, a {@code ${vault:...}} reference included, as it is.
     */
    static String withoutUserInfo(String value) {
        if (value == null) {
            return null;
        }
        int scheme = value.indexOf("://");
        if (scheme < 0) {
            return value;
        }
        int authorityStart = scheme + 3;
        int authorityEnd = value.length();
        for (int i = authorityStart; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i;
                break;
            }
        }
        int at = value.lastIndexOf('@', authorityEnd - 1);
        String stripped = at < authorityStart ? value : value.substring(0, authorityStart) + value.substring(at + 1);
        return withoutProxyCredentials(stripped);
    }

    /**
     * {@code url} without the {@code proxyUsername} and {@code proxyPassword}
     * options of a MongoDB connection string: they are credentials, like the user
     * info, and rotating one does not move the vectors. {@code proxyHost},
     * {@code proxyPort} and every other option stay. Option names are
     * case-insensitive.
     */
    private static String withoutProxyCredentials(String url) {
        int query = url.indexOf('?');
        if (query < 0) {
            return url;
        }
        int fragment = url.indexOf('#', query);
        String options = fragment < 0 ? url.substring(query + 1) : url.substring(query + 1, fragment);
        // The driver accepts '&' and, deprecated, ';' as option separators; each kept
        // option keeps the separator it was written with.
        StringBuilder joined = new StringBuilder();
        int start = 0;
        char separator = 0;
        for (int i = 0; i <= options.length(); i++) {
            if (i < options.length() && options.charAt(i) != '&' && options.charAt(i) != ';') {
                continue;
            }
            String option = options.substring(start, i);
            int equals = option.indexOf('=');
            String name = equals < 0 ? option : option.substring(0, equals);
            if (!name.equalsIgnoreCase("proxyUsername") && !name.equalsIgnoreCase("proxyPassword")) {
                if (joined.length() > 0) {
                    joined.append(separator == 0 ? '&' : separator);
                }
                joined.append(option);
            }
            if (i < options.length()) {
                separator = options.charAt(i);
            }
            start = i + 1;
        }
        String rest = fragment < 0 ? "" : url.substring(fragment);
        return url.substring(0, query) + (joined.length() == 0 ? "" : "?" + joined) + rest;
    }

    /** Whether the configuration uses the per-id layout. */
    public static boolean usesIdNamespace(RagConfiguration config) {
        return config != null && NAMESPACE_ID.equals(config.getStoreNamespace());
    }

    /**
     * The storeParameters key that names the physical location for this store type,
     * or {@code null} for a store without one ({@code in-memory}).
     */
    public static String physicalNameParameter(String storeType) {
        if (storeType == null) {
            return null;
        }
        return switch (storeType) {
            case "pgvector" -> "table";
            case "mongodb-atlas", "qdrant", "chroma" -> "collectionName";
            case "elasticsearch" -> "indexName";
            default -> null;
        };
    }

    /** The explicitly configured physical name, or {@code null}. */
    public static String explicitPhysicalName(RagConfiguration config) {
        if (config == null) {
            return null;
        }
        String key = physicalNameParameter(config.getStoreType());
        Map<String, String> params = config.getStoreParameters();
        if (key == null || params == null) {
            return null;
        }
        String value = params.get(key);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * The physical location the knowledge base's vectors are stored in: the
     * explicit name when one is configured, otherwise the default for its layout.
     * {@code null} for {@code in-memory}, whose store is the cached object itself.
     *
     * @param ragConfigId
     *            the RAG configuration's id (version-independent)
     */
    public static String physicalName(String ragConfigId, RagConfiguration config) {
        String explicit = explicitPhysicalName(config);
        if (explicit != null) {
            return explicit;
        }
        return defaultPhysicalName(ragConfigId, config);
    }

    /**
     * The default physical name, before any explicit storeParameters override. The
     * legacy derivations are reproduced byte for byte — they differ by store type
     * because 6.5.0 sanitised each one differently, and an upgraded knowledge base
     * has to land on the table it was written to.
     */
    public static String defaultPhysicalName(String ragConfigId, RagConfiguration config) {
        String storeType = config.getStoreType();
        if (physicalNameParameter(storeType) == null) {
            return null;
        }
        if (usesIdNamespace(config)) {
            requireId(ragConfigId);
            return truncate(ID_PREFIX + sanitize(ragConfigId), storeType);
        }
        String name = requireName(config);
        return switch (storeType) {
            case "pgvector" -> legacyTableName(name);
            case "mongodb-atlas" -> LEGACY_PREFIX + name;
            case "elasticsearch" -> LEGACY_PREFIX + legacySanitize(name);
            default -> legacyCollectionName(name);
        };
    }

    /**
     * The value every chunk of this knowledge base carries under
     * {@link #METADATA_KB_ID}: the id in the per-id layout, the name in the legacy
     * one (which is what 6.5.0 wrote, so {@code replace=true} keeps superseding
     * documents ingested before the upgrade).
     */
    public static String chunkKbId(String ragConfigId, RagConfiguration config) {
        if (usesIdNamespace(config)) {
            return requireId(ragConfigId);
        }
        return requireName(config);
    }

    /** Prefix of the chunk tag of a document index: {@code doclib:<id>}. */
    public static final String DOCLIB_KB_ID_PREFIX = "doclib:";

    /**
     * The value every <em>document</em> chunk of a document index carries under
     * {@link #METADATA_KB_ID}: {@code doclib:<ragConfigId>}. Never equal to
     * {@link #chunkKbId} of a configuration in the per-id layout (an id contains no
     * {@code :}), so ordinary retrieval, which filters on {@code chunkKbId}, never
     * matches a document chunk, and the knowledge base's own text endpoints never
     * delete one.
     */
    public static String docLibKbId(String ragConfigId) {
        return DOCLIB_KB_ID_PREFIX + requireId(ragConfigId);
    }

    /**
     * Whether retrieval restricts results to chunks tagged with this knowledge
     * base's id. Only in the per-id layout: chunks a 6.5.0 instance wrote carry no
     * id tag, and filtering on it would hide every one of them.
     */
    public static boolean filtersRetrieval(RagConfiguration config) {
        if (!usesIdNamespace(config)) {
            return false;
        }
        // Atlas Vector Search rejects a filter on a field its index does not declare,
        // and the index is the operator's to create, per collection. A knowledge base
        // on its own default collection (eddi_kbid_<id>, a name no explicit location
        // may use) has nothing to be isolated from, so it is not made to declare
        // one; the filter is for an explicit, possibly shared, collection.
        return !("mongodb-atlas".equals(config.getStoreType()) && explicitPhysicalName(config) == null);
    }

    /**
     * Identifies where the vectors of this knowledge base live, for telling whether
     * an update moved them (and the source state has to be forgotten so the next
     * run repopulates the new location).
     * <p>
     * The server, database or tenant is part of the location. Without it, pointing
     * a knowledge base in the per-id layout at another server left the key equal -
     * the table name is derived from the id - so its ingestion state stayed, every
     * later run found every document "unchanged", and the store retrieval now reads
     * was never filled.
     * <p>
     * For comparing only, never for a log line or an answer: it holds the server
     * parameters as they are configured.
     */
    public static String locationKey(String ragConfigId, RagConfiguration config) {
        if (config == null) {
            return null;
        }
        String physical = config.getStoreType() != null && physicalNameParameter(config.getStoreType()) != null
                ? physicalNameOrNull(ragConfigId, config)
                : null;
        return config.getStoreType() + "|" + (usesIdNamespace(config) ? NAMESPACE_ID : NAMESPACE_NAME + ":" + config.getName())
                + "|" + physical + serverKey(config);
    }

    /**
     * Where the vectors physically are, as one string — the store type, the server
     * parameters ({@link #SERVER_PARAMETERS}, as written, with the factory's
     * defaults) and the canonical table or collection name — or {@code null} for
     * {@code in-memory} and for a configuration whose location cannot be derived.
     * Two knowledge bases that name the same table on the same server get the same
     * string, which is exactly when they share vectors, and so share one
     * {@link VectorSpace}. Unlike {@link #locationKey} it does not depend on the
     * knowledge base's name or layout.
     */
    public static String vectorSpaceLocation(String ragConfigId, RagConfiguration config) {
        if (config == null || config.getStoreType() == null || physicalNameParameter(config.getStoreType()) == null) {
            return null;
        }
        String physical = physicalNameOrNull(ragConfigId, config);
        if (physical == null) {
            return null;
        }
        return serverOf(config, false) + '|' + spaceLocationName(config.getStoreType(), physical);
    }

    /**
     * The store type and its server parameters, as {@link #vectorSpaceLocation}
     * writes them.
     */
    private static String serverOf(RagConfiguration config, boolean forAddress) {
        Map<String, String> given = config.getStoreParameters() == null ? Map.of() : config.getStoreParameters();
        StringBuilder location = new StringBuilder(config.getStoreType());
        new TreeMap<>(SERVER_PARAMETERS.getOrDefault(config.getStoreType(), Map.of())).forEach((key, fallback) -> {
            String value = given.get(key);
            location.append('|').append(key).append('=')
                    .append(normalizedServerValue(key, value == null || value.isBlank() ? fallback : value, forAddress));
        });
        return location.toString();
    }

    /**
     * Where a store's vectors are, with a pgvector table's schema kept apart from
     * the table: {@code schema} is what the configuration wrote, or {@code null}
     * when it wrote none.
     *
     * <p>
     * {@link #vectorSpaceLocation} reads {@code public.docs} and {@code docs} as
     * one table, which is right only while the connection's {@code search_path}
     * starts with {@code public}: for a login whose own schema holds a {@code docs}
     * table, the bare name is that table. A caller that would <em>delete</em> on
     * the strength of two names being one table cannot assume either reading, and
     * needs to see which name was qualified.
     *
     * @param server
     *            the store type and server parameters, as in
     *            {@link #vectorSpaceLocation}
     * @param schema
     *            the pgvector schema as written (lower-cased, as PostgreSQL folds
     *            an unquoted identifier); {@code null} for an unqualified name and
     *            for every other store type
     * @param name
     *            the table or collection, compared as {@link #vectorSpaceLocation}
     *            compares it but without the schema
     */
    public record SpaceAddress(String server, String schema, String name) {
    }

    /**
     * {@link SpaceAddress} of a configuration, or {@code null} exactly when
     * {@link #vectorSpaceLocation} is.
     */
    public static SpaceAddress vectorSpaceAddress(String ragConfigId, RagConfiguration config) {
        if (config == null || config.getStoreType() == null || physicalNameParameter(config.getStoreType()) == null) {
            return null;
        }
        String physical = physicalNameOrNull(ragConfigId, config);
        if (physical == null) {
            return null;
        }
        String folded = CASE_SENSITIVE_NAMES.contains(config.getStoreType()) ? physical.trim() : physical.trim().toLowerCase(Locale.ROOT);
        String server = serverAddressOf(config);
        if ("pgvector".equals(config.getStoreType())) {
            int dot = folded.lastIndexOf('.');
            if (dot >= 0) {
                return new SpaceAddress(server, folded.substring(0, dot).trim(), folded.substring(dot + 1).trim());
            }
        }
        return new SpaceAddress(server, null, folded);
    }

    /**
     * Store types whose collections the store opens exactly as written, so that
     * {@code Facts} and {@code facts} are two collections: MongoDB Atlas and
     * Qdrant. Folding their case made two destinations one, and a removal owed at
     * one was taken as handed over to the other (#1179). A pgvector table (an
     * unquoted identifier, which PostgreSQL folds) and an Elasticsearch index
     * (always lower case) are folded, and so is a Chroma collection, whose case
     * handling this comparison does not rely on.
     */
    private static final Set<String> CASE_SENSITIVE_NAMES = Set.of("mongodb-atlas", "qdrant");

    /**
     * {@link #serverOf} for {@link #vectorSpaceAddress}, except that a MongoDB
     * Atlas connection string is reduced to its scheme and hosts
     * ({@link #mongoHosts}). The user name and password in it choose who logs in,
     * not which cluster, database or collection the vectors are in (the database is
     * {@code databaseName}), and the options after {@code ?} change how the driver
     * talks to the cluster: two connection strings that differ only there address
     * one collection and are one destination. Compared as two, a removal owed under
     * the old login ran while a source of the other kind wrote to that same
     * collection, and deleted its vectors by source key (#1179). The digest that
     * carries the address then holds no credential either.
     */
    private static String serverAddressOf(RagConfiguration config) {
        if (!"mongodb-atlas".equals(config.getStoreType())) {
            return serverOf(config, true);
        }
        Map<String, String> given = config.getStoreParameters() == null ? Map.of() : config.getStoreParameters();
        StringBuilder location = new StringBuilder(config.getStoreType());
        new TreeMap<>(SERVER_PARAMETERS.get("mongodb-atlas")).forEach((key, fallback) -> {
            String value = given.get(key);
            String effective = value == null || value.isBlank() ? fallback : value.trim();
            location.append('|').append(key).append('=').append("connectionString".equals(key) ? mongoHosts(effective) : effective);
        });
        return location.toString();
    }

    /**
     * {@code mongodb[+srv]://user:password@host1,host2/database?options} as
     * {@code mongodb[+srv]://host1,host2}, scheme and hosts lower-cased (host names
     * are not case-sensitive). Parsed as text: the driver's own parser resolves an
     * SRV record, which a comparison must not wait on. A value that is not a
     * connection string is kept as it is.
     */
    public static String mongoHosts(String connectionString) {
        int scheme = connectionString.indexOf("://");
        if (scheme < 0) {
            return connectionString;
        }
        String rest = connectionString.substring(scheme + 3);
        int end = rest.length();
        for (char terminator : new char[]{'/', '?'}) {
            int at = rest.indexOf(terminator);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        String authority = rest.substring(0, end);
        int userInfo = authority.lastIndexOf('@');
        String hosts = userInfo >= 0 ? authority.substring(userInfo + 1) : authority;
        // The seed list is a set: the same replica-set members in another order address
        // the same cluster, so the order is not part of the identity.
        String schemeName = connectionString.substring(0, scheme).toLowerCase(Locale.ROOT);
        // A mongodb:// host without a port is the default port: db.example.test and
        // db.example.test:27017 are one server. mongodb+srv:// takes no port.
        boolean defaultPort = "mongodb".equals(schemeName);
        String sorted = String.join(",",
                Arrays.stream(hosts.toLowerCase(Locale.ROOT).split(",")).map(String::trim)
                        .map(host -> defaultPort ? withDefaultMongoPort(host) : host)
                        .sorted().toList());
        String identity = schemeName + "://" + sorted;
        if ("mongodb+srv".equals(schemeName)) {
            // The SRV service name chooses which cluster the same host name resolves to,
            // so two names on one host are two clusters. An omitted name is the driver's
            // default, "mongodb".
            identity += "|srv=" + srvServiceName(rest, end);
        }
        return identity;
    }

    private static String srvServiceName(String rest, int authorityEnd) {
        int query = rest.indexOf('?', authorityEnd);
        if (query >= 0) {
            for (String option : rest.substring(query + 1).split("[&;]")) {
                int eq = option.indexOf('=');
                if (eq > 0 && "srvServiceName".equalsIgnoreCase(option.substring(0, eq).trim())) {
                    String value = option.substring(eq + 1).trim().toLowerCase(Locale.ROOT);
                    return value.isEmpty() ? "mongodb" : value;
                }
            }
        }
        return "mongodb";
    }

    private static String withDefaultMongoPort(String host) {
        if (host.isEmpty()) {
            return host;
        }
        boolean hasPort = host.startsWith("[") ? host.contains("]:") : host.indexOf(':') >= 0;
        return hasPort ? host : host + ":27017";
    }

    /**
     * The table or collection name as {@link #vectorSpaceLocation} compares it:
     * {@link #canonicalLocation}, except that a MongoDB Atlas collection keeps its
     * case. MongoDB collection names are case-sensitive — {@code Facts} and
     * {@code facts} are two collections, and the store opens each as written — so
     * folding them would give two knowledge bases with vectors of different sizes
     * one size record, and refuse one of them. (The collision check,
     * {@link #collisionKey}, still folds case: there a false match only asks for
     * EDIT on both knowledge bases.)
     */
    static String spaceLocationName(String storeType, String physicalName) {
        return "mongodb-atlas".equals(storeType) ? physicalName.trim() : canonicalLocation(storeType, physicalName);
    }

    /**
     * A server parameter as the factory reads it: a numeric {@code port} is parsed,
     * so {@code 5432} and {@code 05432}, which open the same server, are one
     * location. Anything else is kept as written; a port that does not parse is
     * left alone, and the factory refuses it when the store is built.
     *
     * @param forAddress
     *            for {@link #vectorSpaceAddress}, which only compares destinations:
     *            the host's trailing dot and the spelling of a server URL are then
     *            normalized too. {@link #vectorSpaceLocation} keys stored size
     *            records and keeps those as written, so no stored key changes.
     */
    private static String normalizedServerValue(String key, String value, boolean forAddress) {
        if ("database".equals(key)) {
            // Kept as written: PostgreSQL allows a space in a quoted identifier and
            // the factory passes the name unchanged, so "kb" and "kb " can be two
            // databases.
            return value;
        }
        String trimmed = value.trim();
        if ("port".equals(key)) {
            try {
                return Integer.toString(Integer.parseInt(trimmed));
            } catch (NumberFormatException e) {
                return trimmed;
            }
        }
        if ("host".equals(key)) {
            // A DNS name is not case-sensitive: DB.example.test and db.example.test are
            // one server, and compared as two a removal owed at one would run while a
            // source of the other spelling wrote to the same table (#1179). A trailing
            // dot (the root label) names the same host too.
            // Only for the address, which compares destinations: the vector-space location
            // keys the stored model and size records, which a deployment wrote with the
            // host
            // as spelled, and folding it there would orphan them on upgrade.
            String lower = forAddress ? trimmed.toLowerCase(Locale.ROOT) : trimmed;
            if (forAddress && lower.length() > 2 && lower.startsWith("[") && lower.endsWith("]")) {
                // The brackets of an IPv6 literal are optional here: the JDBC URL built
                // from either spelling is the same one.
                lower = lower.substring(1, lower.length() - 1);
            }
            return forAddress ? canonicalIpv6(withoutTrailingDots(lower)) : lower;
        }
        if (forAddress && ("serverUrl".equals(key) || "baseUrl".equals(key))) {
            return normalizedUrl(trimmed);
        }
        return trimmed;
    }

    /**
     * An IPv6 literal in one spelling: {@code 2600:1f18::10} and
     * {@code 2600:1f18:0:0:0:0:0:10} are one address, and a store whose host is
     * respelled while a removal is owed must still be the destination that owes it.
     * Only a string made of hex digits, colons and dots is parsed, so no name is
     * ever looked up; anything else (a DNS name, a literal with a zone) is returned
     * as written. Different addresses stay different.
     */
    static String canonicalIpv6(String host) {
        if (host.indexOf(':') < 0 || !IPV6_LITERAL.matcher(host).matches()) {
            return host;
        }
        try {
            // Bracketed, so the JDK parses it as an IPv6 literal or refuses it, and never
            // falls
            // back to resolving the text as a name.
            return InetAddress.getByName("[" + host + "]").getHostAddress();
        } catch (UnknownHostException | RuntimeException e) {
            return host;
        }
    }

    private static final Pattern IPV6_LITERAL = Pattern.compile("[0-9a-f:.]+");

    private static String withoutTrailingDots(String host) {
        int end = host.length();
        while (end > 0 && host.charAt(end - 1) == '.') {
            end--;
        }
        return host.substring(0, end);
    }

    /**
     * A server URL as one string per server: scheme and host lower-cased, the
     * host's trailing dot dropped, the scheme's default port made explicit, user
     * information and query dropped (they choose who logs in and how the client
     * talks, not which server it is) and a trailing {@code /} of the path removed.
     * {@code http://ES:9200} and {@code http://es:9200/} are then one server. A
     * port the URL leaves out is not guessed beyond the scheme's own default:
     * {@code http://es} is port 80, not the store's usual 9200. A value that does
     * not parse as an absolute URL with a host is kept as written.
     */
    static String normalizedUrl(String value) {
        try {
            URI uri = new URI(value.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return value;
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            if (port < 0) {
                port = "https".equals(scheme) ? 443 : "http".equals(scheme) ? 80 : -1;
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            String host = withoutTrailingDots(uri.getHost().toLowerCase(Locale.ROOT));
            if (host.length() > 2 && host.startsWith("[") && host.endsWith("]")) {
                host = "[" + canonicalIpv6(host.substring(1, host.length() - 1)) + "]";
            }
            return scheme + "://" + host + (port >= 0 ? ":" + port : "") + path;
        } catch (URISyntaxException e) {
            return value;
        }
    }

    private static String physicalNameOrNull(String ragConfigId, RagConfiguration config) {
        try {
            return physicalName(ragConfigId, config);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Collision key for an explicitly named location: the store type plus the name,
     * compared case-insensitively. Deliberately ignores host and database —
     * comparing raw connection strings would miss {@code localhost} versus
     * {@code 127.0.0.1}, and a false positive only asks for EDIT on both knowledge
     * bases.
     */
    public static String collisionKey(RagConfiguration config, String physicalName) {
        return config.getStoreType() + "|" + canonicalLocation(config.getStoreType(), physicalName);
    }

    /**
     * The spelling two names are compared in: trimmed and lower-cased (PostgreSQL
     * folds an unquoted identifier, and a false positive only asks for EDIT), and
     * for pgvector without the default {@code public.} schema, which names the same
     * table as the bare form.
     */
    static String canonicalLocation(String storeType, String physicalName) {
        String canonical = physicalName.trim().toLowerCase(Locale.ROOT);
        if ("pgvector".equals(storeType) && canonical.startsWith("public.")) {
            canonical = canonical.substring("public.".length());
        }
        return canonical;
    }

    /**
     * Whether an explicitly configured name falls inside EDDI's own namespace: it,
     * or any dot-separated part of it (a schema-qualified {@code public.eddi_kb_x}
     * is the same table as {@code eddi_kb_x}), starts with
     * {@link #RESERVED_PREFIX}. Case and surrounding whitespace do not matter.
     */
    public static boolean isReservedName(String physicalName) {
        if (physicalName == null) {
            return false;
        }
        for (String part : physicalName.trim().toLowerCase(Locale.ROOT).split("\\.")) {
            if (part.trim().startsWith(RESERVED_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a pgvector table name is a plain, optionally schema-qualified
     * identifier. langchain4j's pgvector store puts the name into its SQL unquoted
     * and unescaped, so anything else — a quoted identifier (which escapes both the
     * case folding and the reserved-prefix check), whitespace, a comment, a
     * statement separator — is either a way round {@link #isReservedName} or SQL a
     * knowledge base editor could run.
     */
    public static boolean isPlainPgIdentifier(String table) {
        return table != null && PG_QUALIFIED_IDENTIFIER.matcher(table.trim()).matches();
    }

    /**
     * Whether {@code indexName} names exactly one Elasticsearch index. The store
     * passes it to the search API as an index EXPRESSION, so {@code *} or
     * {@code a,b} would search every matching index, past a collision check that
     * compares literal names. Not trimmed: the store receives the configured value
     * as it is, so a name with surrounding spaces must fail here rather than save
     * and then fail when an agent uses it.
     */
    public static boolean isPlainElasticsearchIndex(String indexName) {
        return indexName != null && PLAIN_ES_INDEX.matcher(indexName).matches();
    }

    /** The pgvector table name 6.5.0 derived from a knowledge base name. */
    public static String legacyTableName(String kbId) {
        String result = LEGACY_PREFIX + legacySanitize(kbId);
        return result.length() > MAX_PG_IDENTIFIER_LENGTH ? result.substring(0, MAX_PG_IDENTIFIER_LENGTH) : result;
    }

    /**
     * The Qdrant/Chroma collection name 6.5.0 derived from a knowledge base name.
     */
    public static String legacyCollectionName(String kbId) {
        String name = LEGACY_PREFIX + legacySanitize(kbId);
        // A scan from the end, not the "_+$" regex it replaces: an unanchored-start
        // "_+$" retries at every underscore, quadratic on a name that is a long run of
        // them (CodeQL java/polynomial-redos), and the name is operator input.
        int end = name.length();
        while (end > 0 && name.charAt(end - 1) == '_') {
            end--;
        }
        return name.substring(0, end);
    }

    private static String sanitize(String value) {
        return UNSAFE_IDENTIFIER_CHARS.matcher(value.toLowerCase(Locale.ROOT)).replaceAll("_");
    }

    /**
     * 6.5.0 lowercased with the JVM's default locale. Kept, so that an instance
     * running under, say, a Turkish locale keeps finding the tables it created.
     */
    private static String legacySanitize(String value) {
        return UNSAFE_IDENTIFIER_CHARS.matcher(value.toLowerCase()).replaceAll("_");
    }

    private static String truncate(String name, String storeType) {
        return "pgvector".equals(storeType) && name.length() > MAX_PG_IDENTIFIER_LENGTH
                ? name.substring(0, MAX_PG_IDENTIFIER_LENGTH)
                : name;
    }

    private static String requireId(String ragConfigId) {
        if (ragConfigId == null || ragConfigId.isBlank()) {
            throw new IllegalArgumentException("The knowledge base has no id, and its id is what its vector store is keyed by");
        }
        return ragConfigId;
    }

    private static String requireName(RagConfiguration config) {
        String name = config.getName();
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("The knowledge base has no name, and with storeNamespace '" + NAMESPACE_NAME
                    + "' its name is what the vector store is keyed by");
        }
        return name;
    }
}
