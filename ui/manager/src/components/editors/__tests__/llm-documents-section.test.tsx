import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { act, fireEvent, screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { LlmDocumentsSection } from "@/components/editors/llm-documents-section";
import { EditorSaveErrorContext } from "@/components/editors/editor-save-error";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { isLiveDocumentsKey } from "@/lib/documents/live-keys";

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
  await user.click(screen.getByTestId("documents-toggle"));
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
      "images.maxPerUnit": "20",
      "images.maxEdgePx": "1568",
      "images.minEdgePx": "48",
    };
    for (const [path, placeholder] of Object.entries(expected)) {
      const input = screen.getByTestId(`documents-field-${path}`);
      expect(input).toHaveValue(null);
      expect(input).toHaveAttribute("placeholder", placeholder);
    }
    expect(screen.getByTestId("documents-split-strategy")).toHaveValue("");
    expect(screen.getByTestId("documents-images-mode")).toHaveValue("");
    expect(screen.getByTestId("documents-unit-form")).toHaveValue("");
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
        images: { mode: "EMBEDDED", maxPerUnit: 4, pageRender: "SCANNED", renderDpi: 150 },
        tables: { image: "ALWAYS" },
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
        images: { mode: "EMBEDDED", maxPerUnit: 4, pageRender: "SCANNED", renderDpi: 150 },
        tables: { image: "ALWAYS" },
        library: { enabled: true },
        split: {},
        sharing: { delegation: true },
      },
    });
  });

  it("shows a stored value it does not offer, and keeps it", async () => {
    const spy = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, documents: { structure: "SOMETHING_LATER" } }} onChangeSpy={spy} />);
    const select = screen.getByTestId("documents-structure");
    expect(select).toHaveValue("SOMETHING_LATER");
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

describe("LlmDocumentsSection — AUTO_EXPAND, form and images", () => {
  it("writes Auto expand and the Blocks form at their own paths", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    await user.selectOptions(screen.getByTestId("documents-structure"), "AUTO_EXPAND");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { structure: "AUTO_EXPAND" } });
    await user.selectOptions(screen.getByTestId("documents-unit-form"), "BLOCKS");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { structure: "AUTO_EXPAND", unitForm: "BLOCKS" } });
    await user.selectOptions(screen.getByTestId("documents-unit-form"), "");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { structure: "AUTO_EXPAND" } });
  });

  it("explains Auto expand next to Handling", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    expect(screen.getByTestId("documents-section")).toHaveTextContent(/Auto expand adds/);
  });

  it("writes the image mode and numbers under images, and drops the block when cleared", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    await user.selectOptions(screen.getByTestId("documents-images-mode"), "EMBEDDED");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { images: { mode: "EMBEDDED" } } });
    await user.type(screen.getByTestId("documents-field-images.maxPerUnit"), "8");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { images: { mode: "EMBEDDED", maxPerUnit: 8 } } });
    await user.clear(screen.getByTestId("documents-field-images.maxPerUnit"));
    await user.selectOptions(screen.getByTestId("documents-images-mode"), "");
    const last = spy.mock.lastCall?.[0] as LlmTask;
    expect(last).toEqual(base);
    expect("documents" in last).toBe(false);
  });

  it("writes minEdgePx 0 — it keeps every image, which differs from the default", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    await user.type(screen.getByTestId("documents-field-images.minEdgePx"), "0");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { images: { minEdgePx: 0 } } });
  });

  it("opens Advanced for a task that already sets an image key", () => {
    renderWithProviders(<Harness initial={{ ...base, documents: { images: { maxEdgePx: 1024 } } }} />);
    expect(screen.getByTestId("documents-field-images.maxEdgePx")).toHaveValue(1024);
  });

  it("reports a negative image number to the layout", () => {
    const report = vi.fn();
    renderWithProviders(
      <EditorValidityContext.Provider value={{ report }}>
        <Harness initial={{ ...base, documents: { images: { maxPerUnit: -2 } } }} />
      </EditorValidityContext.Provider>,
    );
    expect(report).toHaveBeenCalledWith(expect.stringContaining("documents"), expect.stringMatching(/negative/));
  });

  it("shows a refusal of an image key next to it", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { images: { mode: "EMBEDDED" } } }}
        saveError="Not saved: langchain.task[0].documents.images.mode is not available in this version (HTTP 400)"
      />,
    );
    const error = screen.getByTestId("documents-error-images.mode");
    expect(within(screen.getByTestId("documents-images-group")).getByTestId("documents-error-images.mode")).toBe(error);
  });

  it("says that an extracted image is not visible in the same turn", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    expect(screen.getByTestId("documents-images-group")).toHaveTextContent(/does not see them in the same turn/);
  });
});

