/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.attachments.DerivedCaps;
import ai.labs.eddi.engine.attachments.LibraryStoreSupport;
import ai.labs.eddi.engine.documents.job.DocumentJobLimits;
import ai.labs.eddi.engine.documents.job.DocumentJobRunLimits;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.documents.library.LibraryRetention;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import io.smallrye.config.Expressions;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.ConfigProvider;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The operator properties the documents feature reads at runtime.
 *
 * <p>
 * <b>Deployment defaults</b> follow one convention:
 * {@code eddi.documents.defaults.<path>}, where {@code <path>} is the dotted
 * designer path of the agent's {@code documents} block — e.g.
 * {@code eddi.documents.defaults.split.maxUnitTokens=8000}. A default applies
 * where the designer left the key unset, and only to a key that is available in
 * this version. <b>Bounds</b> come from {@link DocumentBounds}.
 * </p>
 *
 * <p>
 * Append-only: each package that adds an operator property for documents adds
 * its accessor here in a delimited block.
 * </p>
 */
@ApplicationScoped
public class DocumentSettings {

    /** Prefix of every deployment default for a designer key. */
    public static final String DEFAULTS_PREFIX = "eddi.documents.defaults.";

    private static final DocumentSettings NONE = new DocumentSettings(path -> Optional.empty(), DocumentBounds.none(), true);

    private Function<String, Optional<String>> defaults;
    private DocumentBounds bounds;
    /**
     * Built by {@link #of} or {@link #none} rather than by CDI: such settings never
     * read the deployment's configuration, whatever {@link #bounds} they hold.
     */
    private boolean explicit;

    /** CDI: the deployment's configuration. */
    public DocumentSettings() {
        this(path -> ConfigProvider.getConfig().getOptionalValue(DEFAULTS_PREFIX + path, String.class), null, false);
    }

    private DocumentSettings(Function<String, Optional<String>> defaults, DocumentBounds bounds, boolean explicit) {
        this.defaults = defaults;
        this.bounds = bounds;
        this.explicit = explicit;
    }

    /**
     * Explicit defaults (keyed by designer path, without the prefix) and bounds.
     * {@code null} bounds read the deployment's current bounds; the derived-blob
     * caps of explicit settings are always the built-in defaults.
     */
    public static DocumentSettings of(Map<String, String> defaults, DocumentBounds bounds) {
        Map<String, String> copy = Map.copyOf(defaults);
        return new DocumentSettings(path -> Optional.ofNullable(copy.get(path)), bounds, true);
    }

    /** No operator default and no bound: the built-in defaults apply. */
    public static DocumentSettings none() {
        return NONE;
    }

    /** The operator default for a designer path, as configured (unparsed). */
    public Optional<String> defaultFor(String path) {
        String value = defaults.apply(path).map(String::strip).orElse(null);
        return value == null || value.isEmpty() ? Optional.empty() : Optional.of(value);
    }

    /**
     * The operator bounds. A CDI instance reads them <b>on every call</b>, never
     * caching: the save validator reads {@link DocumentBounds#current()} fresh on
     * every save, so a deploy must see the same values a save would (a resolution
     * reads them once, at its start). Explicit settings ({@link #of}) return the
     * bounds they were given.
     */
    public DocumentBounds bounds() {
        return bounds != null ? bounds : DocumentBounds.current();
    }

    // --- WP-0.1: the mechanism only; later packages append below ---

    // --- WP-2a.2: per-source caps on derived blobs ---

    /**
     * The per-source caps on derived blobs ({@code eddi.attachments.derived.*}).
     * The attachment stores enforce them, reading the same properties; this is for
     * runtime code that wants to know a cap before it produces a view. A CDI
     * instance reads the deployment's configuration on every call; explicit
     * settings ({@link #of}, {@link #none}) return the built-in defaults.
     */
    public DerivedCaps.Limits derivedCaps() {
        if (explicit) {
            return DerivedCaps.Limits.defaults();
        }
        Config config = ConfigProvider.getConfig();
        return new DerivedCaps.Limits(
                derived(config, "eddi.attachments.derived.max-per-source", DerivedCaps.DEFAULT_MAX_PER_SOURCE),
                derived(config, "eddi.attachments.derived.max-total-bytes-per-source", DerivedCaps.DEFAULT_MAX_TOTAL_BYTES_PER_SOURCE),
                derived(config, "eddi.attachments.derived.max-slices-per-source", DerivedCaps.DEFAULT_MAX_SLICES_PER_SOURCE),
                derived(config, "eddi.attachments.derived.max-slice-bytes-per-source", DerivedCaps.DEFAULT_MAX_SLICE_BYTES_PER_SOURCE),
                derived(config, "eddi.attachments.derived.max-text-bytes-per-source", DerivedCaps.DEFAULT_MAX_TEXT_BYTES_PER_SOURCE));
    }

    private static long derived(Config config, String property, long fallback) {
        return config.getOptionalValue(property, Long.class).orElse(fallback);
    }

    // --- WP-4.2: windowed reading of large PDFs ---

    /**
     * Pages one window of a large PDF holds
     * ({@code eddi.documents.structure.window-pages}, default 50): the document is
     * opened afresh per window, and a crash loses at most one. Values below 1 fall
     * back to the default. Explicit settings with non-null bounds return the
     * default; null bounds read the deployment configuration.
     */
    public int windowPages() {
        if (bounds != null) {
            return PdfWindowReader.DEFAULT_WINDOW_PAGES;
        }
        int pages = ConfigProvider.getConfig().getOptionalValue("eddi.documents.structure.window-pages", Integer.class)
                .orElse(PdfWindowReader.DEFAULT_WINDOW_PAGES);
        return pages > 0 ? pages : PdfWindowReader.DEFAULT_WINDOW_PAGES;
    }

