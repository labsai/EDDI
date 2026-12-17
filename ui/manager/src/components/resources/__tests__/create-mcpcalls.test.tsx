import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { CreateResourceDialog } from "../create-resource-dialog";
import { AddExtensionDialog } from "@/components/editors/add-extension-dialog";
import { initialResourceBody, serverUrlProblem } from "@/lib/resource-create";

/**
 * The shared mock API accepts any create body, which is how an empty-body
 * create that the real MCP store refuses went unnoticed. This handler answers
 * like `RestMcpCallsStore.createMcpCalls`, which runs
 * `McpCallsConfiguration.validate()` first: 400 `text/plain` unless
 * `mcpServerUrl` is present and http(s).
 */
const MCP_ID = "6a1f0c2e9b7d4e5f8a3c1d2b";

function mcpStoreLikeTheBackend(received: unknown[]) {
  return http.post("*/mcpcallsstore/mcpcalls", async ({ request }) => {
    const text = await request.text();
    const body = (text ? JSON.parse(text) : {}) as { mcpServerUrl?: unknown };
    received.push(body);
    const url = typeof body.mcpServerUrl === "string" ? body.mcpServerUrl.trim().toLowerCase() : "";
    if (!url) {
      return new HttpResponse("mcpServerUrl is required for an MCP calls configuration", {
        status: 400,
        headers: { "Content-Type": "text/plain" },
      });
    }
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
      return new HttpResponse(
        `mcpServerUrl must use http or https (the MCP client only speaks StreamableHTTP): ${String(body.mcpServerUrl)}`,
        { status: 400, headers: { "Content-Type": "text/plain" } }
      );
    }
    return new HttpResponse(null, {
      status: 201,
      headers: {
        Location: `eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/${MCP_ID}?version=1`,
      },
    });
  });
}

describe("creating an MCP Calls configuration", () => {
  let received: unknown[];

  beforeEach(() => {
    received = [];
    server.use(mcpStoreLikeTheBackend(received));
  });

  describe("from the resource list (CreateResourceDialog)", () => {
    it("sends the server address the store requires, so the create is accepted", async () => {
      const user = userEvent.setup();
      const onClose = vi.fn();
      renderWithProviders(
        <CreateResourceDialog open onClose={onClose} typeSlug="mcpcalls" typeName="MCP Calls" />
      );

      await user.type(screen.getByTestId("resource-server-url-input"), "  http://localhost:7070/mcp ");
      await user.click(screen.getByTestId("create-resource-submit"));

      await waitFor(() => expect(onClose).toHaveBeenCalled());
      expect(received).toEqual([{ mcpServerUrl: "http://localhost:7070/mcp" }]);
      expect(screen.queryByTestId("create-resource-error")).not.toBeInTheDocument();
    });

    it("does not send a create the store would refuse", async () => {
      const user = userEvent.setup();
      renderWithProviders(
        <CreateResourceDialog open onClose={vi.fn()} typeSlug="mcpcalls" typeName="MCP Calls" />
      );

      // No address yet: nothing to send.
      expect(screen.getByTestId("create-resource-submit")).toBeDisabled();

      // An address the client only speaking StreamableHTTP cannot use.
      await user.type(screen.getByTestId("resource-server-url-input"), "stdio://local");
      expect(screen.getByTestId("create-resource-submit")).toBeDisabled();
      expect(screen.getByTestId("resource-server-url-input")).toHaveAttribute("aria-invalid", "true");
      expect(received).toEqual([]);
    });

    it("asks for no server address on a type whose store takes an empty document", () => {
      renderWithProviders(
        <CreateResourceDialog open onClose={vi.fn()} typeSlug="rules" typeName="Ruleset" />
      );
      expect(screen.queryByTestId("resource-server-url-input")).not.toBeInTheDocument();
      expect(screen.getByTestId("create-resource-submit")).toBeEnabled();
    });
  });

  describe("from a workflow (Add Task → Create new)", () => {
    async function openCreateStep() {
      const user = userEvent.setup();
      const onSelect = vi.fn();
      renderWithProviders(<AddExtensionDialog open onClose={vi.fn()} onSelect={onSelect} />);
      await user.click(await screen.findByTestId("ext-option-eddi://ai.labs.mcpcalls"));
      await screen.findByTestId("create-new-config");
      return { user, onSelect };
    }

    it("sends the server address and adds the step with the new config", async () => {
      const { user, onSelect } = await openCreateStep();

      await user.type(screen.getByTestId("new-config-name"), "Weather tools");
      // A name alone is not enough for this store.
      expect(screen.getByTestId("create-new-config")).toBeDisabled();

      await user.type(screen.getByTestId("new-config-server-url"), "https://mcp.example.com/mcp");
      await user.click(screen.getByTestId("create-new-config"));

      await waitFor(() => expect(onSelect).toHaveBeenCalledTimes(1));
      expect(received).toEqual([{ mcpServerUrl: "https://mcp.example.com/mcp" }]);
      const result = onSelect.mock.calls[0]![0];
      expect(result.configUri).toBe(
        `eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/${MCP_ID}?version=1`
      );
      expect(result.created).toMatchObject({ id: MCP_ID, version: 1, name: "Weather tools" });
    });
  });
});