describe("LlmDocumentsSection — live keys only", () => {
  it("offers Off, On demand and Auto expand for Handling", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    const values = within(screen.getByTestId("documents-structure"))
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(values).toEqual(["", "OFF", "ON_DEMAND", "AUTO_EXPAND"]);
  });

  it("offers Auto and Blocks for Form — the server knows no other value", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    const values = within(screen.getByTestId("documents-unit-form"))
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(values).toEqual(["", "AUTO", "BLOCKS"]);
  });

  it("offers only Embedded for the image mode — absent is the off state", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    const values = within(screen.getByTestId("documents-images-mode"))
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(values).toEqual(["", "EMBEDDED"]);
  });

  it("renders the live image keys, page rendering and tables only once live, and nothing else", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={base} />);
    await open(user);
    await user.click(screen.getByTestId("documents-advanced-toggle"));
    const controls = screen
      .getByTestId("documents-section")
      .querySelectorAll("[data-testid^='documents-field-'], select");
    const testIds = [...controls].map((c) => c.getAttribute("data-testid"));
    expect(testIds).toEqual(
      expect.arrayContaining([
        "documents-images-mode",
        "documents-field-images.maxPerUnit",
        "documents-field-images.maxEdgePx",
        "documents-field-images.minEdgePx",
      ]),
    );
    // Built ahead of their keys and shown since WP-2b.4 appended them to live-keys.ts.
    const pending: Record<string, string> = {
      "images.pageRender": "documents-images-page-render",
      "images.renderDpi": "documents-field-images.renderDpi",
      "tables.image": "documents-tables-image",
    };
    for (const [key, testId] of Object.entries(pending)) {
      expect(testIds.includes(testId), key).toBe(isLiveDocumentsKey(key));
    }
    // Never a control for a key no package has made live.
    expect(testIds.some((id) => /audio|library|embedded|derived|tables\.format/.test(id ?? ""))).toBe(false);
    const livePending = Object.keys(pending).filter((k) => isLiveDocumentsKey(k)).length;
    // 15, and WP-4.6's 11 large-document and summary controls.
    expect(testIds).toHaveLength(26 + livePending);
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
        initial={{ ...base, documents: { index: { rag: "kb" } } }}
        saveError="Not saved: langchain.task[0].documents.index.rag is not available in this version (HTTP 400)"
      />,
    );
    expect(screen.getByTestId("documents-error-index.rag")).toHaveTextContent(
      "langchain.task[0].documents.index.rag is not available in this version",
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

  it("an untouched task that sets every WP-2b.5 key, and keys not live yet, saves byte-identical", async () => {
    const user = userEvent.setup();
    // Odd key order, an empty object and keys the section does not render (yet).
    const stored: LlmConfig = {
      tasks: [
        {
          ...base,
          documents: {
            images: { minEdgePx: 0, renderDpi: 150, mode: "EMBEDDED", pageRender: "SCANNED", maxEdgePx: 1024, maxPerUnit: 7 },
            unitForm: "BLOCKS",
            tables: { image: "LOW_CONFIDENCE" },
            structure: "AUTO_EXPAND",
            split: {},
          },
        },
      ],
    };
    const before = JSON.stringify(stored, null, 2);
    const onChange = vi.fn();
    renderWithProviders(<LlmEditor data={structuredClone(stored)} onChange={onChange} />);
    // Let effects and deferred work settle first, so a write after mount is caught.
    await act(async () => {
      await new Promise((resolve) => setTimeout(resolve, 0));
    });
    // Open everything the author could look at: nothing is written by looking.
    await user.click(screen.getByTestId("llm-group-context-toggle"));
    await open(user);
    for (const toggle of screen.queryAllByTestId("documents-advanced-toggle")) {
      if (toggle.getAttribute("aria-expanded") !== "true") await user.click(toggle);
    }
    expect(screen.getByTestId("documents-unit-form")).toHaveValue("BLOCKS");
    expect(screen.getByTestId("documents-images-mode")).toHaveValue("EMBEDDED");
    expect(screen.getByTestId("documents-field-images.minEdgePx")).toHaveValue(0);
    expect(onChange).not.toHaveBeenCalled();

    const temperature = screen.getAllByTestId("llm-temperature")[0] as HTMLInputElement;
    fireEvent.change(temperature, { target: { value: "0.5" } });
    const saved = onChange.mock.lastCall?.[0] as LlmConfig;
    const reverted: LlmConfig = {
      ...saved,
      tasks: saved.tasks?.map((t) => ({ ...t, parameters: stored.tasks?.[0]?.parameters })),
    };
    expect(JSON.stringify(reverted, null, 2)).toBe(before);
  });
});

