/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.attachments;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.ConfigProvider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The operator's switch for large uploads (WP-4.5): files above
 * {@code eddi.attachments.max-size-bytes}, uploaded as multipart or fetched by
 * URL, streamed into the blob backend and counted against their user's quota
 * ({@link QuotaMode#LARGE_PER_USER}).
 * <p>
 * {@code eddi.attachments.large.max-size-bytes} is the switch: {@code 0} (the
 * default) turns the whole feature off — the multipart route refuses anything
 * above {@code eddi.attachments.max-size-bytes} exactly as before, the request
 * body guard keeps its limit for the route, and {@code from-url} answers 404. A
 * positive value must be above {@code eddi.attachments.max-size-bytes}, or
 * startup fails with the reason: a "large" limit at or below the ordinary one
 * would route nothing through the large path while looking switched on.
 */
@ApplicationScoped
public class LargeUploadSettings {

    private static final Logger LOGGER = Logger.getLogger(LargeUploadSettings.class);

    /** The default of {@code eddi.attachments.large.mime-types}. */
    public static final String DEFAULT_MIME_TYPES = "application/pdf";

    /** The default of {@code .large.max-concurrent-url-fetches-per-user}. */
    public static final int DEFAULT_MAX_CONCURRENT_URL_FETCHES_PER_USER = 1;

    /** The default of {@code .large.url-fetch-timeout-seconds}. */
    public static final long DEFAULT_URL_FETCH_TIMEOUT_SECONDS = 150;

    private final long maxSizeBytes;
    private final List<String> mimeTypes;
    private final int maxConcurrentUrlFetchesPerUser;
    private final long urlFetchTimeoutSeconds;
    private final long attachmentMaxSizeBytes;

    @Inject
    public LargeUploadSettings(@ConfigProperty(name = "eddi.attachments.large.max-size-bytes", defaultValue = "0") long maxSizeBytes,
            @ConfigProperty(name = "eddi.attachments.large.mime-types", defaultValue = DEFAULT_MIME_TYPES) List<String> mimeTypes,
            @ConfigProperty(name = "eddi.attachments.large.max-concurrent-url-fetches-per-user",
                            defaultValue = "1") int maxConcurrentUrlFetchesPerUser,
            @ConfigProperty(name = "eddi.attachments.large.url-fetch-timeout-seconds",
                            defaultValue = "150") long urlFetchTimeoutSeconds,
            @ConfigProperty(name = "eddi.attachments.max-size-bytes", defaultValue = "20971520") long attachmentMaxSizeBytes) {
        this.maxSizeBytes = maxSizeBytes;
        this.mimeTypes = normalized(mimeTypes);
        this.maxConcurrentUrlFetchesPerUser = maxConcurrentUrlFetchesPerUser;
        this.urlFetchTimeoutSeconds = urlFetchTimeoutSeconds;
        this.attachmentMaxSizeBytes = attachmentMaxSizeBytes;
    }

    /** The feature switched off, for tests and direct construction. */
    public static LargeUploadSettings off() {
        return new LargeUploadSettings(0, List.of(DEFAULT_MIME_TYPES), DEFAULT_MAX_CONCURRENT_URL_FETCHES_PER_USER,
                DEFAULT_URL_FETCH_TIMEOUT_SECONDS, 20_971_520L);
    }

    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:LargeUploadSettings.onStart", this::checkAtStartup);
    }

    private void checkAtStartup() {
        validate();
        if (enabled()) {
            LOGGER.infof("Large uploads are on: up to %d bytes (%s), at most %d concurrent URL fetch(es) per user.", maxSizeBytes,
                    String.join(", ", mimeTypes), maxConcurrentUrlFetchesPerUser);
            String conflict = workDirConflict(ConfigProvider.getConfig()
                    .getOptionalValue("eddi.attachments.large.work-dir-max-bytes", Long.class).orElse(4_294_967_296L));
            if (conflict != null) {
                LOGGER.warn(conflict);
            }
        }
    }

    /**
     * Fails when the configuration cannot work, naming the reason.
     *
     * @throws IllegalStateException
     *             for a positive large limit that is not above
     *             {@code eddi.attachments.max-size-bytes}, a negative one, no MIME
     *             type, or a non-positive fetch limit or timeout while the feature
     *             is on
     */
    public void validate() {
        if (maxSizeBytes < 0) {
            throw new IllegalStateException("eddi.attachments.large.max-size-bytes must be 0 (off) or positive, was " + maxSizeBytes);
        }
        if (!enabled()) {
            return;
        }
        if (maxSizeBytes <= attachmentMaxSizeBytes) {
            throw new IllegalStateException("eddi.attachments.large.max-size-bytes=" + maxSizeBytes
                    + " must be above eddi.attachments.max-size-bytes=" + attachmentMaxSizeBytes
                    + ": large uploads are the files above that limit. Raise it, or set it to 0 to turn large uploads off.");
        }
        if (mimeTypes.isEmpty()) {
            throw new IllegalStateException("eddi.attachments.large.mime-types names no type; large uploads need at least one "
                    + "(the default is " + DEFAULT_MIME_TYPES + ").");
        }
        if (maxConcurrentUrlFetchesPerUser < 1) {
            throw new IllegalStateException("eddi.attachments.large.max-concurrent-url-fetches-per-user must be at least 1, was "
                    + maxConcurrentUrlFetchesPerUser);
        }
        if (urlFetchTimeoutSeconds < 1) {
            throw new IllegalStateException(
                    "eddi.attachments.large.url-fetch-timeout-seconds must be at least 1, was " + urlFetchTimeoutSeconds);
        }
    }

    /**
     * Why a large file at the limit could not be fetched by URL or read in the
     * background, or null when it can: both copy it into the work directory, whose
     * budget must hold it, and the background reading also reserves the PDF
     * reader's scratch space there.
     */
    String workDirConflict(long workDirMaxBytes) {
        if (!enabled()) {
            return null;
        }
        long scratch = ExtractionLimits.defaults().maxUncompressedBytes();
        if (maxSizeBytes > workDirMaxBytes - scratch && maxSizeBytes <= workDirMaxBytes) {
            return "eddi.attachments.large.work-dir-max-bytes=" + workDirMaxBytes + " holds a file of eddi.attachments.large.max-size-bytes="
                    + maxSizeBytes + ", but not the " + scratch + " bytes that reading it in the background needs besides: "
                    + "such a file can be stored, but its reading fails. "
                    + "Raise eddi.attachments.large.work-dir-max-bytes, or lower the large limit.";
        }
        if (maxSizeBytes <= workDirMaxBytes) {
            return null;
        }
        return "eddi.attachments.large.max-size-bytes=" + maxSizeBytes + " is larger than eddi.attachments.large.work-dir-max-bytes="
                + workDirMaxBytes + ": a file that large cannot be fetched by URL (503) or read in the background. "
                + "Raise eddi.attachments.large.work-dir-max-bytes, or lower the large limit.";
    }

    /** Whether large uploads are on. */
    public boolean enabled() {
        return maxSizeBytes > 0;
    }

    /** The largest file a large upload may be; {@code 0} when off. */
    public long maxSizeBytes() {
        return maxSizeBytes;
    }

    /** {@code eddi.attachments.max-size-bytes}: files above it are large. */
    public long attachmentMaxSizeBytes() {
        return attachmentMaxSizeBytes;
    }

    /** The types a large upload may have, normalized. */
    public List<String> mimeTypes() {
        return mimeTypes;
    }

    /**
     * Whether {@code mime} (any case, parameters ignored) may be uploaded large.
     */
    public boolean allowsMime(String mime) {
        // Lower-cased here first: MimeValidator.normalize lower-cases with the
        // default locale, which in Turkish turns I into a dotless i.
        return mime != null && mimeTypes.contains(MimeValidator.normalize(mime.toLowerCase(Locale.ROOT)));
    }

    public int maxConcurrentUrlFetchesPerUser() {
        return maxConcurrentUrlFetchesPerUser;
    }

    /**
     * The per-hop timeout of a URL fetch. The body may take four times as long (the
     * outbound facade's read budget), so the default of 150 s allows ten minutes
     * for the body.
     */
    public Duration urlFetchTimeout() {
        return Duration.ofSeconds(Math.max(1, urlFetchTimeoutSeconds));
    }

    private static List<String> normalized(List<String> mimeTypes) {
        if (mimeTypes == null) {
            return List.of();
        }
        return mimeTypes.stream().filter(Objects::nonNull).map(String::strip).filter(value -> !value.isEmpty())
                .map(value -> MimeValidator.normalize(value.toLowerCase(Locale.ROOT))).distinct().toList();
    }
}
