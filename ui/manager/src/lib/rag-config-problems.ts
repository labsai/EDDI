import type { TFunction } from "i18next";
import type { IngestionSettings, IngestionSource } from "@/lib/api/ingestion-sources";
import {
  nativeModalities,
  type MediaSourceSettings,
  type MediaVectorMode,
  type MultimodalSettings,
} from "@/lib/media-status";
import { usesIdNamespace } from "@/lib/rag-storage";

/**
 * What the server refuses about a knowledge base's image settings, its document
 * index flag and a source's costs, so the editor can say it before the save.
 * Mirrors `MultimodalSettings.validate`, `MediaSourceSettings.validate`,
 * `IngestionSource.Settings.validate` and `DocumentIndexEligibility`. The server
 * stays authoritative: what depends on other resources (a workflow that uses the
 * knowledge base, a price in the catalog) is only known there.
 */

/** `MultimodalSettings.MAX_OUTPUT_TOKENS_CEILING`. */
export const MAX_CAPTION_TOKENS = 4096;
/** `MediaSourceSettings.MAX_MEDIA_BYTES_CEILING`, in MB. */
export const MAX_MEDIA_MB = 50;
const MB = 1024 * 1024;
const MIN_BUDGET_USD = 0.000001;
const MAX_BUDGET_USD = 1_000_000;

/** `DocumentIndexEligibility.METADATA_FILTERING_STORE_TYPES`. */
const DOCUMENT_INDEX_STORES = new Set([
  "in-memory",
  "pgvector",
  "elasticsearch",
  "qdrant",
  "chroma",
  "mongodb-atlas",
]);

/** `KnowledgeBaseStorage.SERVER_PARAMETERS`: what says which server a store lives on. */
const SERVER_PARAMETERS: Record<string, readonly string[]> = {
  pgvector: ["host", "port", "database"],
  "mongodb-atlas": ["connectionString", "databaseName"],
  elasticsearch: ["serverUrl"],
  qdrant: ["host", "port"],
  chroma: ["baseUrl", "tenantName", "databaseName"],
};
const VAULT_REFERENCE = /\$\{\s*(?:vault|eddivault)\s*:[^}$]*\}/g;

/** A source's media block with the two fields the server adds to or asks of it. */
export type SourceMedia = MediaSourceSettings & {
  /** Required only where the deployment sets `eddi.rag.multimodal.require-paid-tier-ack`. */
  acknowledgePaidTier?: boolean;
  /** Stamped by the server on the save that acknowledged; a value sent is replaced. */
  acknowledgedBy?: string | null;
  acknowledgedAt?: string | null;
};

/** Source settings that `IngestionSettings` does not declare. */
export type SourceSettings = IngestionSettings & {
  /** What one paid image call counts as when the provider reports no tokens (server default 0.01). */
  mediaCostPerItemUsd?: number | null;
  /** Absent: on for uploaded files, off for crawled pages. */
  visibleTextOnly?: boolean | null;
};

/** The parts of a knowledge base these checks read. */
export interface CheckedKnowledgeBase {
  embeddingProvider?: string;
  embeddingParameters?: Record<string, string>;
  storeType?: string;
  storeParameters?: Record<string, string>;
  storeNamespace?: string;
  documentIndex?: boolean;
  multimodal?: MultimodalSettings;
  sources?: IngestionSource[];
}

export type RagProblem =
  | { code: "mediaMinScore" }
  | { code: "captionTokens" }
  | { code: "captionModelNeeded" }
  | { code: "nativeUnsupported" }
  | { code: "captionForVectors" }
  | { code: "sourceMediaType"; source: string }
  | { code: "sourceMediaKbOff"; source: string }
  | { code: "sourceMediaAck"; source: string }
  | { code: "sourceMediaSize"; source: string }
  | { code: "sourcePrice"; source: string }
  | { code: "sourceBudget"; source: string }
  | { code: "indexStore" }
  | { code: "indexNamespace" }
  | { code: "indexAtlas" }
  | { code: "indexSources" }
  | { code: "indexVariable"; parameter: string };

