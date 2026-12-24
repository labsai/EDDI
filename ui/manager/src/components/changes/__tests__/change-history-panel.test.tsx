import { describe, it, expect, vi } from "vitest";
import { render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ChangeHistoryPanel } from "../change-history-panel";
import type { ConfigChange } from "@/lib/api/config-changes";

const LLMS = { store: "llmstore", plural: "llms" };
const URL_PATTERN = "*/llmstore/llms/:id/changes";

function renderPanel(props: Partial<React.ComponentProps<typeof ChangeHistoryPanel>> = {}) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <ChangeHistoryPanel collection={LLMS} resourceId="llm1" currentVersion={2} latestVersion={2} {...props} />
    </QueryClientProvider>,
  );
}

const open = () => userEvent.click(screen.getByTestId("change-history-toggle"));

function row(partial: Partial<ConfigChange> = {}): ConfigChange {
  return { resourceVersion: 1, kind: "UPDATE", at: "2026-12-20T09:15:00Z", origin: "API", redacted: false, ...partial };
}

function answer(rows: ConfigChange[]) {
  server.use(http.get(URL_PATTERN, () => HttpResponse.json(rows)));
}

describe("ChangeHistoryPanel", () => {
  it("asks for nothing until it is opened, then shows version, author, origin and reason", async () => {
    const requests: string[] = [];
    server.use(
      http.get(URL_PATTERN, ({ request }) => {
        requests.push(new URL(request.url).pathname + new URL(request.url).search);
        return HttpResponse.json([
          row({ resourceVersion: 2, actorLabel: "Alice", origin: "MCP", via: "update_resource", note: "Lower temperature" }),
          row({ kind: "CREATE", actorLabel: "system", syntheticActor: "system", origin: "SYSTEM" }),
        ]);
      }),
    );
    renderPanel();
    expect(screen.getByTestId("change-history-toggle")).toHaveAttribute("aria-expanded", "false");
    expect(requests).toEqual([]);

    await open();
    const rows = await screen.findAllByTestId("change-history-row");
    expect(requests).toEqual(["/llmstore/llms/llm1/changes?index=0&limit=20"]);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent("v2");
    expect(rows[0]).toHaveTextContent("Alice");
    expect(rows[0]).toHaveTextContent("MCP tool");
    expect(rows[0]).toHaveTextContent("update_resource");
    expect(within(rows[0]!).getByTestId("change-history-note")).toHaveTextContent("Lower temperature");
    expect(rows[1]).toHaveTextContent("EDDI itself");
    expect(within(rows[1]!).getByTestId("change-history-no-reason")).toBeInTheDocument();
    expect(screen.queryByTestId("change-history-starts-late")).not.toBeInTheDocument();
  });

  it("names EDDI by the server's marker, not by a label that reads like one", async () => {
    answer([
      row({ resourceVersion: 3, actorLabel: "system" }),
      row({ resourceVersion: 2, actorLabel: "anonymous" }),
      row({ resourceVersion: 1, actorLabel: "anonymous", syntheticActor: "anonymous" }),
    ]);
    renderPanel();
    await open();
    const rows = await screen.findAllByTestId("change-history-row");
    expect(rows[0]).toHaveTextContent("system");
    expect(rows[0]).not.toHaveTextContent("EDDI itself");
    expect(rows[1]).not.toHaveTextContent("sign-in was off");
    expect(rows[2]).toHaveTextContent("Anonymous (sign-in was off)");
  });

  it("says what the compatible flag says, not what conversations did", async () => {
    answer([row({ compatible: true })]);
    renderPanel();
    await open();
    expect(await screen.findByTestId("change-history-row")).toHaveTextContent("Marked compatible with existing conversations");
  });

  it("shows a reason as text, never as markup", async () => {
    answer([row({ note: '<img src=x onerror="alert(1)"> **bold**' })]);
    const { container } = renderPanel();
    await open();
    expect(await screen.findByTestId("change-history-note")).toHaveTextContent('<img src=x onerror="alert(1)"> **bold**');
    expect(container.querySelector("img, strong")).toBeNull();
  });

  it("opens another version, but not the one on screen", async () => {
    answer([row({ resourceVersion: 2 }), row({ resourceVersion: 1, kind: "CREATE" })]);
    const onOpenVersion = vi.fn();
    renderPanel({ onOpenVersion });
    await open();
    await userEvent.click(await screen.findByTestId("change-history-open-1"));
    expect(onOpenVersion).toHaveBeenCalledWith(1);
    expect(screen.queryByTestId("change-history-open-2")).not.toBeInTheDocument();
  });

  it("does not switch versions while edits are unsaved", async () => {
    answer([row({ resourceVersion: 2 }), row({ resourceVersion: 1, kind: "CREATE" })]);
    renderPanel({ onOpenVersion: vi.fn(), openDisabled: true });
    await open();
    expect(await screen.findByTestId("change-history-open-1")).toBeDisabled();
  });

  it("tells a viewer the reasons are withheld instead of calling them missing", async () => {
    answer([row({ redacted: true, actorLabel: "Alice" })]);
    renderPanel();
    await open();
    expect(await screen.findByTestId("change-history-redacted")).toBeInTheDocument();
    expect(screen.queryByTestId("change-history-no-reason")).not.toBeInTheDocument();
  });

  it("names a person the directory does not know by principal for an administrator, else as unknown", async () => {
    answer([row({ actor: "u-123" }), row({ kind: "CREATE" })]);
    renderPanel();
    await open();
    const rows = await screen.findAllByTestId("change-history-row");
    expect(rows[0]).toHaveTextContent("u-123");
    expect(rows[1]).toHaveTextContent("Unknown person");
  });

  it("names EDDI's own apps as the user knows them, and any other client as it calls itself", async () => {
    answer([row({ client: "workforce" }), row({ kind: "CREATE", client: "ci-script" })]);
    renderPanel();
    await open();
    const rows = await screen.findAllByTestId("change-history-row");
    expect(rows[0]).toHaveTextContent("Made with: Workforce");
    expect(rows[1]).toHaveTextContent("Made with: ci-script");
  });

  it("explains an empty history", async () => {
    answer([]);
    renderPanel();
    await open();
    expect(await screen.findByTestId("change-history-empty")).toHaveTextContent("EDDI records changes since server version 6.8");
  });

  it("says which older versions have no entry", async () => {
    answer([row({ resourceVersion: 7 }), row({ resourceVersion: 6 })]);
    renderPanel({ currentVersion: 7, latestVersion: 7 });
    await open();
    expect(await screen.findByTestId("change-history-starts-late")).toHaveTextContent("v6 have no entry: they were written before EDDI recorded changes");
  });

  it("loads older pages on demand", async () => {
    const page = (index: number) =>
      index === 0
        ? Array.from({ length: 20 }, (_, i) => row({ resourceVersion: 21 - i }))
        : [row({ resourceVersion: 1, kind: "CREATE" })];
    server.use(
      http.get(URL_PATTERN, ({ request }) =>
        HttpResponse.json(page(Number(new URL(request.url).searchParams.get("index")))),
      ),
    );
    renderPanel({ currentVersion: 21, latestVersion: 21 });
    await open();
    await userEvent.click(await screen.findByTestId("change-history-more"));
    await waitFor(() => expect(screen.getAllByTestId("change-history-row")).toHaveLength(21));
    expect(screen.queryByTestId("change-history-more")).not.toBeInTheDocument();
  });

  it.each([
    [403, "change-history-forbidden"],
    [404, "change-history-unavailable"],
  ])("explains a %i", async (status, testId) => {
    server.use(http.get(URL_PATTERN, () => new HttpResponse(null, { status })));
    renderPanel();
    await open();
    expect(await screen.findByTestId(testId)).toBeInTheDocument();
  });

  it("offers a retry when loading fails", async () => {
    let calls = 0;
    server.use(
      http.get(URL_PATTERN, () => {
        calls += 1;
        return calls === 1 ? new HttpResponse(null, { status: 500 }) : HttpResponse.json([row({ kind: "CREATE" })]);
      }),
    );
    renderPanel();
    await open();
    await userEvent.click(await screen.findByTestId("error-state-retry"));
    expect(await screen.findByTestId("change-history-row")).toBeInTheDocument();
  });
});
