import type { TFunction } from "i18next";

/**
 * What a source does with media files, worked out from the knowledge base's
 * `multimodal` block and the source's `settings.media` — the same rules the
 * backend applies (`MultimodalSettings`, `MediaSourceSettings`).
 */

export type MediaVectorMode = "BOTH" | "MEDIA" | "CAPTION";

/** The knowledge base's `multimodal` block. */
export interface MultimodalSettings {
  enabled?: boolean;
  /** Absent means every modality this release reads (`image`). */
  modalities?: string[];
  /** One mode, or `{ default, image, … }`. Absent means `BOTH`. */
  vectors?: MediaVectorMode | Record<string, string>;
  mediaMinScore?: number | null;
  companionText?: {
    provider?: string;
    parameters?: Record<string, string>;
    instructions?: string;
    maxOutputTokens?: number;
  };
}

/** A source's `settings.media`. Off when absent. */
export interface MediaSourceSettings {
  enabled?: boolean;
  modalities?: string[];
  maxMediaBytes?: number;
  acknowledgeProviderProcessing?: boolean;
  /** Required only by a deployment that sets eddi.rag.multimodal.require-paid-tier-ack. */
  acknowledgePaidTier?: boolean;
}

/** What a run did with media files (`IngestionRun.media`). */
export interface MediaCounts {
  segments: number;
  companionFailed: number;
  skipped: number;
  /** Images stored by their native vector with the caption owed to the next run. */
  captionsPending?: number;
  /** Native image embedding calls. */
  nativeEmbeds?: number;
  /** Companion-model calls. */
  captionCalls?: number;
}

/** The modalities this release reads. */
export const AVAILABLE_MODALITIES = ["image"] as const;

/**
 * The modalities an embedding configuration embeds natively. Mirrors
 * `MultimodalSettings.declaredNativeModalities`: langchain4j's Gemini client
 * declares images for a model whose name contains `embedding-2`; no other
 * client declares any.
 */
export function nativeModalities(
  provider: string | undefined,
  parameters: Record<string, string> | undefined,
): string[] {
  if ((provider ?? "openai").trim() !== "gemini") return [];
  const model = parameters?.modelName ?? parameters?.model ?? "gemini-embedding-2";
  return model.includes("embedding-2") ? ["image"] : [];
}

function configuredMode(multimodal: MultimodalSettings, modality: string): MediaVectorMode {
  const vectors = multimodal.vectors;
  const parse = (value: unknown): MediaVectorMode | undefined => {
    const upper = typeof value === "string" ? value.trim().toUpperCase() : undefined;
    return upper === "BOTH" || upper === "MEDIA" || upper === "CAPTION" ? upper : undefined;
  };
  if (vectors == null) return "BOTH";
  if (typeof vectors === "string") return parse(vectors) ?? "BOTH";
  return parse(vectors[modality]) ?? parse(vectors.default) ?? "BOTH";
}

export interface ModalityStatus {
  modality: string;
  /** The vectors stored per segment; null when the modality cannot be indexed. */
  mode: MediaVectorMode | null;
  /** The model cannot embed the modality, so the caption path is used instead. */
  fallback: boolean;
}

export type MediaStatus =
  | { state: "off" }
  | { state: "blocked"; reason: "kbDisabled" | "notAcknowledged" }
  | { state: "active"; modalities: ModalityStatus[] };

export interface KnowledgeBaseMedia {
  multimodal?: MultimodalSettings;
  embeddingProvider?: string;
  embeddingParameters?: Record<string, string>;
}

/** What the source does with media, as the backend would run it. */
export function mediaStatus(
  media: MediaSourceSettings | undefined,
  knowledgeBase: KnowledgeBaseMedia | undefined,
): MediaStatus {
  if (!media?.enabled) return { state: "off" };
  const multimodal = knowledgeBase?.multimodal;
  if (!multimodal?.enabled) return { state: "blocked", reason: "kbDisabled" };
  if (!media.acknowledgeProviderProcessing) return { state: "blocked", reason: "notAcknowledged" };
  const indexed = multimodal.modalities?.length ? multimodal.modalities : [...AVAILABLE_MODALITIES];
  const own = media.modalities?.length ? media.modalities.filter((m) => indexed.includes(m)) : indexed;
  const native = nativeModalities(knowledgeBase?.embeddingProvider, knowledgeBase?.embeddingParameters);
  const companion = Boolean(multimodal.companionText?.provider?.trim());
  return {
    state: "active",
    modalities: own.map((modality) => {
      if (!native.includes(modality)) {
        return { modality, mode: companion ? "CAPTION" : null, fallback: true };
      }
      const configured = configuredMode(multimodal, modality);
      const mode = configured !== "MEDIA" && !companion ? "MEDIA" : configured;
      return { modality, mode, fallback: false };
    }),
  };
}

/** What a run did with media files, in one sentence. */
export function mediaCountsText(t: TFunction, media: MediaCounts): string {
  return t(
    "ragEditor.runs.mediaCounts",
    "{{segments}} images indexed, {{companionFailed}} without a caption, {{skipped}} skipped",
    { segments: media.segments, companionFailed: media.companionFailed, skipped: media.skipped },
  );
}

/** The media calls a run made, in one sentence; null when none. */
export function mediaCallsText(t: TFunction, media: MediaCounts): string | null {
  const nativeEmbeds = media.nativeEmbeds ?? 0;
  const captionCalls = media.captionCalls ?? 0;
  const captionsPending = media.captionsPending ?? 0;
  if (nativeEmbeds + captionCalls + captionsPending === 0) return null;
  return t(
    "ragEditor.runs.mediaCalls",
    "{{nativeEmbeds}} image embeddings and {{captionCalls}} caption calls; {{captionsPending}} captions owed to the next run",
    { nativeEmbeds, captionCalls, captionsPending },
  );
}

/** Whether a run did anything with media worth a line in its details. */
export function hasMediaActivity(media: MediaCounts | null | undefined): media is MediaCounts {
  return Boolean(
    media &&
      (media.segments > 0 ||
        media.companionFailed > 0 ||
        media.skipped > 0 ||
        (media.captionsPending ?? 0) > 0 ||
        (media.nativeEmbeds ?? 0) > 0 ||
        (media.captionCalls ?? 0) > 0),
  );
}
