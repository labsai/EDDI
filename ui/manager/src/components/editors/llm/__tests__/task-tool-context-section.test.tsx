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
  const expand = (user: ReturnType<typeof userEvent.setup>) =>
    user.click(screen.getByRole("button", { name: /Tool Context/ }));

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
    expect(screen.getByLabelText("Earlier turns shown")).toBe(screen.getByTestId("tool-context-max-turns"));
    expect(screen.getByLabelText("Token budget")).toBe(screen.getByTestId("tool-context-max-tokens"));
    expect(screen.getByLabelText("Most pinned calls")).toBe(screen.getByTestId("tool-context-max-pinned"));
    expect(screen.getByLabelText("Characters per result")).toBe(screen.getByTestId("tool-context-max-chars"));
    expect(screen.getByLabelText("Items per array")).toBeInTheDocument();
    expect(screen.getByLabelText("Characters per value")).toBe(screen.getByTestId("tool-context-max-string-chars"));
    expect(screen.getByLabelText("Nesting depth")).toBeInTheDocument();
  });

  it("is read-only when asked", () => {
    renderWithProviders(<TaskToolContextSection task={taskWithToolContext} onChange={onChange} readOnly />);
    expect(screen.getByTestId("tool-context-enable")).toBeDisabled();
  });
});
