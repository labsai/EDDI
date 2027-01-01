import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import {
  StudioEditorPanel,
  StudioEditorEmpty,
} from "@/components/studio/studio-editor-panel";
import { server } from "@eddi/app-kit/test/mocks/server";
import { delay, http, HttpResponse } from "msw";
import { toast } from "sonner";

// Mock monaco editor since it's externalized
vi.mock("@monaco-editor/react", () => ({
  default: vi.fn(() => <div data-testid="monaco-editor" />),
  DiffEditor: vi.fn(() => <div data-testid="monaco-diff-editor" />),
}));

describe("StudioEditorEmpty", () => {
  it("renders placeholder message", () => {
    renderWithProviders(<StudioEditorEmpty />);
    expect(
      screen.getByText("Click a pipeline stage to open its editor")
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "Select any extension in the pipeline to view and edit its configuration inline"
      )
    ).toBeInTheDocument();
  });
});

describe("StudioEditorPanel", () => {
  const defaultProps = {
    agentId: "agent1",
    agentVersion: 1,
    workflowId: "wf1",
    workflowVersion: 2,
  };

  it("explains a store-backed step that references no resource", () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.rules",
          extensions: {},
          config: {},
        }}
      />
    );
    expect(screen.getByTestId("studio-step-info")).toHaveAttribute("data-kind", "noConfig");
    expect(screen.queryByTestId("studio-step-info-json")).not.toBeInTheDocument();
    expect(screen.getByTestId("studio-step-info-open-workflow")).toHaveAttribute(
      "href",
      "/manage/workflowview/wf1?version=2",
    );
  });

  it("shows an unknown step type's stored configuration read-only", () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.unknown_type",
          extensions: {},
          config: { uri: "eddi://ai.labs.unknown/unknownstore/items/id1?version=1" },
        }}
      />
    );
    expect(screen.getByTestId("studio-step-info")).toHaveAttribute("data-kind", "unknown");
    expect(screen.getByTestId("studio-step-info-type")).toHaveTextContent("eddi://ai.labs.unknown_type");
    expect(screen.getByTestId("studio-step-info-json")).toHaveTextContent("unknownstore/items/id1");
  });

  // The user-reported bug: `ai.labs.httpcalls` is the API-call task's canonical
  // id (ApiCallsTask.ID), yet the Studio's own type table only knew the alias,
  // so every httpcalls step said "Editor not available".
  it.each([
    ["eddi://ai.labs.httpcalls", "eddi://ai.labs.apicalls/apicallstore/apicalls/6aed18496ddb7a7697be8?version=1"],
    ["eddi://ai.labs.apicalls", "eddi://ai.labs.apicalls/apicallstore/apicalls/6aed18496ddb7a7697be8?version=1"],
    ["eddi://ai.labs.httpcalls", "eddi://ai.labs.httpcalls/apicallstore/apicalls/6aed18496ddb7a7697be8?version=1"],
  ])("opens the API-calls editor for a %s step (%s)", async (type, uri) => {
    renderWithProviders(
      <StudioEditorPanel {...defaultProps} workflowStep={{ type, extensions: {}, config: { uri } }} />
    );
    expect(await screen.findByTestId("apicalls-editor")).toBeInTheDocument();
    expect(screen.queryByTestId("studio-step-info")).not.toBeInTheDocument();
  });

  it("opens the LLM editor for a step still typed ai.labs.langchain", async () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.langchain",
          extensions: {},
          config: { uri: "eddi://ai.labs.langchain/llmstore/llms/llm1?version=1" },
        }}
      />
    );
    expect(await screen.findByTestId("llm-task-editor")).toBeInTheDocument();
  });

  it("describes a templating step instead of warning about it", () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{ type: "eddi://ai.labs.templating", extensions: {}, config: {} }}
      />
    );
    expect(screen.getByTestId("studio-step-info")).toHaveAttribute("data-kind", "templating");
    expect(screen.queryByTestId("studio-step-info-json")).not.toBeInTheDocument();
  });

  it("shows a parser's embedded configuration read-only", () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.parser",
          extensions: { dictionaries: [{ type: "eddi://ai.labs.parser.dictionaries.integer" }] },
          config: { appendExpressions: true },
        }}
      />
    );
    expect(screen.getByTestId("studio-step-info")).toHaveAttribute("data-kind", "inline");
    const json = screen.getByTestId("studio-step-info-json");
    expect(json).toHaveTextContent("appendExpressions");
    expect(json).toHaveTextContent("ai.labs.parser.dictionaries.integer");
  });

  it("shows loading skeleton when fetching resource", () => {
    server.use(
      http.get("*/rulestore/rulesets/:id", () => {
        return new Promise(() => {}); // never resolve
      })
    );
    const { container } = renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.rules",
          extensions: {},
          config: {
            uri: "eddi://ai.labs.behavior/rulestore/rulesets/rule-loading?version=1",
          },
        }}
      />
    );
    // Skeleton elements
    const skeletons = container.querySelectorAll("[class*='animate-pulse']");
    expect(skeletons.length).toBeGreaterThan(0);
  });

  it("shows error state when resource fails to load", async () => {
    server.use(
      http.get("*/rulestore/rulesets/:id", () => {
        return new HttpResponse(null, { status: 500 });
      })
    );
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.rules",
          extensions: {},
          config: {
            uri: "eddi://ai.labs.behavior/rulestore/rulesets/rule-err?version=1",
          },
        }}
      />
    );
    await waitFor(() => {
      expect(screen.getByText("Something went wrong")).toBeInTheDocument();
    });
    expect(screen.getByText("Retry")).toBeInTheDocument();
  });

  // agent1 and agent6 share wf1, so switching between them keeps the panel
  // mounted; a tick given for one agent's next version must not carry over.
  it("drops the compatibility tick when the agent changes", async () => {
    const step = {
      type: "eddi://ai.labs.rules",
      extensions: {},
      config: { uri: "eddi://ai.labs.behavior/rulestore/rulesets/rules-1?version=1" },
    };
    const { rerender } = renderWithProviders(<StudioEditorPanel {...defaultProps} workflowStep={step} />);
    const box = (await screen.findByTestId("compatible-version-checkbox")) as HTMLInputElement;
    fireEvent.click(box);
    expect(box.checked).toBe(true);

    rerender(<StudioEditorPanel {...defaultProps} agentId="agent6" workflowStep={step} />);

    await waitFor(() =>
      expect((screen.getByTestId("compatible-version-checkbox") as HTMLInputElement).checked).toBe(false),
    );
  });

  it("renders editor panel when data loads successfully", async () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.rules",
          extensions: {},
          config: {
            uri: "eddi://ai.labs.behavior/rulestore/rulesets/rules-1?version=1",
          },
        }}
      />
    );
    await waitFor(() => {
      expect(
        screen.getByTestId("studio-editor-panel")
      ).toBeInTheDocument();
    });
  });

  // The store writes against the current version only, so a save of an older
  // one is a 409 whatever was changed. A step pins the version it was saved at;
  // a config edited elsewhere since is newer than the pin.
  it("shows a pinned older config version to read, with the way to the latest, which is editable", async () => {
    let writes = 0;
    server.use(
      http.get("*/llmstore/llms/:id/currentversion", () => HttpResponse.json(3)),
      http.put("*/llmstore/llms/:id", () => {
        writes++;
        return new HttpResponse("Resource already modified. Local update is necessary.", { status: 409 });
      }),
    );
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.llm",
          extensions: {},
          config: { uri: "eddi://ai.labs.llm/llmstore/llms/res1?version=1" },
        }}
      />
    );
    expect(await screen.findByTestId("studio-old-version-notice")).toHaveTextContent(/switch to the latest to edit/i);
    await screen.findByTestId("config-editor-layout");
    expect(screen.queryByTestId("save-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("compatible-version-checkbox")).not.toBeInTheDocument();

    fireEvent.click(screen.getByTestId("studio-switch-to-latest"));
    await waitFor(() => expect(screen.queryByTestId("studio-old-version-notice")).not.toBeInTheDocument());
    expect(await screen.findByTestId("save-btn")).toBeInTheDocument();
    expect(writes).toBe(0);
  });

  // Switching stage saves through the panel's registered saver, not the
  // layout's Save button, so it must refuse the same way while a field shows a
  // value the draft does not hold (here a per-task tool-approval timeout).
  it("refuses the stage-switch save while a form field holds a value that cannot be saved", async () => {
    let writes = 0;
    server.use(
      http.get("*/llmstore/llms/:id/currentversion", () => HttpResponse.json(1)),
      http.get("*/llmstore/llms/:id", () =>
        HttpResponse.json({
          tasks: [
            {
              id: "task1",
              type: "openai",
              actions: ["*"],
              parameters: { systemMessage: "Help." },
              toolApprovals: { requireApproval: ["web_search"], timeoutPolicy: "AUTO_APPROVE", approvalTimeout: "PT15M" },
            },
          ],
        }),
      ),
      http.put("*/llmstore/llms/:id", () => {
        writes++;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    let saver: (() => Promise<boolean>) | null = null;
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        registerSaver={(_, save) => {
          saver = save;
        }}
        workflowStep={{
          type: "eddi://ai.labs.llm",
          extensions: {},
          config: { uri: "eddi://ai.labs.llm/llmstore/llms/res1?version=1" },
        }}
      />
    );
    await screen.findByTestId("save-btn");
    fireEvent.click(await screen.findByTestId("llm-group-safety-toggle"));
    const timeout = await screen.findByTestId("task-tool-approval-timeout");
    fireEvent.change(timeout, { target: { value: "PT30M" } });
    fireEvent.blur(timeout);
    await waitFor(() => expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument());
    fireEvent.change(timeout, { target: { value: "24h" } });
    fireEvent.blur(timeout);

    const errorToast = vi.spyOn(toast, "error").mockImplementation(() => "id");
    await waitFor(() => expect(saver).not.toBeNull());
    expect(await saver!()).toBe(false);
    expect(writes).toBe(0);
    // Refused for the field, before any write was tried.
    expect(errorToast).toHaveBeenCalledWith(expect.stringMatching(/tool approval field marked in red/));
    errorToast.mockRestore();
  });

  it("offers no save until the version list says whether the pinned version is the latest", async () => {
    server.use(
      http.get("*/llmstore/llms/:id/currentversion", async () => {
        await delay(300);
        return HttpResponse.json(3);
      }),
    );
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.llm",
          extensions: {},
          config: { uri: "eddi://ai.labs.llm/llmstore/llms/res1?version=1" },
        }}
      />
    );
    await screen.findByTestId("config-editor-layout");
    expect(screen.queryByTestId("save-btn")).not.toBeInTheDocument();
    expect(await screen.findByTestId("studio-old-version-notice")).toBeInTheDocument();
    expect(screen.queryByTestId("save-btn")).not.toBeInTheDocument();
  });

  it("keeps Save and Discard when a newer version appears under unsaved edits", async () => {
    let current = 3;
    server.use(http.get("*/llmstore/llms/:id/currentversion", () => HttpResponse.json(current)));
    const { queryClient } = renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "eddi://ai.labs.llm",
          extensions: {},
          config: { uri: "eddi://ai.labs.llm/llmstore/llms/res1?version=3" },
        }}
      />
    );
    await screen.findByTestId("save-btn");
    fireEvent.change(await screen.findByTestId("model-type-select"), { target: { value: "azure-openai" } });
    await waitFor(() => expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument());

    current = 4;
    await queryClient.invalidateQueries();
    await waitFor(() => expect(screen.getByTestId("studio-old-version-notice")).toHaveTextContent(/discard them/i));
    expect(screen.getByTestId("save-btn")).toBeInTheDocument();
    expect(screen.getByTestId("discard-btn")).toBeInTheDocument();
    expect(screen.getByTestId("studio-switch-to-latest")).toBeDisabled();
  });

  it("displays the extension type name when URI is empty", () => {
    renderWithProviders(
      <StudioEditorPanel
        {...defaultProps}
        workflowStep={{
          type: "ai.labs.parser",
          extensions: {},
          config: {},
        }}
      />
    );
    expect(screen.getByTestId("studio-step-info-type")).toHaveTextContent("ai.labs.parser");
  });
});
