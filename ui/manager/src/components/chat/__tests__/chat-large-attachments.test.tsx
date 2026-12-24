import { describe, it, expect, vi, beforeAll, beforeEach, afterEach } from "vitest";
import { act, fireEvent, renderHook, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ChatPanel } from "@eddi/app-kit/components/chat/chat-panel";
import { MessageAttachments } from "@eddi/app-kit/components/chat/chat-message";
import { PendingAttachmentChip } from "@eddi/app-kit/components/chat/attachment-chip";
import { toSentAttachment, useAttachmentStaging, type ReadyAttachment } from "@eddi/app-kit/hooks/use-attachment-staging";
import { useChatStore } from "@eddi/app-kit/hooks/use-chat";
import { uploadAttachment, UPLOAD_CANCELLED } from "@eddi/app-kit/lib/api/attachments";
import { loadAttachmentLimits } from "@eddi/core";

const MB = 1024 * 1024;
const LIMITS = {
  maxSizeBytes: 20 * MB,
  maxPerTurn: 5,
  largeMaxSizeBytes: 500 * MB,
  largeMimeTypes: ["application/pdf"],
  urlUploads: true,
};
const serveLimits = (over: object = {}) =>
  server.use(http.get("*/conversations/attachment-limits", () => HttpResponse.json({ ...LIMITS, ...over })));

/** A file that says it is large without holding the bytes. */
function sized(name: string, size: number, type: string): File {
  const file = new File(["x"], name, { type });
  Object.defineProperty(file, "size", { value: size });
  return file;
}

beforeAll(() => {
  window.HTMLElement.prototype.scrollIntoView = vi.fn();
});
/** The composer, and the link button with it, is disabled until the agent's profile is read. */
async function openLink() {
  const button = await screen.findByTestId("attach-link-btn");
  await waitFor(() => expect(button).toBeEnabled());
  fireEvent.click(button);
}

beforeEach(() => {
  vi.spyOn(toast, "error").mockImplementation(() => "");
  vi.spyOn(toast, "warning").mockImplementation(() => "");
  useChatStore.getState().reset();
  useChatStore.getState().setSelectedAgent("agent1", "Support Bot");
  useChatStore.getState().setConversationId("conv1");
});
afterEach(() => vi.restoreAllMocks());

describe("the server's limits", () => {
  it("refuses a file above the operator's own limit, naming it, without sending it", async () => {
    serveLimits({ maxSizeBytes: 2 * MB, largeMaxSizeBytes: 0, largeMimeTypes: [], urlUploads: false });
    const uploads = vi.fn();
    server.use(http.post("*/conversations/conv1/attachments", () => (uploads(), HttpResponse.json({}, { status: 201 }))));
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => result.current.stageFiles([sized("a.txt", 3 * MB, "text/plain")]));
    expect(result.current.pendingAttachments[0]).toMatchObject({
      error: "a.txt is too large. Files can be up to 2 MB.",
      status: "error",
      canRetry: false,
    });
    expect(uploads).not.toHaveBeenCalled();
  });

  it("waits for the server before it refuses a large PDF picked early", async () => {
    let answer = () => {};
    const gate = new Promise<void>((resolve) => (answer = resolve));
    server.use(
      http.get("*/conversations/attachment-limits", async () => {
        await gate;
        return HttpResponse.json(LIMITS);
      }),
    );
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => void result.current.stageFiles([sized("scan.png", 30 * MB, "image/png")]));
    expect(result.current.isUploading).toBe(true);
    await act(async () => answer());
    await waitFor(() =>
      expect(result.current.pendingAttachments[0]?.error).toBe(
        "scan.png is too large. Only PDF files can be larger than 20 MB (up to 500 MB).",
      ),
    );
  });
});

describe("limits that are unknown or old", () => {
  const uploads = vi.fn();
  const takeUploads = () =>
    server.use(
      http.post("*/conversations/conv1/attachments", () => {
        uploads();
        return HttpResponse.json({ storageRef: `r${uploads.mock.calls.length}`, fileName: "a.txt" }, { status: 201 });
      }),
    );
  const small = (n: number) => Array.from({ length: n }, (_, i) => new File(["x"], `f${i}.txt`, { type: "text/plain" }));
  beforeEach(() => uploads.mockClear());

  it("waits for the server's cap before it drops small files", async () => {
    serveLimits({ maxPerTurn: 7 });
    takeUploads();
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => result.current.stageFiles(small(7)));
    expect(uploads).toHaveBeenCalledTimes(7);
  });

  it("asks again once they have expired, before it checks a file", async () => {
    await loadAttachmentLimits(async () => LIMITS);
    const now = vi.spyOn(Date, "now").mockReturnValue(10 ** 13);
    serveLimits({ maxSizeBytes: MB, largeMaxSizeBytes: 0 });
    takeUploads();
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => result.current.stageFiles([sized("b.txt", 2 * MB, "text/plain")]));
    expect(result.current.pendingAttachments[0]?.status).toBe("error");
    expect(uploads).not.toHaveBeenCalled();
    now.mockRestore();
  });

  it("stages nothing that was discarded, or whose conversation was left, while it waited", async () => {
    let answer = () => {};
    const gate = new Promise<void>((resolve) => (answer = resolve));
    server.use(http.get("*/conversations/attachment-limits", async () => (await gate, HttpResponse.json(LIMITS))));
    takeUploads();
    const { result, rerender } = renderHook((id: string) => useAttachmentStaging(id), { initialProps: "conv1" });
    act(() => void result.current.stageFiles(small(1)));
    act(() => result.current.discardAll());
    act(() => void result.current.stageFiles(small(1)));
    rerender("conv2");
    await act(async () => answer());
    await waitFor(() => expect(result.current.isUploading).toBe(false));
    expect(result.current.pendingAttachments).toHaveLength(0);
    expect(uploads).not.toHaveBeenCalled();
  });

  it("takes no link while a conversation is loading", async () => {
    serveLimits();
    renderWithProviders(<ChatPanel />);
    await openLink();
    await screen.findByTestId("attach-link-form");
    act(() => useChatStore.setState({ loadingConversationId: "conv2" }));
    expect(screen.getByTestId("attach-link-btn")).toBeDisabled();
    expect(screen.queryByTestId("attach-link-form")).not.toBeInTheDocument();
    act(() => useChatStore.setState({ loadingConversationId: null }));
  });
});

