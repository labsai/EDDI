import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { useLayoutEffect } from "react";
import { createRoot } from "react-dom/client";
import {
  render,
  screen,
  fireEvent,
  waitFor,
  act,
  within,
} from "@testing-library/react";
import {
  Composer as ChatInput,
  ConversationProvider,
  discardAttachment,
  DISCARD_RETRY_MS,
  initialConversationState,
} from "@eddi/conversation";
import { ChatProvider, useChatState } from "@/store/chat-store";
import {
  uploadAttachment,
  deleteAttachment,
  attachmentLimitsAreFor,
  loadAttachmentLimits,
  fetchAttachmentLimits,
  resetAttachmentLimits,
  uploadAttachmentFromUrl,
  MAX_ATTACHMENTS_PER_TURN,
  type UploadOptions,
} from "@eddi/core";
import { ApiError } from "@eddi/core";

/**
 * ChatInput reports upload problems by posting into the transcript, which the
 * widget renders and the composer does not — so mirror the messages here to
 * assert on what the user would actually be told.
 */
function Transcript() {
  const { messages } = useChatState();
  return (
    <div data-testid="transcript">
      {messages.map((m) => (
        <p key={m.id}>{m.content}</p>
      ))}
    </div>
  );
}

function renderInput(props = {}) {
  const onSend = vi.fn();
  const result = render(
    <ChatProvider>
      <ChatInput onSend={onSend} {...props} />
      <Transcript />
    </ChatProvider>,
  );
  return { ...result, onSend };
}

describe("ChatInput", () => {
  it("renders a textarea and send button", () => {
    renderInput();
    expect(screen.getByTestId("chat-input")).toBeInTheDocument();
    expect(screen.getByTestId("chat-send")).toBeInTheDocument();
  });

  it("calls onSend on Enter key", () => {
    const { onSend } = renderInput();
    const textarea = screen.getByTestId("chat-input");
    fireEvent.change(textarea, { target: { value: "Hello" } });
    fireEvent.keyDown(textarea, { key: "Enter", shiftKey: false });
    expect(onSend).toHaveBeenCalledWith("Hello", false);
  });

  it("does NOT send on Shift+Enter", () => {
    const { onSend } = renderInput();
    const textarea = screen.getByTestId("chat-input");
    fireEvent.change(textarea, { target: { value: "Hello" } });
    fireEvent.keyDown(textarea, { key: "Enter", shiftKey: true });
    expect(onSend).not.toHaveBeenCalled();
  });

  it("does NOT send when input is empty", () => {
    const { onSend } = renderInput();
    const textarea = screen.getByTestId("chat-input");
    fireEvent.keyDown(textarea, { key: "Enter", shiftKey: false });
    expect(onSend).not.toHaveBeenCalled();
  });

  it("does NOT send when disabled", () => {
    const { onSend } = renderInput({ disabled: true });
    const textarea = screen.getByTestId("chat-input");
    fireEvent.change(textarea, { target: { value: "Hello" } });
    fireEvent.keyDown(textarea, { key: "Enter", shiftKey: false });
    expect(onSend).not.toHaveBeenCalled();
  });

  it("clears input after send", () => {
    renderInput();
    const textarea = screen.getByTestId("chat-input") as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: "Hello" } });
    fireEvent.keyDown(textarea, { key: "Enter", shiftKey: false });
    expect(textarea.value).toBe("");
  });
});

/* ─── Attachments ───────────────────────────── */

vi.mock("@eddi/core", async () => {
  const actual = await vi.importActual<typeof import("@eddi/core")>(
    "@eddi/core",
  );
  return {
    ...actual,
    uploadAttachment: vi.fn(async (_convId: string, file: File) => ({
      storageRef: `ref-${file.name}`,
      fileName: file.name,
      mimeType: "application/pdf",
      sizeBytes: 3,
      forwardableInline: true,
    })),
    deleteAttachment: vi.fn(async () => {}),
    uploadAttachmentFromUrl: vi.fn(),
    getDocumentStatus: vi.fn(),
    // A server too old to report its limits, unless a test says otherwise.
    fetchAttachmentLimits: vi.fn(async () => {
      throw new Error("404");
    }),
  };
});

const pdf = (name: string) =>
  new File(["abc"], name, { type: "application/pdf" });

