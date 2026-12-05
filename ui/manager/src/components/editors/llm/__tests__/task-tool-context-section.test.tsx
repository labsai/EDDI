import { useState } from "react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { TaskToolContextSection } from "@/components/editors/llm/task-tool-context-section";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

const plainTask: LlmTask = { type: "openai", actions: [], parameters: {} };

// The shape the backend stores (LlmConfiguration.Task.toolContext).
const taskWithToolContext: LlmTask = {
  type: "openai",
  actions: [],
  parameters: {},
  toolContext: {
    maxTurns: 6,
    maxTokens: 1500,
    exclude: ["discover_tools"],
    pin: ["http.post:*", "http.delete:*"],
    result: { maxChars: 600 },
  },
};

/** The editor holds the task in state, as LlmEditor does. */
function Harness({ initial, onChange }: { initial: LlmTask; onChange: (task: LlmTask) => void }) {
  const [task, setTask] = useState(initial);
  return (
    <TaskToolContextSection
      task={task}
      onChange={(next) => {
        setTask(next);
        onChange(next);
      }}
    />
  );
}

describe("TaskToolContextSection", () => {
  const onChange = vi.fn();

  beforeEach(() => {
    vi.clearAllMocks();
  });

  // A task without toolContext starts collapsed.
  const expand = (user: ReturnType<typeof userEvent.setup>) => user.click(screen.getByTestId("tool-context-toggle"));

  it("is off for a task without toolContext and shows no fields", async () => {
    const user = userEvent.setup();
    renderWithProviders(<TaskToolContextSection task={plainTask} onChange={onChange} />);
    await expand(user);
    expect(screen.getByTestId("tool-context-enable")).not.toBeChecked();
    expect(screen.queryByTestId("tool-context-max-turns")).not.toBeInTheDocument();
  });

  it("enabling adds a toolContext object", async () => {
    const user = userEvent.setup();
    renderWithProviders(<TaskToolContextSection task={plainTask} onChange={onChange} />);
    await expand(user);
    await user.click(screen.getByTestId("tool-context-enable"));
    expect(onChange).toHaveBeenLastCalledWith(expect.objectContaining({ toolContext: { enabled: true } }));
  });

  it("disabling keeps the settings (enabled: false); enabling again restores them", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={taskWithToolContext} onChange={onChange} />);
    await user.click(screen.getByTestId("tool-context-enable"));
    expect(onChange.mock.lastCall?.[0].toolContext).toEqual({ ...taskWithToolContext.toolContext, enabled: false });

    await user.click(screen.getByTestId("tool-context-enable"));
    expect(onChange.mock.lastCall?.[0].toolContext).toEqual({ ...taskWithToolContext.toolContext, enabled: true });
  });

  it("the number fields carry the backend's limits", () => {
    renderWithProviders(<TaskToolContextSection task={taskWithToolContext} onChange={onChange} />);
    expect(screen.getByTestId("tool-context-max-turns")).toHaveAttribute("min", "1");
    expect(screen.getByTestId("tool-context-max-turns")).toHaveAttribute("max", "50");
    expect(screen.getByTestId("tool-context-max-tokens")).toHaveAttribute("min", "100");
    expect(screen.getByTestId("tool-context-max-pinned")).toHaveAttribute("min", "0");
    expect(screen.getByTestId("tool-context-max-string-chars")).toHaveAttribute("min", "8");
  });

  it("shows the stored values and edits a number in place", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={taskWithToolContext} onChange={onChange} />);
    expect(screen.getByTestId("tool-context-enable")).toBeChecked();
    expect(screen.getByTestId("tool-context-max-turns")).toHaveValue(6);
    expect(screen.getByTestId("tool-context-max-chars")).toHaveValue(600);

    await user.clear(screen.getByTestId("tool-context-max-turns"));
    await user.type(screen.getByTestId("tool-context-max-turns"), "3");
    expect(onChange).toHaveBeenLastCalledWith(
      expect.objectContaining({
        toolContext: expect.objectContaining({ maxTurns: 3, pin: ["http.post:*", "http.delete:*"] }),
      }),
    );
  });

  it("enabled: false reads as off", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskToolContextSection task={{ ...plainTask, toolContext: { enabled: false } }} onChange={onChange} />,
    );
    await expand(user);
    expect(screen.getByTestId("tool-context-enable")).not.toBeChecked();
  });

  it.each([false, true])("every number field has an accessible name (readOnly: %s)", (readOnly) => {
    renderWithProviders(<TaskToolContextSection task={taskWithToolContext} onChange={onChange} readOnly={readOnly} />);
    for (const id of [
      "tool-context-max-turns",
      "tool-context-max-tokens",
      "tool-context-max-pinned",
      "tool-context-max-chars",
      "tool-context-max-array-items",
      "tool-context-max-string-chars",
      "tool-context-max-depth",
    ]) {
      expect(screen.getByTestId(id)).toHaveAccessibleName();
    }
  });

  it("the save shortcut takes a half-typed pattern along, then reaches the editor's save", async () => {
    const user = userEvent.setup();
    const shortcuts: KeyboardEvent[] = [];
    const onWindowKeyDown = (e: KeyboardEvent) => shortcuts.push(e);
    window.addEventListener("keydown", onWindowKeyDown);
    try {
      renderWithProviders(<Harness initial={taskWithToolContext} onChange={onChange} />);
      await user.type(screen.getByTestId("tool-context-exclude-input"), "get_private");
      await user.keyboard("{Control>}s{/Control}");

      expect(onChange.mock.lastCall?.[0].toolContext.exclude).toEqual(["discover_tools", "get_private"]);
      expect(screen.getByTestId("tool-context-exclude-input")).toHaveValue("");
      // Held back while the pattern was committed, then sent again for the editor.
      await vi.waitFor(() => expect(shortcuts.filter((e) => e.ctrlKey && e.key.toLowerCase() === "s")).toHaveLength(1));
    } finally {
      window.removeEventListener("keydown", onWindowKeyDown);
    }
  });

  it("the save shortcut with nothing half-typed passes straight through", async () => {
    const user = userEvent.setup();
    const shortcuts: KeyboardEvent[] = [];
    const onWindowKeyDown = (e: KeyboardEvent) => shortcuts.push(e);
    window.addEventListener("keydown", onWindowKeyDown);
    try {
      renderWithProviders(<Harness initial={taskWithToolContext} onChange={onChange} />);
      await user.click(screen.getByTestId("tool-context-exclude-input"));
      await user.keyboard("{Control>}s{/Control}");
      expect(onChange).not.toHaveBeenCalled();
      expect(shortcuts.filter((e) => e.ctrlKey && e.key.toLowerCase() === "s")).toHaveLength(1);
    } finally {
      window.removeEventListener("keydown", onWindowKeyDown);
    }
  });

  it("is read-only when asked", () => {
    renderWithProviders(<TaskToolContextSection task={taskWithToolContext} onChange={onChange} readOnly />);
    expect(screen.getByTestId("tool-context-enable")).toBeDisabled();
  });
});
