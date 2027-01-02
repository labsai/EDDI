/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import ai.labs.eddi.configs.PriceSaveCheck;
import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.utils.LogSanitizer;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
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
     * Documents are read from a Google Shared Drive through a service-account
     * connection — see {@link GoogleDriveSource}.
     */
    public static final String TYPE_GOOGLE_DRIVE = "googleDrive";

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

    /** Populated when {@link #type} is {@link #TYPE_GOOGLE_DRIVE}. */
    private GoogleDriveSource googleDrive;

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

    /**
     * Validates a source as new input: a save, an import. {@code maxBytesPerPage}
     * above {@link IngestionSettings#MAX_BYTES_PER_PAGE_CEILING} is refused here.
     */
    public void validate() {
        validate(true);
    }

    /**
     * Validates a source already stored, before it runs: the same checks, except
     * that a {@code maxBytesPerPage} saved above the ceiling before it existed is
     * not an error — it is clamped where it is read
     * ({@code maxBytesPerPageOrDefault}, {@code CrawlRequest.Limits}), so the
     * source keeps crawling within the limit. A price saved above its range is
     * treated the same way.
     */
    public void validateStored() {
        validate(false);
    }

    private void validate(boolean newInput) {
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
            case TYPE_GOOGLE_DRIVE -> {
                if (googleDrive == null) {
                    throw new IllegalArgumentException(
                            "Google Drive ingestion source '" + name + "' needs a 'googleDrive' block");
                }
                googleDrive.validate(name);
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
                            + TYPE_GOOGLE_DRIVE + ", " + TYPE_MICROSOFT_365_FILES);
        }
        settings().validate(name, newInput);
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

    /**
     * The media this source reads at run time: none for a source type that does not
     * read media, and none without the acknowledgements — whatever validation a
     * stored configuration skipped (an import).
     *
     * @param requirePaidTierAck
     *            {@code eddi.rag.multimodal.require-paid-tier-ack}: the second
     *            acknowledgement is required too
     */
    public Set<MediaModality> mediaModalities(MultimodalSettings knowledgeBase, boolean requirePaidTierAck) {
        String sourceType = typeOrDefault();
        if (!TYPE_UPLOAD.equals(sourceType) && !TYPE_GOOGLE_DRIVE.equals(sourceType)) {
            return Set.of();
        }
        MediaSourceSettings media = settings().mediaOrDefault();
        if (requirePaidTierAck && !media.isAcknowledgePaidTier()) {
            return Set.of();
        }
        return media.modalitiesWithin(knowledgeBase);
    }

    /** Whether this source's documents come from uploaded files. */
    public boolean isUpload() {
        return TYPE_UPLOAD.equals(type);
    }

    /**
     * Whether two configurations of one source of the same type read the same
     * documents, so that what a run of the first wrote still belongs to the second.
     * A Google Drive source compares its scope (connection, drive, folders,
     * formats, excluded names), a SharePoint source its library and folders
     * (connection, site, library name, drive id, folder scope); the other types
     * answer {@link #sameTypeAs}.
     */
    public boolean sameScopeAs(IngestionSource other) {
        if (other == null || !sameTypeAs(other)) {
            return false;
        }
        if (TYPE_GOOGLE_DRIVE.equals(typeOrDefault())) {
            if (googleDrive == null || other.googleDrive == null) {
                return googleDrive == other.googleDrive;
            }
            return googleDrive.listsSameFilesAs(other.googleDrive);
        }
        if (TYPE_MICROSOFT_365_FILES.equals(typeOrDefault())) {
            if (microsoft365Files == null || other.microsoft365Files == null) {
                return microsoft365Files == other.microsoft365Files;
            }
            return microsoft365Files.readsSameFilesAs(other.microsoft365Files);
        }
        return true;
    }

    /**
     * The per-file size cap of a source type that has one, or null. Not scope, but
     * a run under a smaller cap skips (Drive) or removes (SharePoint) files a
     * larger cap indexes.
     */
    public Long maxFileBytesOrNull() {
        if (TYPE_GOOGLE_DRIVE.equals(typeOrDefault()) && googleDrive != null) {
            return googleDrive.maxFileBytesOrDefault();
        }
        if (TYPE_MICROSOFT_365_FILES.equals(typeOrDefault()) && microsoft365Files != null) {
            return microsoft365Files.maxFileBytesOrDefault();
        }
        return null;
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
        return other != null && Objects.equals(lifecycleFamily(typeOrDefault()), lifecycleFamily(other.typeOrDefault()));
    }

    /**
     * A website and a sitemap source are read by the same crawler into the same
     * documents, so switching between them keeps what was already ingested.
     */
    private static String lifecycleFamily(String type) {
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

    public GoogleDriveSource getGoogleDrive() {
        return googleDrive;
    }

    public void setGoogleDrive(GoogleDriveSource googleDrive) {
        this.googleDrive = googleDrive;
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

        /** The pages a crawl ingests per run when no {@code maxPages} is set. */
        public static final int DEFAULT_MAX_PAGES = 200;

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
        private Integer maxPages = DEFAULT_MAX_PAGES;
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
     * A Google <b>Shared Drive</b>, or folders within one, read with a
     * service-account connection.
     *
     * <p>
     * The scope is always a Shared Drive, narrowed to folders when
     * {@link #folderIds} is set. There is no "My Drive" option: a service account
     * sees only what it was added to, and Shared Drive membership is the one grant
     * an operator can give it without a Workspace administrator.
     *
     * <pre>
     * "googleDrive": {
     *   "connection": "google-drive-sa",
     *   "sharedDriveId": "0AB…",
     *   "folders": [{ "path": "Sales/Offers" }, { "id": "1xY…", "label": "Legal" }],
     *   "excludeFolders": [{ "path": "Sales/Offers/Archive" }],
     *   "includeSubfolders": true,
     *   "mimeTypes": ["google-docs", "google-sheets", "pdf"],
     *   "excludeNamePatterns": ["*DRAFT*"]
     * }
     * </pre>
     */
    public static class GoogleDriveSource {

        /**
         * The formats {@link #mimeTypes} may name, in the order they are documented.
         */
        public static final List<String> FORMATS = List.of("google-docs", "google-sheets", "google-slides", "pdf",
                "docx", "xlsx", "pptx", "text", "markdown", "csv", "html");

        /**
         * The connection-name rule of the connections framework. Checked here too
         * because the name is spliced into a {@code ${connection:…}} reference, and the
         * {@code tenant/name} form would reach across tenants.
         */
        private static final Pattern CONNECTION_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");

        /**
         * What a Drive id looks like. Ids are spliced into the listing query
         * ({@code 'id' in parents}), so anything else — a quote above all — is refused
         * rather than escaped.
         */
        public static final Pattern DRIVE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,200}$");

        static final int MAX_FOLDERS = 50;
        static final int MAX_EXCLUDE_FOLDERS = 50;
        static final int MAX_EXCLUDE_PATTERNS = 50;
        static final int DEFAULT_MAX_FILES = 2_000;
        static final long DEFAULT_MAX_FILE_BYTES = 25L * 1024 * 1024;
        private static final long MAX_FILE_BYTES_CEILING = 50L * 1024 * 1024;

        /**
         * Name of a {@code SERVICE}-bound connection, usually {@code OAUTH2_JWT_BEARER}
         * holding a Google service-account key.
         */
        private String connection;

        /** The Shared Drive to read. Required. */
        private String sharedDriveId;

        /**
         * Folders of that drive to read, by id — the form before {@link #folders}
         * existed, kept for old configurations and ZIPs. Each id here reads exactly as
         * a {@code folders} entry {@code {"id": …}} does; both lists may be used, and
         * together they may name at most {@value #MAX_FOLDERS} folders.
         */
        private List<String> folderIds = new ArrayList<>();

        /**
         * Folders of that drive to read, each by {@code path} from the drive's root
         * ({@code "Sales/Offers"}) or by {@code id}. Empty, with {@link #folderIds}
         * empty too, means the whole drive.
         * <p>
         * A path is resolved to a folder id on the first run that sees it, and the id
         * is recorded in the source's ingestion state — never in this configuration.
         * Later runs read that id, so renaming or moving the folder does not move the
         * scope; the run reports the folder's new path instead.
         */
        private List<DriveFolder> folders = new ArrayList<>();

        /**
         * Folders, by path or id, whose whole subtree is not read. Exclusion wins over
         * inclusion at any depth: a configured folder inside an excluded one is not
         * read either.
         */
        private List<DriveFolder> excludeFolders = new ArrayList<>();

        /** Read the folders' subfolders too, breadth-first. */
        private boolean includeSubfolders = true;

        /**
         * Formats to read, from {@link #FORMATS}; empty or absent means all of them.
         */
        private List<String> mimeTypes = new ArrayList<>();

        /** File-name globs to skip ({@code *DRAFT*}, {@code ~$*}). */
        private List<String> excludeNamePatterns = new ArrayList<>();

        /** Files one run reads at most. A drive larger than this is read in part. */
        private Integer maxFiles;

        /**
         * Bytes one file may be. A stored file over it is skipped without being
         * downloaded, and an export over it is skipped when it arrives.
         */
        private Long maxFileBytes;

        /**
         * Reserved for per-document access control ({@code DOCUMENT_ACL}), which is not
         * built yet. {@code true} is refused rather than ignored: an operator who asks
         * for it believes retrieval respects each file's sharing, and it does not.
         */
        private Boolean captureAcl;

        /**
         * Read Drive's change feed between full listings ({@code changes.list}): a run
         * reads only what changed since the last one. Absent or true means on; false
         * lists the whole scope on every run, as before the feed existed.
         */
        private Boolean changeFeed;

        /**
         * Days after which a run lists the whole scope again even though the change
         * feed is healthy — the safety net for anything the feed did not say. Absent
         * means {@value #DEFAULT_FULL_RELIST_EVERY_DAYS}.
         */
        private Integer fullRelistEveryDays;

        /**
         * Google Drive quota units this source may spend per UTC day, across every run
         * on every node, or null for no ceiling. A listing or metadata read costs 100
         * units, a download or export 200. Reserved before each call: when the day's
         * units are spent, listing stops where it is and queued documents wait until
         * midnight UTC. Nothing is failed and nothing is treated as deleted.
         */
        private Long maxQuotaUnitsPerDay;

        /** The smallest daily unit budget: one download. */
        public static final long MIN_QUOTA_UNITS_PER_DAY = 200;

        /** What one listing page or metadata read costs in Drive units. */
        static final long LIST_CALL_UNITS = 100;

        /** Files per listing page. */
        static final int FILES_PER_LIST_PAGE = 1000;

        /**
         * A lower bound on the Drive units one full listing costs: the change feed's
         * start token, one access check and one page per configured folder, and a page
         * per thousand files. Subfolders cost more, unknowable before listing.
         */
        public long estimatedListingUnits() {
            long pages = 1 + configuredFolderCount()
                    + ((long) maxFilesOrDefault() + FILES_PER_LIST_PAGE - 1) / FILES_PER_LIST_PAGE;
            return pages * LIST_CALL_UNITS;
        }

        /**
         * The folders a listing starts from: those named by id, the drive's root when
         * none is configured, and those named by path, which a run resolves to ids.
         */
        private int configuredFolderCount() {
            long paths = folders.stream().filter(folder -> folder.getPath() != null && !folder.getPath().isBlank())
                    .count();
            boolean rootOnly = !hasConfiguredFolders();
            return rootOnly ? 1 : (int) (rootFolderIds().size() + paths);
        }

        /**
         * The largest: Drive's whole per-user quota (325,000 units a minute) for a day.
         */
        public static final long MAX_QUOTA_UNITS_PER_DAY = 325_000L * 60 * 24;

        /** The full-listing interval when none is configured. */
        public static final int DEFAULT_FULL_RELIST_EVERY_DAYS = 30;

        /** The longest full-listing interval that can be saved. */
        public static final int MAX_FULL_RELIST_EVERY_DAYS = 365;

        void validate(String sourceName) {
            String prefix = "googleDrive";
            if (fullRelistEveryDays != null
                    && (fullRelistEveryDays < 1 || fullRelistEveryDays > MAX_FULL_RELIST_EVERY_DAYS)) {
                throw new IllegalArgumentException(prefix + ".fullRelistEveryDays of ingestion source '" + sourceName
                        + "' must be between 1 and " + MAX_FULL_RELIST_EVERY_DAYS + ", got: " + fullRelistEveryDays);
            }
            if (maxQuotaUnitsPerDay != null
                    && (maxQuotaUnitsPerDay < MIN_QUOTA_UNITS_PER_DAY || maxQuotaUnitsPerDay > MAX_QUOTA_UNITS_PER_DAY)) {
                throw new IllegalArgumentException(prefix + ".maxQuotaUnitsPerDay of ingestion source '" + sourceName
                        + "' must be between " + MIN_QUOTA_UNITS_PER_DAY + " (one download) and "
                        + MAX_QUOTA_UNITS_PER_DAY + " (Drive's whole quota for a day), got: " + maxQuotaUnitsPerDay
                        + ". Leave it unset for no ceiling");
            }
            if (connection == null || connection.isBlank()) {
                throw new IllegalArgumentException(prefix + ".connection of ingestion source '" + sourceName
                        + "' is required: name a SERVICE-bound connection (OAUTH2_JWT_BEARER with a Google service "
                        + "account)");
            }
            if (!CONNECTION_NAME.matcher(connection).matches()) {
                throw new IllegalArgumentException(prefix + ".connection of ingestion source '" + sourceName
                        + "' is not a connection name (letters, digits, '.', '_' and '-', at most 64): " + connection);
            }
            if (sharedDriveId == null || sharedDriveId.isBlank()) {
                throw new IllegalArgumentException(prefix + ".sharedDriveId of ingestion source '" + sourceName
                        + "' is required: the id of the Shared Drive, from its URL "
                        + "(drive.google.com/drive/folders/<id>)");
            }
            requireDriveId(sharedDriveId, prefix + ".sharedDriveId", sourceName);
            if (folderIds.size() + folders.size() > MAX_FOLDERS) {
                throw new IllegalArgumentException(prefix + ".folders and " + prefix + ".folderIds of ingestion source '"
                        + sourceName + "' may name at most " + MAX_FOLDERS + " folders together, got: "
                        + (folderIds.size() + folders.size()));
            }
            for (String folderId : folderIds) {
                requireDriveId(folderId, prefix + ".folderIds", sourceName);
            }
            for (DriveFolder folder : folders) {
                validateFolder(folder, prefix + ".folders", sourceName);
            }
            // After the folders are validated: the estimate reads them.
            if (maxQuotaUnitsPerDay != null && maxQuotaUnitsPerDay < estimatedListingUnits()) {
                // A listing starts over on every run, so one that never fits in a day
                // never completes, and the source never makes progress.
                throw new IllegalArgumentException(prefix + ".maxQuotaUnitsPerDay of ingestion source '" + sourceName
                        + "' (" + maxQuotaUnitsPerDay + ") is below what one full listing needs, at least "
                        + estimatedListingUnits() + " units for " + maxFilesOrDefault() + " files and "
                        + configuredFolderCount() + " folder(s) — before a single download. Raise it, or lower maxFiles");
            }
            if (excludeFolders.size() > MAX_EXCLUDE_FOLDERS) {
                throw new IllegalArgumentException(prefix + ".excludeFolders of ingestion source '" + sourceName
                        + "' may name at most " + MAX_EXCLUDE_FOLDERS + " folders, got: " + excludeFolders.size());
            }
            for (DriveFolder folder : excludeFolders) {
                validateFolder(folder, prefix + ".excludeFolders", sourceName);
            }
            for (String format : mimeTypes) {
                if (format == null || !FORMATS.contains(format)) {
                    throw new IllegalArgumentException(prefix + ".mimeTypes of ingestion source '" + sourceName
                            + "' contains '" + format + "'. Accepted: " + String.join(", ", FORMATS));
                }
            }
            if (excludeNamePatterns.size() > MAX_EXCLUDE_PATTERNS) {
                throw new IllegalArgumentException(prefix + ".excludeNamePatterns of ingestion source '" + sourceName
                        + "' may list at most " + MAX_EXCLUDE_PATTERNS + " patterns, got: "
                        + excludeNamePatterns.size());
            }
            for (String pattern : excludeNamePatterns) {
                if (pattern == null || pattern.isBlank() || pattern.length() > 512) {
                    throw new IllegalArgumentException(prefix + ".excludeNamePatterns of ingestion source '"
                            + sourceName + "' contains an empty pattern or one longer than 512 characters");
                }
            }
            if (maxFiles != null && (maxFiles <= 0 || maxFiles > 50_000)) {
                throw new IllegalArgumentException(prefix + ".maxFiles of ingestion source '" + sourceName
                        + "' must be between 1 and 50000, got: " + maxFiles);
            }
            if (maxFileBytes != null && (maxFileBytes <= 0 || maxFileBytes > MAX_FILE_BYTES_CEILING)) {
                throw new IllegalArgumentException(prefix + ".maxFileBytes of ingestion source '" + sourceName
                        + "' must be between 1 and " + MAX_FILE_BYTES_CEILING + ", got: " + maxFileBytes);
            }
            if (Boolean.TRUE.equals(captureAcl)) {
                throw new IllegalArgumentException(prefix + ".captureAcl of ingestion source '" + sourceName
                        + "' is not supported yet: per-document access control (DOCUMENT_ACL) is a later phase, and "
                        + "until it exists every conversation of an agent using this knowledge base can retrieve "
                        + "what this source ingests, whatever each file's sharing says. Remove captureAcl or set it "
                        + "to false.");
            }
        }

        private static void requireDriveId(String id, String field, String sourceName) {
            if (id == null || !DRIVE_ID.matcher(id).matches()) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' is not a Drive id (letters, digits, '-' and '_'): " + id);
            }
        }

        private static void validateFolder(DriveFolder folder, String field, String sourceName) {
            if (folder == null) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' contains an empty entry");
            }
            boolean hasId = folder.getId() != null && !folder.getId().isBlank();
            boolean hasPath = folder.getPath() != null && !folder.getPath().isBlank();
            if (hasId == hasPath) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' needs exactly one of 'id' and 'path' in every entry, got: "
                        + (hasId ? "both" : "neither"));
            }
            if (hasId) {
                requireDriveId(folder.getId(), field + ".id", sourceName);
            } else {
                try {
                    DriveFolder.segmentsOf(folder.getPath());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(field + ".path of ingestion source '" + sourceName + "': "
                            + e.getMessage(), e);
                }
            }
            if (folder.getLabel() != null && folder.getLabel().length() > DriveFolder.MAX_LABEL_LENGTH) {
                throw new IllegalArgumentException(field + ".label of ingestion source '" + sourceName
                        + "' may be at most " + DriveFolder.MAX_LABEL_LENGTH + " characters");
            }
        }

        /**
         * The folders to read from by id: {@link #folderIds} and the {@code id} entries
         * of {@link #folders}, or the drive's root when no folder is configured at all.
         * Path entries are not here — they become ids only when a run resolves them.
         */
        public List<String> rootFolderIds() {
            if (!hasConfiguredFolders()) {
                return List.of(sharedDriveId);
            }
            Set<String> ids = new LinkedHashSet<>(folderIds);
            for (DriveFolder folder : folders) {
                if (folder.getId() != null && !folder.getId().isBlank()) {
                    ids.add(folder.getId());
                }
            }
            return List.copyOf(ids);
        }

        /** Whether any folder is configured to read, by id or by path. */
        public boolean hasConfiguredFolders() {
            return !folderIds.isEmpty() || !folders.isEmpty();
        }

        /**
         * Every folder to read as one list: {@link #folderIds} as {@code id} entries
         * first, then {@link #folders}.
         */
        public List<DriveFolder> includedFolders() {
            List<DriveFolder> all = new ArrayList<>();
            for (String id : folderIds) {
                all.add(DriveFolder.ofId(id));
            }
            all.addAll(folders);
            return all;
        }

        /**
         * Whether two configurations of one Drive source list the same files: the same
         * connection, drive, effective root folders (an empty list is the drive's
         * root), subfolder rule, formats and excluded names. Order and duplicates do
         * not count, and an empty format list equals the full one it stands for. The
         * limits ({@code maxFiles}, {@code maxFileBytes}) are not scope: they decide
         * how much of the listing is read, not what it lists.
         */
        public boolean listsSameFilesAs(GoogleDriveSource other) {
            return other != null && Objects.equals(connection, other.connection)
                    && Objects.equals(sharedDriveId, other.sharedDriveId)
                    && includeSubfolders == other.includeSubfolders
                    && Objects.equals(new LinkedHashSet<>(rootFolderIds()), new LinkedHashSet<>(other.rootFolderIds()))
                    && Objects.equals(formatsOrDefault(), other.formatsOrDefault())
                    && Objects.equals(foldedPatterns(), other.foldedPatterns());
        }

        /**
         * The excluded name patterns as the connector applies them: it matches
         * case-insensitively, so {@code *DRAFT*} and {@code *draft*} exclude the same
         * files.
         */
        private Set<String> foldedPatterns() {
            Set<String> folded = new LinkedHashSet<>();
            for (String pattern : excludeNamePatterns) {
                // Runs of '*' match what one does: "draft**" excludes the same names as
                // "draft*".
                folded.add(pattern == null ? null : pattern.toLowerCase(Locale.ROOT).replaceAll("\\*{2,}", "*"));
            }
            return folded;
        }

        /** The formats to read; never empty. */
        public Set<String> formatsOrDefault() {
            return mimeTypes.isEmpty() ? new LinkedHashSet<>(FORMATS) : new LinkedHashSet<>(mimeTypes);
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

        public String getSharedDriveId() {
            return sharedDriveId;
        }

        public void setSharedDriveId(String sharedDriveId) {
            this.sharedDriveId = sharedDriveId;
        }

        public List<String> getFolderIds() {
            return folderIds;
        }

        public void setFolderIds(List<String> folderIds) {
            this.folderIds = folderIds == null ? new ArrayList<>() : folderIds;
        }

        public List<DriveFolder> getFolders() {
            return folders;
        }

        public void setFolders(List<DriveFolder> folders) {
            this.folders = folders == null ? new ArrayList<>() : folders;
        }

        public List<DriveFolder> getExcludeFolders() {
            return excludeFolders;
        }

        public void setExcludeFolders(List<DriveFolder> excludeFolders) {
            this.excludeFolders = excludeFolders == null ? new ArrayList<>() : excludeFolders;
        }

        public boolean isIncludeSubfolders() {
            return includeSubfolders;
        }

        public void setIncludeSubfolders(boolean includeSubfolders) {
            this.includeSubfolders = includeSubfolders;
        }

        public List<String> getMimeTypes() {
            return mimeTypes;
        }

        public void setMimeTypes(List<String> mimeTypes) {
            this.mimeTypes = mimeTypes == null ? new ArrayList<>() : mimeTypes;
        }

        public List<String> getExcludeNamePatterns() {
            return excludeNamePatterns;
        }

        public void setExcludeNamePatterns(List<String> excludeNamePatterns) {
            this.excludeNamePatterns = excludeNamePatterns == null ? new ArrayList<>() : excludeNamePatterns;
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

        /** Whether runs read the change feed between full listings. */
        public boolean changeFeedOrDefault() {
            return changeFeed == null || changeFeed;
        }

        public int fullRelistEveryDaysOrDefault() {
            return fullRelistEveryDays == null ? DEFAULT_FULL_RELIST_EVERY_DAYS : fullRelistEveryDays;
        }

        public Boolean getChangeFeed() {
            return changeFeed;
        }

        public void setChangeFeed(Boolean changeFeed) {
            this.changeFeed = changeFeed;
        }

        public Integer getFullRelistEveryDays() {
            return fullRelistEveryDays;
        }

        public void setFullRelistEveryDays(Integer fullRelistEveryDays) {
            this.fullRelistEveryDays = fullRelistEveryDays;
        }

        public Long getMaxQuotaUnitsPerDay() {
            return maxQuotaUnitsPerDay;
        }

        public void setMaxQuotaUnitsPerDay(Long maxQuotaUnitsPerDay) {
            this.maxQuotaUnitsPerDay = maxQuotaUnitsPerDay;
        }
    }

    /**
     * One folder of a Shared Drive or a SharePoint library, named by its
     * {@code path} from the root or by its {@code id} — exactly one of the two.
     * {@code label} is a name for people, shown in the Manager; it is not used to
     * find the folder.
     *
     * <p>
     * A path is a list of folder names separated by {@code /}, matched one level at
     * a time. A name that itself contains {@code /} cannot be written as a path;
     * name that folder by its id. Names are compared in Unicode NFC, exactly first
     * and then ignoring case, and two folders that match at one level are an error
     * naming both, never a guess.
     */
    public static class DriveFolder {

        static final int MAX_PATH_LENGTH = 1024;
        static final int MAX_SEGMENT_LENGTH = 255;
        static final int MAX_DEPTH = 32;
        static final int MAX_LABEL_LENGTH = 200;

        private String id;
        private String path;
        private String label;

        public DriveFolder() {
        }

        public static DriveFolder ofId(String id) {
            DriveFolder folder = new DriveFolder();
            folder.setId(id);
            return folder;
        }

        public static DriveFolder ofPath(String path) {
            DriveFolder folder = new DriveFolder();
            folder.setPath(path);
            return folder;
        }

        /**
         * The folder names of a path, from the drive's root down. A leading or trailing
         * {@code /} is ignored, and so are spaces around each name
         * ({@code Sales / Offers} is {@code Sales/Offers}; a folder whose own name
         * starts or ends with a space is named by its id). An empty name, a control
         * character or a path deeper or longer than the limits is refused.
         *
         * @throws IllegalArgumentException
         *             naming what is wrong with the path
         */
        public static List<String> segmentsOf(String path) {
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("a folder path must not be empty");
            }
            if (path.length() > MAX_PATH_LENGTH) {
                throw new IllegalArgumentException("a folder path may be at most " + MAX_PATH_LENGTH + " characters");
            }
            for (int i = 0; i < path.length(); i++) {
                if (Character.getType(path.charAt(i)) == Character.CONTROL) {
                    throw new IllegalArgumentException("a folder path must not contain control characters");
                }
            }
            String trimmed = path;
            if (trimmed.startsWith("/")) {
                trimmed = trimmed.substring(1);
            }
            if (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            String[] parts = trimmed.split("/", -1);
            if (parts.length > MAX_DEPTH) {
                throw new IllegalArgumentException("a folder path may be at most " + MAX_DEPTH + " folders deep");
            }
            List<String> segments = new ArrayList<>(parts.length);
            for (String part : parts) {
                if (part.isBlank()) {
                    throw new IllegalArgumentException("'" + path + "' has an empty folder name; separate the names "
                            + "with a single '/'");
                }
                if (part.length() > MAX_SEGMENT_LENGTH) {
                    throw new IllegalArgumentException("a folder name may be at most " + MAX_SEGMENT_LENGTH
                            + " characters");
                }
                segments.add(part.strip());
            }
            return segments;
        }

        /** The path as runs compare it: its segments joined by a single {@code /}. */
        public String normalizedPath() {
            return String.join("/", segmentsOf(path));
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(String label) {
            this.label = label;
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
     * {@link #driveName}. Without a folder scope the whole library is read, through
     * Graph's {@code delta}. With one ({@link #folders}, {@link #excludeFolders} or
     * {@link #includeSubfolders} off) the folders in scope are listed on every run
     * instead, because {@code delta} covers only a whole library and reports no
     * paths.
     *
     * <p>
     * A folder scope limits what is indexed, not what the connection can read: the
     * narrowest grant Graph offers is still the library
     * ({@code Lists.SelectedOperations.Selected}).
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

        /** The only value of {@link #drive}. */
        public static final String OWN_DRIVE = "me";

        /** Folders to read, and separately folders to exclude, one source may name. */
        static final int MAX_FOLDERS = 50;

        /** Characters SharePoint and OneDrive allow in no file or folder name. */
        private static final Pattern NOT_IN_A_NAME = Pattern.compile("[\"*:<>?\\\\|]");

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
         * {@code "me"}: the OneDrive of the person who owns the knowledge base, instead
         * of {@link #site} and {@link #driveId}. Needs a {@code PER_USER} connection
         * and a knowledge base with audience {@code OWNER}.
         */
        private String drive;

        /**
         * Folders of the library to read, each by {@code path} from the library's root
         * ({@code "Policies/HR"}) or by {@code id} (its Graph item id). Empty means the
         * whole library. A path is resolved to an id on the first run that sees it and
         * read by that id afterwards, so renaming or moving the folder does not move
         * the scope.
         */
        private List<DriveFolder> folders = new ArrayList<>();

        /**
         * Folders, by path or id, whose whole subtree is not read. Exclusion wins over
         * inclusion at any depth.
         */
        private List<DriveFolder> excludeFolders = new ArrayList<>();

        /** Read the folders' subfolders too. */
        private boolean includeSubfolders = true;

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
            if (drive != null && !OWN_DRIVE.equals(drive)) {
                throw new IllegalArgumentException(prefix + ".drive of ingestion source '" + sourceName + "' must be '" + OWN_DRIVE
                        + "' (the OneDrive of the knowledge base's owner); name a library with 'site' or 'driveId'");
            }
            if (readsOwnDrive() ? hasDrive || hasSite || driveName != null : hasDrive == hasSite) {
                throw new IllegalArgumentException(prefix + " of ingestion source '" + sourceName
                        + "' needs exactly one of 'driveId', 'site' (with an optional 'driveName'), or 'drive': '" + OWN_DRIVE + "'");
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
            validateFolders(folders, prefix + ".folders", sourceName);
            validateFolders(excludeFolders, prefix + ".excludeFolders", sourceName);
            if (startFromLatest && hasFolderScope()) {
                throw new IllegalArgumentException(prefix + ".startFromLatest of ingestion source '" + sourceName
                        + "' cannot be combined with folders, excludeFolders or includeSubfolders=false: a source with "
                        + "a folder scope lists its folders on every run and has no change feed to start from");
            }
        }

        private static void validateFolders(List<DriveFolder> entries, String field, String sourceName) {
            if (entries.size() > MAX_FOLDERS) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName + "' may name at most "
                        + MAX_FOLDERS + " folders, got: " + entries.size());
            }
            for (DriveFolder folder : entries) {
                if (folder == null) {
                    throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                            + "' contains an empty entry");
                }
                boolean hasId = folder.getId() != null && !folder.getId().isBlank();
                boolean hasPath = folder.getPath() != null && !folder.getPath().isBlank();
                if (hasId == hasPath) {
                    throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                            + "' needs exactly one of 'id' and 'path' in every entry, got: "
                            + (hasId ? "both" : "neither"));
                }
                if (hasId && !DRIVE_ID.matcher(folder.getId()).matches()) {
                    throw new IllegalArgumentException(field + ".id of ingestion source '" + sourceName
                            + "' is not a Graph item id: " + folder.getId());
                }
                if (hasPath) {
                    validatePath(folder.getPath(), field, sourceName);
                }
                if (folder.getLabel() != null && folder.getLabel().length() > DriveFolder.MAX_LABEL_LENGTH) {
                    throw new IllegalArgumentException(field + ".label of ingestion source '" + sourceName
                            + "' may be at most " + DriveFolder.MAX_LABEL_LENGTH + " characters");
                }
            }
        }

        /**
         * A path is spliced into {@code /drives/{id}/root:/{path}}: no name that is a
         * step ({@code ..}) and none of the characters SharePoint allows in no name,
         * the colon that would end the path among them.
         */
        private static void validatePath(String path, String field, String sourceName) {
            List<String> segments;
            try {
                segments = DriveFolder.segmentsOf(path);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(field + ".path of ingestion source '" + sourceName + "': "
                        + e.getMessage(), e);
            }
            for (String segment : segments) {
                if (".".equals(segment) || "..".equals(segment) || NOT_IN_A_NAME.matcher(segment).find()) {
                    throw new IllegalArgumentException(field + ".path of ingestion source '" + sourceName
                            + "' contains '" + segment + "', which is not a SharePoint folder name");
                }
            }
        }

        /**
         * Whether anything narrows the source to part of its library. Such a source is
         * listed folder by folder on every run; one without reads the change feed.
         */
        public boolean hasFolderScope() {
            return !folders.isEmpty() || !excludeFolders.isEmpty() || !includeSubfolders;
        }

        /** Whether the source reads the OneDrive of the knowledge base's owner. */
        public boolean readsOwnDrive() {
            return OWN_DRIVE.equals(drive);
        }

        public String getDrive() {
            return drive;
        }

        public void setDrive(String drive) {
            this.drive = drive;
        }

        public String driveNameOrDefault() {
            return driveName == null || driveName.isBlank() ? "Documents" : driveName.strip();
        }

        /**
         * Whether two configurations read the same library: same connection, site,
         * library name (matched case-insensitively, as the connector looks it up) and
         * drive id. Blank and absent are the same; the site is compared as the
         * connector reads it ({@link #siteKey}).
         */
        public boolean readsSameLibraryAs(Microsoft365FilesSource other) {
            return other != null && Objects.equals(stripped(connection), stripped(other.connection))
                    && Objects.equals(drive, other.drive) && Objects.equals(siteKey(site), siteKey(other.site))
                    && Objects.equals(stripped(driveId), stripped(other.driveId))
                    && driveNameOrDefault().equalsIgnoreCase(other.driveNameOrDefault());
        }

        /**
         * Whether two configurations read the same files: the same library
         * ({@link #readsSameLibraryAs}) and the same folder scope. Order and repeats do
         * not count, nor does a folder's label; paths compare ignoring case, as
         * SharePoint does.
         */
        public boolean readsSameFilesAs(Microsoft365FilesSource other) {
            return readsSameLibraryAs(other) && includeSubfolders == other.includeSubfolders
                    && folderKeys(folders).equals(folderKeys(other.folders))
                    && folderKeys(excludeFolders).equals(folderKeys(other.excludeFolders));
        }

        private static Set<String> folderKeys(List<DriveFolder> entries) {
            Set<String> keys = new LinkedHashSet<>();
            for (DriveFolder folder : entries) {
                if (folder == null) {
                    continue;
                }
                if (folder.getId() != null && !folder.getId().isBlank()) {
                    keys.add("id:" + folder.getId());
                    continue;
                }
                String path = folder.getPath() == null ? "" : folder.getPath();
                try {
                    path = folder.normalizedPath();
                } catch (IllegalArgumentException e) {
                    // A stored configuration this version would refuse compares as written.
                }
                keys.add("path:" + path.toLowerCase(Locale.ROOT));
            }
            return keys;
        }

        private static String stripped(String value) {
            return value == null || value.isBlank() ? null : value.strip();
        }

        /**
         * A site as the connector addresses it: the host, then the non-empty path
         * segments, ignoring case (SharePoint host names and site paths are
         * case-insensitive). {@code contoso.sharepoint.com:/sites//HR/} and
         * {@code Contoso.sharepoint.com:/sites/hr} are one site.
         */
        static String siteKey(String site) {
            String value = stripped(site);
            if (value == null) {
                return null;
            }
            value = value.toLowerCase(Locale.ROOT);
            int colon = value.indexOf(':');
            StringBuilder key = new StringBuilder(colon < 0 ? value : value.substring(0, colon));
            if (colon >= 0) {
                for (String segment : value.substring(colon + 1).split("/")) {
                    if (!segment.isEmpty()) {
                        key.append('/').append(segment);
                    }
                }
            }
            return key.toString();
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

        public List<DriveFolder> getFolders() {
            return folders;
        }

        public void setFolders(List<DriveFolder> folders) {
            this.folders = folders == null ? new ArrayList<>() : folders;
        }

        public List<DriveFolder> getExcludeFolders() {
            return excludeFolders;
        }

        public void setExcludeFolders(List<DriveFolder> excludeFolders) {
            this.excludeFolders = excludeFolders == null ? new ArrayList<>() : excludeFolders;
        }

        public boolean isIncludeSubfolders() {
            return includeSubfolders;
        }

        public void setIncludeSubfolders(boolean includeSubfolders) {
            this.includeSubfolders = includeSubfolders;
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

        /**
         * Optional rate used to report a run's cost when the embedding model has no
         * token price: what a thousand segments cost. It prices no ceiling.
         */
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

        /**
         * Dollar ceiling on embedding in one run, or null for none. Each document's
         * embedding is priced before it is sent; one that would cross the ceiling is
         * not sent, and it and the rest wait in the work table for the next run. Never
         * a failure.
         */
        private Double maxCostPerRunUsd;

        /**
         * Dollar ceiling on this source's embedding per UTC day, across every run on
         * every node, or null for none. Reserved before each document is sent, so two
         * nodes cannot overspend it together. When it is spent, the documents left wait
         * until midnight UTC; nothing is failed.
         */
        private Double maxCostPerDayUsd;

        static final double DEFAULT_MEDIA_COST_PER_ITEM_USD = 0.01;

        /**
         * What one paid media call (a native image embedding, or a caption with its
         * text embedding) is taken to cost, in USD, when the provider reports no token
         * count for it. Gates and counts media against {@link #maxCostPerMonthUsd} and
         * the tenant's budget. A pair under {@code BOTH} is two calls. Unset means
         * {@value #DEFAULT_MEDIA_COST_PER_ITEM_USD}: deliberately on the high side, so
         * a capped source stops early rather than late.
         */
        private Double mediaCostPerItemUsd;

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

        /**
         * Leave out text the document hides from a reader. Unset means the default,
         * which differs by source type: {@code true} for an upload (Word text marked
         * hidden, hidden Excel sheets, rows and columns, hidden PowerPoint slides and
         * shapes, hidden HTML elements), {@code false} for a crawl, where a page hides
         * accordions and tabs that a script reveals and that a knowledge base wants.
         * Retrieved text is prompt input, and hidden text is the classic carrier for
         * instructions aimed at a model, so set it {@code true} on a web source for
         * content you do not control, or {@code false} on an upload whose hidden sheets
         * are data you do want. A PDF is not affected: its invisible text is also an
         * OCR'd scan's only text.
         */
        private Boolean visibleTextOnly;

        /** The source's opt-in to media; absent means off. */
        private MediaSourceSettings media;

        void validate(String sourceName) {
            validate(sourceName, true);
        }

        void validate(String sourceName, boolean newInput) {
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
            if (costPerThousandSegments != null && (costPerThousandSegments < 0 || !Double.isFinite(costPerThousandSegments))) {
                throw new IllegalArgumentException(
                        "costPerThousandSegments of ingestion source '" + sourceName + "' must be a finite number, not negative");
            }
            if (costPerMillionTokens != null && (!Double.isFinite(costPerMillionTokens) || costPerMillionTokens < 0)) {
                throw new IllegalArgumentException("costPerMillionTokens of ingestion source '" + sourceName
                        + "' must be a finite price, zero or more");
            }
            if (maxCostPerMonthUsd != null && (!Double.isFinite(maxCostPerMonthUsd) || maxCostPerMonthUsd < 0)) {
                throw new IllegalArgumentException("maxCostPerMonthUsd of ingestion source '" + sourceName
                        + "' must be a finite amount, zero or more");
            }
            if (mediaCostPerItemUsd != null && (!Double.isFinite(mediaCostPerItemUsd) || mediaCostPerItemUsd < 0)) {
                throw new IllegalArgumentException("mediaCostPerItemUsd of ingestion source '" + sourceName
                        + "' must be a finite amount, zero or more");
            }
            if (fullResyncEveryDays != null && (fullResyncEveryDays < 1 || fullResyncEveryDays > 365)) {
                throw new IllegalArgumentException("fullResyncEveryDays of ingestion source '" + sourceName
                        + "' must be between 1 and 365 — a change feed with no full listing never notices the "
                        + "events it lost");
            }
            if (newInput) {
                PriceSaveCheck.refuseOrWarn(priceProblems(sourceName));
            } else {
                priceProblems(sourceName).forEach(problem -> ConfiguredPrices.warnOnce(LogSanitizer.sanitize(problem)
                        + ". The stored price is not charged as written"));
            }
            requireBudget(maxCostPerRunUsd, "maxCostPerRunUsd", sourceName);
            requireBudget(maxCostPerDayUsd, "maxCostPerDayUsd", sourceName);
            if (maxBytesPerPage != null && maxBytesPerPage <= 0) {
                // The fetcher reads a non-positive cap as "no cap", so letting one
                // through would turn a typo into unbounded downloads.
                throw new IllegalArgumentException(
                        "maxBytesPerPage of ingestion source '" + sourceName + "' must be positive");
            }
            // Each page is buffered whole in memory up to this cap, so an unbounded value
            // let one source pin the heap with a single large response.
            if (newInput) {
                UploadSource.requirePositiveAtMost(maxBytesPerPage, MAX_BYTES_PER_PAGE_CEILING, "maxBytesPerPage", sourceName);
            }
        }

        /**
         * The largest {@code maxBytesPerPage}: the same ceiling as an uploaded file.
         * The crawler buffers a page in memory up to the cap.
         */
        public static final long MAX_BYTES_PER_PAGE_CEILING = 50L * 1024 * 1024;

        /**
         * Lowers a {@code maxBytesPerPage} above {@link #MAX_BYTES_PER_PAGE_CEILING} to
         * the ceiling, the value a stored source already runs with
         * ({@link #maxBytesPerPageOrDefault()}). For an archive from a release without
         * the ceiling, which cannot be edited before it is imported.
         *
         * @return whether the value was changed
         */
        public boolean clampMaxBytesPerPage() {
            if (maxBytesPerPage != null && maxBytesPerPage > MAX_BYTES_PER_PAGE_CEILING) {
                maxBytesPerPage = MAX_BYTES_PER_PAGE_CEILING;
                return true;
            }
            return false;
        }

        /**
         * The largest dollar budget a source accepts: high enough for any real
         * ingestion, low enough that a typo of a few zeros is caught.
         */
        public static final double MAX_BUDGET_USD = 1_000_000;

        /** The smallest: one micro-dollar, the unit the budget ledger counts in. */
        public static final double MIN_BUDGET_USD = 0.000_001;

        /** One message per price above its range. */
        public List<String> priceProblems(String sourceName) {
            List<String> problems = new ArrayList<>();
            ConfiguredPrices.checkTokenPrice(costPerMillionTokens, "costPerMillionTokens of ingestion source '" + sourceName + "'", problems);
            ConfiguredPrices.checkUnitPrice(mediaCostPerItemUsd, "mediaCostPerItemUsd of ingestion source '" + sourceName + "'", problems);
            return problems;
        }

        private static void requireBudget(Double value, String field, String sourceName) {
            if (value == null) {
                return;
            }
            if (!Double.isFinite(value) || value < MIN_BUDGET_USD || value > MAX_BUDGET_USD) {
                throw new IllegalArgumentException(field + " of ingestion source '" + sourceName
                        + "' must be a dollar amount between " + MIN_BUDGET_USD + " and " + (long) MAX_BUDGET_USD
                        + ", got: " + value + ". Leave it unset for no ceiling");
            }
        }

        /** Whether any dollar ceiling is set, which needs a price to enforce. */
        public boolean hasDollarBudget() {
            return maxCostPerRunUsd != null || maxCostPerDayUsd != null;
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
            // Clamped for documents stored before the ceiling was validated.
            return maxBytesPerPage == null ? 5L * 1024 * 1024 : Math.min(maxBytesPerPage, MAX_BYTES_PER_PAGE_CEILING);
        }

        public int timeBudgetMinutesOrDefault() {
            return timeBudgetMinutes == null ? 10 : timeBudgetMinutes;
        }

        /**
         * Whether hidden text is left out, for a source that is or is not an upload —
         * see {@link #visibleTextOnly}.
         */
        public boolean visibleTextOnlyOrDefault(boolean upload) {
            return visibleTextOnly == null ? upload : visibleTextOnly;
        }

        public Boolean getVisibleTextOnly() {
            return visibleTextOnly;
        }

        public void setVisibleTextOnly(Boolean visibleTextOnly) {
            this.visibleTextOnly = visibleTextOnly;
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

        public Double getMaxCostPerRunUsd() {
            return maxCostPerRunUsd;
        }

        public void setMaxCostPerRunUsd(Double maxCostPerRunUsd) {
            this.maxCostPerRunUsd = maxCostPerRunUsd;
        }

        public Double getMaxCostPerDayUsd() {
            return maxCostPerDayUsd;
        }

        public void setMaxCostPerDayUsd(Double maxCostPerDayUsd) {
            this.maxCostPerDayUsd = maxCostPerDayUsd;
        }

        public Long getMaxBytesPerPage() {
            return maxBytesPerPage;
        }

        public void setMaxBytesPerPage(Long maxBytesPerPage) {
            this.maxBytesPerPage = maxBytesPerPage;
        }

        /** Never null — an absent media block means media is off. */
        public MediaSourceSettings mediaOrDefault() {
            return media == null ? new MediaSourceSettings() : media;
        }

        public MediaSourceSettings getMedia() {
            return media;
        }

        public void setMedia(MediaSourceSettings media) {
            this.media = media;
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

        public Double getMediaCostPerItemUsd() {
            return mediaCostPerItemUsd;
        }

        public void setMediaCostPerItemUsd(Double mediaCostPerItemUsd) {
            this.mediaCostPerItemUsd = mediaCostPerItemUsd;
        }

        public double mediaCostPerItemUsdOrDefault() {
            // The default too: an operator may set a maximum below it.
            return ConfiguredPrices.clampPerCall(mediaCostPerItemUsd == null ? (Double) DEFAULT_MEDIA_COST_PER_ITEM_USD : mediaCostPerItemUsd,
                    "a media item (mediaCostPerItemUsd of an ingestion source)");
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