    /**
     * How long one window may take
     * ({@code eddi.documents.structure.window-deadline-seconds}, default 90).
     * Values below 1 fall back to the default. Explicit settings return the
     * default.
     */
    public Duration windowDeadline() {
        if (bounds != null) {
            return PdfWindowReader.DEFAULT_WINDOW_DEADLINE;
        }
        long seconds = ConfigProvider.getConfig()
                .getOptionalValue("eddi.documents.structure.window-deadline-seconds", Long.class)
                .orElse(PdfWindowReader.DEFAULT_WINDOW_DEADLINE.toSeconds());
        return seconds > 0 ? Duration.ofSeconds(seconds) : PdfWindowReader.DEFAULT_WINDOW_DEADLINE;
    }

    /**
     * How long one whole read of a large PDF may take, all its windows and passes
     * together ({@code eddi.documents.structure.read-deadline-seconds}, default
     * 600). A turn's read; a background job sets a longer one of its own. Values
     * below 1 fall back to the default. Explicit settings with non-null bounds
     * return the default; null bounds read the deployment configuration.
     */
    public Duration readDeadline() {
        if (bounds != null) {
            return PdfWindowReader.DEFAULT_READ_DEADLINE;
        }
        long seconds = ConfigProvider.getConfig()
                .getOptionalValue("eddi.documents.structure.read-deadline-seconds", Long.class)
                .orElse(PdfWindowReader.DEFAULT_READ_DEADLINE.toSeconds());
        return seconds > 0 ? Duration.ofSeconds(seconds) : PdfWindowReader.DEFAULT_READ_DEADLINE;
    }

    // --- WP-6.1: the deployment's default document index ---

    /**
     * The deployment's default document index: a RAG configuration id or URI,
     * validated at startup ({@code DocumentIndexDefaultCheck}) and before every
     * write. Unset by default: without it, and without a task's
     * {@code documents.index.rag}, document search stays lexical.
     */
    public static final String INDEX_DEFAULT_RAG = "eddi.documents.index.default-rag";

    /** {@link #INDEX_DEFAULT_RAG}, when set to something other than blank. */
    public Optional<String> indexDefaultRag() {
        return ConfigProvider.getConfig().getOptionalValue(INDEX_DEFAULT_RAG, String.class).map(String::strip).filter(value -> !value.isEmpty());
    }

    // --- WP-4b.1: daily document spend ceilings ---

    /**
     * The cumulative daily ceilings and the bucket retention
     * ({@code eddi.documents.spend.*}). A CDI instance reads the deployment's
     * configuration on every call; explicit settings ({@link #of}, {@link #none})
     * return the built-in defaults (no ceiling, 35 days).
     */
    public DocumentSpendLimits spendLimits() {
        if (explicit) {
            return DocumentSpendLimits.defaults();
        }
        return spendLimits(ConfigProvider.getConfig());
    }

    /**
     * A malformed ceiling throws: admission fails closed on it, as on an unreadable
     * counter. A malformed retention does not: it has nothing to do with admitting
     * work, so it falls back to the default (35 days) and says so once, rather than
     * refusing every document job with a message about the ceilings.
     */
    static DocumentSpendLimits spendLimits(Config config) {
        return new DocumentSpendLimits(usd(config.getOptionalValue(DocumentSpendLimits.MAX_PER_USER_PER_DAY, Double.class)),
                usd(config.getOptionalValue(DocumentSpendLimits.MAX_PER_TEAM_PER_DAY, Double.class)), retentionDays(config));
    }

    private static int retentionDays(Config config) {
        try {
            return config.getOptionalValue(DocumentSpendLimits.RETENTION_DAYS, Integer.class).orElse(DocumentSpendLimits.DEFAULT_RETENTION_DAYS);
        } catch (RuntimeException e) {
            if (RETENTION_WARNED.compareAndSet(false, true)) {
                LOGGER.warnf("%s is not a whole number of days; using the default of %d days", DocumentSpendLimits.RETENTION_DAYS,
                        DocumentSpendLimits.DEFAULT_RETENTION_DAYS);
            }
            return DocumentSpendLimits.DEFAULT_RETENTION_DAYS;
        }
    }

    private static final Logger LOGGER = Logger.getLogger(DocumentSettings.class);
    private static final AtomicBoolean RETENTION_WARNED = new AtomicBoolean();

    private static OptionalDouble usd(Optional<Double> value) {
        return value.map(OptionalDouble::of).orElse(OptionalDouble.empty());
    }

    // --- WP-2b.2a: the pixel cap on embedded images ---

    /** The most pixels one embedded image may declare before it is decoded. */
    public static final String IMAGES_MAX_PIXELS = "eddi.documents.images.max-pixels";

    /** {@link #IMAGES_MAX_PIXELS} unless set: 40 megapixels. */
    public static final long DEFAULT_IMAGES_MAX_PIXELS = 40_000_000L;

    /**
     * {@link #IMAGES_MAX_PIXELS}: an image that declares more pixels, or a mask
     * that does, is refused before anything is allocated for it. A CDI instance
     * reads the deployment's configuration on every call, and a value that is not a
     * positive number falls back to the default; explicit settings ({@link #of},
     * {@link #none}) return the default.
     */
    public long imagesMaxPixels() {
        if (explicit) {
            return DEFAULT_IMAGES_MAX_PIXELS;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue("eddi.documents.images.max-pixels", Long.class)
                    .filter(pixels -> pixels > 0).orElse(DEFAULT_IMAGES_MAX_PIXELS);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_IMAGES_MAX_PIXELS;
        }
    }

