import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { act, fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";
import type { DocumentsConfig, LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { EditorSaveErrorContext } from "@/components/editors/editor-save-error";
import { LlmDocumentsSection } from "@/components/editors/llm-documents-section";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";

const ID_A = "65f0aa11bb22cc33dd44ee77";
const ID_B = "65f0aa11bb22cc33dd44ee88";
const uri = (id: string) => `eddi://ai.labs.llm/llmstore/llms/${id}`;
const base: LlmTask = { id: "t", type: "openai", actions: ["chat"], parameters: { systemMessage: "hi" } };

/** The LLM store's descriptors, as `GET /llmstore/llms/descriptors` answers. Returns the filters asked for. */
function llmStore(rows = [{ id: ID_A, name: "Cheap summarizer" }, { id: ID_B, name: "" }]) {
  const filters: (string | null)[] = [];
  server.use(
    http.get("*/llmstore/llms/descriptors", ({ request }) => {
      filters.push(new URL(request.url).searchParams.get("filter"));
      return HttpResponse.json(
        rows.map((r) => ({ resource: `${uri(r.id)}?version=3`, name: r.name, description: "", createdOn: 1, lastModifiedOn: 2 })),
      );
    }),
  );
  return filters;
}

function Harness({ documents, spy, saveError }: { documents?: DocumentsConfig; spy?: (t: LlmTask) => void; saveError?: string }) {
  const [task, setTask] = useState<LlmTask>(documents ? { ...base, documents } : base);
  return (
    <EditorSaveErrorContext.Provider value={saveError}>
      <LlmDocumentsSection
        task={task}
        taskIndex={0}
        onChange={(t) => {
          setTask(t);
          spy?.(t);
        }}
      />
    </EditorSaveErrorContext.Provider>
  );
}

async function openAdvanced(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByTestId("documents-toggle"));
  await user.click(screen.getByTestId("documents-advanced-toggle"));
}

const last = (spy: ReturnType<typeof vi.fn>) => (spy.mock.lastCall?.[0] as LlmTask).documents;

describe("LlmLargeDocumentsFields", () => {
  it("writes each large key at its own path, and drops the block when all are cleared", async () => {
    llmStore();
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness spy={spy} />);
    await openAdvanced(user);
    expect(spy).not.toHaveBeenCalled();
    fireEvent.change(screen.getByTestId("documents-field-large.thresholdPages"), { target: { value: "40" } });
    fireEvent.change(screen.getByTestId("documents-field-large.thresholdBytes"), { target: { value: "5000000" } });
    await user.selectOptions(screen.getByTestId("documents-large-process"), "true");
    await user.selectOptions(screen.getByTestId("documents-large-on-ready"), "NONE");
    expect(last(spy)).toEqual({
      large: { thresholdPages: 40, thresholdBytes: 5_000_000, processOnUpload: true, onReady: "NONE" },
    });
    // An explicit "on first use" is written: the deployment's default may differ.
    await user.selectOptions(screen.getByTestId("documents-large-process"), "false");
    expect(last(spy)?.large?.processOnUpload).toBe(false);

    await user.clear(screen.getByTestId("documents-field-large.thresholdPages"));
    await user.clear(screen.getByTestId("documents-field-large.thresholdBytes"));
    await user.selectOptions(screen.getByTestId("documents-large-process"), "");
    await user.selectOptions(screen.getByTestId("documents-large-on-ready"), "");
    expect(spy.mock.lastCall?.[0]).toEqual(base);
  });

  it("offers NOTE and NONE only — the server refuses CONTINUE — and captions only for figures", async () => {
    llmStore();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await openAdvanced(user);
    const values = (testId: string) => [...screen.getByTestId(testId).querySelectorAll("option")].map((o) => o.value);
    expect(values("documents-large-on-ready")).toEqual(["", "NOTE", "NONE"]);
    expect(values("documents-summary-images")).toEqual(["", "CAPTIONS"]);
  });

  it("writes the summary numbers, with a fraction for the cost limit and for nothing else", async () => {
    llmStore();
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness spy={spy} />);
    await openAdvanced(user);
    const type = (path: string, value: string) =>
      fireEvent.change(screen.getByTestId(`documents-field-large.summary.${path}`), { target: { value } });
    type("leafOutputTokens", "200");
    type("reduceFanIn", "8");
    type("maxLevels", "3");
    type("maxParallelUnits", "2");
    type("maxCostPerDocument", "2.5");
    const written = {
      large: {
        summary: { leafOutputTokens: 200, reduceFanIn: 8, maxLevels: 3, maxParallelUnits: 2, maxCostPerDocument: 2.5 },
      },
    };
    expect(last(spy)).toEqual(written);
    type("reduceFanIn", "8.5");
    expect(last(spy)).toEqual(written);
    expect(screen.getByTestId("documents-field-large.summary.reduceFanIn")).toHaveAttribute("aria-invalid", "true");
  });

  it("says that a model without a price is not stopped by the cost limit, and that numbers can only be lowered", async () => {
    llmStore();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await openAdvanced(user);
    expect(screen.getByTestId("documents-summary-group")).toHaveTextContent(/without a known price counts as \$0/);
    expect(screen.getByTestId("documents-large-bound-hint")).toHaveTextContent(/you can only set a lower one/);
  });

  it("reports a negative large number to the layout", () => {
    llmStore();
    const report = vi.fn();
    renderWithProviders(
      <EditorValidityContext.Provider value={{ report }}>
        <Harness documents={{ large: { summary: { maxCostPerDocument: -0.5 } } }} />
      </EditorValidityContext.Provider>,
    );
    expect(report).toHaveBeenCalledWith(expect.stringContaining("documents"), expect.stringMatching(/negative/));
  });

  it("shows a refusal above the operator's maximum next to its field", () => {
    llmStore();
    renderWithProviders(
      <Harness
        documents={{ large: { thresholdPages: 500 } }}
        saveError="Not saved: langchain.task[0].documents.large.thresholdPages is 500, above the operator bound of 80 (eddi.documents.large.threshold-pages) (HTTP 400)"
      />,
    );
    expect(screen.getByTestId("documents-error-large.thresholdPages")).toHaveTextContent("above the operator bound of 80");
  });
});

