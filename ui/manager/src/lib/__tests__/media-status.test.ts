import { describe, it, expect } from "vitest";
import { hasMediaActivity, mediaStatus, nativeModalities } from "@/lib/media-status";

const gemini = { embeddingProvider: "gemini", embeddingParameters: { model: "gemini-embedding-2" } };
const companion = { provider: "gemini", parameters: { modelName: "gemini-2.5-flash" } };
const enabled = { enabled: true, acknowledgeProviderProcessing: true };

describe("nativeModalities", () => {
  it("mirrors the backend: gemini-embedding-2 embeds images, nothing else does", () => {
    expect(nativeModalities("gemini", undefined)).toEqual(["image"]);
    expect(nativeModalities("gemini", { model: "text-embedding-004" })).toEqual([]);
    expect(nativeModalities("openai", { model: "text-embedding-3-small" })).toEqual([]);
    expect(nativeModalities(undefined, undefined)).toEqual([]);
  });
});

describe("mediaStatus", () => {
  it("is off without settings.media", () => {
    expect(mediaStatus(undefined, { ...gemini, multimodal: { enabled: true } })).toEqual({ state: "off" });
  });

  it("is blocked while the knowledge base has no multimodal block, or the acknowledgement is missing", () => {
    expect(mediaStatus(enabled, gemini)).toEqual({ state: "blocked", reason: "kbDisabled" });
    expect(
      mediaStatus({ enabled: true }, { ...gemini, multimodal: { enabled: true, companionText: companion } }),
    ).toEqual({ state: "blocked", reason: "notAcknowledged" });
  });

  it("defaults to BOTH on a native model with a companion model", () => {
    expect(mediaStatus(enabled, { ...gemini, multimodal: { enabled: true, companionText: companion } })).toEqual({
      state: "active",
      modalities: [{ modality: "image", mode: "BOTH", fallback: false }],
    });
  });

  it("falls back to captions on a model without image support, and skips with no companion either", () => {
    const openai = { embeddingProvider: "openai" };
    expect(mediaStatus(enabled, { ...openai, multimodal: { enabled: true, companionText: companion } })).toEqual({
      state: "active",
      modalities: [{ modality: "image", mode: "CAPTION", fallback: true }],
    });
    expect(mediaStatus(enabled, { ...openai, multimodal: { enabled: true } })).toEqual({
      state: "active",
      modalities: [{ modality: "image", mode: null, fallback: true }],
    });
  });

  it("reads a per-modality vectors map", () => {
    const status = mediaStatus(enabled, {
      ...gemini,
      multimodal: { enabled: true, companionText: companion, vectors: { default: "BOTH", image: "MEDIA" } },
    });
    expect(status).toEqual({ state: "active", modalities: [{ modality: "image", mode: "MEDIA", fallback: false }] });
  });
});

describe("hasMediaActivity", () => {
  it("is false for an older server's run and for a run that met no media", () => {
    expect(hasMediaActivity(undefined)).toBe(false);
    expect(hasMediaActivity({ segments: 0, companionFailed: 0, skipped: 0 })).toBe(false);
    expect(hasMediaActivity({ segments: 0, companionFailed: 0, skipped: 2 })).toBe(true);
    // A failed run can have made calls and stored nothing.
    expect(hasMediaActivity({ segments: 0, companionFailed: 0, skipped: 0, captionCalls: 1 })).toBe(true);
    expect(hasMediaActivity({ segments: 0, companionFailed: 0, skipped: 0, nativeEmbeds: 1 })).toBe(true);
  });
});