const MODES: readonly string[] = ["BOTH", "MEDIA", "CAPTION"];

/** The vectors configured for images; undefined when nothing is set (the server then uses BOTH). */
export function imageVectors(vectors: MultimodalSettings["vectors"] | null): MediaVectorMode | undefined {
  const raw = vectors != null && typeof vectors === "object" ? (vectors.image ?? vectors.default) : vectors;
  const mode = typeof raw === "string" ? raw.trim().toUpperCase() : "";
  return MODES.includes(mode) ? (mode as MediaVectorMode) : undefined;
}

/** Why the server would refuse the knowledge base's `multimodal` block, or null. */
export function multimodalProblem(kb: CheckedKnowledgeBase): RagProblem | null {
  const multimodal = kb.multimodal;
  if (!multimodal?.enabled) return null;
  const minScore = multimodal.mediaMinScore;
  if (minScore != null && (minScore < 0 || minScore > 1)) return { code: "mediaMinScore" };
  const tokens = multimodal.companionText?.maxOutputTokens;
  if (tokens != null && (tokens < 1 || tokens > MAX_CAPTION_TOKENS)) return { code: "captionTokens" };
  const companion = Boolean(multimodal.companionText?.provider?.trim());
  const native = nativeModalities(kb.embeddingProvider, kb.embeddingParameters).includes("image");
  const mode = imageVectors(multimodal.vectors) ?? "BOTH";
  if (!native && !companion) return { code: "captionModelNeeded" };
  if (!native && mode === "MEDIA") return { code: "nativeUnsupported" };
  if (mode !== "MEDIA" && !companion) return { code: "captionForVectors" };
  return null;
}

/** Whether a source of this type reads images at all. */
export function readsMedia(type: string | undefined): boolean {
  return type === "upload" || type === "googleDrive";
}

/** Why the server would refuse a source's `settings`, as far as this editor offers them; or null. */
export function sourceSettingsProblem(
  source: IngestionSource,
  multimodal: MultimodalSettings | undefined,
): RagProblem | null {
  const name = source.name ?? "";
  const settings = source.settings as SourceSettings | undefined;
  if (!settings) return null;
  for (const price of [settings.costPerMillionTokens, settings.mediaCostPerItemUsd]) {
    if (price != null && price < 0) return { code: "sourcePrice", source: name };
  }
  for (const budget of [settings.maxCostPerRunUsd, settings.maxCostPerDayUsd]) {
    if (budget != null && (budget < MIN_BUDGET_USD || budget > MAX_BUDGET_USD)) {
      return { code: "sourceBudget", source: name };
    }
  }
  const media = settings.media;
  if (!media) return null;
  if (media.maxMediaBytes != null && (media.maxMediaBytes <= 0 || media.maxMediaBytes > MAX_MEDIA_MB * MB)) {
    return { code: "sourceMediaSize", source: name };
  }
  if (!media.enabled) return null;
  if (!readsMedia(source.type)) return { code: "sourceMediaType", source: name };
  if (!multimodal?.enabled) return { code: "sourceMediaKbOff", source: name };
  if (!media.acknowledgeProviderProcessing) return { code: "sourceMediaAck", source: name };
  return null;
}

/**
 * Why the knowledge base may not be a document index, or null.
 *
 * @param isNew the knowledge base was never saved: the server gives it the per-id
 *              layout, so an absent `storeNamespace` is no obstacle
 */
export function documentIndexProblem(kb: CheckedKnowledgeBase, isNew: boolean): RagProblem | null {
  if (!kb.documentIndex) return null;
  const storeType = kb.storeType ?? "in-memory";
  if (!DOCUMENT_INDEX_STORES.has(storeType)) return { code: "indexStore" };
  if (!isNew && !usesIdNamespace(kb.storeNamespace)) return { code: "indexNamespace" };
  if (storeType === "mongodb-atlas" && !kb.storeParameters?.collectionName?.trim()) return { code: "indexAtlas" };
  if (kb.sources?.length) return { code: "indexSources" };
  const variable = (SERVER_PARAMETERS[storeType] ?? []).find((name) =>
    (kb.storeParameters?.[name] ?? "").replace(VAULT_REFERENCE, "").includes("${"),
  );
  return variable ? { code: "indexVariable", parameter: variable } : null;
}