describe("ChatInput — attachments", () => {
  beforeEach(() => {
    vi.mocked(deleteAttachment).mockClear();
  });

  async function attach(fileName = "invoice.pdf") {
    const { onSend } = renderInput({ conversationId: "conv-1" });
    const input = screen.getByTestId("chat-file-input");
    fireEvent.change(input, { target: { files: [pdf(fileName)] } });
    return { onSend };
  }

  it("stages the upload instead of sending it as a message", async () => {
    // The ref used to be stitched into the message text as "📎 name [ref:…]",
    // which the backend never reads — the file silently never reached the model.
    const { onSend } = await attach();

    await screen.findByTestId("attachment-chip");
    expect(onSend).not.toHaveBeenCalled();
  });

  it("drops an upload that settles in the gap between the commit and passive effects", async () => {
    // CodeRabbit on #948: with the ref synced in useEffect, a conversation
    // change rendered at default priority commits first and runs its passive
    // effects in a later task. An upload settling in between still saw the
    // old id and staged its file into the new conversation. The probe below
    // settles the upload from inside the very commit that switches to
    // conv-new (a microtask queued by a layout effect), which lands exactly in
    // that gap. Rendered with createRoot outside act(), because act() flushes
    // passive effects synchronously and would close the gap.
    const env = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    const previousActEnv = env.IS_REACT_ACT_ENVIRONMENT;
    env.IS_REACT_ACT_ENVIRONMENT = false;
    let finish!: (r: Awaited<ReturnType<typeof uploadAttachment>>) => void;
    vi.mocked(uploadAttachment).mockImplementationOnce(
      () => new Promise((resolve) => { finish = resolve; }),
    );
    function SettleOnCommit({ conversationId }: { conversationId: string }) {
      useLayoutEffect(() => {
        if (conversationId !== "conv-new") return;
        queueMicrotask(() =>
          finish({
            storageRef: "ref-gap",
            fileName: "gap.pdf",
            mimeType: "application/pdf",
            sizeBytes: 3,
            forwardableInline: true,
          }),
        );
      }, [conversationId]);
      return null;
    }
    const ui = (conversationId: string) => (
      <ChatProvider>
        <ChatInput onSend={vi.fn()} conversationId={conversationId} />
        <SettleOnCommit conversationId={conversationId} />
      </ChatProvider>
    );
    const container = document.createElement("div");
    document.body.appendChild(container);
    const root = createRoot(container);
    try {
      root.render(ui("conv-old"));
      await vi.waitFor(() =>
        expect(container.querySelector('[data-testid="chat-file-input"]')).not.toBeNull(),
      );
      const input = container.querySelector('[data-testid="chat-file-input"]') as HTMLInputElement;
      Object.defineProperty(input, "files", { value: [pdf("gap.pdf")], configurable: true });
      input.dispatchEvent(new Event("change", { bubbles: true }));
      await vi.waitFor(() => expect(uploadAttachment).toHaveBeenCalledWith("conv-old", expect.anything(), expect.anything()));

      // The first delete fails transiently: the late path must go through
      // discardAttachment, which tries once more, not a bare fire-and-forget.
      vi.mocked(deleteAttachment).mockRejectedValueOnce(new Error("offline"));
      root.render(ui("conv-new"));

      await vi.waitFor(
        () => expect(vi.mocked(deleteAttachment).mock.calls).toEqual([
          ["conv-old", "ref-gap"],
          ["conv-old", "ref-gap"],
        ]),
        { timeout: DISCARD_RETRY_MS + 2_000 },
      );
      expect(container.querySelector('[data-testid="attachment-chip"]')).toBeNull();
    } finally {
      root.unmount();
      container.remove();
      env.IS_REACT_ACT_ENVIRONMENT = previousActEnv;
    }
  });

  describe("an upload that settles while the composer is unmounted", () => {
    // ChatWidget swaps ChatInput out for SecretInput while an agent's input
    // field is open, and mounts a fresh ChatInput afterwards (CodeRabbit on
    // #948, round 2).
    function Harness({ show, conversationId }: { show: boolean; conversationId: string }) {
      return (
        <ChatProvider>
          {show ? (
            <ChatInput onSend={vi.fn()} conversationId={conversationId} />
          ) : (
            <p data-testid="secret-input-stand-in" />
          )}
        </ChatProvider>
      );
    }

    async function startHeldUpload(conversationId: string) {
      let finish!: (r: Awaited<ReturnType<typeof uploadAttachment>>) => void;
      vi.mocked(uploadAttachment).mockImplementationOnce(
        () => new Promise((resolve) => { finish = resolve; }),
      );
      const view = render(<Harness show conversationId={conversationId} />);
      fireEvent.change(screen.getByTestId("chat-file-input"), {
        target: { files: [pdf("held.pdf")] },
      });
      await waitFor(() => expect(uploadAttachment).toHaveBeenCalledWith(conversationId, expect.anything(), expect.anything()));
      return {
        ...view,
        settle: () =>
          act(async () => {
            finish({
              storageRef: "ref-held",
              fileName: "held.pdf",
              mimeType: "application/pdf",
              sizeBytes: 3,
              forwardableInline: true,
            });
          }),
      };
    }

    it("keeps it when the composer returns to the same conversation", async () => {
      // Clearing the ref on unmount, as suggested, would delete a file the
      // user attached to the conversation they are still in.
      const { rerender, settle } = await startHeldUpload("conv-1");
      rerender(<Harness show={false} conversationId="conv-1" />);
      await settle();
      rerender(<Harness show conversationId="conv-1" />);

      expect(await screen.findByTestId("attachment-chip")).toHaveTextContent("held.pdf");
      expect(deleteAttachment).not.toHaveBeenCalled();
    });

    it("discards it when the composer returns for a new conversation", async () => {
      // A ref owned by the unmounted instance stayed on conv-1 for good, so
      // the old upload was staged into conv-2's composer.
      const { rerender, settle } = await startHeldUpload("conv-1");
      rerender(<Harness show={false} conversationId="conv-1" />);
      rerender(<Harness show conversationId="conv-2" />);
      await settle();

      await waitFor(() => expect(deleteAttachment).toHaveBeenCalledWith("conv-1", "ref-held"));
      expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument();
    });

    it("discards it when the conversation changes while no composer is mounted", async () => {
      // The provider's record followed only a mounted composer, so an upload
      // settling before any composer came back for conv-2 was staged into it
      // (CodeRabbit on #1280).
      let finish!: (r: Awaited<ReturnType<typeof uploadAttachment>>) => void;
      vi.mocked(uploadAttachment).mockImplementationOnce(
        () => new Promise((resolve) => { finish = resolve; }),
      );
      const dispatch = vi.fn();
      const ui = (show: boolean, conversationId: string) => (
        <ConversationProvider state={{ ...initialConversationState, conversationId }} dispatch={dispatch}>
          {show ? <ChatInput onSend={vi.fn()} conversationId={conversationId} /> : <p />}
        </ConversationProvider>
      );
      const { rerender } = render(ui(true, "conv-1"));
      fireEvent.change(screen.getByTestId("chat-file-input"), {
        target: { files: [pdf("held.pdf")] },
      });
      await waitFor(() => expect(uploadAttachment).toHaveBeenCalledWith("conv-1", expect.anything(), expect.anything()));
      rerender(ui(false, "conv-1"));
      rerender(ui(false, "conv-2"));
      await act(async () => {
        finish({
          storageRef: "ref-held",
          fileName: "held.pdf",
          mimeType: "application/pdf",
          sizeBytes: 3,
          forwardableInline: true,
        });
      });

      await waitFor(() => expect(deleteAttachment).toHaveBeenCalledWith("conv-1", "ref-held"));
      expect(dispatch).not.toHaveBeenCalledWith(expect.objectContaining({ type: "ADD_ATTACHMENT" }));
    });
  });

  it("does not stage an upload that finishes after the conversation changed", async () => {
    let finish!: (r: Awaited<ReturnType<typeof uploadAttachment>>) => void;
    vi.mocked(uploadAttachment).mockImplementationOnce(
      () => new Promise((resolve) => { finish = resolve; }),
    );
    const onSend = vi.fn();
    const ui = (conversationId: string) => (
      <ChatProvider>
        <ChatInput onSend={onSend} conversationId={conversationId} />
        <Transcript />
      </ChatProvider>
    );
    const { rerender } = render(ui("conv-old"));
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("late.pdf")] },
    });
    await vi.waitFor(() => expect(finish).toBeDefined());
    rerender(ui("conv-new"));
    finish({
      storageRef: "ref-late",
      fileName: "late.pdf",
      mimeType: "application/pdf",
      sizeBytes: 3,
      forwardableInline: true,
    });

    await vi.waitFor(() =>
      expect(deleteAttachment).toHaveBeenCalledWith("conv-old", "ref-late"),
    );
    expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument();
  });

  it("shows the staged file name as a removable chip", async () => {
    await attach("invoice.pdf");

    const chip = await screen.findByTestId("attachment-chip");
    expect(chip).toHaveTextContent("invoice.pdf");
    expect(screen.getByTestId("attachment-remove")).toBeInTheDocument();
  });

  it("removes a staged attachment when its remove button is clicked", async () => {
    await attach();
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument();
  });

  it("allows sending with only an attachment and no typed text", async () => {
    const { onSend } = await attach();
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("chat-send"));

    expect(onSend).toHaveBeenCalled();
  });

  it("deletes the blob server-side when a staged chip is removed", async () => {
    // Removing the chip client-side only left the file in the store for the
    // life of the conversation, still counting against the per-conversation
    // file and byte quotas until no further attachment could be accepted.
    await attach("invoice.pdf");
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    expect(vi.mocked(deleteAttachment)).toHaveBeenCalledWith(
      "conv-1",
      "ref-invoice.pdf",
    );
  });

  it("keeps removing the chip even when the server-side delete fails", async () => {
    vi.mocked(deleteAttachment).mockRejectedValueOnce(new Error("offline"));
    await attach();
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument();
  });

  it("warns on a file that was stored but is too large to send to the model", async () => {
    // The backend accepts up to max-size-bytes but only inlines up to
    // max-forward-bytes. A file in between is dropped at forward time and the
    // skip is recorded setPublic(false), so the upload response is the only
    // chance we get to tell the user.
    vi.mocked(uploadAttachment).mockResolvedValueOnce({
      storageRef: "ref-big",
      fileName: "huge.pdf",
      mimeType: "application/pdf",
      sizeBytes: 14_000_000,
      forwardableInline: false,
    });
    await attach("huge.pdf");

    expect(await screen.findByTestId("attachment-warn")).toHaveTextContent(
      "too large to send directly",
    );
    expect(await screen.findByTestId("attachment-chip")).toHaveClass(
      "chat-attachments__chip--warn",
    );
  });

  it("does NOT warn when the backend omits forwardableInline", async () => {
    // An older backend simply does not send the field. Absence is not a denial.
    vi.mocked(uploadAttachment).mockResolvedValueOnce({
      storageRef: "ref-x",
      fileName: "x.pdf",
      mimeType: "application/pdf",
      sizeBytes: 3,
    });
    await attach("x.pdf");
    await screen.findByTestId("attachment-chip");

    expect(screen.queryByTestId("attachment-warn")).not.toBeInTheDocument();
  });

  it("marks the file input as multi-select", async () => {
    // Asserted directly because jsdom does not enforce `multiple`:
    // fireEvent.change can hand a component several files whether or not the
    // attribute is present, so the batch tests below would pass without it.
    // This is the only assertion that pins the attribute that makes the real
    // OS picker allow more than one file.
    renderInput({ conversationId: "conv-1" });

    expect(screen.getByTestId("chat-file-input")).toHaveAttribute("multiple");
  });

  it("uploads every file from a single multi-file pick", async () => {
    renderInput({ conversationId: "conv-1" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("a.pdf"), pdf("b.pdf"), pdf("c.pdf")] },
    });

    await waitFor(() =>
      expect(screen.getAllByTestId("attachment-chip")).toHaveLength(3),
    );
  });

  it("caps a multi-file pick at the per-turn limit and says so", async () => {
    // The backend drops the excess server-side, so accepting all seven here
    // would tell the user files were sent that never reached the agent.
    renderInput({ conversationId: "conv-1" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: Array.from({ length: 7 }, (_, i) => pdf(`f${i}.pdf`)) },
    });

    await waitFor(() =>
      expect(screen.getAllByTestId("attachment-chip")).toHaveLength(
        MAX_ATTACHMENTS_PER_TURN,
      ),
    );
    // Names them: slice() keeps OS-determined FileList order, so a bare count
    // would leave the user guessing which two were dropped.
    expect(
      within(screen.getByTestId("transcript")).getByText(
        /Not attached: f5\.pdf, f6\.pdf/,
      ),
    ).toBeInTheDocument();
  });

  it("shows a placeholder chip while the upload is still in flight", async () => {
    let release: (v: unknown) => void = () => {};
    vi.mocked(uploadAttachment).mockImplementationOnce(
      () => new Promise((res) => { release = res; }) as never,
    );
    renderInput({ conversationId: "conv-1" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("slow.pdf")] },
    });

    expect(
      await screen.findByTestId("attachment-chip-uploading"),
    ).toHaveTextContent("slow.pdf");

    await act(async () => {
      release({
        storageRef: "ref-slow",
        fileName: "slow.pdf",
        mimeType: "application/pdf",
        sizeBytes: 3,
        forwardableInline: true,
      });
    });
    expect(
      screen.queryByTestId("attachment-chip-uploading"),
    ).not.toBeInTheDocument();
  });

  it("surfaces the server's own reason for a rejection", async () => {
    // ATTACHMENT_REJECTED is a catch-all — a quota rejection used to be
    // reported to the user as an unaccepted file type.
    vi.mocked(uploadAttachment).mockRejectedValueOnce(
      new ApiError(
        400,
        JSON.stringify({
          error: "Conversation attachment limit reached (50). Delete some attachments first.",
          code: "ATTACHMENT_REJECTED",
        }),
        "Attachment upload failed",
      ),
    );
    await attach("late.pdf");

    await waitFor(() =>
      expect(
        within(screen.getByTestId("transcript")).getByText(
          /Delete some attachments first/,
        ),
      ).toBeInTheDocument(),
    );
  });

  it.each([
    ["a bare 413 with no JSON envelope", new ApiError(413, "<html>413</html>", "x"), /too large to upload/],
    ["a 400 ATTACHMENT_TOO_LARGE", new ApiError(400, JSON.stringify({ error: "File too large: 9", code: "ATTACHMENT_TOO_LARGE" }), "x"), /too large to upload/],
    ["a 403", new ApiError(403, "", "x"), /not allowed to attach/],
    ["a 401", new ApiError(401, "", "x"), /not allowed to attach/],
    ["a non-ApiError", new Error("socket hang up"), /Failed to upload/],
  ])("explains %s", async (_label, err, expected) => {
    vi.mocked(uploadAttachment).mockRejectedValueOnce(err);
    await attach("doc.pdf");

    await waitFor(() =>
      expect(
        within(screen.getByTestId("transcript")).getByText(expected),
      ).toBeInTheDocument(),
    );
  });

  it("refuses a further pick once the cap is already full", async () => {
    // The batch-overflow path and the already-full path are different branches.
    renderInput({ conversationId: "conv-1" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: Array.from({ length: 5 }, (_, i) => pdf(`f${i}.pdf`)) },
    });
    await waitFor(() =>
      expect(screen.getAllByTestId("attachment-chip")).toHaveLength(5),
    );

    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("one-too-many.pdf")] },
    });

    await waitFor(() =>
      expect(
        within(screen.getByTestId("transcript")).getByText(
          /You can attach at most 5 files per message\.$/,
        ),
      ).toBeInTheDocument(),
    );
    expect(screen.getAllByTestId("attachment-chip")).toHaveLength(5);
  });

  it("keeps the live region mounted before anything is attached", async () => {
    // A live region that appears together with its content is not announced,
    // so this one must already exist while the composer is empty.
    renderInput({ conversationId: "conv-1" });

    expect(screen.getByTestId("chat-live")).toHaveAttribute("aria-live", "polite");
    expect(screen.queryByTestId("attachment-chips")).not.toBeInTheDocument();
  });

  it("announces an attachment and its removal", async () => {
    await attach("invoice.pdf");
    await screen.findByTestId("attachment-chip");
    expect(screen.getByTestId("chat-live")).toHaveTextContent("invoice.pdf attached.");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    expect(screen.getByTestId("chat-live")).toHaveTextContent("invoice.pdf removed.");
  });

  it("announces an upload failure, which only ever REMOVES a chip", async () => {
    // The default aria-relevant does not cover removals, so a failure had no
    // other route to a screen reader.
    vi.mocked(uploadAttachment).mockRejectedValueOnce(
      new ApiError(400, JSON.stringify({ error: "Bad type", code: "ATTACHMENT_REJECTED" }), "x"),
    );
    await attach("virus.exe");

    await waitFor(() =>
      expect(screen.getByTestId("chat-live")).toHaveTextContent("virus.exe was rejected"),
    );
    expect(screen.queryByTestId("attachment-chip-uploading")).not.toBeInTheDocument();
  });

  it("refuses to send while an upload is still in flight", async () => {
    // Sending here would go out with NO attachment context, then CLEAR_ATTACHMENTS
    // would fire and the upload would land as a chip belonging to the NEXT turn —
    // leaving the user looking at a file they believe they already sent.
    let release: (v: unknown) => void = () => {};
    vi.mocked(uploadAttachment).mockImplementationOnce(
      () => new Promise((res) => { release = res; }) as never,
    );
    const { onSend } = renderInput({ conversationId: "conv-1" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("slow.pdf")] },
    });
    await screen.findByTestId("attachment-chip-uploading");

    const input = screen.getByTestId("chat-input");
    fireEvent.change(input, { target: { value: "here you go" } });
    fireEvent.keyDown(input, { key: "Enter", shiftKey: false });

    expect(onSend).not.toHaveBeenCalled();
    expect(screen.getByTestId("chat-send")).toBeDisabled();

    await act(async () => {
      release({
        storageRef: "ref-slow", fileName: "slow.pdf",
        mimeType: "application/pdf", sizeBytes: 3, forwardableInline: true,
      });
    });
    fireEvent.keyDown(input, { key: "Enter", shiftKey: false });
    expect(onSend).toHaveBeenCalled();
  });

  it("deletes against the conversation the upload reported, not the current one", async () => {
    // An upload started before New Conversation lands afterwards and stages
    // into the fresh composer. Deleting it against the new id is refused by the
    // store's owner check, and the original blob leaks against the very quota
    // this is meant to protect.
    vi.mocked(uploadAttachment).mockResolvedValueOnce({
      storageRef: "ref-old",
      fileName: "old.pdf",
      mimeType: "application/pdf",
      sizeBytes: 3,
      conversationId: "conv-OLD",
    });
    renderInput({ conversationId: "conv-NEW" });
    fireEvent.change(screen.getByTestId("chat-file-input"), {
      target: { files: [pdf("old.pdf")] },
    });
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    expect(vi.mocked(deleteAttachment)).toHaveBeenCalledWith("conv-OLD", "ref-old");
  });

  it("moves focus to the attach button when the last chip is removed", async () => {
    await attach();
    await screen.findByTestId("attachment-chip");

    fireEvent.click(screen.getByTestId("attachment-remove"));

    await waitFor(() =>
      expect(screen.getByTestId("chat-attach-btn")).toHaveFocus(),
    );
  });

  it("moves focus to the attach button even when the chip's own effects are still pending", async () => {
    // The race behind the CI flake, made deterministic. The upload resolves
    // OUTSIDE act, so React commits the new chip but defers that commit's
    // passive effects to a scheduler task. If the remove click lands before
    // that task runs, React flushes the stale effect first — and it used to
    // consume the focus intent while the chip was still in the DOM, focusing
    // the very button about to unmount. Focus then fell to <body>.
    //
    // Whether the scheduler task ran before the test clicked depended on
    // setImmediate-vs-setTimeout ordering in Node, which flips under CPU load.
    // Here the click is issued natively (no act) the moment the chip appears,
    // so the effect is always still pending.
    const g = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    const prev = g.IS_REACT_ACT_ENVIRONMENT;
    renderInput({ conversationId: "conv-1" });
    g.IS_REACT_ACT_ENVIRONMENT = false;
    try {
      const chipAppeared = new Promise<HTMLButtonElement>((resolve) => {
        const observer = new MutationObserver(() => {
          const btn = document.querySelector<HTMLButtonElement>(
            '[data-testid="attachment-remove"]',
          );
          if (btn) {
            observer.disconnect();
            resolve(btn);
          }
        });
        observer.observe(document.body, { childList: true, subtree: true });
      });
      fireEvent.change(screen.getByTestId("chat-file-input"), {
        target: { files: [pdf("race.pdf")] },
      });
      const removeBtn = await chipAppeared;
      removeBtn.click();
    } finally {
      g.IS_REACT_ACT_ENVIRONMENT = prev;
    }

    await waitFor(() =>
      expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument(),
    );
    expect(screen.getByTestId("chat-attach-btn")).toHaveFocus();
  });
});