    // --- WP-5a.1: the personal library's store limits ---

    /**
     * The personal library's limits ({@code eddi.documents.library.max-per-user},
     * {@code .max-total-bytes-per-user}, {@code .retention-days},
     * {@code .max-grants-per-document}). The attachment stores enforce them,
     * reading the same properties; this is for runtime code that names a limit to a
     * user before the store refuses. A CDI instance reads the deployment's
     * configuration on every call; explicit settings return the built-in defaults.
     */
    public LibraryStoreSupport.Limits libraryLimits() {
        if (bounds != null) {
            return LibraryStoreSupport.Limits.defaults();
        }
        Config config = ConfigProvider.getConfig();
        return new LibraryStoreSupport.Limits(
                derived(config, "eddi.documents.library.max-per-user", LibraryStoreSupport.DEFAULT_MAX_PER_USER),
                derived(config, "eddi.documents.library.max-total-bytes-per-user", LibraryStoreSupport.DEFAULT_MAX_TOTAL_BYTES_PER_USER),
                (int) derived(config, "eddi.documents.library.retention-days", LibraryStoreSupport.DEFAULT_RETENTION_DAYS),
                (int) derived(config, "eddi.documents.library.max-grants-per-document", LibraryStoreSupport.DEFAULT_MAX_GRANTS_PER_DOCUMENT));
    }

    // --- WP-2b.2b: images taken from one document ---

    /** The most images taken from one document, across all its units. */
    public static final String IMAGES_MAX_PER_DOCUMENT = "eddi.documents.images.max-per-document";

    /** {@link #IMAGES_MAX_PER_DOCUMENT} unless set. */
    public static final int DEFAULT_IMAGES_MAX_PER_DOCUMENT = 300;

    // --- WP-5a.2: the library tools ---

    /** {@link LibraryIdentity#ALLOW_SELF_ASSERTED} unless set. */
    public static final boolean DEFAULT_LIBRARY_ALLOW_SELF_ASSERTED = false;

    /**
     * The library scopes this deployment offers at all; an agent's
     * {@code library.scopes} are narrowed to them.
     */
    public static final String LIBRARY_ALLOWED_SCOPES = "eddi.documents.library.allowed-scopes";

    /** {@link #LIBRARY_ALLOWED_SCOPES} unless set. */
    public static final List<String> DEFAULT_LIBRARY_ALLOWED_SCOPES = List.of("self", "global", "team");

    /**
     * Most {@code saveToLibrary} and {@code removeFromLibrary} calls, together, in
     * one turn of a conversation.
     */
    public static final String LIBRARY_MAX_CHANGES_PER_TURN = "eddi.documents.library.tools.max-changes-per-turn";

    /** {@link #LIBRARY_MAX_CHANGES_PER_TURN} unless set. */
    public static final int DEFAULT_LIBRARY_MAX_CHANGES_PER_TURN = 3;

    /** Most {@code openLibraryDocument} calls in one turn of a conversation. */
    public static final String LIBRARY_MAX_OPENS_PER_TURN = "eddi.documents.library.tools.max-opens-per-turn";

    /** {@link #LIBRARY_MAX_OPENS_PER_TURN} unless set. */
    public static final int DEFAULT_LIBRARY_MAX_OPENS_PER_TURN = 5;

    /**
     * {@link LibraryIdentity#ALLOW_SELF_ASSERTED}: whether a self-asserted user id
     * may have a library. Anything but {@code true} reads as {@code false};
     * Explicit settings with non-null bounds return the default; null bounds read
     * the deployment configuration.
     */
    public boolean libraryAllowSelfAsserted() {
        if (bounds != null) {
            return DEFAULT_LIBRARY_ALLOW_SELF_ASSERTED;
        }
        return ConfigProvider.getConfig().getOptionalValue(LibraryIdentity.ALLOW_SELF_ASSERTED, String.class)
                .map(value -> "true".equalsIgnoreCase(value.strip())).orElse(DEFAULT_LIBRARY_ALLOW_SELF_ASSERTED);
    }

