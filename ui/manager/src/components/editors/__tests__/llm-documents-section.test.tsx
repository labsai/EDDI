import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { fireEvent, screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { LlmDocumentsSection } from "@/components/editors/llm-documents-section";
import { EditorSaveErrorContext } from "@/components/editors/editor-save-error";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

vi.mock("@monaco-editor/react", () => ({
  default: ({ value }: { value: string }) => <textarea data-testid="mock-monaco" value={value} readOnly />,
}));

function Harness({
  initial,
  onChangeSpy,
  saveError,
  taskIndex = 0,
}: {
  initial: LlmTask;
  onChangeSpy?: (t: LlmTask) => void;
  saveError?: string;
  taskIndex?: number;
}) {
  const [task, setTask] = useState<LlmTask>(initial);
  return (
    <EditorSaveErrorContext.Provider value={saveError}>
      <LlmDocumentsSection
        task={task}
        taskIndex={taskIndex}
        onChange={(t) => {
          setTask(t);
          onChangeSpy?.(t);
        }}
      />
    </EditorSaveErrorContext.Provider>
  );
}

const base: LlmTask = { id: "t", type: "openai", actions: ["chat"], parameters: { systemMessage: "hi" } };

/** The section is collapsed for a task without a documents block. */
async function open(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByRole("button", { name: /Documents \(PDF\)/ }));
}

describe("LlmDocumentsSection — minimal JSON", () => {
  it("writes only the field the author set, never a default", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    expect(spy).not.toHaveBeenCalled();

    await user.selectOptions(screen.getByTestId("documents-structure"), "ON_DEMAND");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { structure: "ON_DEMAND" } });

    await user.selectOptions(screen.getByTestId("documents-delegation"), "true");
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { structure: "ON_DEMAND", sharing: { delegation: true } },
    });
  });

  it("writes an explicit false, which differs from the deployment default", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    await user.selectOptions(screen.getByTestId("documents-delegation"), "false");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { sharing: { delegation: false } } });
  });

  it("drops a cleared key, and the block once nothing is left in it", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, documents: { split: { maxUnits: 40 } } }} onChangeSpy={spy} />);
    const maxUnits = screen.getByTestId("documents-field-split.maxUnits");
    expect(maxUnits).toHaveValue(40);
    await user.clear(maxUnits);
    const last = spy.mock.lastCall?.[0] as LlmTask;
    expect(last).toEqual(base);
    expect("documents" in last).toBe(false);
  });

  it("selecting the deployment default removes the key", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(
      <Harness initial={{ ...base, documents: { structure: "ON_DEMAND", sharing: { delegation: true } } }} onChangeSpy={spy} />,
    );
    await user.selectOptions(screen.getByTestId("documents-structure"), "");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { sharing: { delegation: true } } });
  });

  it("shows the built-in defaults as placeholders, not values", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    const expected: Record<string, string> = {
      "split.pagesPerUnit": "10",
      "split.maxUnitTokens": "12000",
      "split.minUnitTokens": "500",
      "split.maxUnits": "60",
      "sharing.maxFilesPerShare": "5",
      "sharing.maxSharesPerTurn": "10",
      "sharing.maxDepth": "3",
    };
    for (const [path, placeholder] of Object.entries(expected)) {
      const input = screen.getByTestId(`documents-field-${path}`);
      expect(input).toHaveValue(null);
      expect(input).toHaveAttribute("placeholder", placeholder);
    }
    expect(screen.getByTestId("documents-split-strategy")).toHaveValue("");
  });

  it("writes a typed number at its own path", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    await user.type(screen.getByTestId("documents-field-sharing.maxDepth"), "2");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { sharing: { maxDepth: 2 } } });
    await user.selectOptions(screen.getByTestId("documents-split-strategy"), "HEADINGS");
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { sharing: { maxDepth: 2 }, split: { strategy: "HEADINGS" } },
    });
  });

  it("keeps keys the form does not render when another field is edited", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    const stored: LlmTask = {
      ...base,
      documents: {
        structure: "ON_DEMAND",
        images: { mode: "EMBEDDED", maxPerUnit: 4 },
        library: { enabled: true },
        split: {},
      },
    };
    renderWithProviders(<Harness initial={stored} onChangeSpy={spy} />);
    await user.selectOptions(screen.getByTestId("documents-delegation"), "true");
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: {
        structure: "ON_DEMAND",
        images: { mode: "EMBEDDED", maxPerUnit: 4 },
        library: { enabled: true },
        split: {},
        sharing: { delegation: true },
      },
    });
  });

  it("shows a stored value it does not offer, and keeps it", async () => {
    const spy = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, documents: { structure: "AUTO_EXPAND" } }} onChangeSpy={spy} />);
    const select = screen.getByTestId("documents-structure");
    expect(select).toHaveValue("AUTO_EXPAND");
    expect(spy).not.toHaveBeenCalled();
  });

  it("reports a negative number to the layout, which then blocks Save", () => {
    const report = vi.fn();
    renderWithProviders(
      <EditorValidityContext.Provider value={{ report }}>
        <Harness initial={{ ...base, documents: { split: { maxUnits: -1 } } }} />
      </EditorValidityContext.Provider>,
    );
    expect(screen.getByTestId("documents-field-split.maxUnits")).toHaveValue(-1);
    expect(report).toHaveBeenCalledWith(expect.stringContaining("documents"), expect.stringMatching(/negative/));
  });

  it("reports nothing for a valid block", () => {
    const report = vi.fn();
    renderWithProviders(
      <EditorValidityContext.Provider value={{ report }}>
        <Harness initial={{ ...base, documents: { split: { maxUnits: 0 } } }} />
      </EditorValidityContext.Provider>,
    );
    expect(report.mock.calls.filter(([, reason]) => reason !== null)).toEqual([]);
  });
});

