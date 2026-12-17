/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Where a knowledge base gets its documents from, and on what terms.
 *
 * <p>
 * A source belongs to its {@link RagConfiguration} rather than being a resource
 * of its own. That is deliberate: the vector store is keyed by the knowledge
 * base, so a source that could exist independently of one would need to name
 * its target by a string, and the draft this replaces did exactly that and
 * keyed ingestion on the <em>source's</em> name while retrieval keyed on the
 * <em>knowledge base's</em>. Crawled content went into one table and queries
 * read another, and because no test performed a retrieval after an ingest,
 * nothing failed. Owning the source removes the possibility.
 *
 * <h2>Defaults are defaults, not traps</h2>
 * <p>
 * Every unset value falls back to something sensible. The draft's config
 * records threw on a missing {@code maxPages} or {@code maxDepth} — which is
 * precisely what Jackson supplies for an omitted field — so {@code {"scope":
 * {"pathPrefix": "/docs/"}}} was rejected outright while its own comment
 * claimed it "provides safe defaults". Values that are present but nonsensical
 * are still rejected, loudly, by {@link #validate}.
 */
public class IngestionSource {

    /** Documents are crawled from a website. */
    public static final String TYPE_WEB = "web";

    /**
     * Documents are files an operator uploaded, held by EDDI and re-read on every
     * run.
     *
     * <p>
     * Keeping the files rather than embedding them once and forgetting them is what
     * makes this a source at all: changing the embedding model or the chunk size
     * re-ingests from what is stored, a purge is recoverable, and deleting a file
     * removes its vectors through the same reconciliation every other source uses.
     * The alternative — embed on upload, keep nothing — would make every one of
     * those an ask-the-operator-to-upload-200-files-again.
     */
    public static final String TYPE_UPLOAD = "upload";

    /**
     * Documents are exactly the pages a site's sitemaps list: no link is followed,
     * so faceted or generated navigation cannot multiply the crawl.
     */
    public static final String TYPE_SITEMAP = "sitemap";

    /**
     * Documents are files of a SharePoint document library (or a OneDrive), read
     * through Microsoft Graph with an app-only {@code SERVICE} connection.
     */
    public static final String TYPE_MICROSOFT_365_FILES = "microsoft365Files";

    /** Stable identity within the knowledge base; generated when absent. */
    private String id;

    /** Operator-facing label. */
    private String name;

    /** A disabled source keeps its configuration and history but does not run. */
    private boolean enabled = true;

    private String type = TYPE_WEB;

    /** Populated when {@link #type} is {@link #TYPE_WEB}. */
    private WebSource web;

    /**
     * Optional for a {@link #TYPE_UPLOAD} source — absent means all defaults, the
     * same as everywhere else in this class.
     */
    private UploadSource upload;

    /** Populated when {@link #type} is {@link #TYPE_SITEMAP}. */
    private SitemapSource sitemap;

    /** Populated when {@link #type} is {@link #TYPE_MICROSOFT_365_FILES}. */
    private Microsoft365FilesSource microsoft365Files;

    private IngestionSettings settings;

    /**
     * Standard five-field cron for scheduled runs — {@code min hour dom month dow},
     * the form {@code CronParser} accepts. Not Quartz: a six- or seven-field
     * expression with seconds is refused. Null means the source only runs when
     * triggered by hand.
     */
    private String cron;

    public void validate() {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Ingestion source needs a name");
        }
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("Ingestion source '" + name + "' needs a type");
        }
        switch (type) {
            case TYPE_WEB -> {
                if (web == null) {
                    throw new IllegalArgumentException("Web ingestion source '" + name + "' needs a 'web' block");
                }
                web.validate(name);
            }
            case TYPE_UPLOAD -> upload().validate(name);
            case TYPE_SITEMAP -> {
                if (sitemap == null) {
                    throw new IllegalArgumentException("Sitemap ingestion source '" + name + "' needs a 'sitemap' block");
                }
                sitemap.validate(name);
            }
            case TYPE_MICROSOFT_365_FILES -> {
                if (microsoft365Files == null) {
                    throw new IllegalArgumentException("Microsoft 365 files ingestion source '" + name
                            + "' needs a 'microsoft365Files' block");
                }
                microsoft365Files.validate(name);
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported ingestion source type '" + type + "' on source '" + name
                            + "'. Supported: " + TYPE_WEB + ", " + TYPE_UPLOAD + ", " + TYPE_SITEMAP + ", "
                            + TYPE_MICROSOFT_365_FILES);
        }
        settings().validate(name);
    }

    /**
     * What this source's ingestion state is keyed by: its id, or its name when it
     * has none. Two sources of one knowledge base must never share it — see
     * {@code RagConfiguration.validate()}.
     */
    public String effectiveId() {
        return id == null || id.isBlank() ? name : id;
    }

    /** Never null — an absent settings block means "all defaults". */
    public IngestionSettings settings() {
        return settings == null ? new IngestionSettings() : settings;
    }

    /** Never null — an absent upload block means "all defaults". */
    public UploadSource upload() {
        return upload == null ? new UploadSource() : upload;
    }

    /** Whether this source's documents come from uploaded files. */
    public boolean isUpload() {
        return TYPE_UPLOAD.equals(type);
    }

    /**
     * Whether two configurations of one source read the same kind of thing, so that
     * what the first ingested still belongs to the second. A change of type — a
     * website replaced by a Drive folder under the same id — is a different source,
     * and what the old one put into the knowledge base has to go.
     *
     * <p>
     * {@code web} and {@code sitemap} are one kind: both are the crawler, keyed by
     * the page's URL, so a website source narrowed to its sitemaps keeps every page
     * it already holds instead of paying to crawl and embed them all again.
     */
    public boolean sameTypeAs(IngestionSource other) {
        return other != null && Objects.equals(family(typeOrDefault()), family(other.typeOrDefault()));
    }

    private static String family(String type) {
        return TYPE_SITEMAP.equals(type) ? TYPE_WEB : type;
    }

    public String typeOrDefault() {
        return type == null || type.isBlank() ? TYPE_WEB : type;
    }

    // --- Getters and Setters ---

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public WebSource getWeb() {
        return web;
    }

    public void setWeb(WebSource web) {
        this.web = web;
    }

    public UploadSource getUpload() {
        return upload;
    }

    public void setUpload(UploadSource upload) {
        this.upload = upload;
    }

    public SitemapSource getSitemap() {
        return sitemap;
    }

    public void setSitemap(SitemapSource sitemap) {
        this.sitemap = sitemap;
    }

    public Microsoft365FilesSource getMicrosoft365Files() {
        return microsoft365Files;
    }

    public void setMicrosoft365Files(Microsoft365FilesSource microsoft365Files) {
        this.microsoft365Files = microsoft365Files;
    }

    public IngestionSettings getSettings() {
        return settings;
    }

    public void setSettings(IngestionSettings settings) {
        this.settings = settings;
    }

    public String getCron() {
        return cron;
    }

    public void setCron(String cron) {
        this.cron = cron;
    }

    /** Crawl configuration for a {@link #TYPE_WEB} source. */
    public static class WebSource {

        /**
         * Cap on configured sitemaps — the same ceiling the crawler applies to the
         * sitemaps it reads per run, indexes included.
         */
        static final int MAX_SITEMAP_URLS = 20;

        private String startUrl;

        /** Stay on the seed's site. */
        private boolean sameSiteOnly = true;

        /**
         * Treat subdomains as part of the site. Off by default: a crawl seeded at a
         * docs site should not wander into every subdomain a company owns.
         */
        private boolean includeSubdomains;

        private String pathPrefix = "/";
        private Integer maxDepth = 3;
        private Integer maxPages = 200;
        private List<String> excludePatterns = new ArrayList<>();

        /**
         * Sitemaps to seed the crawl from, in addition to any the site's robots.txt
         * advertises. For a site that publishes a sitemap without listing it in
         * robots.txt, or a crawl with {@link #respectRobots} off, which reads no
         * robots.txt at all. Sitemap indexes are followed. The pages they list are held
         * to the same scope as linked ones.
         */
        private List<String> sitemapUrls = new ArrayList<>();

        private Integer requestDelayMs = 500;
        private Integer timeoutSeconds = 15;
        private String userAgent;

        /**
         * Honour {@code robots.txt}. On by default — EDDI installations crawl sites
         * their operators do not own, on a schedule. Turn it off only for a site you
         * own.
         */
        private boolean respectRobots = true;

        void validate(String sourceName) {
            if (startUrl == null || startUrl.isBlank()) {
                throw new IllegalArgumentException("Ingestion source '" + sourceName + "' needs a startUrl");
            }
            if (!startUrl.startsWith("http://") && !startUrl.startsWith("https://")) {
                throw new IllegalArgumentException(
                        "startUrl of ingestion source '" + sourceName + "' must be http or https, got: " + startUrl);
            }
            requireRoutableHost(startUrl, "startUrl", sourceName);
            if (sitemapUrls.size() > MAX_SITEMAP_URLS) {
                throw new IllegalArgumentException("sitemapUrls of ingestion source '" + sourceName + "' may list at most "
                        + MAX_SITEMAP_URLS + " sitemaps, got: " + sitemapUrls.size());
            }
            for (String sitemapUrl : sitemapUrls) {
                if (sitemapUrl == null || !(sitemapUrl.startsWith("http://") || sitemapUrl.startsWith("https://"))) {
                    throw new IllegalArgumentException(
                            "sitemapUrls of ingestion source '" + sourceName + "' must be http or https URLs, got: " + sitemapUrl);
                }
                requireRoutableHost(sitemapUrl, "sitemapUrls", sourceName);
            }
            requirePositiveAtMost(maxDepth, 20, "maxDepth", sourceName);
            requirePositiveAtMost(maxPages, 50_000, "maxPages", sourceName);
            requirePositiveAtMost(timeoutSeconds, 300, "timeoutSeconds", sourceName);
            if (requestDelayMs != null && (requestDelayMs < 0 || requestDelayMs > 60_000)) {
                throw new IllegalArgumentException("requestDelayMs of ingestion source '" + sourceName
                        + "' must be between 0 and 60000, got: " + requestDelayMs);
            }
        }

        /**
         * Refuses a start URL whose host is a literal address the fetcher will always
         * reject — loopback, private, link-local, or the cloud metadata endpoint.
         * Saving one produces a source that fails on every run with an error the
         * operator only sees in the run history.
         *
         * <p>
         * Literals only, deliberately. Resolving a hostname here would make saving a
         * knowledge base depend on DNS and would reject a perfectly good configuration
         * during an outage; the real check runs per request in {@code OutboundHttp},
         * where it belongs.
         */
        private static void requireRoutableHost(String url, String field, String sourceName) {
            String host;
            try {
                host = URI.create(url).getHost();
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' is not a valid URL: " + url);
            }
            if (host == null || host.isBlank()) {
                throw new IllegalArgumentException(
                        field + " of ingestion source '" + sourceName + "' has no host: " + url);
            }
            boolean literal = host.chars().allMatch(c -> c == '.' || (c >= '0' && c <= '9'))
                    || host.startsWith("[") || host.contains(":");
            if (!literal && !"localhost".equalsIgnoreCase(host)) {
                return;
            }
            try {
                InetAddress address = InetAddress.getByName(host.replace("[", "").replace("]", ""));
                if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                        || address.isAnyLocalAddress()) {
                    throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                            + "' points at a local or private address (" + host + "), which the crawler refuses "
                            + "on every run");
                }
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException(
                        field + " of ingestion source '" + sourceName + "' has an unusable host: " + host);
            }
        }

        private static void requirePositiveAtMost(Integer value, int ceiling, String field, String sourceName) {
            // Null is "unset" and gets the default; a value the operator actually typed
            // is held to the limits.
            if (value != null && (value <= 0 || value > ceiling)) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' must be between 1 and " + ceiling + ", got: " + value);
            }
        }

        public String getStartUrl() {
            return startUrl;
        }

        public void setStartUrl(String startUrl) {
            this.startUrl = startUrl;
        }

        public boolean isSameSiteOnly() {
            return sameSiteOnly;
        }

        public void setSameSiteOnly(boolean sameSiteOnly) {
            this.sameSiteOnly = sameSiteOnly;
        }

        public boolean isIncludeSubdomains() {
            return includeSubdomains;
        }

        public void setIncludeSubdomains(boolean includeSubdomains) {
            this.includeSubdomains = includeSubdomains;
        }

        public String getPathPrefix() {
            return pathPrefix;
        }

        public void setPathPrefix(String pathPrefix) {
            this.pathPrefix = pathPrefix;
        }

        public Integer getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(Integer maxDepth) {
            this.maxDepth = maxDepth;
        }

        public Integer getMaxPages() {
            return maxPages;
        }

        public void setMaxPages(Integer maxPages) {
            this.maxPages = maxPages;
        }

        public List<String> getExcludePatterns() {
            return excludePatterns;
        }

        public void setExcludePatterns(List<String> excludePatterns) {
            this.excludePatterns = excludePatterns == null ? new ArrayList<>() : excludePatterns;
        }

        public List<String> getSitemapUrls() {
            return sitemapUrls;
        }

        public void setSitemapUrls(List<String> sitemapUrls) {
            this.sitemapUrls = sitemapUrls == null ? new ArrayList<>() : sitemapUrls;
        }

        public Integer getRequestDelayMs() {
            return requestDelayMs;
        }

        public void setRequestDelayMs(Integer requestDelayMs) {
            this.requestDelayMs = requestDelayMs;
        }

        public Integer getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(Integer timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public String getUserAgent() {
            return userAgent;
        }

        public void setUserAgent(String userAgent) {
            this.userAgent = userAgent;
        }

        public boolean isRespectRobots() {
            return respectRobots;
        }

        public void setRespectRobots(boolean respectRobots) {
            this.respectRobots = respectRobots;
        }
    }

    /**
     * How much may be uploaded to a {@link #TYPE_UPLOAD} source.
     *
     * <p>
     * These are storage limits, not ingestion limits: they bound what EDDI keeps on
     * the operator's behalf. What is done with the text afterwards is bounded by
     * {@link IngestionSettings} exactly as it is for a crawl.
     */
    public static class UploadSource {

        /**
         * The largest {@code maxFileBytes} that can be saved, held below
         * {@code quarkus.http.limits.max-body-size} (60 MB) so that a file at the limit
         * still reaches the code that knows what the limit is.
         */
        private static final long MAX_FILE_BYTES_CEILING = 50L * 1024 * 1024;

        /** Files this source may hold. */
        private Integer maxFiles = 500;

        /**
         * Bytes a single file may be. Twenty-five megabytes covers a long PDF with
         * images and stops an operator filling the database from a browser tab.
         *
         * <p>
         * The ceiling below is not arbitrary: the request carrying the file has to fit
         * inside {@code quarkus.http.limits.max-body-size}, and a file over that is
         * refused by the server with a bare 413 before anything here can explain why.
         * Raise the two together or not at all.
         */
        private Long maxFileBytes = 25L * 1024 * 1024;

        /** Bytes this source may hold across all of its files. */
        private Long maxTotalBytes = 500L * 1024 * 1024;

        void validate(String sourceName) {
            requirePositiveAtMost(maxFiles, 10_000, "upload.maxFiles", sourceName);
            requirePositiveAtMost(maxFileBytes, MAX_FILE_BYTES_CEILING, "upload.maxFileBytes", sourceName);
            requirePositiveAtMost(maxTotalBytes, 20L * 1024 * 1024 * 1024, "upload.maxTotalBytes", sourceName);
            if (maxFileBytes != null && maxTotalBytes != null && maxFileBytes > maxTotalBytes) {
                // Otherwise every upload is refused: the first file is under its own
                // limit and over the source's, with two error messages that each look
                // wrong on their own.
                throw new IllegalArgumentException("upload.maxFileBytes of ingestion source '" + sourceName
                        + "' is larger than upload.maxTotalBytes, so no file could ever be stored");
            }
        }

        public int maxFilesOrDefault() {
            return maxFiles == null ? 500 : maxFiles;
        }

        public long maxFileBytesOrDefault() {
            return maxFileBytes == null ? 25L * 1024 * 1024 : maxFileBytes;
        }

        public long maxTotalBytesOrDefault() {
            return maxTotalBytes == null ? 500L * 1024 * 1024 : maxTotalBytes;
        }

        private static void requirePositiveAtMost(Number value, long ceiling, String field, String sourceName) {
            if (value != null && (value.longValue() <= 0 || value.longValue() > ceiling)) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' must be between 1 and " + ceiling + ", got: " + value);
            }
        }

        public Integer getMaxFiles() {
            return maxFiles;
        }

        public void setMaxFiles(Integer maxFiles) {
            this.maxFiles = maxFiles;
        }

        public Long getMaxFileBytes() {
            return maxFileBytes;
        }

        public void setMaxFileBytes(Long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        public Long getMaxTotalBytes() {
            return maxTotalBytes;
        }

        public void setMaxTotalBytes(Long maxTotalBytes) {
            this.maxTotalBytes = maxTotalBytes;
        }
    }

    /**
     * A {@link #TYPE_SITEMAP} source: the pages a site's sitemaps list, and nothing
     * a link leads to.
     *
     * <p>
     * Read by the same crawler as a {@link #TYPE_WEB} source, with the same scope
     * rules, politeness, robots.txt handling and sitemap formats, so it is
     * validated as the web source it is turned into ({@link #toWebSource()}): the
     * site is the origin of the first sitemap.
     */
    public static class SitemapSource {

        /**
         * The most pages a run reads: the crawler's cap on URLs taken from sitemaps.
         */
        public static final int MAX_URLS = 5_000;
        static final int DEFAULT_MAX_URLS = 2_000;

        /** The sitemaps to read; at least one. robots.txt's are read too. */
        private List<String> sitemapUrls = new ArrayList<>();
        private boolean sameSiteOnly = true;
        private boolean includeSubdomains;
        private String pathPrefix = "/";
        private List<String> excludePatterns = new ArrayList<>();
        /** Pages one run reads at most. */
        private Integer maxUrls;
        private Integer requestDelayMs;
        private Integer timeoutSeconds;
        private String userAgent;
        private boolean respectRobots = true;

        void validate(String sourceName) {
            if (sitemapUrls == null || sitemapUrls.isEmpty()) {
                throw new IllegalArgumentException("sitemap.sitemapUrls of ingestion source '" + sourceName
                        + "' must list at least one sitemap");
            }
            if (maxUrls != null && (maxUrls < 1 || maxUrls > MAX_URLS)) {
                throw new IllegalArgumentException("sitemap.maxUrls of ingestion source '" + sourceName
                        + "' must be between 1 and " + MAX_URLS + " (the crawler reads no more from sitemaps)");
            }
            toWebSource().validate(sourceName);
        }

        public int maxUrlsOrDefault() {
            return maxUrls == null ? DEFAULT_MAX_URLS : maxUrls;
        }

        /**
         * The web source this sitemap source is crawled as: seeded at the origin of its
         * first sitemap, which names the site and its robots.txt and is not itself read
         * as a page.
         */
        public WebSource toWebSource() {
            var web = new WebSource();
            web.setStartUrl(originOf(sitemapUrls == null || sitemapUrls.isEmpty() ? null : sitemapUrls.get(0)));
            web.setSitemapUrls(sitemapUrls);
            web.setSameSiteOnly(sameSiteOnly);
            web.setIncludeSubdomains(includeSubdomains);
            web.setPathPrefix(pathPrefix);
            web.setExcludePatterns(excludePatterns);
            web.setMaxPages(maxUrlsOrDefault());
            web.setRequestDelayMs(requestDelayMs);
            web.setTimeoutSeconds(timeoutSeconds);
            web.setUserAgent(userAgent);
            web.setRespectRobots(respectRobots);
            return web;
        }

        private static String originOf(String url) {
            if (url == null) {
                return null;
            }
            try {
                URI uri = URI.create(url.strip());
                if (uri.getScheme() == null || uri.getRawAuthority() == null) {
                    return url;
                }
                return uri.getScheme() + "://" + uri.getRawAuthority() + "/";
            } catch (IllegalArgumentException e) {
                // Left as it is: the web source's validation names what is wrong with it.
                return url;
            }
        }

        public List<String> getSitemapUrls() {
            return sitemapUrls;
        }

        public void setSitemapUrls(List<String> sitemapUrls) {
            this.sitemapUrls = sitemapUrls;
        }

        public boolean isSameSiteOnly() {
            return sameSiteOnly;
        }

        public void setSameSiteOnly(boolean sameSiteOnly) {
            this.sameSiteOnly = sameSiteOnly;
        }

        public boolean isIncludeSubdomains() {
            return includeSubdomains;
        }

        public void setIncludeSubdomains(boolean includeSubdomains) {
            this.includeSubdomains = includeSubdomains;
        }

        public String getPathPrefix() {
            return pathPrefix;
        }

        public void setPathPrefix(String pathPrefix) {
            this.pathPrefix = pathPrefix;
        }

        public List<String> getExcludePatterns() {
            return excludePatterns;
        }

        public void setExcludePatterns(List<String> excludePatterns) {
            this.excludePatterns = excludePatterns;
        }

        public Integer getMaxUrls() {
            return maxUrls;
        }

        public void setMaxUrls(Integer maxUrls) {
            this.maxUrls = maxUrls;
        }

        public Integer getRequestDelayMs() {
            return requestDelayMs;
        }

        public void setRequestDelayMs(Integer requestDelayMs) {
            this.requestDelayMs = requestDelayMs;
        }

        public Integer getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(Integer timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public String getUserAgent() {
            return userAgent;
        }

        public void setUserAgent(String userAgent) {
            this.userAgent = userAgent;
        }

        public boolean isRespectRobots() {
            return respectRobots;
        }

        public void setRespectRobots(boolean respectRobots) {
            this.respectRobots = respectRobots;
        }
    }

    /**
     * One SharePoint document library, or one OneDrive, read through Microsoft
     * Graph for a {@link #TYPE_MICROSOFT_365_FILES} source.
     *
     * <pre>
     * "microsoft365Files": {
     *   "connection": "graph-app",
     *   "site": "contoso.sharepoint.com:/sites/HR",
     *   "driveName": "Documents"
     * }
     * </pre>
     *
     * The library is named either by {@link #driveId} or by {@link #site} plus
     * {@link #driveName}. The whole library is read: one knowledge base per library
     * matches the narrowest grant Graph offers
     * ({@code Lists.SelectedOperations.Selected} on that library). Folder scope
     * needs a folder index, because Graph's {@code delta} is offered only on a
     * SharePoint library's root and does not report item paths, and is not built.
     */
    public static class Microsoft365FilesSource {

        /** The connection-name rule of the connections framework. */
        private static final Pattern CONNECTION_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

        /**
         * What a Graph drive id looks like ({@code b!…}). Spliced into a path, so
         * anything else is refused rather than escaped.
         */
        public static final Pattern DRIVE_ID = Pattern.compile("^(?!\\.+$)[A-Za-z0-9!_.,-]{1,200}$");

        /**
         * {@code host:/server/relative/path}, or a bare host for the root site. Spliced
         * into {@code /sites/{host}:{path}}, so the characters are restricted.
         */
        public static final Pattern SITE = Pattern
                .compile("^[A-Za-z0-9-]{1,63}(\\.[A-Za-z0-9-]{1,63}){1,10}"
                        + "(:/([\\p{L}\\p{N}._~ '(),&-][\\p{L}\\p{N}._~/ '(),&-]{0,399})?)?$");

        static final int DEFAULT_MAX_FILES = 2_000;
        public static final long DEFAULT_MAX_FILE_BYTES = 25L * 1024 * 1024;
        private static final long MAX_FILE_BYTES_CEILING = 50L * 1024 * 1024;

        /**
         * Name of a {@code SERVICE}-bound {@code OAUTH2_CLIENT_CREDENTIALS} connection
         * to Entra, whose {@code baseUrlAllowlist} lists
         * {@code https://graph.microsoft.com}.
         */
        private String connection;

        /** {@code contoso.sharepoint.com:/sites/HR}; with {@link #driveName}. */
        private String site;

        /** The library's name on {@link #site}; {@code Documents} when absent. */
        private String driveName;

        /**
         * The library's drive id, instead of {@link #site} and {@link #driveName} —
         * needed when the grant does not reach the site
         * ({@code Lists.SelectedOperations.Selected}).
         */
        private String driveId;

        /**
         * Start from now: the first run takes Graph's {@code token=latest} and ingests
         * only what changes afterwards. Off by default.
         */
        private boolean startFromLatest;

        /**
         * Files one run hands over at most; a larger library is read over several runs,
         * resuming from its cursor.
         */
        private Integer maxFiles;

        /** Bytes one file may be; a larger file is skipped without being downloaded. */
        private Long maxFileBytes;

        /**
         * Reserved for per-document access control ({@code DOCUMENT_ACL}), which is not
         * built. {@code true} is refused rather than ignored: an operator who asks for
         * it believes retrieval respects each file's sharing, and it does not.
         */
        private Boolean captureAcl;

        void validate(String sourceName) {
            String prefix = "microsoft365Files";
            if (connection == null || connection.isBlank()) {
                throw new IllegalArgumentException(prefix + ".connection of ingestion source '" + sourceName
                        + "' is required: name a SERVICE-bound OAUTH2_CLIENT_CREDENTIALS connection to Entra");
            }
            if (!CONNECTION_NAME.matcher(connection).matches()) {
                throw new IllegalArgumentException(prefix + ".connection of ingestion source '" + sourceName
                        + "' is not a connection name (letters, digits, '.', '_' and '-', at most 64): " + connection);
            }
            boolean hasDrive = driveId != null && !driveId.isBlank();
            boolean hasSite = site != null && !site.isBlank();
            if (hasDrive == hasSite) {
                throw new IllegalArgumentException(prefix + " of ingestion source '" + sourceName
                        + "' needs exactly one of 'driveId', or 'site' (with an optional 'driveName')");
            }
            if (hasDrive && !DRIVE_ID.matcher(driveId).matches()) {
                throw new IllegalArgumentException(prefix + ".driveId of ingestion source '" + sourceName
                        + "' is not a Graph drive id: " + driveId);
            }
            if (hasSite && (!SITE.matcher(site).matches() || site.contains(".."))) {
                throw new IllegalArgumentException(prefix + ".site of ingestion source '" + sourceName
                        + "' must look like contoso.sharepoint.com:/sites/HR (or a bare host for the root site): " + site);
            }
            if (driveName != null && (driveName.isBlank() || driveName.length() > 255)) {
                throw new IllegalArgumentException(prefix + ".driveName of ingestion source '" + sourceName
                        + "' must be the library's name, 1 to 255 characters");
            }
            if (hasDrive && driveName != null) {
                throw new IllegalArgumentException(prefix + ".driveName of ingestion source '" + sourceName
                        + "' names a library on 'site'; with 'driveId' it means nothing");
            }
            if (maxFiles != null && (maxFiles < 1 || maxFiles > 100_000)) {
                throw new IllegalArgumentException(prefix + ".maxFiles of ingestion source '" + sourceName
                        + "' must be between 1 and 100000");
            }
            if (maxFileBytes != null && (maxFileBytes < 1 || maxFileBytes > MAX_FILE_BYTES_CEILING)) {
                throw new IllegalArgumentException(prefix + ".maxFileBytes of ingestion source '" + sourceName
                        + "' must be between 1 and " + MAX_FILE_BYTES_CEILING);
            }
            if (Boolean.TRUE.equals(captureAcl)) {
                throw new IllegalArgumentException(prefix + ".captureAcl of ingestion source '" + sourceName
                        + "' is not supported yet: per-document access control is not built, so every reader of "
                        + "the knowledge base would see every file. Leave it out.");
            }
        }

        public String driveNameOrDefault() {
            return driveName == null || driveName.isBlank() ? "Documents" : driveName.strip();
        }

        public int maxFilesOrDefault() {
            return maxFiles == null ? DEFAULT_MAX_FILES : maxFiles;
        }

        public long maxFileBytesOrDefault() {
            return maxFileBytes == null ? DEFAULT_MAX_FILE_BYTES : maxFileBytes;
        }

        public String getConnection() {
            return connection;
        }

        public void setConnection(String connection) {
            this.connection = connection;
        }

        public String getSite() {
            return site;
        }

        public void setSite(String site) {
            this.site = site;
        }

        public String getDriveName() {
            return driveName;
        }

        public void setDriveName(String driveName) {
            this.driveName = driveName;
        }

        public String getDriveId() {
            return driveId;
        }

        public void setDriveId(String driveId) {
            this.driveId = driveId;
        }

        public boolean isStartFromLatest() {
            return startFromLatest;
        }

        public void setStartFromLatest(boolean startFromLatest) {
            this.startFromLatest = startFromLatest;
        }

        public Integer getMaxFiles() {
            return maxFiles;
        }

        public void setMaxFiles(Integer maxFiles) {
            this.maxFiles = maxFiles;
        }

        public Long getMaxFileBytes() {
            return maxFileBytes;
        }

        public void setMaxFileBytes(Long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        public Boolean getCaptureAcl() {
            return captureAcl;
        }

        public void setCaptureAcl(Boolean captureAcl) {
            this.captureAcl = captureAcl;
        }
    }

    /** Limits that apply to the ingestion itself rather than to the crawl. */
    public static class IngestionSettings {

        /** Characters kept per document after conversion to Markdown. */
        private Integer maxContentLength = 100_000;

        /**
         * How many consecutive completed runs may miss a document before it is
         * considered gone and its vectors removed. Two, not one: sites go down and
         * crawls hit their caps, and a hair trigger empties a knowledge base because a
         * site was briefly unreachable.
         */
        private Integer tombstoneAfterMissedRuns = 2;

        /**
         * Hard ceiling on embedded segments per run — the cost control. Segments rather
         * than dollars because it needs no pricing table to be exact; set
         * {@link #costPerThousandSegments} to have runs report a dollar figure too.
         */
        private Integer maxSegmentsPerRun = 20_000;

        /** Optional rate used to report a run's cost. */
        private Double costPerThousandSegments;

        /**
         * The embedding model's price in USD per million input tokens, for this source.
         * Overrides the model price catalog; unset means the catalog's price for the
         * knowledge base's embedding model, and when the catalog has none,
         * {@link #costPerThousandSegments}. Zero for a local model.
         */
        private Double costPerMillionTokens;

        /**
         * The most this source may spend on embedding in one calendar month (UTC), in
         * USD. A run stops before the embedding that would cross it, with stop reason
         * {@code BUDGET_EXHAUSTED}, and the next run resumes. Unset means no monthly
         * ceiling for the source; the tenant's monthly budget still applies.
         */
        private Double maxCostPerMonthUsd;

        /** Cap on a single response body. */
        private Long maxBytesPerPage = 5L * 1024 * 1024;

        /** Wall-clock ceiling for one run. */
        private Integer timeBudgetMinutes = 10;

        static final int DEFAULT_FULL_RESYNC_EVERY_DAYS = 7;

        /**
         * For a source whose connector keeps a change cursor: how old the listing a
         * cursor continues may get before the next run ignores it and lists the source
         * in full. Change feeds do lose events, and a full listing is the only run that
         * reconciles deletions by absence. Ignored by sources without cursors (web,
         * upload), which list in full every run anyway.
         */
        private Integer fullResyncEveryDays = DEFAULT_FULL_RESYNC_EVERY_DAYS;

        void validate(String sourceName) {
            if (maxContentLength != null && maxContentLength <= 0) {
                throw new IllegalArgumentException(
                        "maxContentLength of ingestion source '" + sourceName + "' must be positive");
            }
            if (tombstoneAfterMissedRuns != null && tombstoneAfterMissedRuns < 1) {
                throw new IllegalArgumentException("tombstoneAfterMissedRuns of ingestion source '" + sourceName
                        + "' must be at least 1 — a document missing from a single run is not a deleted document");
            }
            if (maxSegmentsPerRun != null && maxSegmentsPerRun <= 0) {
                throw new IllegalArgumentException(
                        "maxSegmentsPerRun of ingestion source '" + sourceName + "' must be positive");
            }
            if (timeBudgetMinutes != null && (timeBudgetMinutes <= 0 || timeBudgetMinutes > 24 * 60)) {
                throw new IllegalArgumentException("timeBudgetMinutes of ingestion source '" + sourceName
                        + "' must be between 1 and 1440");
            }
            if (costPerThousandSegments != null && costPerThousandSegments < 0) {
                throw new IllegalArgumentException(
                        "costPerThousandSegments of ingestion source '" + sourceName + "' must not be negative");
            }
            if (costPerMillionTokens != null && (!Double.isFinite(costPerMillionTokens) || costPerMillionTokens < 0)) {
                throw new IllegalArgumentException("costPerMillionTokens of ingestion source '" + sourceName
                        + "' must be a finite price, zero or more");
            }
            if (maxCostPerMonthUsd != null && (!Double.isFinite(maxCostPerMonthUsd) || maxCostPerMonthUsd < 0)) {
                throw new IllegalArgumentException("maxCostPerMonthUsd of ingestion source '" + sourceName
                        + "' must be a finite amount, zero or more");
            }
            if (fullResyncEveryDays != null && (fullResyncEveryDays < 1 || fullResyncEveryDays > 365)) {
                throw new IllegalArgumentException("fullResyncEveryDays of ingestion source '" + sourceName
                        + "' must be between 1 and 365 — a change feed with no full listing never notices the "
                        + "events it lost");
            }
            if (maxBytesPerPage != null && maxBytesPerPage <= 0) {
                // The fetcher reads a non-positive cap as "no cap", so letting one
                // through would turn a typo into unbounded downloads.
                throw new IllegalArgumentException(
                        "maxBytesPerPage of ingestion source '" + sourceName + "' must be positive");
            }
        }

        public int maxContentLengthOrDefault() {
            return maxContentLength == null ? 100_000 : maxContentLength;
        }

        public int tombstoneAfterMissedRunsOrDefault() {
            return tombstoneAfterMissedRuns == null ? 2 : tombstoneAfterMissedRuns;
        }

        public int maxSegmentsPerRunOrDefault() {
            return maxSegmentsPerRun == null ? 20_000 : maxSegmentsPerRun;
        }

        public long maxBytesPerPageOrDefault() {
            return maxBytesPerPage == null ? 5L * 1024 * 1024 : maxBytesPerPage;
        }

        public int timeBudgetMinutesOrDefault() {
            return timeBudgetMinutes == null ? 10 : timeBudgetMinutes;
        }

        public Integer getMaxContentLength() {
            return maxContentLength;
        }

        public void setMaxContentLength(Integer maxContentLength) {
            this.maxContentLength = maxContentLength;
        }

        public Integer getTombstoneAfterMissedRuns() {
            return tombstoneAfterMissedRuns;
        }

        public void setTombstoneAfterMissedRuns(Integer tombstoneAfterMissedRuns) {
            this.tombstoneAfterMissedRuns = tombstoneAfterMissedRuns;
        }

        public Integer getMaxSegmentsPerRun() {
            return maxSegmentsPerRun;
        }

        public void setMaxSegmentsPerRun(Integer maxSegmentsPerRun) {
            this.maxSegmentsPerRun = maxSegmentsPerRun;
        }

        public Double getCostPerThousandSegments() {
            return costPerThousandSegments;
        }

        public void setCostPerThousandSegments(Double costPerThousandSegments) {
            this.costPerThousandSegments = costPerThousandSegments;
        }

        public Long getMaxBytesPerPage() {
            return maxBytesPerPage;
        }

        public void setMaxBytesPerPage(Long maxBytesPerPage) {
            this.maxBytesPerPage = maxBytesPerPage;
        }

        public Integer getTimeBudgetMinutes() {
            return timeBudgetMinutes;
        }

        public void setTimeBudgetMinutes(Integer timeBudgetMinutes) {
            this.timeBudgetMinutes = timeBudgetMinutes;
        }

        public Double getCostPerMillionTokens() {
            return costPerMillionTokens;
        }

        public void setCostPerMillionTokens(Double costPerMillionTokens) {
            this.costPerMillionTokens = costPerMillionTokens;
        }

        public Double getMaxCostPerMonthUsd() {
            return maxCostPerMonthUsd;
        }

        public void setMaxCostPerMonthUsd(Double maxCostPerMonthUsd) {
            this.maxCostPerMonthUsd = maxCostPerMonthUsd;
        }

        public int fullResyncEveryDaysOrDefault() {
            return fullResyncEveryDays == null ? DEFAULT_FULL_RESYNC_EVERY_DAYS : fullResyncEveryDays;
        }

        public Integer getFullResyncEveryDays() {
            return fullResyncEveryDays;
        }

        public void setFullResyncEveryDays(Integer fullResyncEveryDays) {
            this.fullResyncEveryDays = fullResyncEveryDays;
        }
    }
}