describe("LlmDocumentsSection — document library", () => {
  async function openLibrary(user: ReturnType<typeof userEvent.setup>) {
    await open(user);
    await user.click(screen.getByTestId("documents-library-toggle"));
  }

  it("writes only the library keys that were set, each at its own path", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await openLibrary(user);
    expect(spy).not.toHaveBeenCalled();
    expect(screen.getByTestId("documents-library-enabled")).toHaveValue("");
    expect(screen.getByTestId("documents-field-library.maxCardsRecalled")).toHaveAttribute("placeholder", "5");
    expect(screen.getByTestId("documents-field-library.retentionDays")).toHaveAttribute("placeholder", "365");

    await user.selectOptions(screen.getByTestId("documents-library-enabled"), "true");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { library: { enabled: true } } });
    await user.selectOptions(screen.getByTestId("documents-library-promote"), "NEVER");
    await user.selectOptions(screen.getByTestId("documents-library-memory-card"), "false");
    fireEvent.change(screen.getByTestId("documents-field-library.maxCardsRecalled"), { target: { value: "0" } });
    fireEvent.change(screen.getByTestId("documents-field-library.retentionDays"), { target: { value: "30" } });
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { library: { enabled: true, promote: "NEVER", memoryCard: false, maxCardsRecalled: 0, retentionDays: 30 } },
    });
  });

  it("writes the checked scopes, and drops the key once none is checked", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={base} onChangeSpy={spy} />);
    await openLibrary(user);
    await user.click(screen.getByTestId("documents-library-scope-global"));
    await user.click(screen.getByTestId("documents-library-scope-self"));
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { library: { scopes: ["self", "global"] } } });
    await user.click(screen.getByTestId("documents-library-scope-global"));
    await user.click(screen.getByTestId("documents-library-scope-self"));
    expect(spy).toHaveBeenLastCalledWith(base);
  });

  it("offers the deployment's teams and an explicit list, even an empty one, as two choices", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={{ ...base }} onChangeSpy={spy} />);
    await openLibrary(user);
    const mode = screen.getByTestId("documents-library-teams-mode");
    expect(mode).toHaveValue("");
    await user.selectOptions(mode, "listed");
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { library: { teams: [] } } });
    expect(mode).toHaveValue("listed");
    await user.selectOptions(mode, "");
    expect(spy).toHaveBeenLastCalledWith(base);
  });

  it("adds and removes teams, and warns when the team scope has none", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    renderWithProviders(<Harness initial={{ ...base, documents: { library: { scopes: ["team"] } } }} onChangeSpy={spy} />);
    expect(screen.getByTestId("documents-library-no-team")).toBeInTheDocument();
    await user.type(screen.getByTestId("documents-library-team-input"), "team:acme/eng{Enter}");
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { library: { scopes: ["team"], teams: ["team:acme/eng"] } },
    });
    expect(screen.queryByTestId("documents-library-no-team")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("documents-library-team-remove-team:acme/eng"));
    // Removing the last team is "no team", not "whatever the deployment names".
    expect(spy).toHaveBeenLastCalledWith({ ...base, documents: { library: { scopes: ["team"], teams: [] } } });
  });

  it("opens a stored block, and keeps a value and a key it does not know", async () => {
    const user = userEvent.setup();
    const spy = vi.fn();
    const library = { promote: "LATER", scopes: ["self", "company"], somethingNew: 1 } as Record<string, unknown>;
    renderWithProviders(<Harness initial={{ ...base, documents: { library } } as LlmTask} onChangeSpy={spy} />);
    expect(screen.getByTestId("documents-library-promote")).toHaveValue("LATER");
    expect(screen.getByTestId("documents-library-scope-company")).toBeChecked();
    await user.click(screen.getByTestId("documents-library-scope-self"));
    expect(spy).toHaveBeenLastCalledWith({
      ...base,
      documents: { library: { promote: "LATER", scopes: ["company"], somethingNew: 1 } },
    });
  });

  it("shows the server's refusal beside the library field it names", () => {
    renderWithProviders(
      <Harness
        initial={{ ...base, documents: { structure: "ON_DEMAND" } }}
        saveError="Not saved: langchain.task[0].documents.library.retentionDays is 900, above the operator bound of 730 (HTTP 400)"
      />,
    );
    const group = screen.getByTestId("documents-library");
    expect(within(group).getByTestId("documents-error-library.retentionDays")).toHaveTextContent("above the operator bound of 730");
  });
});
