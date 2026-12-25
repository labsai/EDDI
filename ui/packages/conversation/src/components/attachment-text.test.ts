import { beforeEach, describe, expect, it } from "vitest";
import { loadAttachmentLimits, resetAttachmentLimits } from "@eddi/core";
import { englishText } from "../i18n/text";
import { describeAttachmentFailure, describeSize, describeSizeProblem, type AttachmentFailure } from "./attachment-text";

const MB = 1024 * 1024;
const say = (failure: AttachmentFailure) => describeAttachmentFailure(failure, "a.pdf", englishText);

beforeEach(resetAttachmentLimits);

describe("describeAttachmentFailure", () => {
  it.each<[string, AttachmentFailure, RegExp]>([
    ["413 from the HTTP layer", { status: 413, message: "Request body too large" }, /a\.pdf is too large/],
    ["411", { status: 411, message: "Content-Length required" }, /size was missing/],
    ["429 for a second link", { status: 429, code: "URL_UPLOAD_BUSY" }, /Another file is still being fetched/],
    ["503 while links are busy", { status: 503, code: "URL_UPLOAD_BUSY" }, /cannot take a\.pdf right now/],
    ["503 while storage is down", { status: 503, code: "ATTACHMENT_UPLOAD_FAILED", message: "x" }, /cannot take a\.pdf right now/],
    ["500 while storage fails", { status: 500, code: "ATTACHMENT_UPLOAD_FAILED", message: "x" }, /^Failed to upload/],
    ["a full conversation", { status: 400, code: "ATTACHMENT_REJECTED", quota: "conversation", message: "q" }, /cannot hold more files/],
    ["a full user quota", { status: 400, code: "ATTACHMENT_REJECTED", quota: "user", message: "q" }, /storage for files is full/],
    ["a wrong type", { status: 400, code: "ATTACHMENT_TYPE_NOT_ALLOWED", message: "x" }, /must be PDF/],
    ["a refused link", { status: 400, code: "URL_UPLOAD_REFUSED", message: "The server answered 404." }, /could not be fetched.*404/],
    ["links switched off", { status: 404, code: "URL_UPLOAD_DISABLED" }, /switched off/],
    ["a deleted conversation", { status: 404, code: "CONVERSATION_NOT_FOUND" }, /no longer exists/],
    ["no permission", { status: 403 }, /not allowed/],
    ["a lost connection", { status: 0 }, /connection was lost/],
    ["any other refusal", { status: 400, code: "ATTACHMENT_REJECTED", message: "It is empty" }, /rejected — It is empty/],
    ["nothing known", { status: 500 }, /Failed to upload/],
  ])("%s", (_, failure, text) => {
    expect(say(failure)).toMatch(text);
  });

  it("names the limits once the server has said them", async () => {
    await loadAttachmentLimits(async () => ({
      maxSizeBytes: 20 * MB,
      maxPerTurn: 5,
      largeMaxSizeBytes: 1536 * MB,
      largeMimeTypes: ["application/pdf"],
      urlUploads: true,
    }));
    expect(say({ status: 400, code: "ATTACHMENT_TOO_LARGE" })).toBe(
      "a.pdf is too large. Files can be up to 20 MB, or 1.5 GB for PDF.",
    );
    expect(describeSizeProblem("type-too-large", "a.png", englishText)).toBe(
      "a.png is too large. Only PDF files can be larger than 20 MB (up to 1.5 GB).",
    );
  });

  it("never rounds a limit up", () => {
    expect(describeSize(59.96 * MB)).toBe("59.9 MB");
    expect(describeSize(512)).toBe("512 B");
  });
});
