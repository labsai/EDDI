import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  attachmentLimitsAreFor,
  attachmentSizeProblem,
  currentAttachmentLimits,
  DEFAULT_ATTACHMENT_LIMITS,
  fileNameOfUrl,
  isAttachableUrl,
  loadAttachmentLimits,
  parseAttachmentLimits,
  resetAttachmentLimits,
  subscribeAttachmentLimits,
} from "./attachment-limits";
import { buildAttachmentContext, type AttachmentResult } from "./attachments";
import { isBeingRead, readingDocument, watchDocument } from "./document-processing";

const MB = 1024 * 1024;
/** RestAttachmentUpload.AttachmentLimits, field for field. */
const LARGE = {
  maxSizeBytes: 20 * MB,
  maxPerTurn: 5,
  largeMaxSizeBytes: 500 * MB,
  largeMimeTypes: ["application/pdf"],
  urlUploads: true,
};

beforeEach(resetAttachmentLimits);
afterEach(() => vi.useRealTimers());

describe("attachment limits", () => {
  it("keeps the backend's defaults for a server that cannot say", async () => {
    await loadAttachmentLimits(() => Promise.reject(new Error("404")));
    expect(currentAttachmentLimits()).toEqual(DEFAULT_ATTACHMENT_LIMITS);
    expect(currentAttachmentLimits().known).toBe(false);
  });

  it("takes the server's answer, tells its readers, and asks once", async () => {
    const changed = vi.fn();
    const stop = subscribeAttachmentLimits(changed);
    const fetcher = vi.fn(async () => LARGE);
    await Promise.all([loadAttachmentLimits(fetcher), loadAttachmentLimits(fetcher)]);
    await loadAttachmentLimits(fetcher);
    stop();
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(changed).toHaveBeenCalledTimes(1);
    expect(currentAttachmentLimits()).toEqual({ ...LARGE, known: true });
  });

  it("asks again after a while, and keeps the last answer when that fails", async () => {
    vi.useFakeTimers();
    await loadAttachmentLimits(async () => LARGE);
    vi.advanceTimersByTime(6 * 60_000);
    const failing = vi.fn(() => Promise.reject(new Error("down")));
    await loadAttachmentLimits(failing);
    expect(failing).toHaveBeenCalledTimes(1);
    expect(currentAttachmentLimits().largeMaxSizeBytes).toBe(500 * MB);
  });

  it("reads 0 files per turn as no cap, and refuses an answer that is not one", async () => {
    expect(parseAttachmentLimits({ ...LARGE, maxPerTurn: 0 })?.maxPerTurn).toBe(Infinity);
    expect(parseAttachmentLimits("<html>")).toBeNull();
    expect(parseAttachmentLimits({ error: "x" })).toBeNull();
  });

  it("forwards as many files as the server's cap, not five", async () => {
    await loadAttachmentLimits(async () => ({ ...LARGE, maxPerTurn: 7 }));
    const files = Array.from({ length: 9 }, (_, i) => ({ storageRef: `r${i}` }) as AttachmentResult);
    expect(Object.keys(buildAttachmentContext(files))).toHaveLength(7);
  });
});

describe("attachmentSizeProblem", () => {
  const on = parseAttachmentLimits(LARGE)!;
  it.each([
    ["an ordinary file", 20 * MB, "image/png", null],
    ["a large PDF", 300 * MB, "application/pdf", null],
    ["a large PDF with a parameter in its type", 300 * MB, "Application/PDF; x=1", null],
    ["a large file the browser cannot name", 300 * MB, "", null],
    ["a large image", 21 * MB, "image/png", "type-too-large"],
    ["a PDF above the large limit", 501 * MB, "application/pdf", "too-large"],
  ])("%s", (_, size, type, problem) => {
    expect(attachmentSizeProblem({ size, type }, on)).toBe(problem);
  });

  it("refuses a large PDF while large uploads are off", () => {
    expect(attachmentSizeProblem({ size: 21 * MB, type: "application/pdf" }, DEFAULT_ATTACHMENT_LIMITS)).toBe("too-large");
  });
});

