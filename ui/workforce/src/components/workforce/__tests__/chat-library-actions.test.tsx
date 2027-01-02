import { beforeEach, describe, expect, it, vi } from "vitest";
import { act, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { resetDocumentLibraryMock } from "@eddi/app-kit/test/mocks/document-library-handlers";
import { ChatMessage } from "@eddi/app-kit/components/chat/chat-message";
import type { MessageAttachment } from "@eddi/app-kit/lib/api/chat";
import { conversationFilesKey, useLibraryDocuments } from "@eddi/app-kit/hooks/use-document-library";
import { AttachmentSaveAction, ChatFilesButton } from "@/components/workforce/chat-library-actions";

vi.mock("sonner", () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}));

const FILE: MessageAttachment = { storageRef: "attachment-1", fileName: "document.pdf", mimeType: "application/pdf", sizeBytes: 102_400 };

/** The conversation's own listing: a saved file leaves it. */
function listing(...refs: string[]) {
  const files = new Set(refs);
  server.use(
    http.get("*/conversations/:id/attachments", ({ params }) =>
      HttpResponse.json([...files].map((storageRef) => ({ storageRef, filename: "document.pdf", mimeType: "application/pdf", sizeBytes: 102_400, conversationId: params.id }))),
    ),
  );
  return files;
}

const bubble = () =>
  renderWithProviders(
    <ChatMessage
      message={{ id: "m1", role: "user", content: "Please read this", timestamp: 0, attachments: [FILE] }}
      renderAttachmentAction={(attachment) => <AttachmentSaveAction conversationId="c1" attachment={attachment} agentName="Support" />}
    />,
  );

/** An open list of library documents, which a save refreshes too. */
function OpenLibrary() {
  const { data } = useLibraryDocuments({ team: null });
  return data ? <p>library read</p> : null;
}

