import { describe, it, expect, vi, beforeEach } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { TaskToolApprovalsSection } from "@/components/editors/llm/task-tool-approvals-section";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

const toastError = vi.fn();
vi.mock("sonner", () => ({
  toast: { error: (...args: unknown[]) => toastError(...args), success: vi.fn(), warning: vi.fn() },
}));

// A Monaco stand-in that reports edits, so the JSON tab can be made invalid.
vi.mock("@monaco-editor/react", () => ({
  default: ({ value, onChange }: { value: string; onChange?: (v: string) => void }) => (
    <textarea
      data-testid="mock-monaco"
      value={value}
      onChange={(e) => onChange?.(e.target.value)}
    />
  ),
}));

const props = {
  typeName: "Behavior Rules",
  resourceId: "abc-123",
  data: JSON.stringify({ a: 1 }, null, 2),
  versions: [{ version: 1 }, { version: 2 }],
  currentVersion: 2,
  onVersionChange: vi.fn(),
  onSave: vi.fn(),
};

describe("ConfigEditorLayout — save feedback", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  // A per-task tool-approval timeout that is not ISO-8601 is kept out of the
  // task, so saving then would store a different timeout from the one the
  // field shows: the save is refused until the field holds a valid value.
  it("refuses a save while a form field holds a value that cannot be saved, and saves once it is valid", async () => {
    const onSave = vi.fn();
    const user = userEvent.setup();
    const task = {
      id: "task1",
      type: "openai",
      actions: ["*"],
      parameters: {},
      toolApprovals: { requireApproval: ["web_search"], timeoutPolicy: "AUTO_APPROVE", approvalTimeout: "PT15M" },
    } as unknown as LlmTask;
    renderWithProviders(
      <ConfigEditorLayout
        {...props}
        data={JSON.stringify({ task }, null, 2)}
        onSave={onSave}
        renderFormEditor={(parsed, onChange) => {
          const doc = parsed as { task: LlmTask };
          return <TaskToolApprovalsSection task={doc.task} onChange={(next) => onChange({ ...doc, task: next })} />;
        }}
      />,
    );
    const timeout = await screen.findByTestId("task-tool-approval-timeout");
    // A valid edit first, so there is something to save.
    fireEvent.change(timeout, { target: { value: "PT30M" } });
    fireEvent.blur(timeout);
    // What a designer types for "a day": not ISO-8601, so it never reaches the task.
    fireEvent.change(timeout, { target: { value: "24h" } });
    fireEvent.blur(timeout);

    // Save is held, with the reason next to it, and the shortcut does not save either.
    await waitFor(() => expect(screen.getByTestId("save-btn")).toBeDisabled());
    expect(screen.getByText(/Fix the tool approval field marked in red/)).toBeInTheDocument();
    fireEvent.keyDown(timeout, { key: "s", ctrlKey: true });
    await new Promise((r) => setTimeout(r, 20));
    expect(onSave).not.toHaveBeenCalled();

    fireEvent.change(timeout, { target: { value: "PT24H" } });
    fireEvent.blur(timeout);
    await user.click(screen.getByTestId("save-btn"));
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    expect(JSON.parse(onSave.mock.calls[0]![0] as string).task.toolApprovals).toMatchObject({
      approvalTimeout: "PT24H",
      timeoutPolicy: "AUTO_APPROVE",
    });
  });

  it("refuses an invalid-JSON save out loud and moves to the JSON tab", async () => {
    const onSave = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(
      <ConfigEditorLayout
        {...props}
        onSave={onSave}
        renderFormEditor={(parsed, onChange) => (
          <button
            data-testid="make-change"
            onClick={() => onChange({ ...(parsed as object), b: 2 })}
          >
            change
          </button>
        )}
      />,
    );
    // Dirty through the form, then break the JSON in the JSON tab.
    await user.click(screen.getByTestId("make-change"));
    await user.click(screen.getByTestId("tab-json"));
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: "{ nope" } });
    // Back on the form tab, where the broken JSON used to be invisible.
    await user.click(screen.getByTestId("tab-form"));
    expect(screen.getByTestId("form-view")).toBeInTheDocument();

    await user.click(screen.getByTestId("save-btn"));

    expect(onSave).not.toHaveBeenCalled();
    expect(toastError).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId("json-view")).toBeInTheDocument();
    expect(screen.getByTestId("save-invalid-json")).toBeInTheDocument();
  });

  it("refuses an invalid-JSON Save & Test the same way", async () => {
    const onSaveAndDeploy = vi.fn();
    renderWithProviders(
      <ConfigEditorLayout {...props} onSaveAndDeploy={onSaveAndDeploy} />,
    );
    // No form editor, so the JSON tab is already showing.
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: "{ nope" } });
    await userEvent.setup().click(screen.getByTestId("save-test-btn"));
    expect(onSaveAndDeploy).not.toHaveBeenCalled();
    expect(toastError).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId("save-invalid-json")).toBeInTheDocument();
  });

  it("clears the parse error once the JSON is edited again", async () => {
    renderWithProviders(<ConfigEditorLayout {...props} />);
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: "{ nope" } });
    await userEvent.setup().click(screen.getByTestId("save-btn"));
    expect(screen.getByTestId("save-invalid-json")).toBeInTheDocument();
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: '{"a": 2}' } });
    expect(screen.queryByTestId("save-invalid-json")).not.toBeInTheDocument();
  });

  it("hides the stale 'saved' tick as soon as there are unsaved edits again", () => {
    renderWithProviders(
      <ConfigEditorLayout {...props} saveSuccess />,
    );
    expect(screen.getByTestId("save-success")).toBeInTheDocument();
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: '{"a": 3}' } });
    expect(screen.getByTestId("dirty-indicator")).toBeInTheDocument();
    expect(screen.queryByTestId("save-success")).not.toBeInTheDocument();
  });

  it("explains why the version picker is locked while dirty", () => {
    const { container } = renderWithProviders(<ConfigEditorLayout {...props} />);
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: '{"a": 3}' } });
    expect(screen.getByTestId("version-picker")).toBeDisabled();
    expect(container.querySelector("[title]")).not.toBeNull();
  });

  // The save runs one task after the key, once a field that commits on blur has
  // committed (commitFocusedField), so each check waits for it.
  it("saves on Ctrl+S and on Cmd+S, only when there is something to save", async () => {
    const onSave = vi.fn();
    renderWithProviders(<ConfigEditorLayout {...props} onSave={onSave} />);
    fireEvent.keyDown(screen.getByTestId("config-editor-layout"), { key: "s", ctrlKey: true });
    await new Promise((r) => setTimeout(r, 20));
    expect(onSave).not.toHaveBeenCalled(); // clean

    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: '{"a": 3}' } });
    fireEvent.keyDown(screen.getByTestId("config-editor-layout"), { key: "s", ctrlKey: true });
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    expect(onSave).toHaveBeenCalledWith('{"a": 3}');

    fireEvent.keyDown(screen.getByTestId("config-editor-layout"), { key: "s", metaKey: true });
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(2));
  });

  it("ignores Ctrl+S that does not come from inside this editor", async () => {
    const onSave = vi.fn();
    renderWithProviders(<ConfigEditorLayout {...props} onSave={onSave} />);
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: '{"a": 3}' } });
    fireEvent.keyDown(document.body, { key: "s", ctrlKey: true });
    await new Promise((r) => setTimeout(r, 20));
    expect(onSave).not.toHaveBeenCalled();
  });

  it("does not save on Ctrl+S in read-only mode", () => {
    const onSave = vi.fn();
    renderWithProviders(<ConfigEditorLayout {...props} onSave={onSave} readOnly />);
    fireEvent.keyDown(screen.getByTestId("config-editor-layout"), { key: "s", ctrlKey: true });
    expect(onSave).not.toHaveBeenCalled();
  });
});