describe("links", () => {
  it("takes absolute http and https links only", () => {
    expect(isAttachableUrl(" https://a.example/b.pdf ")).toBe(true);
    expect(isAttachableUrl("http://a.example")).toBe(true);
    for (const bad of ["", "a.pdf", "ftp://a.example/b", "file:///etc/x", "javascript:alert(1)"]) {
      expect(isAttachableUrl(bad)).toBe(false);
    }
  });
  it("names a file by its link", () => {
    expect(fileNameOfUrl("https://a.example/x/My%20file.pdf?t=1")).toBe("My file.pdf");
    expect(fileNameOfUrl("https://a.example/")).toBe("a.example");
    expect(fileNameOfUrl("https://a.example/%E0%A4%A")).toBe("%E0%A4%A");
  });
});

describe("watchDocument", () => {
  beforeEach(() => vi.useFakeTimers());

  it("asks until the reading ends, then no more", async () => {
    const answers = [
      { state: "running", pagesDone: 10, pagesTotal: 20 },
      { state: "ready", pagesDone: 20, pagesTotal: 20 },
    ];
    const read = vi.fn(async () => answers.shift()!);
    const seen: string[] = [];
    watchDocument(read, (s) => seen.push(s.state), "queued");
    await vi.advanceTimersByTimeAsync(120_000);
    expect(seen).toEqual(["running", "ready"]);
    expect(read).toHaveBeenCalledTimes(2);
  });

  it("does not ask about a document that is done, and stops when told", async () => {
    const read = vi.fn(async () => ({ state: "running" }));
    watchDocument(read, vi.fn(), "partial");
    const stop = watchDocument(read, vi.fn(), "running");
    stop();
    await vi.advanceTimersByTimeAsync(60_000);
    expect(read).not.toHaveBeenCalled();
  });

  it("does not ask while nobody is looking, and goes on afterwards", async () => {
    let hidden = true;
    const read = vi.fn(async () => ({ state: "ready" }));
    watchDocument(read, vi.fn(), "running", () => hidden);
    await vi.advanceTimersByTimeAsync(60_000);
    expect(read).not.toHaveBeenCalled();
    hidden = false;
    await vi.advanceTimersByTimeAsync(20_000);
    expect(read).toHaveBeenCalledTimes(1);
  });

  it("gives up after repeated failures, and on a document nobody starts to read", async () => {
    const broken = vi.fn(() => Promise.reject(new Error("404")));
    watchDocument(broken, vi.fn(), "running");
    const idle = vi.fn(async () => ({ state: "not_started" }));
    watchDocument(idle, vi.fn(), "not_started");
    await vi.advanceTimersByTimeAsync(11 * 60_000);
    expect(broken).toHaveBeenCalledTimes(4);
    const asked = idle.mock.calls.length;
    expect(asked).toBeGreaterThan(3);
    await vi.advanceTimersByTimeAsync(60 * 60_000);
    expect(idle).toHaveBeenCalledTimes(asked);
  });

  it("stops asking about a reading that makes no progress, but not about a slow one", async () => {
    const stuck = vi.fn(async () => ({ state: "running", pagesDone: 7, pagesTotal: 20 }));
    watchDocument(stuck, vi.fn(), "queued");
    let page = 0;
    const slow = vi.fn(async () => ({ state: "running", pagesDone: (page += 1), pagesTotal: 9_999 }));
    const stopSlow = watchDocument(slow, vi.fn(), "queued");
    await vi.advanceTimersByTimeAsync(60 * 60_000);
    const asked = stuck.mock.calls.length;
    const slowAsked = slow.mock.calls.length;
    await vi.advanceTimersByTimeAsync(60 * 60_000);
    expect(stuck).toHaveBeenCalledTimes(asked);
    expect(slow.mock.calls.length).toBeGreaterThan(slowAsked + 100);
    stopSlow();
  });

  it("does not count the time a tab was hidden", async () => {
    let hidden = true;
    const read = vi.fn(async () => ({ state: "not_started" }));
    const stop = watchDocument(read, vi.fn(), "not_started", () => hidden);
    await vi.advanceTimersByTimeAsync(60 * 60_000);
    hidden = false;
    await vi.advanceTimersByTimeAsync(60_000);
    expect(read.mock.calls.length).toBeGreaterThan(1);
    stop();
  });

  it("describes only a file that is read in the background", () => {
    expect(readingDocument({ storageRef: "r", conversationId: "c" })).toBeUndefined();
    expect(readingDocument({ storageRef: "r", conversationId: "c", processingState: "queued" })).toEqual({
      conversationId: "c",
      storageRef: "r",
      state: "queued",
    });
    expect(isBeingRead("queued")).toBe(true);
    expect(isBeingRead("ready")).toBe(false);
  });
});