    /**
     * {@link #LIBRARY_ALLOWED_SCOPES}, lower-cased; an unset or blank property is
     * the default (all scopes), unknown names are kept and simply match nothing.
     * Explicit settings with non-null bounds return the default; null bounds read
     * the deployment configuration.
     */
    public List<String> libraryAllowedScopes() {
        if (bounds != null) {
            return DEFAULT_LIBRARY_ALLOWED_SCOPES;
        }
        String configured = ConfigProvider.getConfig().getOptionalValue(LIBRARY_ALLOWED_SCOPES, String.class).map(String::strip)
                .orElse("");
        if (configured.isEmpty()) {
            return DEFAULT_LIBRARY_ALLOWED_SCOPES;
        }
        return Arrays.stream(configured.split(",")).map(s -> s.strip().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * {@link #LIBRARY_MAX_CHANGES_PER_TURN}; a value that is not a positive number
     * falls back to the default, and explicit settings return it.
     */
    public int libraryMaxChangesPerTurn() {
        if (bounds != null) {
            return DEFAULT_LIBRARY_MAX_CHANGES_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(LIBRARY_MAX_CHANGES_PER_TURN, Integer.class).filter(changes -> changes > 0)
                    .orElse(DEFAULT_LIBRARY_MAX_CHANGES_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_LIBRARY_MAX_CHANGES_PER_TURN;
        }
    }

    /**
     * {@link #LIBRARY_MAX_OPENS_PER_TURN}; a value that is not a positive number
     * falls back to the default, and explicit settings return it.
     */
    public int libraryMaxOpensPerTurn() {
        if (bounds != null) {
            return DEFAULT_LIBRARY_MAX_OPENS_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(LIBRARY_MAX_OPENS_PER_TURN, Integer.class).filter(opens -> opens > 0)
                    .orElse(DEFAULT_LIBRARY_MAX_OPENS_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_LIBRARY_MAX_OPENS_PER_TURN;
        }
    }

    /**
     * {@link #IMAGES_MAX_PER_DOCUMENT}: once this many images of one document are
     * stored, further ones become placeholders. Also caps how many one unit may
     * take. A CDI instance reads the deployment's configuration on every call, and
     * a value that is not a positive number falls back to the default; explicit
     * settings ({@link #of}, {@link #none}) return the default.
     */
    public int imagesMaxPerDocument() {
        if (bounds != null) {
            return DEFAULT_IMAGES_MAX_PER_DOCUMENT;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(IMAGES_MAX_PER_DOCUMENT, Integer.class).filter(count -> count > 0)
                    .orElse(DEFAULT_IMAGES_MAX_PER_DOCUMENT);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_IMAGES_MAX_PER_DOCUMENT;
        }
    }

    // --- WP-2a.6: the document tools ---

    /** Most {@code readDocumentUnit} calls one LLM task may make in one turn. */
    public static final String TOOLS_MAX_READS_PER_TURN = "eddi.documents.tools.max-reads-per-turn";

    /** {@link #TOOLS_MAX_READS_PER_TURN} unless set. */
    public static final int DEFAULT_TOOLS_MAX_READS_PER_TURN = 10;

    /**
     * {@link #TOOLS_MAX_READS_PER_TURN}. A CDI instance reads the deployment's
     * configuration on every call, and a value that is not a positive number falls
     * back to the default; explicit settings ({@link #of}, {@link #none}) return
     * the default.
     */
    public int toolsMaxReadsPerTurn() {
        if (bounds != null) {
            return DEFAULT_TOOLS_MAX_READS_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(TOOLS_MAX_READS_PER_TURN, Integer.class).filter(reads -> reads > 0)
                    .orElse(DEFAULT_TOOLS_MAX_READS_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_TOOLS_MAX_READS_PER_TURN;
        }
    }

    // --- WP-4.4b: lexical searchDocument ---

    /** Most {@code searchDocument} calls one LLM task may make in one turn. */
    public static final String TOOLS_MAX_SEARCHES_PER_TURN = "eddi.documents.tools.max-searches-per-turn";

    /** {@link #TOOLS_MAX_SEARCHES_PER_TURN} unless set. */
    public static final int DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN = 5;

    /** The most stored bytes one {@code searchDocument} call reads. */
    public static final String SEARCH_MAX_SCAN_BYTES = "eddi.documents.search.max-scan-bytes";

    /** {@link #SEARCH_MAX_SCAN_BYTES} unless set: 64 MiB. */
    public static final long DEFAULT_SEARCH_MAX_SCAN_BYTES = 67_108_864L;

    /**
     * {@link #TOOLS_MAX_SEARCHES_PER_TURN}. A CDI instance reads the deployment's
     * configuration on every call, and a value that is not a positive number falls
     * back to the default; explicit settings ({@link #of}, {@link #none}) return
     * the default.
     */
    public int toolsMaxSearchesPerTurn() {
        if (explicit) {
            return DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(TOOLS_MAX_SEARCHES_PER_TURN, Integer.class).filter(calls -> calls > 0)
                    .orElse(DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_TOOLS_MAX_SEARCHES_PER_TURN;
        }
    }

    /**
     * {@link #SEARCH_MAX_SCAN_BYTES}: a search reads stored text until the next
     * part would take it past this, then reports the pages it covered. A CDI
     * instance reads the deployment's configuration on every call, and a value that
     * is not a positive number falls back to the default; explicit settings return
     * the default.
     */
    public long searchMaxScanBytes() {
        if (explicit) {
            return DEFAULT_SEARCH_MAX_SCAN_BYTES;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(SEARCH_MAX_SCAN_BYTES, Long.class).filter(bytes -> bytes > 0)
                    .orElse(DEFAULT_SEARCH_MAX_SCAN_BYTES);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_SEARCH_MAX_SCAN_BYTES;
        }
    }

    // --- WP-4b.2: the background summary ---

    /** Most {@code summarizeDocument} calls one LLM task may make in one turn. */
    public static final String SUMMARY_MAX_CALLS_PER_TURN = "eddi.documents.summary.max-calls-per-turn";

    /** {@link #SUMMARY_MAX_CALLS_PER_TURN} unless set. */
    public static final int DEFAULT_SUMMARY_MAX_CALLS_PER_TURN = 1;

    /** Most summary jobs started for one document per UTC day. */
    public static final String SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY = "eddi.documents.summary.max-calls-per-document-per-day";

    /** {@link #SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY} unless set. */
    public static final int DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY = 3;

    /**
     * Tokens one page is estimated at before a document's structure is known (the
     * rough summary estimate).
     */
    public static final String ESTIMATE_TOKENS_PER_PAGE = "eddi.documents.estimate.tokens-per-page";

    /** {@link #ESTIMATE_TOKENS_PER_PAGE} unless set. */
    public static final int DEFAULT_ESTIMATE_TOKENS_PER_PAGE = 500;

    /**
     * {@link #SUMMARY_MAX_CALLS_PER_TURN}. A CDI instance reads the deployment's
     * configuration on every call, and a value that is not a positive number falls
     * back to the default; explicit settings return the default.
     */
    public int summaryMaxCallsPerTurn() {
        if (explicit) {
            return DEFAULT_SUMMARY_MAX_CALLS_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(SUMMARY_MAX_CALLS_PER_TURN, Integer.class).filter(calls -> calls > 0)
                    .orElse(DEFAULT_SUMMARY_MAX_CALLS_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_SUMMARY_MAX_CALLS_PER_TURN;
        }
    }

    /**
     * {@link #SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY}. A CDI instance reads the
     * deployment's configuration on every call, and a value that is not a positive
     * number falls back to the default; explicit settings return the default.
     */
    public int summaryMaxCallsPerDocumentPerDay() {
        if (explicit) {
            return DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY, Integer.class).filter(calls -> calls > 0)
                    .orElse(DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_SUMMARY_MAX_CALLS_PER_DOCUMENT_PER_DAY;
        }
    }

    /**
     * {@link #ESTIMATE_TOKENS_PER_PAGE}. A CDI instance reads the deployment's
     * configuration on every call, and a value that is not a positive number falls
     * back to the default; explicit settings return the default.
     */
    public int estimateTokensPerPage() {
        if (explicit) {
            return DEFAULT_ESTIMATE_TOKENS_PER_PAGE;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(ESTIMATE_TOKENS_PER_PAGE, Integer.class).filter(tokens -> tokens > 0)
                    .orElse(DEFAULT_ESTIMATE_TOKENS_PER_PAGE);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_ESTIMATE_TOKENS_PER_PAGE;
        }
    }

    // --- WP-4.3a: background document jobs ---

    /**
     * The limits on background document jobs ({@code eddi.documents.processing.*}).
     * A CDI instance reads the deployment's configuration on every call, so a
     * changed limit applies at the next sweep; explicit settings ({@link #of},
     * {@link #none}) return the built-in defaults. A value below a limit's minimum
     * reads as the minimum; a value that is not a number makes every limit fall
     * back to its default (they are capacities, so failing a sweep or a request
     * over a typo would only stall the queue).
     */
    public DocumentJobLimits jobLimits() {
        if (bounds != null) {
            return DocumentJobLimits.defaults();
        }
        try {
            return configuredJobLimits(ConfigProvider.getConfig());
        } catch (IllegalArgumentException notANumber) {
            return DocumentJobLimits.defaults();
        }
    }

    private static DocumentJobLimits configuredJobLimits(Config config) {
        return new DocumentJobLimits(
                config.getOptionalValue(DocumentJobLimits.MAX_CONCURRENT, Integer.class).orElse(DocumentJobLimits.DEFAULT_MAX_CONCURRENT),
                config.getOptionalValue(DocumentJobLimits.MAX_CONCURRENT_PER_USER, Integer.class)
                        .orElse(DocumentJobLimits.DEFAULT_MAX_CONCURRENT_PER_USER),
                config.getOptionalValue(DocumentJobLimits.MAX_CONCURRENT_PER_TEAM, Integer.class)
                        .orElse(DocumentJobLimits.DEFAULT_MAX_CONCURRENT_PER_TEAM),
                config.getOptionalValue(DocumentJobLimits.MAX_QUEUED_PER_USER, Integer.class).orElse(DocumentJobLimits.DEFAULT_MAX_QUEUED_PER_USER),
                config.getOptionalValue(DocumentJobLimits.MAX_QUEUED, Integer.class).orElse(DocumentJobLimits.DEFAULT_MAX_QUEUED),
                config.getOptionalValue(DocumentJobLimits.MAX_ATTEMPTS, Integer.class).orElse(DocumentJobLimits.DEFAULT_MAX_ATTEMPTS),
                Duration.ofSeconds(config.getOptionalValue(DocumentJobLimits.HEARTBEAT_STALE_SECONDS, Long.class)
                        .orElse(DocumentJobLimits.DEFAULT_HEARTBEAT_STALE_SECONDS)));
    }

    // --- WP-4.3b: what one document job may do ---

    /**
     * One year: a larger {@code max-job-minutes} reads as this, never overflows a
     * {@link Duration}.
     */
    private static final long MAX_JOB_MINUTES_CEILING = 365L * 24 * 60;

    /**
     * The limits on one running document job
     * ({@code eddi.documents.processing.max-pages},
     * {@code .max-pages-per-user-per-day}, {@code .max-job-minutes}). A CDI
     * instance reads the deployment's configuration on every call; explicit
     * settings ({@link #of}, {@link #none}) return the built-in defaults. A value
     * below a limit's minimum reads as the minimum; a value that is not a number
     * makes every limit fall back to its default, as for {@link #jobLimits()}.
     */
    public DocumentJobRunLimits jobRunLimits() {
        if (bounds != null) {
            return DocumentJobRunLimits.defaults();
        }
        try {
            Config config = ConfigProvider.getConfig();
            return new DocumentJobRunLimits(
                    config.getOptionalValue(DocumentJobRunLimits.MAX_PAGES, Integer.class).orElse(DocumentJobRunLimits.DEFAULT_MAX_PAGES),
                    config.getOptionalValue(DocumentJobRunLimits.MAX_PAGES_PER_USER_PER_DAY, Long.class)
                            .orElse(DocumentJobRunLimits.DEFAULT_MAX_PAGES_PER_USER_PER_DAY),
                    Duration.ofMinutes(Math.min(MAX_JOB_MINUTES_CEILING, config.getOptionalValue(DocumentJobRunLimits.MAX_JOB_MINUTES, Long.class)
                            .orElse(DocumentJobRunLimits.DEFAULT_MAX_JOB_MINUTES))));
        } catch (IllegalArgumentException notANumber) {
            return DocumentJobRunLimits.defaults();
        }
    }

    /** {@code eddi.attachments.max-size-bytes} unless set: 20 MB, as the stores. */
    public static final long DEFAULT_ATTACHMENT_MAX_SIZE_BYTES = 20_971_520L;

    /**
     * {@code eddi.attachments.max-size-bytes} (WP-4.3b reads it): the largest blob
     * the attachment stores hold in memory, and so the largest derived file they
     * accept. A background job keeps each part it stores below it. Explicit
     * settings return the default.
     */
    public long attachmentMaxSizeBytes() {
        if (bounds != null) {
            return DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue("eddi.attachments.max-size-bytes", Long.class).filter(bytes -> bytes > 0)
                    .orElse(DEFAULT_ATTACHMENT_MAX_SIZE_BYTES);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
        }
    }

    // --- WP-2b.3: ordered blocks, AUTO_EXPAND, extractDocumentImages ---

    /**
     * Prefix of the per-provider cap on the images one request carries from
     * documents: {@code eddi.documents.max-images-per-request.<provider>}, the
     * provider as an LLM task's {@code type} names it (e.g. {@code anthropic}).
     */
    public static final String MAX_IMAGES_PER_REQUEST_PREFIX = "eddi.documents.max-images-per-request.";

    /** Tokens one image is estimated at, when units are fitted into a budget. */
    public static final String ESTIMATE_TOKENS_PER_IMAGE = "eddi.documents.estimate.tokens-per-image";

    /**
     * {@link #ESTIMATE_TOKENS_PER_IMAGE} unless set: about what an image of the
     * default {@code images.maxEdgePx} (1568 pixels) costs on the providers that
     * publish a figure.
     */
    public static final int DEFAULT_ESTIMATE_TOKENS_PER_IMAGE = 1_600;

    /**
     * Most {@code extractDocumentImages} calls one LLM task may make in one turn.
     */
    public static final String TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN = "eddi.documents.tools.max-image-extractions-per-turn";

    /** {@link #TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN} unless set. */
    public static final int DEFAULT_TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN = 3;

    /**
     * The most images one request to {@code provider} may carry from documents, or
     * empty when the operator set none — then {@code images.maxPerUnit} and the
     * byte budgets alone limit them. A CDI instance reads the deployment's
     * configuration on every call; a value that is not a positive number counts as
     * unset. Explicit settings ({@link #of}, {@link #none}) set none.
     */
    public OptionalInt maxImagesPerRequest(String provider) {
        if (bounds != null || provider == null || provider.isBlank()) {
            return OptionalInt.empty();
        }
        // The constant is a prefix, not a property: the property is this name.
        String property = MAX_IMAGES_PER_REQUEST_PREFIX + provider.strip().toLowerCase(Locale.ROOT);
        try {
            return ConfigProvider.getConfig().getOptionalValue(property, Integer.class).filter(count -> count > 0).map(OptionalInt::of)
                    .orElse(OptionalInt.empty());
        } catch (IllegalArgumentException notANumber) {
            return OptionalInt.empty();
        }
    }

    /**
     * {@link #ESTIMATE_TOKENS_PER_IMAGE}. A CDI instance reads the deployment's
     * configuration on every call; a negative value or one that is not a number
     * falls back to the default. Explicit settings with non-null bounds return the
     * default; null bounds read the deployment configuration.
     */
    public int estimateTokensPerImage() {
        if (bounds != null) {
            return DEFAULT_ESTIMATE_TOKENS_PER_IMAGE;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(ESTIMATE_TOKENS_PER_IMAGE, Integer.class).filter(tokens -> tokens >= 0)
                    .orElse(DEFAULT_ESTIMATE_TOKENS_PER_IMAGE);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_ESTIMATE_TOKENS_PER_IMAGE;
        }
    }

    /**
     * {@link #TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN}. A CDI instance reads the
     * deployment's configuration on every call, and a value that is not a positive
     * number falls back to the default; explicit settings with non-null bounds
     * return the default; null bounds read the deployment configuration.
     */
    public int toolsMaxImageExtractionsPerTurn() {
        if (bounds != null) {
            return DEFAULT_TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN, Integer.class)
                    .filter(calls -> calls > 0).orElse(DEFAULT_TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_TOOLS_MAX_IMAGE_EXTRACTIONS_PER_TURN;
        }
    }

    // --- WP-8.1: embedded audio files ---

    /** Most embedded files one document read looks at. */
    public static final String EMBEDDED_FILES_MAX_ENUMERATED = "eddi.documents.embedded-files.max-enumerated";

    /** {@link #EMBEDDED_FILES_MAX_ENUMERATED} unless set. */
    public static final int DEFAULT_EMBEDDED_FILES_MAX_ENUMERATED = 50;

    /**
     * Tokens one second of audio is estimated at, when units are fitted into a
     * budget.
     */
    public static final String ESTIMATE_TOKENS_PER_AUDIO_SECOND = "eddi.documents.estimate.tokens-per-audio-second";

    /**
     * {@link #ESTIMATE_TOKENS_PER_AUDIO_SECOND} unless set: the figure Google
     * publishes for Gemini (32 tokens per second), the only provider that publishes
     * one.
     */
    public static final int DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND = 32;

    /**
     * {@link #EMBEDDED_FILES_MAX_ENUMERATED}: the embedded files — name-tree
     * entries and file-attachment annotations together — one read lists, and the
     * most the manifest lists. A CDI instance reads the deployment's configuration
     * on every call, and a value that is not a positive number falls back to the
     * default; explicit settings ({@link #of}, {@link #none}) return the default.
     */
    public int embeddedFilesMaxEnumerated() {
        if (explicit) {
            return DEFAULT_EMBEDDED_FILES_MAX_ENUMERATED;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(EMBEDDED_FILES_MAX_ENUMERATED, Integer.class)
                    .filter(count -> count > 0).orElse(DEFAULT_EMBEDDED_FILES_MAX_ENUMERATED);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_EMBEDDED_FILES_MAX_ENUMERATED;
        }
    }

    /**
     * {@link #ESTIMATE_TOKENS_PER_AUDIO_SECOND}. A CDI instance reads the
     * deployment's configuration on every call; a negative value or one that is not
     * a number falls back to the default. Explicit settings return the default.
     */
    public int estimateTokensPerAudioSecond() {
        if (explicit) {
            return DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(ESTIMATE_TOKENS_PER_AUDIO_SECOND, Integer.class)
                    .filter(tokens -> tokens >= 0).orElse(DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_ESTIMATE_TOKENS_PER_AUDIO_SECOND;
        }
    }

    // --- WP-2b.4: page and region rendering ---

    /** Most renderings one read produces. */
    public static final String RENDER_MAX_PAGES_PER_WINDOW = "eddi.documents.render.max-pages-per-window";

    /** Default of {@link #RENDER_MAX_PAGES_PER_WINDOW}. */
    public static final int DEFAULT_RENDER_MAX_PAGES_PER_WINDOW = 30;

    /** Most renderings stored for one document. */
    public static final String RENDER_MAX_PAGES_PER_DOCUMENT = "eddi.documents.render.max-pages-per-document";

    /** Default of {@link #RENDER_MAX_PAGES_PER_DOCUMENT}. */
    public static final int DEFAULT_RENDER_MAX_PAGES_PER_DOCUMENT = 300;

    /**
     * Highest resolution an agent may ask for; the bound on
     * {@code images.renderDpi} ({@link DocumentBounds}).
     */
    public static final String RENDER_MAX_DPI = "eddi.documents.render.max-dpi";

    /** Default of {@link #RENDER_MAX_DPI}. */
    public static final int DEFAULT_RENDER_MAX_DPI = 200;

    /** How long one read's renders may take. */
    public static final String RENDER_DEADLINE_SECONDS = "eddi.documents.render.deadline-seconds";

    /** Default of {@link #RENDER_DEADLINE_SECONDS}. */
    public static final int DEFAULT_RENDER_DEADLINE_SECONDS = 30;

    /**
     * {@link #RENDER_MAX_PAGES_PER_WINDOW}; a value that is not a positive number
     * falls back to the default. Explicit settings return the default.
     */
    public int renderMaxPagesPerWindow() {
        return positive(() -> ConfigProvider.getConfig().getOptionalValue(RENDER_MAX_PAGES_PER_WINDOW, Integer.class),
                DEFAULT_RENDER_MAX_PAGES_PER_WINDOW);
    }

    /**
     * {@link #RENDER_MAX_PAGES_PER_DOCUMENT}, as
     * {@link #renderMaxPagesPerWindow()}.
     */
    public int renderMaxPagesPerDocument() {
        return positive(() -> ConfigProvider.getConfig().getOptionalValue(RENDER_MAX_PAGES_PER_DOCUMENT, Integer.class),
                DEFAULT_RENDER_MAX_PAGES_PER_DOCUMENT);
    }

    /**
     * {@link #RENDER_MAX_DPI}, as {@link #renderMaxPagesPerWindow()}. The save-time
     * bound on {@code images.renderDpi} reads the same property; this is the
     * runtime cap, which holds even for settings without bounds.
     */
    public int renderMaxDpi() {
        return positive(() -> ConfigProvider.getConfig().getOptionalValue(RENDER_MAX_DPI, Integer.class), DEFAULT_RENDER_MAX_DPI);
    }

    /** {@link #RENDER_DEADLINE_SECONDS}, as {@link #renderMaxPagesPerWindow()}. */
    public Duration renderDeadline() {
        return Duration.ofSeconds(
                positive(() -> ConfigProvider.getConfig().getOptionalValue(RENDER_DEADLINE_SECONDS, Integer.class), DEFAULT_RENDER_DEADLINE_SECONDS));
    }

    // --- WP-8.3: structural tables and exportTable ---

    /**
     * Whether tables are detected at all: {@code false} turns detection and the
     * {@code exportTable} tool off for every agent (table text then flows as text,
     * as before phase 8).
     */
    public static final String TABLES_ENABLED = "eddi.documents.tables.enabled";

    /**
     * The confidence, 0 to 1, a detected table needs to become a table; below it
     * its text stays text (and its region image goes beside it when
     * {@code tables.image} asks).
     */
    public static final String TABLES_MIN_CONFIDENCE = "eddi.documents.tables.min-confidence";

    /** Default of {@link #TABLES_MIN_CONFIDENCE}. */
    public static final double DEFAULT_TABLES_MIN_CONFIDENCE = 0.7;

    /** Most {@code exportTable} calls one LLM task may make in one turn. */
    public static final String TOOLS_MAX_TABLE_EXPORTS_PER_TURN = "eddi.documents.tools.max-table-exports-per-turn";

    /** Default of {@link #TOOLS_MAX_TABLE_EXPORTS_PER_TURN}. */
    public static final int DEFAULT_TOOLS_MAX_TABLE_EXPORTS_PER_TURN = 3;

    /**
     * {@link #TABLES_ENABLED}; anything but {@code false} is on. Explicit settings
     * return on.
     */
    public boolean tablesEnabled() {
        if (explicit) {
            return true;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(TABLES_ENABLED, String.class).map(v -> !"false".equalsIgnoreCase(v.strip()))
                    .orElse(true);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * {@link #TABLES_MIN_CONFIDENCE}; a value outside 0..1 or not a number falls
     * back to the default. Explicit settings return the default.
     */
    public double tablesMinConfidence() {
        if (explicit) {
            return DEFAULT_TABLES_MIN_CONFIDENCE;
        }
        try {
            return ConfigProvider.getConfig().getOptionalValue(TABLES_MIN_CONFIDENCE, Double.class).filter(v -> v >= 0 && v <= 1)
                    .orElse(DEFAULT_TABLES_MIN_CONFIDENCE);
        } catch (IllegalArgumentException notANumber) {
            return DEFAULT_TABLES_MIN_CONFIDENCE;
        }
    }

    /**
     * {@link #TOOLS_MAX_TABLE_EXPORTS_PER_TURN}, as
     * {@link #renderMaxPagesPerWindow()}.
     */
    public int toolsMaxTableExportsPerTurn() {
        return positive(() -> ConfigProvider.getConfig().getOptionalValue(TOOLS_MAX_TABLE_EXPORTS_PER_TURN, Integer.class),
                DEFAULT_TOOLS_MAX_TABLE_EXPORTS_PER_TURN);
    }

    // --- end WP-8.3 ---

    private int positive(Supplier<Optional<Integer>> configured, int fallback) {
        if (explicit) {
            return fallback;
        }
        try {
            return configured.get().filter(value -> value > 0).orElse(fallback);
        } catch (IllegalArgumentException notANumber) {
            return fallback;
        }
    }

    // --- WP-5a.4: library retention ---

    /**
     * Explicit settings only: whether they allow unlimited library retention
     * ({@link #withUnlimitedRetention()}); a CDI instance reads the property.
     */
    private boolean unlimitedRetention;

    /**
     * A copy of explicit settings that allows unlimited library retention, as
     * {@value LibraryRetention#ALLOW_UNLIMITED_PROPERTY}{@code =true} would. For
     * tests and callers holding explicit settings; a CDI instance is returned
     * unchanged.
     */
    public DocumentSettings withUnlimitedRetention() {
        if (bounds == null) {
            return this;
        }
        DocumentSettings copy = new DocumentSettings(defaults, bounds, explicit);
        copy.unlimitedRetention = true;
        return copy;
    }

    /**
     * {@value LibraryRetention#ALLOW_UNLIMITED_PROPERTY}: whether an agent may keep
     * library documents until they are removed ({@code library.retentionDays: 0}).
     * A CDI instance reads the deployment's configuration on every call; anything
     * but {@code true} reads as {@code false}.
     */
    public boolean libraryUnlimitedRetentionAllowed() {
        if (bounds != null) {
            return unlimitedRetention;
        }
        return LibraryRetention.unlimitedAllowed();
    }

    /**
     * The retention to store on a document an agent with the resolved
     * {@code library.retentionDays} saves: {@link LibraryRetention#forDocument}
     * against the deployment's {@value LibraryRetention#RETENTION_DAYS_PROPERTY}.
     *
     * @return the document's own retention, {@code null} for the deployment's
     */
    public Integer libraryRetentionFor(Integer designerDays) {
        return LibraryRetention.forDocument(designerDays, libraryLimits().defaultRetentionDays(), libraryUnlimitedRetentionAllowed());
    }

    /**
     * The transcription model of an {@code openai} {@code documents.bridge.audio}
     * whose parameters name none.
     */
    public static final String BRIDGE_AUDIO_DEFAULT_MODEL = "eddi.documents.bridge.audio.default-model-name";

    /** The built-in {@link #BRIDGE_AUDIO_DEFAULT_MODEL}. */
    public static final String DEFAULT_BRIDGE_AUDIO_MODEL = "whisper-1";

    /**
     * {@link #BRIDGE_AUDIO_DEFAULT_MODEL}. A value with a {@code ${vars:…}}
     * reference is returned as written, for the bridge to resolve: Config would
     * read it as the property {@code vars} with a default. Every other value has
     * its {@code ${…}} property expressions expanded; a value cannot use both.
     * Explicit settings return the default.
     */
    public String bridgeAudioDefaultModel() {
        if (explicit) {
            return DEFAULT_BRIDGE_AUDIO_MODEL;
        }
        Supplier<Optional<String>> configured = () -> ConfigProvider.getConfig().getOptionalValue(BRIDGE_AUDIO_DEFAULT_MODEL, String.class);
        return Expressions.withoutExpansion(configured).filter(raw -> raw.contains("${vars:")).or(configured).map(String::strip)
                .filter(name -> !name.isEmpty()).orElse(DEFAULT_BRIDGE_AUDIO_MODEL);
    }

    /**
     * {@value LibraryRetention#REMOVAL_GRACE_DAYS_PROPERTY}: days a soft-removed
     * library document stays restorable. Explicit settings return the default.
     */
    public int libraryRemovalGraceDays() {
        if (bounds != null) {
            return LibraryRetention.DEFAULT_REMOVAL_GRACE_DAYS;
        }
        return LibraryRetention.removalGraceDays();
    }
}
