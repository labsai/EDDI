import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { server } from "@eddi/app-kit/test/mocks/server";
import { api } from "@eddi/app-kit/lib/api-client";
import { changeHeaders } from "@eddi/app-kit/lib/api/change-note";
import { useChangeNote } from "@/hooks/use-change-note";
import { uploadSourceFile } from "@/lib/api/ingestion-sources";
import { ChangeNoteField } from "@eddi/app-kit/components/shared/change-note-field";
import { ChangeNotePrompt } from "@eddi/app-kit/components/shared/change-note-prompt";
import { AlertDialog } from "@eddi/app-kit/components/ui/alert-dialog";
import { GrantRequiredDialog } from "@eddi/app-kit/components/secrets/grant-required-dialog";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";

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
      <button data-testid="fixture-save" onClick={() => note.check() && saved(changeHeaders(note.change()))}>
        save
      </button>
    </>
  );
}

beforeEach(() => saved.mockClear());

describe("ChangeNoteField", () => {
  it("sends an optional reason percent-encoded, with the client and a changeset", async () => {
    serveRules({ mode: "optional", maxLength: 280 });
    wrap(<Editor />);
    const field = await screen.findByTestId("change-note-input");
    expect(field).not.toBeRequired();
    await userEvent.type(field, "  Gründe & mehr ");
    await userEvent.click(screen.getByTestId("fixture-save"));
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
    await userEvent.click(screen.getByTestId("fixture-save"));
    await userEvent.click(screen.getByTestId("fixture-save"));
    const [first, second] = saved.mock.calls.map(([h]) => h as Record<string, string>);
    expect(first).not.toHaveProperty("X-EDDI-Change-Note");
    expect(first!["X-EDDI-Changeset"]).not.toBe(second!["X-EDDI-Changeset"]);
  });

  it("refuses a save without a required reason, says why and focuses the field", async () => {
    serveRules({ mode: "required", maxLength: 280 });
    wrap(<Editor />);
    const input = await screen.findByTestId("change-note-input");
    expect(input).toBeRequired();
    expect(screen.queryByTestId("change-note-problem")).not.toBeInTheDocument();
    await userEvent.click(screen.getByTestId("fixture-save"));
    expect(saved).not.toHaveBeenCalled();
    expect(screen.getByTestId("change-note-problem")).toHaveTextContent("Say why");
    expect(input).toHaveFocus();
    await userEvent.type(input, "because");
    expect(screen.queryByTestId("change-note-problem")).not.toBeInTheDocument();
    await userEvent.click(screen.getByTestId("fixture-save"));
    expect(saved).toHaveBeenCalledTimes(1);
  });

  it("counts characters as the server does, and refuses a longer reason", async () => {
    serveRules({ mode: "optional", maxLength: 3 });
    wrap(<Editor />);
    const input = await screen.findByTestId("change-note-input");
    await userEvent.click(input);
    await userEvent.paste("😀😀😀");
    expect(screen.queryByTestId("change-note-problem")).not.toBeInTheDocument();
    await userEvent.paste("x");
    expect(screen.getByTestId("change-note-problem")).toHaveTextContent("at most 3 characters");
    await userEvent.click(screen.getByTestId("fixture-save"));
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
    wrap(<ChangeNotePrompt client="manager" />);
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
    wrap(<ChangeNotePrompt client="manager" />);
    const failure = api.delete("/llmstore/llms/a?version=1").catch((e: Error) => e.message);
    await screen.findByTestId("change-note-prompt");
    await userEvent.click(screen.getByTestId("change-note-confirm"));
    expect(screen.getByTestId("change-note-problem")).toHaveTextContent("Say why");
    await userEvent.click(screen.getByTestId("change-note-cancel"));
    expect(await failure).toContain("This change was not made");
    expect(written).toEqual([]);
  });

  it("asks again, with the words kept, when the server refuses the reason itself", async () => {
    const sent: string[] = [];
    server.use(
      http.delete("*/llmstore/llms/:id", ({ request }) => {
        const note = request.headers.get("X-EDDI-Change-Note");
        if (!note) return new HttpResponse(REFUSAL, { status: 400 });
        sent.push(decodeURIComponent(note));
        return note.includes("sk-")
          ? new HttpResponse("Change notes must not contain credentials", { status: 400 })
          : new HttpResponse(null, { status: 204 });
      }),
    );
    wrap(<ChangeNotePrompt client="workforce" />);
    const action = api.delete("/llmstore/llms/a?version=1");
    await userEvent.type(await screen.findByTestId("change-note-input"), "sk-1{Enter}");
    expect(await screen.findByTestId("change-note-refused")).toHaveTextContent("password or key");
    const input = screen.getByTestId("change-note-input");
    expect(input).toHaveValue("sk-1");
    await userEvent.clear(input);
    await userEvent.type(input, "clean up{Enter}");
    await action;
    expect(sent).toEqual(["sk-1", "clean up"]);
  });

  it("starts a queued question empty, not with what answered the one before it", async () => {
    const written = serveRequired();
    let refused = 0;
    server.events.on("response:mocked", ({ response }) => {
      if (response.status === 400) refused += 1;
    });
    wrap(<ChangeNotePrompt client="manager" />);
    const first = api.delete("/llmstore/llms/a?version=1");
    const input = await screen.findByTestId("change-note-input");
    fireEvent.click(document.body); // the user starts something else
    const second = api.delete("/llmstore/llms/b?version=1");
    await waitFor(() => expect(refused).toBe(2));
    await act(async () => {});
    await userEvent.type(input, "first");
    // Clicked as a browser does it: act() would render the closed dialog before
    // the queued question is asked, which a browser does not.
    const env = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean };
    const inAct = env.IS_REACT_ACT_ENVIRONMENT;
    env.IS_REACT_ACT_ENVIRONMENT = false;
    screen.getByTestId("change-note-confirm").click();
    await first;
    await new Promise((resolve) => setTimeout(resolve, 50));
    env.IS_REACT_ACT_ENVIRONMENT = inAct;
    await waitFor(() => expect(screen.getByTestId("change-note-input")).toHaveValue(""));
    await userEvent.type(screen.getByTestId("change-note-input"), "second{Enter}");
    await second;
    expect(written.map((w) => w.note)).toEqual(["first", "second"]);
    server.events.removeAllListeners("response:mocked");
  });

  it("ties the server's refusal to the input until the reason is edited", async () => {
    server.use(
      http.delete("*/llmstore/llms/:id", ({ request }) =>
        request.headers.get("X-EDDI-Change-Note")
          ? new HttpResponse("Change notes must not contain credentials", { status: 400 })
          : new HttpResponse(REFUSAL, { status: 400 }),
      ),
    );
    wrap(<ChangeNotePrompt client="manager" />);
    const action = api.delete("/llmstore/llms/a?version=1").catch(() => "cancelled");
    await userEvent.type(await screen.findByTestId("change-note-input"), "sk-1{Enter}");
    await screen.findByTestId("change-note-refused");
    const input = screen.getByTestId("change-note-input");
    expect(input).toHaveAttribute("aria-invalid", "true");
    expect(input).toHaveAccessibleDescription(/password or key/);
    await userEvent.type(input, "x");
    expect(input).not.toHaveAttribute("aria-invalid");
    expect(input).not.toHaveAccessibleDescription(/password or key/);
    await userEvent.click(screen.getByTestId("change-note-cancel"));
    expect(await action).toBe("cancelled");
  });

  it("never repeats a request whose inner write was refused: it may have written something", async () => {
    let calls = 0;
    server.use(
      http.post("*/administration/agents/other", () => {
        calls += 1;
        return new HttpResponse(
          "This deployment requires a change note: send the X-EDDI-Change-Note header with the request that made this change " +
            "(percent-encoded UTF-8, at most 280 characters)",
          { status: 400 },
        );
      }),
    );
    wrap(<ChangeNotePrompt client="manager" />);
    await expect(api.post("/administration/agents/other", {})).rejects.toThrow("requires a change note");
    expect(calls).toBe(1);
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
  });

  it("covers the next write of an action however long the write before it took", async () => {
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      const written = serveRequired();
      server.use(
        http.post("*/administration/agents/setup", ({ request }) => {
          if (!request.headers.get("X-EDDI-Change-Note")) return new HttpResponse(REFUSAL, { status: 400 });
          vi.setSystemTime(Date.now() + 20_000);
          return new HttpResponse(null, { status: 204 });
        }),
      );
      wrap(<ChangeNotePrompt client="manager" />);
      const action = (async () => {
        await api.post("/administration/agents/setup", {});
        await api.post("/llmstore/llms", {});
      })();
      await userEvent.type(await screen.findByTestId("change-note-input"), "new bot{Enter}");
      await action;
      expect(written).toHaveLength(1);
      vi.setSystemTime(Date.now() + 4000);
      const later = api.delete("/llmstore/llms/a?version=1").catch(() => "cancelled");
      await screen.findByTestId("change-note-prompt");
      await userEvent.click(screen.getByTestId("change-note-cancel"));
      expect(await later).toBe("cancelled");
    } finally {
      vi.useRealTimers();
    }
  });

  it("can be answered over a confirmation that is still waiting for the request", async () => {
    const written = serveRequired();
    wrap(
      <>
        <ChangeNotePrompt client="manager" />
        <AlertDialog open isPending onOpenChange={() => {}} title="Delete it?" description="Sure?" onConfirm={() => {}} />
      </>,
    );
    const action = api.delete("/llmstore/llms/a?version=1");
    const input = await screen.findByTestId("change-note-input");
    await waitFor(() => expect(input).toHaveFocus());
    await userEvent.type(input, "unused");
    await userEvent.click(screen.getByTestId("change-note-confirm"));
    await action;
    expect(written).toHaveLength(1);
  });

  it("asks for a file upload too, which has a transport of its own", async () => {
    const notes: (string | null)[] = [];
    server.use(
      http.post("*/ragstore/rags/:id/sources/:sourceId/files", ({ request }) => {
        const note = request.headers.get("X-EDDI-Change-Note");
        notes.push(note);
        return note
          ? HttpResponse.json({ stored: [{ id: "f1" }], rejected: [] })
          : new HttpResponse(REFUSAL, { status: 400, headers: { "Content-Type": "text/plain" } });
      }),
    );
    wrap(<ChangeNotePrompt client="manager" />);
    const upload = uploadSourceFile("kb1", "src1", 1, new File(["x"], "a.txt"));
    await userEvent.type(await screen.findByTestId("change-note-input"), "handbook{Enter}");
    expect((await upload).stored).toHaveLength(1);
    expect(notes).toEqual([null, "handbook"]);
  });

  it("sends the retry to the workspace chosen when the write was made, not to one chosen since", async () => {
    const spaces: (string | null)[] = [];
    server.use(
      http.post("*/llmstore/llms", ({ request }) => {
        spaces.push(request.headers.get("X-EDDI-Space"));
        return request.headers.get("X-EDDI-Change-Note")
          ? new HttpResponse(null, { status: 204 })
          : new HttpResponse(REFUSAL, { status: 400 });
      }),
    );
    wrap(<ChangeNotePrompt client="manager" />);
    try {
      for (const chosen of ["space-a", null]) {
        spaces.length = 0;
        api.setCreateSpace(chosen);
        const action = api.post("/llmstore/llms", {});
        const input = await screen.findByTestId("change-note-input");
        api.setCreateSpace("space-b");
        await userEvent.type(input, "new config{Enter}");
        await action;
        expect(spaces).toEqual([chosen, chosen]);
        await userEvent.click(document.body);
      }
    } finally {
      api.setCreateSpace(null);
    }
  });

  it("asks again for an action the user starts afterwards, however soon", async () => {
    const written = serveRequired();
    wrap(
      <>
        <ChangeNotePrompt client="manager" />
        <button data-testid="save" onClick={() => void api.post("/llmstore/llms", {})}>
          save
        </button>
        <button data-testid="remove" onClick={() => void api.delete("/llmstore/llms/a?version=1")}>
          remove
        </button>
      </>,
    );
    await userEvent.click(screen.getByTestId("save"));
    await userEvent.type(await screen.findByTestId("change-note-input"), "tune it{Enter}");
    await waitFor(() => expect(written).toHaveLength(1));

    await userEvent.click(screen.getByTestId("remove"));
    const input = await screen.findByTestId("change-note-input");
    expect(input).toHaveValue("");
    await userEvent.type(input, "no longer used{Enter}");
    await waitFor(() => expect(written).toHaveLength(2));
    expect(written.map((w) => w.note)).toEqual(["tune%20it", "no%20longer%20used"]);
    expect(written[0]!.changeset).not.toBe(written[1]!.changeset);
  });

  it("does not answer one action's refusal with the reason asked for another", async () => {
    const written = serveRequired();
    let release = () => {};
    const slow = new Promise<void>((resolve) => (release = resolve));
    server.use(
      http.put("*/llmstore/llms/:id", async ({ request }) => {
        const note = request.headers.get("X-EDDI-Change-Note");
        if (!note) {
          await slow;
          return new HttpResponse(REFUSAL, { status: 400 });
        }
        written.push({ url: "slow", note, changeset: request.headers.get("X-EDDI-Changeset") });
        return new HttpResponse(null, { status: 204 });
      }),
    );
    const first = vi.fn<() => Promise<unknown>>(() => api.put("/llmstore/llms/a?version=1", {}));
    let firstDone: Promise<unknown> | undefined;
    wrap(
      <>
        <ChangeNotePrompt client="manager" />
        <button data-testid="save" onClick={() => (firstDone = first())}>
          save
        </button>
        <button data-testid="remove" onClick={() => void api.delete("/llmstore/llms/b?version=1")}>
          remove
        </button>
      </>,
    );
    await userEvent.click(screen.getByTestId("save"));
    await userEvent.click(screen.getByTestId("remove"));
    const input = await screen.findByTestId("change-note-input");
    release();
    await act(async () => void (await new Promise((resolve) => setTimeout(resolve, 50))));
    await userEvent.type(input, "for the removal{Enter}");
    await userEvent.type(await screen.findByTestId("change-note-input"), "for the save{Enter}");
    await firstDone;
    expect(written.map((w) => w.note)).toEqual(["for%20the%20removal", "for%20the%20save"]);
  });

  it("keeps the deployment's length limit when a later refusal names none", async () => {
    const sent: string[] = [];
    server.use(
      http.delete("*/llmstore/llms/:id", ({ request }) => {
        const note = request.headers.get("X-EDDI-Change-Note");
        if (!note) return new HttpResponse(REFUSAL.replace("280", "1000"), { status: 400 });
        sent.push(decodeURIComponent(note));
        return note.includes("sk-")
          ? new HttpResponse("Change notes must not contain credentials", { status: 400 })
          : new HttpResponse(null, { status: 204 });
      }),
    );
    wrap(<ChangeNotePrompt client="manager" />);
    const action = api.delete("/llmstore/llms/a?version=1");
    const long = "x".repeat(400);
    await userEvent.click(await screen.findByTestId("change-note-input"));
    await userEvent.paste(`${long}sk-1`);
    await userEvent.keyboard("{Enter}");
    await screen.findByTestId("change-note-refused");
    const input = screen.getByTestId("change-note-input");
    await userEvent.clear(input);
    await userEvent.paste(long);
    expect(screen.queryByTestId("change-note-problem")).not.toBeInTheDocument();
    await userEvent.keyboard("{Enter}");
    await action;
    expect(sent).toEqual([`${long}sk-1`, long]);
  });

  it("does not take a click beside its own panel for a new action", async () => {
    const written = serveRequired();
    wrap(<ChangeNotePrompt client="manager" />);
    const action = (async () => {
      await api.post("/llmstore/llms", {});
      await api.post("/llmstore/llms", {});
    })();
    const input = await screen.findByTestId("change-note-input");
    const overlay = screen.getByTestId("change-note-prompt").previousElementSibling as HTMLElement;
    fireEvent.click(overlay);
    await userEvent.type(input, "one reason{Enter}");
    await action;
    expect(written.map((w) => w.note)).toEqual(["one%20reason", "one%20reason"]);
  });

  it("keeps one reason across the vault grant question a deploy asks half way", async () => {
    const written = serveRequired();
    renderWithProviders(
      <>
        <ChangeNotePrompt client="manager" />
        <GrantRequiredDialog
          request={{ agentId: "a1", version: 1, environment: "production", enforcement: "WARN", source: "preflight", issues: [] }}
          onDecision={() => {}}
        />
      </>,
    );
    const first = api.post("/llmstore/llms", {});
    await userEvent.type(await screen.findByTestId("change-note-input"), "new team{Enter}");
    await first;
    await userEvent.click(screen.getByTestId("grant-required-cancel"));
    await api.post("/llmstore/llms", {});
    expect(written).toHaveLength(2);
    expect(written[1]!.changeset).toBe(written[0]!.changeset);
  });

  it("leaves any other refusal alone", async () => {
    server.use(http.delete("*/llmstore/llms/:id", () => new HttpResponse("Bad version", { status: 400 })));
    wrap(<ChangeNotePrompt client="manager" />);
    await expect(api.delete("/llmstore/llms/a?version=1")).rejects.toThrow("Bad version");
    expect(screen.queryByTestId("change-note-prompt")).not.toBeInTheDocument();
  });
});