describe("a request that never answers", () => {
  it("settles after a few seconds, and its late answer changes nothing", async () => {
    vi.useFakeTimers();
    let late: (value: unknown) => void = () => {};
    const stalled = loadAttachmentLimits(() => new Promise((resolve) => (late = resolve)));
    await vi.advanceTimersByTimeAsync(5_000);
    await expect(stalled).resolves.toMatchObject({ known: false });

    vi.advanceTimersByTime(2 * 60_000);
    await loadAttachmentLimits(async () => ({ ...LARGE, maxPerTurn: 9 }));
    late(LARGE);
    await vi.advanceTimersByTimeAsync(0);
    expect(currentAttachmentLimits().maxPerTurn).toBe(9);
  });
});

describe("another API server", () => {
  it("forgets the old server's answer, and asks again", async () => {
    attachmentLimitsAreFor("https://a.example");
    await loadAttachmentLimits(async () => LARGE);
    attachmentLimitsAreFor("https://a.example");
    expect(currentAttachmentLimits().known).toBe(true);
    attachmentLimitsAreFor("https://b.example");
    expect(currentAttachmentLimits()).toEqual(DEFAULT_ATTACHMENT_LIMITS);
    const fetcher = vi.fn(async () => LARGE);
    await loadAttachmentLimits(fetcher);
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("keeps a load under way for the same server", async () => {
    attachmentLimitsAreFor("https://c.example");
    let answer: (value: unknown) => void = () => {};
    const first = loadAttachmentLimits(() => new Promise((resolve) => (answer = resolve)));
    attachmentLimitsAreFor("https://c.example");
    answer(LARGE);
    expect((await first).known).toBe(true);
  });

  it("answers a caller still waiting on the old server with the new one's limits", async () => {
    attachmentLimitsAreFor("https://d.example");
    let answer: (value: unknown) => void = () => {};
    let calls = 0;
    const fetcher = () => {
      calls += 1;
      return calls === 1 ? new Promise((resolve) => (answer = resolve)) : Promise.resolve({ ...LARGE, maxPerTurn: 9 });
    };
    const waiting = loadAttachmentLimits(fetcher);
    attachmentLimitsAreFor("https://e.example");
    answer(LARGE);
    expect((await waiting).maxPerTurn).toBe(9);
  });
});

describe("a server that no longer has the limits route", () => {
  it("drops the answer it gave before", async () => {
    vi.useFakeTimers();
    await loadAttachmentLimits(async () => LARGE);
    vi.advanceTimersByTime(6 * 60_000);
    await loadAttachmentLimits(() => Promise.reject(Object.assign(new Error("gone"), { status: 404 })));
    expect(currentAttachmentLimits()).toEqual(DEFAULT_ATTACHMENT_LIMITS);
  });
});

describe("the request body a server takes", () => {
  it("reads it where the server reports it", () => {
    expect(parseAttachmentLimits({ ...LARGE, maxJsonBodyBytes: 29 * MB })?.maxJsonBodyBytes).toBe(29 * MB);
    expect(parseAttachmentLimits(LARGE)?.maxJsonBodyBytes).toBeUndefined();
    expect(parseAttachmentLimits({ ...LARGE, maxJsonBodyBytes: 0 })?.maxJsonBodyBytes).toBeUndefined();
  });
});