describe("discardAttachment — background delete of an attachment nobody will send", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.mocked(deleteAttachment).mockReset();
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.mocked(deleteAttachment).mockReset();
    vi.mocked(deleteAttachment).mockImplementation(async () => {});
  });

  it("retries a transient failure once, and stays quiet when the retry succeeds", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    vi.mocked(deleteAttachment)
      .mockRejectedValueOnce(new Error("offline"))
      .mockResolvedValueOnce(undefined);

    discardAttachment("conv-old", "ref-1");
    await vi.advanceTimersByTimeAsync(DISCARD_RETRY_MS + 1);

    expect(deleteAttachment).toHaveBeenCalledTimes(2);
    expect(deleteAttachment).toHaveBeenLastCalledWith("conv-old", "ref-1");
    expect(warn).not.toHaveBeenCalled();
    warn.mockRestore();
  });

  it("logs, without retrying again, when the retry fails too", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    vi.mocked(deleteAttachment).mockRejectedValue(new ApiError(503, "", "Failed to remove attachment"));

    discardAttachment("conv-old", "ref-2");
    await vi.advanceTimersByTimeAsync(DISCARD_RETRY_MS * 5);

    expect(deleteAttachment).toHaveBeenCalledTimes(2);
    expect(warn).toHaveBeenCalledTimes(1);
    expect(String(warn.mock.calls[0][0])).toContain("ref-2");
    warn.mockRestore();
  });

  it("does not retry a 4xx — the file is gone or not ours to delete", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    vi.mocked(deleteAttachment).mockRejectedValue(new ApiError(404, "", "Failed to remove attachment"));

    discardAttachment("conv-old", "ref-3");
    await vi.advanceTimersByTimeAsync(DISCARD_RETRY_MS * 5);

    expect(deleteAttachment).toHaveBeenCalledTimes(1);
    expect(warn).not.toHaveBeenCalled();
    warn.mockRestore();
  });
});