describe("adding a file by link", () => {
  it("offers nothing where the server does not", async () => {
    renderWithProviders(<ChatPanel />);
    await screen.findByTestId("chat-attach-btn");
    await act(async () => new Promise((r) => setTimeout(r, 50)));
    expect(screen.queryByTestId("attach-link-btn")).not.toBeInTheDocument();
  });

  it("sends the link to the server and shows the stored file", async () => {
    serveLimits();
    const bodies: unknown[] = [];
    server.use(
      http.post("*/conversations/conv1/attachments/from-url", async ({ request }) => {
        bodies.push(await request.json());
        return HttpResponse.json(
          { storageRef: "r1", fileName: "report.pdf", mimeType: "application/pdf", sizeBytes: 5, conversationId: "conv1", forwardableInline: true },
          { status: 201 },
        );
      }),
    );
    renderWithProviders(<ChatPanel />);
    await openLink();
    const field = await screen.findByTestId("attach-link-input");
    await waitFor(() => expect(field).toHaveFocus());

    fireEvent.change(field, { target: { value: "report.pdf" } });
    fireEvent.keyDown(field, { key: "Enter" });
    expect(field).toHaveAttribute("aria-invalid", "true");
    expect(bodies).toHaveLength(0);

    fireEvent.change(field, { target: { value: "https://files.example/report.pdf" } });
    fireEvent.keyDown(field, { key: "Enter" });
    await waitFor(() => expect(bodies).toEqual([{ url: "https://files.example/report.pdf" }]));
    expect(screen.queryByTestId("attach-link-form")).not.toBeInTheDocument();
    await screen.findByTestId("attachment-remove");
  });

  it("closes on Escape and returns the focus", async () => {
    serveLimits();
    renderWithProviders(<ChatPanel />);
    const button = await screen.findByTestId("attach-link-btn");
    fireEvent.click(button);
    fireEvent.keyDown(await screen.findByTestId("attach-link-input"), { key: "Escape" });
    expect(screen.queryByTestId("attach-link-form")).not.toBeInTheDocument();
    expect(button).toHaveFocus();
  });

  it("deletes a file that arrives after its chip was cancelled", async () => {
    let answer = () => {};
    const gate = new Promise<void>((resolve) => (answer = resolve));
    const deleted: string[] = [];
    server.use(
      http.post("*/conversations/conv1/attachments/from-url", async () => {
        await gate;
        return HttpResponse.json({ storageRef: "late", fileName: "a.pdf", conversationId: "conv1" }, { status: 201 });
      }),
      http.delete("*/conversations/conv1/attachments/:ref", ({ params }) => {
        deleted.push(String(params.ref));
        return HttpResponse.json({ deleted: true });
      }),
    );
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => void result.current.stageUrl("https://files.example/a.pdf"));
    act(() => result.current.removeAttachment(result.current.pendingAttachments[0]!.id));
    expect(result.current.pendingAttachments).toHaveLength(0);
    await act(async () => answer());
    await waitFor(() => expect(deleted).toEqual(["late"]));
    expect(toast.error).not.toHaveBeenCalled();
  });

  it("deletes a small file that was cancelled while its answer was on the way", async () => {
    let answer = () => {};
    const gate = new Promise<void>((resolve) => (answer = resolve));
    const deleted: string[] = [];
    let arrived = false;
    server.use(
      http.post("*/conversations/conv1/attachments", async () => {
        arrived = true;
        await gate;
        return HttpResponse.json({ storageRef: "late", fileName: "a.txt", conversationId: "conv1" }, { status: 201 });
      }),
      http.delete("*/conversations/conv1/attachments/:ref", ({ params }) => {
        deleted.push(String(params.ref));
        return HttpResponse.json({ deleted: true });
      }),
    );
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => void result.current.stageFiles([new File(["x"], "a.txt", { type: "text/plain" })]));
    await waitFor(() => expect(arrived).toBe(true));
    act(() => result.current.removeAttachment(result.current.pendingAttachments[0]!.id));
    await act(async () => answer());
    await waitFor(() => expect(deleted).toEqual(["late"]));
    expect(toast.error).not.toHaveBeenCalled();
  });

  it("sends nothing for a small file that was cancelled before", async () => {
    const uploads = vi.fn();
    server.use(http.post("*/conversations/conv1/attachments", () => (uploads(), HttpResponse.json({}, { status: 201 }))));
    const file = new File(["x"], "a.txt", { type: "text/plain" });
    await expect(uploadAttachment("conv1", file, undefined, AbortSignal.abort())).rejects.toMatchObject({
      code: UPLOAD_CANCELLED,
    });
    expect(uploads).not.toHaveBeenCalled();
  });

  it("says why the server could not fetch it, and tries again on request", async () => {
    server.use(
      http.post("*/conversations/conv1/attachments/from-url", () =>
        HttpResponse.json({ error: "Another download is running.", code: "URL_UPLOAD_BUSY" }, { status: 429 }),
      ),
    );
    const { result } = renderHook(() => useAttachmentStaging("conv1"));
    await act(async () => result.current.stageUrl("https://files.example/a.pdf"));
    expect(result.current.pendingAttachments[0]).toMatchObject({
      status: "error",
      canRetry: true,
      error: expect.stringContaining("Another file is still being fetched"),
    });
  });
});