describe("LlmLargeDocumentsFields — the summary model", () => {
  it("does not list the LLM store until Advanced is open", async () => {
    const asked = llmStore();
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.click(screen.getByTestId("documents-toggle"));
    await act(() => new Promise((resolve) => setTimeout(resolve, 50)));
    expect(asked).toHaveLength(0);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    await waitFor(() => expect(asked).toHaveLength(1));
  });

  it("writes the picked configuration's URI without a version, and removes the key again", async () => {
    llmStore();
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness spy={spy} />);
    await openAdvanced(user);
    // A configuration without a name is listed by its id.
    await screen.findByRole("option", { name: ID_B });
    await user.selectOptions(screen.getByTestId("documents-summary-llm"), "Cheap summarizer");
    expect(last(spy)).toEqual({ large: { summary: { llm: uri(ID_A) } } });
    // The server refuses a blank string: the key goes, it is not emptied.
    await user.selectOptions(screen.getByTestId("documents-summary-llm"), "");
    expect(spy.mock.lastCall?.[0]).toEqual(base);
  });

  it.each([
    [`${uri(ID_A)}?version=2`, "Cheap summarizer (version 2 only)"],
    [ID_A, "Cheap summarizer"],
    [uri("65f0aa11bb22cc33dd44ee99"), uri("65f0aa11bb22cc33dd44ee99")],
  ])("shows the stored reference %s and keeps it when another field changes", async (stored, label) => {
    llmStore();
    const spy = vi.fn();
    renderWithProviders(<Harness documents={{ large: { summary: { llm: stored } } }} spy={spy} />);
    await screen.findByRole("option", { name: ID_B });
    const select = screen.getByTestId("documents-summary-llm") as HTMLSelectElement;
    expect(select).toHaveValue(stored);
    expect(select.selectedOptions[0]).toHaveTextContent(label);
    expect(spy).not.toHaveBeenCalled();
    fireEvent.change(screen.getByTestId("documents-field-large.summary.maxLevels"), { target: { value: "2" } });
    expect(last(spy)).toEqual({ large: { summary: { llm: stored, maxLevels: 2 } } });
  });

  it("offers a filter once the store holds more than one page, and asks the server with it", async () => {
    const many = Array.from({ length: 100 }, (_, i) => ({ id: `65f0aa11bb22cc33dd44${String(i).padStart(4, "0")}`, name: `LLM ${i}` }));
    const asked = llmStore(many);
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await openAdvanced(user);
    await user.type(await screen.findByTestId("documents-summary-llm-filter"), "cheap");
    await waitFor(() => expect(asked).toContain("cheap"));
    expect(screen.getByTestId("documents-summary-llm-filter")).toBeInTheDocument();
  });

  it("keeps the filter field and the stored name while a filter hides the configuration", async () => {
    const many = Array.from({ length: 100 }, (_, i) => ({ id: `65f0aa11bb22cc33dd44${String(i).padStart(4, "0")}`, name: `LLM ${i}` }));
    server.use(
      http.get("*/llmstore/llms/descriptors", ({ request }) => {
        const rows = new URL(request.url).searchParams.get("filter") ? [{ id: ID_A, name: "Cheap summarizer" }] : many;
        return HttpResponse.json(
          rows.map((r) => ({ resource: `${uri(r.id)}?version=3`, name: r.name, description: "", createdOn: 1, lastModifiedOn: 2 })),
        );
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(<Harness documents={{ large: { summary: { llm: uri(many[7]!.id) } } }} />);
    const filter = await screen.findByTestId("documents-summary-llm-filter");
    const select = screen.getByTestId("documents-summary-llm");
    await user.type(filter, "cheap");
    expect(await screen.findByRole("option", { name: "Cheap summarizer" })).toBeInTheDocument();
    expect(select).toHaveDisplayValue("LLM 7");

    // Cleared: the list is still the filtered one for a moment, and the field keeps the focus.
    await user.clear(filter);
    expect(screen.getByTestId("documents-summary-llm-filter")).toBe(filter);
    expect(filter).toHaveFocus();

    // A configuration picked through the filter keeps its name once the list no longer holds it.
    await user.type(filter, "cheap");
    await user.selectOptions(select, await screen.findByRole("option", { name: "Cheap summarizer" }));
    await user.clear(filter);
    expect(await screen.findByRole("option", { name: "LLM 99" })).toBeInTheDocument();
    expect(select).toHaveDisplayValue("Cheap summarizer");
  });

  it("keeps a stored reference when the store cannot be listed, and says so", async () => {
    server.use(http.get("*/llmstore/llms/descriptors", () => HttpResponse.json({}, { status: 500 })));
    renderWithProviders(<Harness documents={{ large: { summary: { llm: uri(ID_A) } } }} />);
    expect(await screen.findByTestId("documents-summary-llm-load-error")).toBeInTheDocument();
    expect(screen.getByTestId("documents-summary-llm")).toHaveValue(uri(ID_A));
  });
});

describe("LlmEditor — a stored large block", () => {
  it("saves byte-identical when only something else changed, with values and keys this version does not offer", async () => {
    llmStore();
    // Odd key order, a value the server does not offer yet, and a key nobody renders.
    const stored = {
      tasks: [
        {
          ...base,
          documents: {
            large: {
              onReady: "CONTINUE",
              summary: { images: "KEY", maxCostPerDocument: 1.25, llm: `${uri(ID_A)}?version=2`, later: { a: 1 } },
              thresholdBytes: 1048576,
              thresholdPages: 0,
              processOnUpload: false,
            },
          },
        },
      ],
    } as unknown as LlmConfig;
    const before = JSON.stringify(stored, null, 2);
    const onChange = vi.fn();
    renderWithProviders(<LlmEditor data={structuredClone(stored)} onChange={onChange} />);
    fireEvent.click(screen.getByTestId("llm-group-context-toggle"));
    for (const id of ["documents-toggle", "documents-advanced-toggle"]) {
      const toggle = screen.getByTestId(id);
      if (toggle.getAttribute("aria-expanded") !== "true") fireEvent.click(toggle);
    }
    await screen.findByRole("option", { name: ID_B });
    expect(screen.getByTestId("documents-summary-images")).toHaveValue("KEY");
    expect(screen.getByTestId("documents-large-on-ready")).toHaveValue("CONTINUE");
    expect(screen.getByTestId("documents-field-large.thresholdPages")).toHaveValue(0);
    expect(onChange).not.toHaveBeenCalled();

    fireEvent.change(screen.getAllByTestId("llm-temperature")[0] as HTMLInputElement, { target: { value: "0.5" } });
    const saved = onChange.mock.lastCall?.[0] as LlmConfig;
    const reverted = { ...saved, tasks: saved.tasks?.map((t) => ({ ...t, parameters: base.parameters })) };
    expect(JSON.stringify(reverted, null, 2)).toBe(before);
  });
});
