/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A source's opt-in to media — {@code settings.media}. Off by default.
 *
 * <pre>
 * "settings": { "media": {
 *   "enabled": true,
 *   "modalities": ["image"],
 *   "maxMediaBytes": 20971520,
 *   "acknowledgeProviderProcessing": true
 * } }
 * </pre>
 *
 * <p>
 * Media leaves the deployment: every image goes to the embedding provider and,
 * for its caption, to the companion model.
 * {@code acknowledgeProviderProcessing} records that the operator accepted
 * that, and is required.
 *
 * <p>
 * The time-window settings of audio and video ({@code windowSeconds},
 * {@code overlapSeconds}, {@code maxDurationSeconds},
 * {@code maxMediaSecondsPerDay}) are named here so that a configuration written
 * for them is refused by name rather than silently ignored; they arrive with
 * those modalities.
 */
public class MediaSourceSettings {

    /**
     * Images larger than this are skipped; the provider's inline payload is bounded
     * too.
     */
    public static final long DEFAULT_MAX_MEDIA_BYTES = 20L * 1024 * 1024;

    private static final long MAX_MEDIA_BYTES_CEILING = 50L * 1024 * 1024;

    private boolean enabled;

    /** A subset of the knowledge base's modalities; absent means all of them. */
    private List<MediaModality> modalities = new ArrayList<>();

    private Long maxMediaBytes;

    private boolean acknowledgeProviderProcessing;

    /**
     * The second acknowledgement (plan §9), required when
     * {@code eddi.rag.multimodal.require-paid-tier-ack=true}: the provider keys are
     * on a paid tier, whose terms do not use submitted content to improve the
     * model.
     */
    private boolean acknowledgePaidTier;

    /**
     * Who acknowledged provider processing, and when (ISO-8601) — stamped by the
     * server when the knowledge base is saved, not taken from the request.
     */
    private String acknowledgedBy;
    private String acknowledgedAt;

    private Map<String, Integer> windowSeconds;
    private Map<String, Integer> overlapSeconds;
    private Integer maxDurationSeconds;
    private Integer maxMediaSecondsPerDay;

    /**
     * The modalities this source reads: its own list, or every modality the
     * knowledge base indexes.
     */
    public Set<MediaModality> modalitiesWithin(MultimodalSettings knowledgeBase) {
        // The acknowledgement is checked here too, not only by validate(): a
        // configuration that reached the store without passing it (an import) must
        // not send media to a provider nobody agreed to.
        if (!enabled || !acknowledgeProviderProcessing || knowledgeBase == null || !knowledgeBase.isEnabled()) {
            return EnumSet.noneOf(MediaModality.class);
        }
        Set<MediaModality> indexed = knowledgeBase.modalitiesOrDefault();
        if (modalities == null || modalities.isEmpty()) {
            return indexed;
        }
        Set<MediaModality> own = EnumSet.copyOf(modalities);
        own.retainAll(indexed);
        return own;
    }

    public long maxMediaBytesOrDefault() {
        return maxMediaBytes == null ? DEFAULT_MAX_MEDIA_BYTES : maxMediaBytes;
    }

    /**
     * @param knowledgeBase
     *            the knowledge base's {@code multimodal} block, possibly null
     * @throws IllegalArgumentException
     *             naming the field and the fix
     */
    void validate(String sourceName, String sourceType, MultimodalSettings knowledgeBase) {
        String prefix = "settings.media of ingestion source '" + sourceName + "'";
        if (windowSeconds != null || overlapSeconds != null || maxDurationSeconds != null
                || maxMediaSecondsPerDay != null) {
            throw new IllegalArgumentException(prefix + ": windowSeconds, overlapSeconds, maxDurationSeconds and "
                    + "maxMediaSecondsPerDay apply to audio and video, which are not supported yet");
        }
        if (maxMediaBytes != null && (maxMediaBytes <= 0 || maxMediaBytes > MAX_MEDIA_BYTES_CEILING)) {
            throw new IllegalArgumentException(prefix + ": maxMediaBytes must be between 1 and "
                    + MAX_MEDIA_BYTES_CEILING);
        }
        if (!enabled) {
            return;
        }
        if (!IngestionSource.TYPE_UPLOAD.equals(sourceType) && !IngestionSource.TYPE_GOOGLE_DRIVE.equals(sourceType)) {
            throw new IllegalArgumentException(prefix + ": media is read from upload and Google Drive sources only");
        }
        if (knowledgeBase == null || !knowledgeBase.isEnabled()) {
            throw new IllegalArgumentException(prefix + " is enabled, but the knowledge base's multimodal block is "
                    + "not: enable multimodal on the knowledge base first");
        }
        if (!acknowledgeProviderProcessing) {
            throw new IllegalArgumentException(prefix + ": set acknowledgeProviderProcessing to true. Every media "
                    + "file is sent to the embedding provider and the companion model; on Gemini's free tier, "
                    + "Google may use it to improve its products");
        }
        if (modalities != null) {
            Set<MediaModality> indexed = knowledgeBase.modalitiesOrDefault();
            for (MediaModality modality : modalities) {
                if (modality == null || !indexed.contains(modality)) {
                    throw new IllegalArgumentException(prefix + ": modality '"
                            + (modality == null ? null : modality.id())
                            + "' is not among the knowledge base's multimodal.modalities");
                }
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<MediaModality> getModalities() {
        return modalities;
    }

    public void setModalities(List<MediaModality> modalities) {
        this.modalities = modalities == null ? new ArrayList<>() : modalities;
    }

    public Long getMaxMediaBytes() {
        return maxMediaBytes;
    }

    public void setMaxMediaBytes(Long maxMediaBytes) {
        this.maxMediaBytes = maxMediaBytes;
    }

    public boolean isAcknowledgeProviderProcessing() {
        return acknowledgeProviderProcessing;
    }

    public void setAcknowledgeProviderProcessing(boolean acknowledgeProviderProcessing) {
        this.acknowledgeProviderProcessing = acknowledgeProviderProcessing;
    }

    public boolean isAcknowledgePaidTier() {
        return acknowledgePaidTier;
    }

    public void setAcknowledgePaidTier(boolean acknowledgePaidTier) {
        this.acknowledgePaidTier = acknowledgePaidTier;
    }

    public String getAcknowledgedBy() {
        return acknowledgedBy;
    }

    public void setAcknowledgedBy(String acknowledgedBy) {
        this.acknowledgedBy = acknowledgedBy;
    }

    public String getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public void setAcknowledgedAt(String acknowledgedAt) {
        this.acknowledgedAt = acknowledgedAt;
    }

    public Map<String, Integer> getWindowSeconds() {
        return windowSeconds;
    }

    public void setWindowSeconds(Map<String, Integer> windowSeconds) {
        this.windowSeconds = windowSeconds;
    }

    public Map<String, Integer> getOverlapSeconds() {
        return overlapSeconds;
    }

    public void setOverlapSeconds(Map<String, Integer> overlapSeconds) {
        this.overlapSeconds = overlapSeconds;
    }

    public Integer getMaxDurationSeconds() {
        return maxDurationSeconds;
    }

    public void setMaxDurationSeconds(Integer maxDurationSeconds) {
        this.maxDurationSeconds = maxDurationSeconds;
    }

    public Integer getMaxMediaSecondsPerDay() {
        return maxMediaSecondsPerDay;
    }

    public void setMaxMediaSecondsPerDay(Integer maxMediaSecondsPerDay) {
        this.maxMediaSecondsPerDay = maxMediaSecondsPerDay;
    }
}