describe("chips", () => {
  const file = new File(["x"], "report.pdf", { type: "application/pdf" });

  it("can cancel an upload, and says so when only the server is still busy", () => {
    const onRemove = vi.fn();
    renderWithProviders(<PendingAttachmentChip att={{ id: "1", file, status: "uploading", progress: 1 }} onRemove={onRemove} />);
    expect(screen.getByTestId("attachment-status")).toHaveTextContent("Storing on the server…");
    fireEvent.click(screen.getByTestId("attachment-cancel"));
    expect(onRemove).toHaveBeenCalledTimes(1);
  });

  it("offers no retry where the same file would be refused again", () => {
    renderWithProviders(
      <PendingAttachmentChip att={{ id: "1", file, status: "error", error: "Too large", canRetry: false }} onRemove={vi.fn()} onRetry={vi.fn()} />,
    );
    expect(screen.queryByTestId("attachment-retry")).not.toBeInTheDocument();
  });

  const ready = (state: string): ReadyAttachment => ({
    id: "1",
    file,
    status: "ready",
    result: {
      storageRef: `ref-${state}`,
      fileName: "report.pdf",
      mimeType: "application/pdf",
      sizeBytes: 300 * MB,
      conversationId: "conv1",
      forwardableInline: false,
      processingState: state,
    },
  });

  it("shows where the reading of a large document stands, instead of 'not sent'", async () => {
    renderWithProviders(<MessageAttachments attachments={[toSentAttachment(ready("unavailable"))]} />);
    expect(await screen.findByTestId("document-reading")).toHaveTextContent("This server cannot read it");
    expect(screen.queryByTestId("attachment-not-forwarded")).not.toBeInTheDocument();
  });

  it("follows the reading until it is ready", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      let asked = 0;
      server.use(
        http.get("*/conversations/conv1/attachments/ref-queued/structure", () => {
          asked += 1;
          return HttpResponse.json(
            asked === 1
              ? { state: "running", message: "Reading.", pagesDone: 300, pagesTotal: 1200 }
              : { state: "ready", message: "Ready.", pagesDone: 1200, pagesTotal: 1200 },
          );
        }),
      );
      renderWithProviders(<MessageAttachments attachments={[toSentAttachment(ready("queued"))]} />);
      const note = await screen.findByTestId("document-reading");
      expect(note).toHaveTextContent("Waiting to be read");
      await vi.advanceTimersByTimeAsync(3_500);
      await waitFor(() => expect(note).toHaveTextContent("Being read · 300 of 1200 pages"));
      await vi.advanceTimersByTimeAsync(6_000);
      await waitFor(() => expect(note).toHaveTextContent("Read and ready"));
      await vi.advanceTimersByTimeAsync(60_000);
      expect(asked).toBe(2);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe("while the conversation is still being created", () => {
  it("counts as uploading, so nothing can be sent without the file", async () => {
    let created: (id: string) => void = () => {};
    const ensure = () => new Promise<string>((resolve) => (created = resolve));
    server.use(
      http.post("*/conversations/conv9/attachments", () =>
        HttpResponse.json({ storageRef: "r9", fileName: "a.txt", conversationId: "conv9" }, { status: 201 }),
      ),
    );
    const { result } = renderHook(() => useAttachmentStaging(null, ensure));
    act(() => void result.current.stageFiles([new File(["x"], "a.txt", { type: "text/plain" })]));
    expect(result.current.isUploading).toBe(true);
    await act(async () => created("conv9"));
    await waitFor(() => expect(result.current.hasReadyAttachment).toBe(true));
    expect(result.current.isUploading).toBe(false);
  });
});