/** The upload's transport is an XMLHttpRequest, so the token is its own to renew. */
describe("uploadSourceFile and the access token", () => {
  let token = 0;
  let sent: (string | undefined)[] = [];
  let answers: { status: number; body: string }[] = [];

  class FakeXhr {
    status = 0;
    statusText = "";
    responseText = "";
    upload = {};
    onload: (() => void) | null = null;
    onerror: (() => void) | null = null;
    onabort: (() => void) | null = null;
    private headers: Record<string, string> = {};
    open() {}
    setRequestHeader(name: string, value: string) {
      this.headers[name] = value;
    }
    abort() {
      this.onabort?.();
    }
    send() {
      sent.push(this.headers["Authorization"]);
      const answer = answers.shift()!;
      this.status = answer.status;
      this.responseText = answer.body;
      queueMicrotask(() => this.onload?.());
    }
  }

  const OK = { status: 200, body: JSON.stringify({ stored: [], rejected: [] }) };
  const file = new File(["x"], "a.txt");
  const upload = (signal?: AbortSignal) => uploadSourceFile("kb", "src", 1, file, { signal });

  beforeEach(() => {
    token = 0;
    sent = [];
    answers = [];
    vi.stubGlobal("XMLHttpRequest", FakeXhr);
    api.setTokenRefresher(async () => {
      api.setAuthToken(`t${++token}`);
      return true;
    });
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    api.setTokenRefresher(null);
    api.clearAuthToken();
    api.setChangeNoteProvider(null);
  });

  it("renews the token before each attempt, the one with the reason included", async () => {
    answers = [{ status: 400, body: REFUSAL }, OK];
    api.setChangeNoteProvider({
      action: () => 0,
      ask: async () => ({ "X-EDDI-Change-Note": "why" }),
      accepted: () => {},
    });
    await upload();
    expect(sent).toEqual(["Bearer t1", "Bearer t2"]);
  });

  it("sends nothing when it is already cancelled", async () => {
    const controller = new AbortController();
    controller.abort();
    await expect(upload(controller.signal)).rejects.toMatchObject({ name: "AbortError" });
    expect(sent).toEqual([]);
  });

  it("sends nothing when cancelled while the token is being renewed", async () => {
    const controller = new AbortController();
    api.setTokenRefresher(async () => {
      controller.abort();
      return true;
    });
    answers = [OK];
    await expect(upload(controller.signal)).rejects.toMatchObject({ name: "AbortError" });
    expect(sent).toEqual([]);
  });
});
