import { describe, it, expect, vi, beforeEach } from "vitest";
import { act, renderHook, waitFor } from "@testing-library/react";
import { MAX_GROUP_ATTACHMENTS } from "@eddi/app-kit/lib/api/groups";
import { DEFAULT_ATTACHMENT_LIMITS, loadAttachmentLimits, resetAttachmentLimits } from "@eddi/core";
import { useGroupAttachmentStaging } from "@eddi/app-kit/hooks/use-group-attachment-staging";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), warning: vi.fn(), success: vi.fn() },
}));

/**
 * The caps a discussion's attachments are staged under. Both are enforced
 * before the bytes reach the wire, and both used to be spendable by files that
 * were never staged at all.
 */

function file(name: string, sizeBytes: number, type = "text/plain"): File {
  const f = new File([new ArrayBuffer(8)], name, { type });
  Object.defineProperty(f, "size", { value: sizeBytes });
  Object.defineProperty(f, "lastModified", { value: 1 });
  return f;
}

/** N distinct small files, enough to fill the count cap. */
function fill(n: number) {
  return Array.from({ length: n }, (_, i) => file(`f${i}.txt`, 10));
}

describe("useGroupAttachmentStaging", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("takes the per-file limit from the server", async () => {
    await loadAttachmentLimits(async () => ({
      maxSizeBytes: 100,
      maxPerTurn: 5,
      largeMaxSizeBytes: 1000,
      largeMimeTypes: ["application/pdf"],
      urlUploads: true,
    }));
    const { result } = renderHook(() => useGroupAttachmentStaging(true));
    await act(async () => {
      // The large-file limit does not apply: these bytes travel inline.
      await result.current.addFiles([file("over.pdf", 101, "application/pdf"), file("fits.txt", 100)]);
    });
    await waitFor(() => expect(result.current.attachments.map((a) => a.fileName)).toEqual(["fits.txt"]));
  });

  it("holds all files together to the request body the server takes", async () => {
    resetAttachmentLimits();
    const MB = 1024 * 1024;
    await loadAttachmentLimits(async () => ({ maxSizeBytes: 20 * MB, maxJsonBodyBytes: 29_010_604 }));
    const { result } = renderHook(() => useGroupAttachmentStaging(true));
    // Each passes the per-file limit and both pass the 32 MiB total, but not
    // as base64 in one request.
    await act(async () => {
      await result.current.addFiles([file("a.pdf", 15 * MB), file("b.pdf", 15 * MB), file("c.pdf", 5 * MB)]);
    });
    await waitFor(() => expect(result.current.attachments.map((a) => a.fileName)).toEqual(["a.pdf", "c.pdf"]));
  });

  it("asks again once its limits have expired", async () => {
    resetAttachmentLimits();
    await loadAttachmentLimits(async () => ({ maxSizeBytes: 40 * 1024 * 1024 }));
    const now = vi.spyOn(Date, "now").mockReturnValue(10 ** 13);
    server.use(http.get("*/conversations/attachment-limits", () => HttpResponse.json({ maxSizeBytes: 100 })));
    const { result } = renderHook(() => useGroupAttachmentStaging(false));
    await act(async () => {
      await result.current.addFiles([file("big.pdf", 101)]);
    });
    expect(result.current.attachments).toHaveLength(0);
    now.mockRestore();
  });

  it("still takes one file at the limit under the server's defaults", async () => {
    resetAttachmentLimits();
    const MB = 1024 * 1024;
    await loadAttachmentLimits(async () => ({ maxSizeBytes: 20 * MB, maxJsonBodyBytes: 29_010_604 }));
    const { result } = renderHook(() => useGroupAttachmentStaging(true));
    await act(async () => {
      await result.current.addFiles([file("a.pdf", 20 * MB)]);
    });
    await waitFor(() => expect(result.current.attachments).toHaveLength(1));
  });

  it("does not let a rejected file consume the last free slot", async () => {
    // Truncating the selection to the remaining room BEFORE validating it meant
    // an oversized file took the slot and the legal file behind it was never
    // looked at, with no message saying why.
    const { result } = renderHook(() => useGroupAttachmentStaging(true));

    await act(async () => {
      await result.current.addFiles(fill(MAX_GROUP_ATTACHMENTS - 1));
    });
    await waitFor(() => {
      expect(result.current.attachments).toHaveLength(MAX_GROUP_ATTACHMENTS - 1);
    });

    await act(async () => {
      await result.current.addFiles([
        file("huge.bin", DEFAULT_ATTACHMENT_LIMITS.maxSizeBytes + 1),
        file("small.txt", 10),
      ]);
    });

    await waitFor(() => {
      expect(result.current.attachments).toHaveLength(MAX_GROUP_ATTACHMENTS);
    });
    expect(result.current.attachments.map((a) => a.fileName)).toContain("small.txt");
    expect(result.current.attachments.map((a) => a.fileName)).not.toContain("huge.bin");
  });

  it("stops at the count cap", async () => {
    const { result } = renderHook(() => useGroupAttachmentStaging(true));

    await act(async () => {
      await result.current.addFiles(fill(MAX_GROUP_ATTACHMENTS + 5));
    });

    await waitFor(() => {
      expect(result.current.attachments).toHaveLength(MAX_GROUP_ATTACHMENTS);
    });
  });

  it("drops everything staged the moment attaching is disallowed", async () => {
    // A continuation is a 400 server-side, so anything staged has to go rather
    // than sit in the composer as a request the backend will refuse.
    const { result, rerender } = renderHook(
      ({ enabled }) => useGroupAttachmentStaging(enabled),
      { initialProps: { enabled: true } },
    );

    await act(async () => {
      await result.current.addFiles([file("a.txt", 10)]);
    });
    await waitFor(() => expect(result.current.attachments).toHaveLength(1));

    rerender({ enabled: false });

    await waitFor(() => expect(result.current.attachments).toHaveLength(0));
    expect(result.current.toRefs()).toBeNull();
  });
});