describe("initialResourceBody", () => {
  it("is empty for the stores that accept an empty document", () => {
    for (const slug of ["rules", "apicalls", "llm", "output", "dictionary", "propertysetter", "rag", "parser"]) {
      expect(initialResourceBody(slug, { name: "n", mcpServerUrl: "http://x" })).toEqual({});
    }
  });

  it("carries the name for snippets and test suites", () => {
    expect(initialResourceBody("snippets", { name: " greet ", description: " " })).toEqual({
      name: "greet",
      description: undefined,
    });
    expect(initialResourceBody("testsuite", { name: "smoke", description: "d" })).toEqual({
      name: "smoke",
      description: "d",
    });
  });
});

describe("serverUrlProblem", () => {
  it("mirrors McpCallsConfiguration.validate()", () => {
    expect(serverUrlProblem("")).toBe("required");
    expect(serverUrlProblem("   ")).toBe("required");
    expect(serverUrlProblem("localhost:7070/mcp")).toBe("scheme");
    expect(serverUrlProblem("ws://host/mcp")).toBe("scheme");
    expect(serverUrlProblem("HTTP://host/mcp")).toBeNull();
    expect(serverUrlProblem(" https://host/mcp ")).toBeNull();
  });
});

/**
 * "Add Task -> use existing" listed the newest 200 configs of the type with no
 * search, so an older one could not be picked by any means. The search goes to
 * the server as its `filter`, which covers the whole store.
 */
describe("Add Task: picking an existing config beyond the newest 200", () => {
  it("searches the whole store on the server", async () => {
    const filters: string[] = [];
    server.use(
      http.get("*/mcpcallsstore/mcpcalls/descriptors", ({ request }) => {
        const filter = new URL(request.url).searchParams.get("filter") ?? "";
        filters.push(filter);
        const newest = Array.from({ length: 200 }, (_, i) => ({
          resource: `eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/n${String(i).padStart(23, "0")}?version=1`,
          name: `Recent ${i}`,
          description: "",
          createdOn: 1,
          lastModifiedOn: 1000 - i,
        }));
        const old = {
          resource: "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/old000000000000000000001?version=4",
          name: "Weather tools",
          description: "",
          createdOn: 1,
          lastModifiedOn: 1,
        };
        return HttpResponse.json(filter ? [old].filter((d) => d.name.toLowerCase().includes(filter.toLowerCase())) : newest);
      }),
    );
    const user = userEvent.setup();
    const onSelect = vi.fn();
    renderWithProviders(<AddExtensionDialog open onClose={vi.fn()} onSelect={onSelect} />);
    await user.click(await screen.findByTestId("ext-option-eddi://ai.labs.mcpcalls"));

    await screen.findByText("Recent 0");
    expect(screen.queryByText("Weather tools")).not.toBeInTheDocument();

    await user.type(screen.getByTestId("existing-config-search"), "weather");
    await user.click(await screen.findByText("Weather tools"));

    expect(filters).toContain("weather");
    expect(onSelect.mock.calls[0]![0].configUri).toBe(
      "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/old000000000000000000001?version=4",
    );
  });

  it("keeps the search box, and its focus, while a search that found nothing is cleared", async () => {
    server.use(
      http.get("*/mcpcallsstore/mcpcalls/descriptors", ({ request }) => {
        const filter = new URL(request.url).searchParams.get("filter") ?? "";
        const all = [
          { resource: "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/aaa000000000000000000001?version=1", name: "Recent tools", description: "", createdOn: 1, lastModifiedOn: 2 },
          { resource: "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/old000000000000000000001?version=4", name: "Weather tools", description: "", createdOn: 1, lastModifiedOn: 1 },
        ];
        return HttpResponse.json(all.filter((d) => d.name.toLowerCase().includes(filter.toLowerCase())));
      }),
    );
    const user = userEvent.setup();
    const onSelect = vi.fn();
    renderWithProviders(<AddExtensionDialog open onClose={vi.fn()} onSelect={onSelect} />);
    await user.click(await screen.findByTestId("ext-option-eddi://ai.labs.mcpcalls"));
    await screen.findByText("Recent tools");

    const search = screen.getByTestId("existing-config-search");
    await user.type(search, "zzz");
    await screen.findByTestId("existing-configs-empty");
    await user.type(search, "{Backspace}{Backspace}{Backspace}");
    // Still the same box, still focused: the next term goes into it.
    expect(screen.getByTestId("existing-config-search")).toBe(search);
    expect(search).toHaveFocus();
    await user.type(search, "weather");
    await user.click(await screen.findByText("Weather tools"));
    expect(onSelect.mock.calls[0]![0].configUri).toBe(
      "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/old000000000000000000001?version=4",
    );
  });
});