/** The first thing the server would refuse, in the order the editor shows its sections. */
export function knowledgeBaseProblem(kb: CheckedKnowledgeBase, isNew: boolean): RagProblem | null {
  const problem = multimodalProblem(kb);
  if (problem) return problem;
  for (const source of kb.sources ?? []) {
    const own = sourceSettingsProblem(source, kb.multimodal);
    if (own) return own;
  }
  return documentIndexProblem(kb, isNew);
}

/** A problem as a sentence that says how to fix it. */
export function ragProblemText(t: TFunction, problem: RagProblem): string {
  switch (problem.code) {
    case "mediaMinScore":
      return t("ragEditor.problems.mediaMinScore", "The image similarity score must be between 0 and 1.");
    case "captionTokens":
      return t("ragEditor.problems.captionTokens", "The caption length must be between 1 and {{max}} tokens.", {
        max: MAX_CAPTION_TOKENS,
      });
    case "captionModelNeeded":
      return t(
        "ragEditor.problems.captionModelNeeded",
        "This embedding model cannot embed images. Choose a caption model, or switch to gemini-embedding-2.",
      );
    case "nativeUnsupported":
      return t(
        "ragEditor.problems.nativeUnsupported",
        "This embedding model cannot embed images, so “Image only” is not possible. Choose another option, or switch to gemini-embedding-2.",
      );
    case "captionForVectors":
      return t(
        "ragEditor.problems.captionForVectors",
        "Captions need a caption model. Choose one, or store the image only.",
      );
    case "sourceMediaType":
      return t(
        "ragEditor.problems.sourceMediaType",
        "Source “{{source}}” indexes images, but only Files and Google Drive sources can. Turn it off there.",
        { source: problem.source },
      );
    case "sourceMediaKbOff":
      return t(
        "ragEditor.problems.sourceMediaKbOff",
        "Source “{{source}}” indexes images, but images are off for this knowledge base. Turn them on under Images, or off in the source.",
        { source: problem.source },
      );
    case "sourceMediaAck":
      return t(
        "ragEditor.problems.sourceMediaAck",
        "Source “{{source}}”: confirm that its images may be sent to the AI providers.",
        { source: problem.source },
      );
    case "sourceMediaSize":
      return t("ragEditor.problems.sourceMediaSize", "Source “{{source}}”: the largest image must be above 0 and at most {{max}} MB.", {
        source: problem.source,
        max: MAX_MEDIA_MB,
      });
    case "sourcePrice":
      return t("ragEditor.problems.sourcePrice", "Source “{{source}}”: a price cannot be negative.", {
        source: problem.source,
      });
    case "sourceBudget":
      return t(
        "ragEditor.problems.sourceBudget",
        "Source “{{source}}”: a run or day ceiling must be more than 0 and at most 1,000,000 USD. Leave it empty for no ceiling.",
        { source: problem.source },
      );
    case "indexStore":
      return t("ragEditor.problems.indexStore", "This vector store cannot hold a document index.");
    case "indexNamespace":
      return t(
        "ragEditor.problems.indexNamespace",
        "A document index needs its own store. Move this knowledge base to its own store first (see Vector Store).",
      );
    case "indexAtlas":
      return t(
        "ragEditor.problems.indexAtlas",
        "On MongoDB Atlas, a document index needs an explicit collectionName under Vector Store.",
      );
    case "indexSources":
      return t(
        "ragEditor.problems.indexSources",
        "A document index cannot have ingestion sources. Remove them, or create a separate knowledge base.",
      );
    case "indexVariable":
      return t(
        "ragEditor.problems.indexVariable",
        "A document index needs {{parameter}} written out or as a vault reference, not as a variable.",
        { parameter: problem.parameter },
      );
  }
}
