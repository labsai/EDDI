import { describe, it, expect, vi, beforeAll, afterEach } from "vitest";
import { act, screen, waitFor } from "@testing-library/react";
import { focusManager, onlineManager } from "@tanstack/react-query";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { AttachmentsSection } from "@/components/conversations/attachments-section";

beforeAll(() => {
  // jsdom doesn't implement object URLs; the download path uses them.
  Object.defineProperty(URL, "createObjectURL", {
    value: vi.fn(() => "blob:mock"),
    writable: true,
  });
  Object.defineProperty(URL, "revokeObjectURL", {
    value: vi.fn(),
    writable: true,
  });
});

/** RestAttachmentUpload.StructureResponse of a large PDF, with its real fields. */
function structure(state: string, extra: Record<string, unknown> = {}) {
  return {
    fileName: "manual.pdf",
    mimeType: "application/pdf",
    sizeBytes: 60_000_000,
    pageCount: 1200,
    state,
    message: "a sentence.",
    pagesDone: 0,
    pagesTotal: null,
    failedWindows: [],
    outline: [],
    units: [],
    ...extra,
  };
}

/** The attachment list answers with these files; `IAttachmentStore.Attachment`. */
function listing(...files: { storageRef: string; filename: string; mimeType: string }[]) {
  server.use(
    http.get("*/conversations/:conversationId/attachments", ({ params }) =>
      HttpResponse.json(files.map((f) => ({ ...f, sizeBytes: 1000, conversationId: params.conversationId }))),
    ),
  );
}

/** Answers the structure requests in order, the last one again and again; records who asked. */
function structures(...answers: Record<string, unknown>[]) {
  const asked: string[] = [];
  server.use(
    http.get("*/conversations/:conversationId/attachments/:storageRef/structure", ({ params }) => {
      asked.push(String(params.storageRef));
      return HttpResponse.json(answers[Math.min(asked.length, answers.length) - 1]);
    }),
  );
  return asked;
}

describe("AttachmentsSection — reading state of a large document", () => {
  afterEach(() => {
    focusManager.setFocused(undefined);
    vi.useRealTimers();
  });

  it.each([
    ["queued", {}, "Waiting to be read"],
    ["running", { pagesDone: 300, pagesTotal: 1200 }, "Being read · 300 of 1200 pages"],
    ["ready", { pagesDone: 1200, pagesTotal: 1200 }, "Read and ready"],
    ["partial", { pagesDone: 1175, pagesTotal: 1200, failedWindows: ["w26-50"] }, "Read, but some pages are missing"],
    ["failed", { message: "it is encrypted." }, "Could not be read"],
    ["cancelled", {}, "Reading was stopped"],
  ])("shows %s", async (state, extra, text) => {
    const ref = `ref-${state}`;
    listing({ storageRef: ref, filename: "manual.pdf", mimeType: "application/pdf" });
    structures(structure(state, extra));
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    const note = await screen.findByTestId("document-reading");
    expect(note).toHaveTextContent(text);
    expect(note).toHaveAttribute("data-state", state);
    expect(note).toHaveAttribute("title", String((extra as { message?: string }).message ?? "a sentence."));
  });

  it("asks about PDFs only, never about an image or another file", async () => {
    listing(
      { storageRef: "ref-png", filename: "photo.png", mimeType: "image/png" },
      { storageRef: "ref-txt", filename: "notes.txt", mimeType: "text/plain" },
      { storageRef: "ref-pdf", filename: "manual.pdf", mimeType: "application/pdf" },
    );
    const asked = structures(structure("ready"));
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await screen.findByTestId("document-reading");
    expect(screen.getAllByTestId("attachment-row")).toHaveLength(3);
    expect(asked).toEqual(["ref-pdf"]);
  });

  it.each(["not_started", "unavailable"])("says nothing about a PDF that is %s, and asks once", async (state) => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    listing({ storageRef: "ref-small", filename: "small.pdf", mimeType: "application/pdf" });
    const asked = structures(structure(state));
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await waitFor(() => expect(asked).toHaveLength(1));
    await vi.advanceTimersByTimeAsync(60_000);
    // Coming back to the tab, or back online, is no reason to ask about every PDF again.
    act(() => {
      focusManager.setFocused(false);
      focusManager.setFocused(true);
      onlineManager.setOnline(false);
      onlineManager.setOnline(true);
    });
    await vi.advanceTimersByTimeAsync(5_000);
    expect(screen.getByTestId("attachment-row")).toBeInTheDocument();
    expect(screen.queryByTestId("document-reading")).not.toBeInTheDocument();
    expect(asked).toHaveLength(1);
  });

  it.each([
    ["partial", "Read, but some pages are missing"],
    ["failed", "Could not be read"],
  ])("follows a document from queued to %s, then stops asking", async (end, text) => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const ref = `ref-follow-${end}`;
    listing({ storageRef: ref, filename: "manual.pdf", mimeType: "application/pdf" });
    const asked = structures(
      structure("queued"),
      structure("running", { pagesDone: 25, pagesTotal: 1200 }),
      structure(end),
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await waitFor(() => expect(screen.getByTestId("document-reading")).toHaveTextContent("Waiting to be read"));
    await vi.advanceTimersByTimeAsync(3_500);
    await waitFor(() => expect(screen.getByTestId("document-reading")).toHaveTextContent("25 of 1200 pages"));
    await vi.advanceTimersByTimeAsync(6_000);
    await waitFor(() => expect(screen.getByTestId("document-reading")).toHaveTextContent(text));
    await vi.advanceTimersByTimeAsync(60_000);
    expect(asked).toHaveLength(3);
  });

  it("trusts the answer it just got over what a chat chip saw earlier", async () => {
    listing({ storageRef: "ref-seen", filename: "manual.pdf", mimeType: "application/pdf" });
    vi.useFakeTimers({ shouldAdvanceTime: true });
    // The note remembers "running" from the first mount; the second answer is "ready".
    structures(structure("queued"), structure("running", { pagesDone: 1, pagesTotal: 9 }), structure("ready"));
    const first = renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await waitFor(() => expect(screen.getByTestId("document-reading")).toBeInTheDocument());
    await vi.advanceTimersByTimeAsync(3_500);
    await waitFor(() => expect(screen.getByTestId("document-reading")).toHaveTextContent("1 of 9 pages"));
    first.unmount();
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    expect(await screen.findByTestId("document-reading")).toHaveAttribute("data-state", "ready");
  });

  it("does not fall back to the answer of an earlier visit when the refresh fails", async () => {
    listing({ storageRef: "ref-stale", filename: "manual.pdf", mimeType: "application/pdf" });
    let asked = 0;
    server.use(
      http.get("*/conversations/:conversationId/attachments/:storageRef/structure", () => {
        asked += 1;
        return asked === 1
          ? HttpResponse.json(structure("queued"))
          : HttpResponse.json({ error: "Failed to read the attachment structure" }, { status: 500 });
      }),
    );
    // The key remounts the page over the same query cache.
    const { queryClient, rerender } = renderWithProviders(<AttachmentsSection key="first" conversationId="conv-1" />);
    expect(await screen.findByTestId("document-reading")).toHaveAttribute("data-state", "queued");
    rerender(<AttachmentsSection key="second" conversationId="conv-1" />);
    await waitFor(() =>
      expect(queryClient.getQueryState(["document-reading", "conv-1", "ref-stale"])).toMatchObject({
        status: "error",
        data: { state: "queued" },
      }),
    );
    expect(screen.getByTestId("attachment-row")).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByTestId("document-reading")).not.toBeInTheDocument());
  });

  it("keeps the row usable when the state cannot be read", async () => {
    listing({ storageRef: "ref-err", filename: "manual.pdf", mimeType: "application/pdf" });
    let asked = 0;
    server.use(
      http.get("*/conversations/:conversationId/attachments/:storageRef/structure", () => {
        asked += 1;
        return HttpResponse.json({ error: "Failed to read the attachment structure" }, { status: 500 });
      }),
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await waitFor(() => expect(asked).toBe(1));
    expect(screen.getByText("manual.pdf")).toBeInTheDocument();
    expect(screen.queryByTestId("document-reading")).not.toBeInTheDocument();
    expect(screen.queryByTestId("attachments-error")).not.toBeInTheDocument();
  });
});