describe("LlmDocumentsSection — live keys only", () => {
  it("offers only Off and On demand for Handling (AUTO_EXPAND is not available yet)", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    const values = within(screen.getByTestId("documents-structure"))
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(values).toEqual(["", "OFF", "ON_DEMAND"]);
  });

  it("renders no control for an image key", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    const controls = screen
      .getByTestId("documents-section")
      .querySelectorAll("[data-testid^='documents-field-'], select");
    const testIds = [...controls].map((c) => c.getAttribute("data-testid"));
    expect(testIds.some((id) => id?.includes("images"))).toBe(false);
    expect(testIds).toHaveLength(10);
  });
});

describe("LlmDocumentsSection — server refusals", () => {
  it("shows a refusal next to the field it names", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { sharing: { maxDepth: 9 } } }}
        saveError="Not saved: langchain.task[0].documents.sharing.maxDepth is 9, above the operator bound of 3 (eddi.documents.sharing.max-depth) (HTTP 400)"
      />,
    );
    expect(screen.getByTestId("documents-error-sharing.maxDepth")).toHaveTextContent(
      "langchain.task[0].documents.sharing.maxDepth is 9, above the operator bound of 3 (eddi.documents.sharing.max-depth)",
    );
  });

  it("puts a refusal next to the field it names and no other", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { split: { maxUnitTokens: -5 } } }}
        saveError="Not saved: langchain.task[0].documents.split.maxUnitTokens must not be negative (was -5) (HTTP 400)"
      />,
    );
    expect(screen.getByTestId("documents-error-split.maxUnitTokens")).toBeInTheDocument();
    expect(screen.queryByTestId("documents-error-split.maxUnits")).toBeNull();
  });

  it("ignores another task's refusal", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { structure: "AUTO_EXPAND" } }}
        taskIndex={1}
        saveError="Not saved: langchain.task[0].documents.structure is not available in this version (HTTP 400)"
      />,
    );
    expect(screen.queryByTestId("documents-error-structure")).toBeNull();
  });

  it("shows a refusal of a key it does not render at the top of the section", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { library: { enabled: true } } }}
        saveError="Not saved: langchain.task[0].documents.library.enabled is not available in this version (HTTP 400)"
      />,
    );
    expect(screen.getByTestId("documents-error-library.enabled")).toHaveTextContent(
      "langchain.task[0].documents.library.enabled is not available in this version",
    );
  });

  it("reaches the section from the editor layout's save error", () => {
    const config: LlmConfig = { tasks: [base, { ...base, id: "u", documents: { structure: "AUTO_EXPAND" } }] };
    renderWithProviders(
      <ConfigEditorLayout
        typeName="LLM"
        resourceId="abc"
        data={JSON.stringify(config, null, 2)}
        versions={[{ version: 1 }]}
        currentVersion={1}
        onVersionChange={vi.fn()}
        onSave={vi.fn()}
        saveError="Not saved: langchain.task[1].documents.structure is not available in this version (HTTP 400)"
        renderFormEditor={(parsed, onChange, readOnly) => (
          <LlmEditor data={parsed as LlmConfig} onChange={onChange as (c: LlmConfig) => void} readOnly={readOnly} />
        )}
      />,
    );
    const errors = screen.getAllByTestId("documents-error-structure");
    expect(errors).toHaveLength(1);
    expect(errors[0]).toHaveTextContent("langchain.task[1].documents.structure is not available in this version");
  });
});

describe("LlmEditor — documents and byte-identical saves", () => {
  it("an edit elsewhere leaves every task's documents block exactly as stored", () => {
    const stored: LlmConfig = {
      tasks: [
        {
          ...base,
          documents: { structure: "ON_DEMAND", split: {}, images: { mode: "EMBEDDED" }, sharing: { delegation: true } },
        },
        { ...base, id: "second" },
      ],
    };
    const before = JSON.stringify(stored, null, 2);
    const onChange = vi.fn();
    renderWithProviders(<LlmEditor data={structuredClone(stored)} onChange={onChange} />);
    expect(onChange).not.toHaveBeenCalled();

    const temperature = screen.getAllByTestId("llm-temperature")[0] as HTMLInputElement;
    fireEvent.change(temperature, { target: { value: "0.5" } });
    const saved = onChange.mock.lastCall?.[0] as LlmConfig;
    expect(saved.tasks?.[0]?.documents).toEqual(stored.tasks?.[0]?.documents);
    expect("documents" in (saved.tasks?.[1] ?? {})).toBe(false);
    // Undo the one edit: the document is the stored text again, byte for byte.
    const reverted: LlmConfig = {
      ...saved,
      tasks: saved.tasks?.map((t, i) => (i === 0 ? { ...t, parameters: stored.tasks?.[0]?.parameters } : t)),
    };
    expect(JSON.stringify(reverted, null, 2)).toBe(before);
  });
});
