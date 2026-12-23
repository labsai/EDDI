import { describe, it, expect, vi, beforeEach } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { server } from "@eddi/app-kit/test/mocks/server";
import { api } from "@eddi/app-kit/lib/api-client";
import { changeHeaders } from "@eddi/app-kit/lib/api/change-note";
import { useChangeNote } from "@/hooks/use-change-note";
import { ChangeNoteField } from "../change-note-field";
import { ChangeNotePrompt } from "../change-note-prompt";

/** `ChangeNotePolicy`'s refusal, as `ConfigChangeRequestFilter` answers it (text/plain). */
const REFUSAL =
  "This deployment requires a change note: send the X-EDDI-Change-Note header (percent-encoded UTF-8, at most 280 characters)";

function serveRules(changeNotes?: { mode: string; maxLength: number }) {
  server.use(
    http.get("*/workspaces", () =>
      HttpResponse.json({ enabled: false, spaces: [], seesEverything: true, ...(changeNotes ? { changeNotes } : {}) }),
    ),
  );
}

function wrap(ui: React.ReactElement) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={client}>{ui}</QueryClientProvider>);
}

const saved = vi.fn();
function Editor() {
  const note = useChangeNote("r1");
  return (
    <>
      <ChangeNoteField note={note} />
      <button onClick={() => note.check() && saved(changeHeaders(note.change()))}>save</button>
    </>
  );
}

beforeEach(() => saved.mockClear());

describe("ChangeNoteField", () => {
  it("sends an optional reason percent-encoded, with the client and a changeset", async () => {
    serveRules({ mode: "optional", maxLength: 280 });
    wrap(<Editor />);
    await userEvent.type(await screen.findByLabelText("Reason for this change (optional)"), "  Gründe & mehr ");
    await userEvent.click(screen.getByText("save"));
    expect(saved).toHaveBeenCalledWith({
      "X-EDDI-Client": "manager",
      "X-EDDI-Changeset": expect.stringMatching(/^[A-Za-z0-9._:-]{1,64}$/),
      "X-EDDI-Change-Note": "Gr%C3%BCnde%20%26%20mehr",
    });
  });

  it("saves without a reason when it is optional, and gives each save its own changeset", async () => {
    serveRules({ mode: "optional", maxLength: 280 });
    wrap(<Editor />);
    await screen.findByTestId("change-note-input");
    await userEvent.click(screen.getByText("save"));
    await userEvent.click(screen.getByText("save"));
    const [first, second] = saved.mock.calls.map(([h]) => h as Record<string, string>);
    expect(first).not.toHaveProperty("X-EDDI-Change-Note");
    expect(first!["X-EDDI-Changeset"]).not.toBe(second!["X-EDDI-Changeset"]);
  });

  it("refuses a save without a required reason, says why and focuses the field", async () => {
    serveRules({ mode: "required", maxLength: 280 });
    wrap(<Editor />);
    const input = await screen.findByLabelText("Reason for this change (required)");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("save"));
    expect(saved).not.toHaveBeenCalled();
    expect(screen.getByRole("alert")).toHaveTextContent("Say why");
    expect(input).toHaveFocus();
    await userEvent.type(input, "because");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("save"));
    expect(saved).toHaveBeenCalledTimes(1);
  });

  it("counts characters as the server does, and refuses a longer reason", async () => {
    serveRules({ mode: "optional", maxLength: 3 });
    wrap(<Editor />);
    const input = await screen.findByTestId("change-note-input");
    await userEvent.click(input);
    await userEvent.paste("😀😀😀");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    await userEvent.paste("x");
    expect(screen.getByRole("alert")).toHaveTextContent("at most 3 characters");
    await userEvent.click(screen.getByText("save"));
    expect(saved).not.toHaveBeenCalled();
  });

  it.each([["off", { mode: "off", maxLength: 280 }], ["an older server", undefined]])(
    "asks for nothing with %s",
    async (_name, rules) => {
      let answered = false;
      server.use(
        http.get("*/workspaces", () => {
          answered = true;
          return HttpResponse.json({ enabled: false, spaces: [], seesEverything: true, ...(rules ? { changeNotes: rules } : {}) });
        }),
      );
      wrap(<Editor />);
      await waitFor(() => expect(answered).toBe(true));
      await act(async () => {});
      expect(screen.queryByTestId("change-note")).not.toBeInTheDocument();
    },
  );
});

describe("ChangeNotePrompt", () => {
  /** A server in `required` mode: refuses a write without a note, before writing. */
  function serveRequired() {
    const written: { url: string; note: string | null; changeset: string | null }[] = [];
    const answer = ({ request }: { request: Request }) => {
      const note = request.headers.get("X-EDDI-Change-Note");
      if (!note) return new HttpResponse(REFUSAL, { status: 400, headers: { "Content-Type": "text/plain" } });
      written.push({ url: new URL(request.url).pathname, note, changeset: request.headers.get("X-EDDI-Changeset") });
      return new HttpResponse(null, { status: 204 });
    };
    server.use(http.delete("*/llmstore/llms/:id", answer), http.post("*/llmstore/llms", answer));
    serveRules({ mode: "required", maxLength: 280 });
    return written;
  }

  it("asks for a reason a refused write lacks, sends it again, and covers the writes right behind it", async () => {
    const written = serveRequired();
    wrap(<ChangeNotePrompt />);
    const action = (async () => {
      await api.post("/llmstore/llms", {});
      await api.delete("/llmstore/llms/a?version=1");
    })();
    await userEvent.type(await screen.findByTestId("change-note-input"), "clean up{Enter}");
    await action;
    expect(written.map((w) => [w.url, w.note])).toEqual([
      ["/llmstore/llms", "clean%20up"],
      ["/llmstore/llms/a", "clean%20up"],
    ]);
    expect(written[0]!.changeset).toBe(written[1]!.changeset);
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
  });

  it("writes nothing when the user gives no reason", async () => {
    const written = serveRequired();
    wrap(<ChangeNotePrompt />);
    const failure = api.delete("/llmstore/llms/a?version=1").catch((e: Error) => e.message);
    await screen.findByTestId("change-note-prompt");
    await userEvent.click(screen.getByTestId("change-note-confirm"));
    expect(screen.getByRole("alert")).toHaveTextContent("Say why");
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(await failure).toContain("Nothing was changed");
    expect(written).toEqual([]);
  });

  it("leaves any other refusal alone", async () => {
    server.use(http.delete("*/llmstore/llms/:id", () => new HttpResponse("Bad version", { status: 400 })));
    wrap(<ChangeNotePrompt />);
    await expect(api.delete("/llmstore/llms/a?version=1")).rejects.toThrow("Bad version");
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
  });
});