describe("ChatInput — large files, links and the server's limits", () => {
  const MB = 1024 * 1024;
  const LIMITS = {
    maxSizeBytes: 20 * MB,
    maxPerTurn: 5,
    largeMaxSizeBytes: 500 * MB,
    largeMimeTypes: ["application/pdf"],
    urlUploads: true,
  };
  const sized = (name: string, size: number, type = "application/pdf") => {
    const file = new File(["x"], name, { type });
    Object.defineProperty(file, "size", { value: size });
    return file;
  };
  const pick = (...files: File[]) => fireEvent.change(screen.getByTestId("chat-file-input"), { target: { files } });

  beforeEach(() => {
    vi.mocked(uploadAttachment).mockClear();
    vi.mocked(deleteAttachment).mockClear();
    vi.mocked(uploadAttachmentFromUrl).mockReset();
    resetAttachmentLimits();
    vi.mocked(fetchAttachmentLimits).mockResolvedValue(LIMITS);
  });
  afterEach(() => {
    vi.mocked(fetchAttachmentLimits).mockRejectedValue(new Error("404"));
    resetAttachmentLimits();
  });

  it("refuses a large file of another type in words, and uploads a large PDF", async () => {
    renderInput({ conversationId: "conv-1" });
    pick(sized("film.mp4", 30 * MB, "video/mp4"), sized("book.pdf", 300 * MB));
    await waitFor(() => expect(uploadAttachment).toHaveBeenCalledTimes(1));
    expect(vi.mocked(uploadAttachment).mock.calls[0]![1]).toMatchObject({ name: "book.pdf" });
    expect(screen.getByTestId("transcript")).toHaveTextContent(
      "film.mp4 is too large. Only PDF files can be larger than 20 MB (up to 500 MB).",
    );
  });

  it("offers no link where the server does not", async () => {
    vi.mocked(fetchAttachmentLimits).mockResolvedValue({ ...LIMITS, urlUploads: false });
    renderInput({ conversationId: "conv-1" });
    await waitFor(() => expect(fetchAttachmentLimits).toHaveBeenCalled());
    await act(async () => {});
    expect(screen.queryByTestId("attach-link-btn")).not.toBeInTheDocument();
  });

  it("shows progress and can be cancelled; a file stored anyway is deleted", async () => {
    let options: UploadOptions | undefined;
    let land: (v: unknown) => void = () => {};
    vi.mocked(uploadAttachment).mockImplementationOnce((_id, _file, given) => {
      options = given;
      return new Promise((resolve) => (land = resolve)) as never;
    });
    renderInput({ conversationId: "conv-1" });
    pick(pdf("book.pdf"));
    await screen.findByTestId("attachment-chip-uploading");
    act(() => options?.onProgress?.(0.42));
    expect(screen.getByTestId("attachment-progress")).toHaveAttribute("aria-valuenow", "42");
    act(() => options?.onProgress?.(1));
    expect(screen.getByTestId("attachment-status")).toHaveTextContent("Storing on the server");

    fireEvent.click(screen.getByRole("button", { name: "Cancel book.pdf" }));
    expect(options?.signal?.aborted).toBe(true);
    expect(screen.queryByTestId("attachment-chip-uploading")).not.toBeInTheDocument();
    expect(screen.getByTestId("chat-attach-btn")).toHaveFocus();
    await act(async () => land({ storageRef: "late", fileName: "book.pdf" }));
    expect(deleteAttachment).toHaveBeenCalledWith("conv-1", "late");
    expect(screen.queryByTestId("attachment-chip")).not.toBeInTheDocument();
  });

  it("holds the server's cap for a file that waited for it, and for a link", async () => {
    let answer: (v: unknown) => void = () => {};
    vi.mocked(fetchAttachmentLimits).mockReturnValue(new Promise((resolve) => (answer = resolve)));
    renderInput({ conversationId: "conv-1" });
    pick(sized("a.pdf", 300 * MB), sized("b.pdf", 300 * MB), sized("c.pdf", 300 * MB));
    await act(async () => answer({ ...LIMITS, maxPerTurn: 2 }));
    await waitFor(() => expect(uploadAttachment).toHaveBeenCalledTimes(2));
    expect(screen.getByTestId("transcript")).toHaveTextContent("c.pdf");
  });

  it("adds no link once other files took the last slot", async () => {
    vi.mocked(fetchAttachmentLimits).mockResolvedValue({ ...LIMITS, maxPerTurn: 1 });
    renderInput({ conversationId: "conv-1" });
    fireEvent.click(await screen.findByRole("button", { name: "Add PDF by link" }));
    const field = await screen.findByLabelText("Link to the file");
    fireEvent.change(field, { target: { value: "https://files.example/report.pdf" } });
    pick(pdf("first.pdf"));
    await screen.findByTestId("attachment-chip");
    fireEvent.click(screen.getByTestId("attach-link-add"));
    expect(uploadAttachmentFromUrl).not.toHaveBeenCalled();
    // The link is not lost: it can be added after a file is removed.
    expect(field).toHaveValue("https://files.example/report.pdf");
  });

  it("adds a file by link and follows its reading", async () => {
    vi.mocked(uploadAttachmentFromUrl).mockResolvedValue({
      storageRef: "ref-link",
      fileName: "report.pdf",
      mimeType: "application/pdf",
      sizeBytes: 300 * MB,
      conversationId: "conv-1",
      forwardableInline: false,
      processingState: "queued",
    });
    renderInput({ conversationId: "conv-1" });
    fireEvent.click(await screen.findByRole("button", { name: "Add PDF by link" }));
    const field = await screen.findByLabelText("Link to the file");
    expect(field).toHaveFocus();
    fireEvent.change(field, { target: { value: "nope" } });
    fireEvent.click(screen.getByTestId("attach-link-add"));
    expect(screen.getByRole("alert")).toHaveTextContent("Enter a full link");
    expect(uploadAttachmentFromUrl).not.toHaveBeenCalled();

    fireEvent.change(field, { target: { value: "https://files.example/report.pdf" } });
    fireEvent.keyDown(field, { key: "Enter" });
    expect(uploadAttachmentFromUrl).toHaveBeenCalledWith("conv-1", "https://files.example/report.pdf");
    const chip = await screen.findByTestId("attachment-chip");
    await waitFor(() => expect(chip).toHaveTextContent("Waiting to be read"));
    expect(screen.queryByTestId("attachment-warn")).not.toBeInTheDocument();
  });

  /** Limits that answer only when the test says so. */
  function heldLimits() {
    let answer: (v: object) => void = () => {};
    vi.mocked(fetchAttachmentLimits).mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
    return (over: object = {}) => act(async () => answer({ ...LIMITS, ...over }));
  }
  const typeAndEnter = (text: string) => {
    const input = screen.getByTestId("chat-input");
    fireEvent.change(input, { target: { value: text } });
    fireEvent.keyDown(input, { key: "Enter" });
  };

  it("does not send while a picked file still waits for the limits", async () => {
    const answer = heldLimits();
    const { onSend } = renderInput({ conversationId: "conv-1" });
    pick(sized("scan.pdf", 25 * MB));
    expect(screen.getByTestId("attachment-chip-uploading")).toHaveTextContent("scan.pdf");
    typeAndEnter("see the file");
    expect(onSend).not.toHaveBeenCalled();
    expect(screen.getByTestId("chat-send")).toBeDisabled();

    await answer();
    await screen.findByTestId("attachment-chip");
    typeAndEnter("see the file");
    expect(onSend).toHaveBeenCalledWith("see the file", false);
  });

  it("lets the message go once a waiting file is cancelled, and never uploads it", async () => {
    const answer = heldLimits();
    const { onSend } = renderInput({ conversationId: "conv-1" });
    pick(sized("scan.pdf", 25 * MB));
    fireEvent.click(screen.getByRole("button", { name: "Cancel scan.pdf" }));
    typeAndEnter("without it");
    expect(onSend).toHaveBeenCalledWith("without it", false);
    await answer();
    expect(uploadAttachment).not.toHaveBeenCalled();
  });

  it("drops a waiting file when another conversation is opened", async () => {
    const answer = heldLimits();
    const onSend = vi.fn();
    const tree = (conversationId: string) => (
      <ChatProvider>
        <ChatInput onSend={onSend} conversationId={conversationId} />
      </ChatProvider>
    );
    const { rerender } = render(tree("conv-1"));
    pick(sized("scan.pdf", 25 * MB));
    rerender(tree("conv-2"));
    // Gone at once, although the server has not answered yet.
    expect(screen.queryByTestId("attachment-chip-uploading")).not.toBeInTheDocument();
    typeAndEnter("in the new one");
    expect(onSend).toHaveBeenCalledWith("in the new one", false);
    await answer();
    expect(uploadAttachment).not.toHaveBeenCalled();
  });

  it("lets the message go once a waiting file is refused", async () => {
    const answer = heldLimits();
    const { onSend } = renderInput({ conversationId: "conv-1" });
    pick(sized("film.mp4", 25 * MB, "video/mp4"));
    await answer();
    expect(screen.queryByTestId("attachment-chip-uploading")).not.toBeInTheDocument();
    typeAndEnter("without it");
    expect(onSend).toHaveBeenCalledWith("without it", false);
  });

  it("counts other picks made while one waits, and keeps to the cap", async () => {
    const answer = heldLimits();
    renderInput({ conversationId: "conv-1" });
    pick(sized("a.pdf", 25 * MB), sized("b.pdf", 25 * MB), sized("c.pdf", 25 * MB));
    pick(sized("d.pdf", 25 * MB), sized("e.pdf", 25 * MB), sized("f.pdf", 25 * MB));
    await answer({ maxPerTurn: 4 });
    await waitFor(() => expect(screen.getAllByTestId("attachment-chip")).toHaveLength(4));
    expect(uploadAttachment).toHaveBeenCalledTimes(4);
    // The earlier pick keeps its files.
    expect(vi.mocked(uploadAttachment).mock.calls.map((c) => (c[1] as File).name)).toEqual(["a.pdf", "b.pdf", "c.pdf", "d.pdf"]);
  });

  it("counts a file that needed no wait against the one that waits", async () => {
    const answer = heldLimits();
    renderInput({ conversationId: "conv-1" });
    pick(sized("big.pdf", 25 * MB), sized("bigger.pdf", 26 * MB));
    pick(pdf("small.pdf"));
    await answer({ maxPerTurn: 2 });
    await waitFor(() => expect(screen.getAllByTestId("attachment-chip")).toHaveLength(2));
    expect(uploadAttachment).toHaveBeenCalledTimes(2);
  });

  it("waits for the server's cap before it drops small files", async () => {
    const answer = heldLimits();
    renderInput({ conversationId: "conv-1" });
    pick(...Array.from({ length: 7 }, (_, i) => pdf(`f${i}.pdf`)));
    await answer({ maxPerTurn: 7 });
    await waitFor(() => expect(uploadAttachment).toHaveBeenCalledTimes(7));
  });

  it("asks again before a pick once its limits have expired", async () => {
    const now = vi.spyOn(Date, "now");
    try {
      renderInput({ conversationId: "conv-1" });
      await screen.findByTestId("attach-link-btn");
      vi.mocked(fetchAttachmentLimits).mockClear();
      pick(pdf("a.pdf"));
      await screen.findByTestId("attachment-chip");
      expect(fetchAttachmentLimits).not.toHaveBeenCalled();

      now.mockReturnValue(10 ** 13);
      vi.mocked(fetchAttachmentLimits).mockResolvedValue({ ...LIMITS, maxSizeBytes: MB, largeMaxSizeBytes: 0 });
      pick(sized("b.pdf", 2 * MB));
      await waitFor(() => expect(screen.getByTestId("transcript")).toHaveTextContent("b.pdf is too large"));
      expect(uploadAttachment).toHaveBeenCalledTimes(1);
    } finally {
      now.mockRestore();
    }
  });

  it("returns the focus to an enabled control after cancelling", async () => {
    vi.mocked(fetchAttachmentLimits).mockResolvedValue({ ...LIMITS, maxPerTurn: 2 });
    vi.mocked(uploadAttachment).mockImplementation(() => new Promise(() => {}) as never);
    try {
      renderInput({ conversationId: "conv-1" });
      await screen.findByTestId("attach-link-btn");
      pick(pdf("a.pdf"), pdf("b.pdf"), pdf("c.pdf"));
      await waitFor(() => expect(uploadAttachment).toHaveBeenCalledTimes(2));
      expect(screen.getByTestId("chat-attach-btn")).toBeDisabled();
      fireEvent.click(screen.getByRole("button", { name: "Cancel a.pdf" }));
      expect(screen.getByTestId("chat-attach-btn")).toHaveFocus();
      // Where the button stays disabled (the cap went down), the message field takes it.
      const now = vi.spyOn(Date, "now").mockReturnValue(10 ** 13);
      await act(() => loadAttachmentLimits(async () => ({ ...LIMITS, maxPerTurn: 1 })));
      now.mockRestore();
      expect(screen.getByTestId("chat-attach-btn")).toBeDisabled();
      const cancel = screen.getByRole("button", { name: "Cancel b.pdf" });
      act(() => cancel.focus());
      fireEvent.click(cancel);
    } finally {
      vi.mocked(uploadAttachment).mockReset();
    }
  });

  it("closes an open link form while a turn runs or the composer is disabled", async () => {
    const onSend = vi.fn();
    const tree = (disabled: boolean) => (
      <ChatProvider>
        <ChatInput onSend={onSend} conversationId="conv-1" disabled={disabled} />
      </ChatProvider>
    );
    const { rerender } = render(tree(false));
    fireEvent.click(await screen.findByTestId("attach-link-btn"));
    await screen.findByTestId("attach-link-form");
    rerender(tree(true));
    expect(screen.queryByTestId("attach-link-form")).not.toBeInTheDocument();
    rerender(tree(false));
    expect(screen.queryByTestId("attach-link-form")).not.toBeInTheDocument();
    expect(uploadAttachmentFromUrl).not.toHaveBeenCalled();
  });

  it("reads the limits again for another API server", async () => {
    renderInput({ conversationId: "conv-1" });
    await screen.findByTestId("attach-link-btn");
    attachmentLimitsAreFor("https://a.example");
    vi.mocked(fetchAttachmentLimits).mockClear();
    vi.mocked(fetchAttachmentLimits).mockResolvedValue({ ...LIMITS, urlUploads: false });
    act(() => attachmentLimitsAreFor("https://b.example"));
    await waitFor(() => expect(fetchAttachmentLimits).toHaveBeenCalledTimes(1));
    await act(async () => {});
    expect(screen.queryByTestId("attach-link-btn")).not.toBeInTheDocument();
  });
});