describe("AttachmentsSection", () => {
  it("lists the attachments a conversation owns", async () => {
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    await waitFor(() => {
      expect(screen.getByText("document.pdf")).toBeInTheDocument();
    });
    expect(screen.getByText(/application\/pdf/)).toBeInTheDocument();
    expect(screen.getByText(/100 KB/)).toBeInTheDocument();
    expect(screen.getByTestId("attachment-row")).toBeInTheDocument();
  });

  it("shows an empty state when there are no attachments", async () => {
    server.use(
      http.get("*/conversations/:conversationId/attachments", () =>
        HttpResponse.json([])
      )
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-empty" />);
    await waitFor(() => {
      expect(
        screen.getByText("This conversation has no attachments.")
      ).toBeInTheDocument();
    });
    expect(screen.queryByTestId("attachments-delete-all")).not.toBeInTheDocument();
  });

  it("shows an error state when the list fails to load", async () => {
    server.use(
      http.get("*/conversations/:conversationId/attachments", () =>
        HttpResponse.json({ message: "boom" }, { status: 500 })
      )
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-err" />);
    await waitFor(() => {
      expect(screen.getByTestId("attachments-error")).toBeInTheDocument();
    });
  });

  it("deletes a single attachment only after confirmation", async () => {
    let deletedRef = "";
    server.use(
      http.delete(
        "*/conversations/:conversationId/attachments/:storageRef",
        ({ params }) => {
          deletedRef = params.storageRef as string;
          return HttpResponse.json({ deleted: true });
        }
      )
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByText("document.pdf")).toBeInTheDocument();
    });
    await user.click(screen.getByLabelText("Delete attachment"));
    // confirm dialog first — not deleted yet
    expect(deletedRef).toBe("");
    await user.click(screen.getByRole("button", { name: "Delete" }));
    await waitFor(() => {
      expect(deletedRef).toBe("attachment-1");
    });
  });

  it("deletes all attachments after confirmation", async () => {
    let deletedAll = false;
    server.use(
      http.delete("*/conversations/:conversationId/attachments", () => {
        deletedAll = true;
        return HttpResponse.json({ deletedCount: 1 });
      })
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByTestId("attachments-delete-all")).toBeInTheDocument();
    });
    await user.click(screen.getByTestId("attachments-delete-all"));
    expect(deletedAll).toBe(false);
    await user.click(screen.getByRole("button", { name: "Delete" }));
    await waitFor(() => {
      expect(deletedAll).toBe(true);
    });
  });

  it("downloads an attachment's bytes", async () => {
    let downloaded = false;
    server.use(
      http.get(
        "*/conversations/:conversationId/attachments/:storageRef",
        () => {
          downloaded = true;
          return HttpResponse.text("bytes");
        }
      )
    );
    renderWithProviders(<AttachmentsSection conversationId="conv-1" />);
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByText("document.pdf")).toBeInTheDocument();
    });
    await user.click(screen.getByLabelText("Download"));
    await waitFor(() => {
      expect(downloaded).toBe(true);
    });
  });
});