describe("saving a chat's file to the library", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    resetDocumentLibraryMock();
  });

  it("offers it under the sent file, saves it, and stops offering it", async () => {
    // The default mocks: a saved file leaves the chat's listing by itself.
    const user = userEvent.setup();
    bubble();
    await user.click(await screen.findByTestId("attachment-save"));
    const dialog = await screen.findByTestId("save-to-library-dialog");
    expect(within(dialog).getByTestId("save-to-library-choice-self")).toBeChecked();
    await user.click(within(dialog).getByTestId("save-to-library-choice-global"));
    await user.click(within(dialog).getByTestId("save-to-library-submit"));
    await waitFor(() => expect(screen.queryByTestId("save-to-library-dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.queryByTestId("attachment-save")).not.toBeInTheDocument());
    expect(toast.success).toHaveBeenCalledWith("Saved “document.pdf” to the library");
  });

  it("confirms the save although the chat's list drops the file before the library list is read again", async () => {
    const files = listing("attachment-1");
    let saved = false;
    let releaseLibrary = () => {};
    const libraryHeld = new Promise<void>((resolve) => (releaseLibrary = resolve));
    server.use(
      http.get("*/documentlibrary/documents", async () => {
        if (saved) await libraryHeld;
        return undefined;
      }),
      http.post("*/documentlibrary/documents", () => {
        saved = true;
        files.clear();
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(
      <>
        <OpenLibrary />
        <AttachmentSaveAction conversationId="c1" attachment={FILE} agentName="Support" />
      </>,
    );
    await screen.findByText("library read");
    await user.click(await screen.findByTestId("attachment-save"));
    await user.click(await screen.findByTestId("save-to-library-submit"));
    // The file has left the chat's list; the save itself is not settled yet.
    await waitFor(() => expect(screen.queryByTestId("attachment-save")).not.toBeInTheDocument());
    expect(toast.success).not.toHaveBeenCalled();
    releaseLibrary();
    await waitFor(() => expect(toast.success).toHaveBeenCalledWith("Saved “document.pdf” to the library"));
    expect(screen.queryByTestId("save-to-library-dialog")).not.toBeInTheDocument();
  });

  it("offers no team while team libraries are off, though the person is in one", async () => {
    listing("attachment-1");
    let asked = false;
    server.use(
      http.get("*/workspaces", () =>
        HttpResponse.json({ enabled: true, principal: "alice", defaultSpace: "user:alice", spaces: [{ id: "team:engineering", kind: "team", label: "engineering" }], seesEverything: false }),
      ),
      http.get("*/documentlibrary/documents", ({ request }) => {
        if (!new URL(request.url).searchParams.get("team")) return undefined;
        asked = true;
        return HttpResponse.json({ error: "Not found", code: "NOT_FOUND" }, { status: 404 });
      }),
    );
    const user = userEvent.setup();
    bubble();
    await user.click(await screen.findByTestId("attachment-save"));
    await waitFor(() => expect(asked).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("save-to-library-choice-team:engineering")).not.toBeInTheDocument();
    expect(screen.getByTestId("save-to-library-choice-global")).toBeInTheDocument();
  });

  it("does not offer it for a file the chat no longer lists", async () => {
    listing();
    let read = false;
    server.events.on("response:mocked", () => {
      read = true;
    });
    bubble();
    await waitFor(() => expect(read).toBe(true));
    expect(screen.queryByTestId("attachment-save")).not.toBeInTheDocument();
    server.events.removeAllListeners();
  });

  it.each([
    [409, "WITHHELD", /safety check/],
    [409, "LIBRARY_FULL", /library is full/],
    [409, "STILL_READING", /still being read/],
    [409, "PROCESSING_RESTRICTED", /processing of your data is restricted/],
    [503, "UNAVAILABLE", /still answering/],
    [400, "SCOPE_NOT_OFFERED", /turned off here/],
  ])("keeps the dialog open and explains a refusal (%i %s)", async (status, code, sentence) => {
    listing("attachment-1");
    server.use(http.post("*/documentlibrary/documents", () => HttpResponse.json({ error: "raw", code }, { status })));
    const user = userEvent.setup();
    bubble();
    await user.click(await screen.findByTestId("attachment-save"));
    await user.click(await screen.findByTestId("save-to-library-submit"));
    expect(await screen.findByTestId("save-to-library-error")).toHaveTextContent(sentence);
  });

  it("keeps the open save form when reading the chat's files fails in the background", async () => {
    listing("attachment-1");
    const user = userEvent.setup();
    const { queryClient } = renderWithProviders(<ChatFilesButton conversationId="c1" agentName="Support" />);
    await user.click(screen.getByTestId("chat-files"));
    await user.click(await screen.findByTestId("conversation-file-save"));
    await user.clear(screen.getByTestId("save-to-library-title"));
    await user.type(screen.getByTestId("save-to-library-title"), "My title");
    server.use(http.get("*/conversations/:id/attachments", () => HttpResponse.json({}, { status: 500 })));
    await act(() => queryClient.refetchQueries({ queryKey: conversationFilesKey("c1") }));
    expect(queryClient.getQueryState(conversationFilesKey("c1"))?.status).toBe("error");
    // The observers hear about it a tick later.
    await act(() => new Promise((resolve) => setTimeout(resolve, 20)));
    expect(screen.getByTestId("save-to-library-title")).toHaveValue("My title");
    expect(screen.queryByTestId("conversation-files-error")).not.toBeInTheDocument();
  });

  it("cannot be dismissed while the save is pending", async () => {
    let release = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.post("*/documentlibrary/documents", async () => {
        await held;
        return undefined;
      }),
    );
    const user = userEvent.setup();
    bubble();
    await user.click(await screen.findByTestId("attachment-save"));
    await user.click(await screen.findByTestId("save-to-library-submit"));
    await waitFor(() => expect(screen.getByTestId("save-to-library-cancel")).toBeDisabled());
    await user.keyboard("{Escape}");
    await user.click(screen.getByTestId("save-to-library-dialog-overlay"));
    expect(screen.getByTestId("save-to-library-dialog")).toBeInTheDocument();
    release();
    await waitFor(() => expect(screen.queryByTestId("save-to-library-dialog")).not.toBeInTheDocument());
    expect(toast.success).toHaveBeenCalled();
  });

  it("lists the files of the chat, for after a reload", async () => {
    listing("attachment-1");
    const user = userEvent.setup();
    renderWithProviders(<ChatFilesButton conversationId="c1" agentName="Support" />);
    await user.click(screen.getByTestId("chat-files"));
    expect(await screen.findByTestId("conversation-file-save")).toBeInTheDocument();
  });
});
