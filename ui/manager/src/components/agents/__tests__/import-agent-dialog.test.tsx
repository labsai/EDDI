import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { ImportAgentDialog } from "@/components/agents/import-agent-dialog";

// vi.hoisted ensures these are available when vi.mock factory runs
const { mockImportMutate, mockPreviewMutate, mockMergeMutate } = vi.hoisted(
  () => ({
    mockImportMutate: vi.fn(),
    mockPreviewMutate: vi.fn(),
    mockMergeMutate: vi.fn(),
  })
);

vi.mock("@/hooks/use-backup", () => ({
  useImportAgent: () => ({
    mutate: mockImportMutate,
    isPending: false,
  }),
  usePreviewImport: () => ({
    mutate: mockPreviewMutate,
    isPending: false,
  }),
  useImportAgentMerge: () => ({
    mutate: mockMergeMutate,
    isPending: false,
  }),
  usePreviewUpgrade: () => ({
    mutate: vi.fn(),
    isPending: false,
  }),
  useImportUpgrade: () => ({
    mutate: vi.fn(),
    isPending: false,
  }),
  usePreviewSync: () => ({
    mutate: vi.fn(),
    isPending: false,
  }),
  useExecuteSync: () => ({
    mutate: vi.fn(),
    isPending: false,
  }),
  useListRemoteAgents: () => ({
    mutate: vi.fn(),
    isPending: false,
  }),
}));

function renderDialog(
  props?: Partial<{
    open: boolean;
    onClose: () => void;
    onSuccess: () => void;
  }>
) {
  const defaultProps = {
    open: true,
    onClose: vi.fn(),
    onSuccess: vi.fn(),
    ...props,
  };
  return {
    ...renderWithProviders(<ImportAgentDialog {...defaultProps} />),
    ...defaultProps,
  };
}

async function uploadFile(user: ReturnType<typeof userEvent.setup>) {
  const fileInput = screen.getByTestId("import-file-input");
  await user.upload(
    fileInput,
    new File(["zip"], "agent.zip", { type: "application/zip" })
  );
}

const PREVIEW_RESPONSE = {
  sourceAgentId: "origin-agent-1",
  sourceAgentName: "Weather Agent",
  targetAgentId: null,
  targetAgentName: null,
  resources: [
    { sourceId: "o1", resourceType: "agent", name: "WAgent Config", action: "UPDATE", targetId: "b1", targetVersion: 1, matchStrategy: null, sourceContent: null, targetContent: null, workflowIndex: 0 },
    { sourceId: "o2", resourceType: "workflow", name: "Main Pkg", action: "UPDATE", targetId: "p1", targetVersion: 1, matchStrategy: null, sourceContent: null, targetContent: null, workflowIndex: 0 },
    { sourceId: "o3", resourceType: "behavior", name: "Greeting Rules", action: "CREATE", targetId: null, targetVersion: null, matchStrategy: null, sourceContent: null, targetContent: null, workflowIndex: 0 },
  ],
};

/** What EDDI says when it wrote `signInterAgentMessages` off (X-Agent-Signing-Turned-Off). */
const SIGNING_OFF =
  "signInterAgentMessages was turned off: the imported agent is new and has no signing key yet.";

async function navigateToPreview(user: ReturnType<typeof userEvent.setup>) {
  await uploadFile(user);
  mockPreviewMutate.mockImplementation(
    (_file: File, opts: { onSuccess?: (data: unknown) => void }) => {
      opts.onSuccess?.(PREVIEW_RESPONSE);
    }
  );
  await user.click(screen.getByTestId("strategy-merge"));
  await user.click(screen.getByTestId("import-confirm-strategy"));
}

beforeEach(() => {
  mockImportMutate.mockReset();
  mockPreviewMutate.mockReset();
  mockMergeMutate.mockReset();
});

describe("ImportAgentDialog", () => {
  // --- Rendering ---

  it("renders nothing when closed", () => {
    renderDialog({ open: false });
    expect(screen.queryByTestId("import-agent-dialog")).not.toBeInTheDocument();
  });

  it("renders upload drop zone when open", () => {
    renderDialog();
    expect(screen.getByTestId("import-agent-dialog")).toBeInTheDocument();
    expect(screen.getByTestId("import-drop-zone")).toBeInTheDocument();
  });

  // --- Upload step ---

  it("transitions to strategy step after file selection", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    expect(screen.getByTestId("strategy-create")).toBeInTheDocument();
    expect(screen.getByTestId("strategy-merge")).toBeInTheDocument();
  });

  it("shows file name and size", async () => {
    renderDialog();
    const user = userEvent.setup();
    const fileInput = screen.getByTestId("import-file-input");
    await user.upload(
      fileInput,
      new File(["x".repeat(2048)], "my-agent-export.zip", { type: "application/zip" })
    );
    expect(screen.getByText("my-agent-export.zip")).toBeInTheDocument();
    expect(screen.getByText("2.0 KB")).toBeInTheDocument();
  });

  // --- Strategy step ---

  it("create strategy is selected by default", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    const radio = screen.getByTestId("strategy-create").querySelector("input[type='radio']") as HTMLInputElement;
    expect(radio.checked).toBe(true);
  });

  it("can switch to merge strategy", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    await user.click(screen.getByTestId("strategy-merge"));
    const radio = screen.getByTestId("strategy-merge").querySelector("input[type='radio']") as HTMLInputElement;
    expect(radio.checked).toBe(true);
  });

  it("Import Now calls import mutation", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    await user.click(screen.getByTestId("import-confirm-strategy"));

    expect(mockImportMutate).toHaveBeenCalledTimes(1);
    expect(mockImportMutate.mock.calls[0]![0].name).toBe("agent.zip");
  });

  it("create import calls onSuccess on completion", async () => {
    const { onSuccess } = renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);

    mockImportMutate.mockImplementation(
      (_file: File, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "/agentstore/agents/new-1?version=1", signingTurnedOff: null, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-strategy"));
    expect(onSuccess).toHaveBeenCalled();
    expect(screen.queryByTestId("import-outcome")).not.toBeInTheDocument();
  });

  // An archive with signing on lands with it off (the new agent has no key yet),
  // and the response header is the only place that is said. Closing on success
  // hid it, so the agent ran unsigned behind a plain success.
  it("stays open after a create import that turned signing off, and says why", async () => {
    const { onClose, onSuccess } = renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);

    mockImportMutate.mockImplementation(
      (_file: File, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "/agentstore/agents/new-1?version=1", signingTurnedOff: SIGNING_OFF, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-strategy"));

    expect(onSuccess).toHaveBeenCalled();
    expect(screen.getByTestId("result-warnings")).toHaveTextContent(SIGNING_OFF);
    expect(onClose).not.toHaveBeenCalled();
  });

  // What the import dropped, or wrote although it cannot work (an unknown LLM
  // provider, say), comes back in the 201's body; closing on success hid it.
  it("stays open after a create import that answered with findings, and lists them", async () => {
    const { onClose } = renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    const finding = "LLM configuration: tasks[0].type 'acme' is not a known LLM provider";

    mockImportMutate.mockImplementation(
      (_file: File, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "/agentstore/agents/new-1?version=1", signingTurnedOff: null, warnings: [finding] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-strategy"));

    expect(screen.getByTestId("result-warnings")).toHaveTextContent(finding);
    expect(onClose).not.toHaveBeenCalled();
  });

  // --- Preview step ---

  it("Preview Changes calls preview mutation", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    await user.click(screen.getByTestId("strategy-merge"));
    await user.click(screen.getByTestId("import-confirm-strategy"));

    expect(mockPreviewMutate).toHaveBeenCalledTimes(1);
    expect(mockPreviewMutate.mock.calls[0]![0]).toBeInstanceOf(File);
  });

  it("preview renders resource table", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    // Agent name header
    expect(screen.getByText("Weather Agent")).toBeInTheDocument();

    // Table has rows with resource names
    expect(screen.getByText("Main Pkg")).toBeInTheDocument();
    expect(screen.getByText("Greeting Rules")).toBeInTheDocument();

    // Action badges: 2 updates + 1 new
    expect(screen.getAllByText("Update").length).toBe(2);
    expect(screen.getAllByText("New").length).toBe(1);

    // Merge button visible
    expect(screen.getByTestId("import-confirm-merge")).toBeInTheDocument();
  });

  it("preview has checkboxes, all checked by default", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    // The compatible-version choice is a checkbox too, and unticked by default:
    // it is not part of the selection.
    const compatible = screen.getByTestId("import-compatibility-checkbox");
    expect(compatible).not.toBeChecked();
    const checkboxes = screen.getAllByRole("checkbox").filter((cb) => cb !== compatible);
    expect(checkboxes.length).toBe(4); // 3 resources + 1 select-all
    checkboxes.forEach((cb) => expect(cb).toBeChecked());
  });

  it("unchecking a checkbox updates selection", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    const checkboxes = screen.getAllByRole("checkbox");
    await user.click(checkboxes[1]!); // first resource row
    expect(checkboxes[1]!).not.toBeChecked();
  });

  it("merge confirm calls merge mutation with selected IDs and triggers onSuccess", async () => {
    const { onSuccess } = renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    // The mock resolves with what the real function resolves with. It used to
    // call `onSuccess()` bare, which no longer describes the contract: the merge
    // now reports how many of the archive's schedules the selection left out.
    mockMergeMutate.mockImplementation(
      (_args: unknown, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "", schedulesSkipped: null, signingTurnedOff: null, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(mockMergeMutate).toHaveBeenCalledTimes(1);
    const args = mockMergeMutate.mock.calls[0]![0];
    expect(args.file).toBeInstanceOf(File);
    expect(args.selectedSourceIds).toEqual(expect.arrayContaining(["o1", "o2", "o3"]));
    expect(onSuccess).toHaveBeenCalled();
  });

  // --- Declaring the promotion compatible ---

  it("a merge is breaking unless the operator ticks compatible", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(mockMergeMutate.mock.calls[0]![0].compatible).toBe(false);
  });

  it("a ticked compatible reaches the merge", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    await user.click(screen.getByTestId("import-compatibility-checkbox"));
    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(mockMergeMutate.mock.calls[0]![0].compatible).toBe(true);
  });

  it("a new preview needs a new compatible declaration", async () => {
    renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    await user.click(screen.getByTestId("import-compatibility-checkbox"));
    expect(screen.getByTestId("import-compatibility-checkbox")).toBeChecked();

    // Back and preview again: the tick was a judgement about the previous change.
    await user.click(screen.getByText("Back"));
    await user.click(screen.getByTestId("import-confirm-strategy"));

    expect(screen.getByTestId("import-compatibility-checkbox")).not.toBeChecked();
  });

  // --- Partial outcomes ---
  //
  // Upgrade and sync answer 201 wrote-something, 200 already-identical and 207
  // some-resources-failed, all inside the 2xx range. The dialog used to close
  // on every one of them, so a half-applied sync looked exactly like a clean
  // one and the list of what was left behind went nowhere.

  it("stays open and names the resources a partial import could not write", async () => {
    const { onClose } = renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    mockMergeMutate.mockImplementation(
      (_args: unknown, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "", schedulesSkipped: 2, signingTurnedOff: null, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(screen.getByTestId("import-outcome")).toBeInTheDocument();
    expect(screen.getByTestId("import-schedules-skipped")).toHaveTextContent("2");
    expect(onClose).not.toHaveBeenCalled();
  });

  it("stays open after a merge that turned signing off, and says why", async () => {
    const { onClose } = renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    mockMergeMutate.mockImplementation(
      (_args: unknown, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "", schedulesSkipped: null, signingTurnedOff: SIGNING_OFF, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(screen.getByTestId("result-warnings")).toHaveTextContent(SIGNING_OFF);
    expect(screen.queryByTestId("import-schedules-skipped")).not.toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
  });

  it("closes on a clean import, as it always did", async () => {
    // The other half of the pin: a dialog that always stopped on the outcome
    // step would satisfy the test above while making every import two clicks.
    const { onClose } = renderDialog();
    const user = userEvent.setup();
    await navigateToPreview(user);

    mockMergeMutate.mockImplementation(
      (_args: unknown, opts: { onSuccess?: (r: unknown) => void }) => {
        opts.onSuccess?.({ location: "", schedulesSkipped: null, signingTurnedOff: null, warnings: [] });
      }
    );
    await user.click(screen.getByTestId("import-confirm-merge"));

    expect(screen.queryByTestId("import-outcome")).not.toBeInTheDocument();
    expect(onClose).toHaveBeenCalled();
  });

  // --- Navigation ---

  it("back button returns to upload", async () => {
    renderDialog();
    const user = userEvent.setup();
    await uploadFile(user);
    await user.click(screen.getByText("Back"));
    expect(screen.getByTestId("import-drop-zone")).toBeInTheDocument();
  });

  it("X button calls onClose", async () => {
    const { onClose } = renderDialog();
    const user = userEvent.setup();
    const btn = screen.getByTestId("import-agent-dialog").querySelector("button");
    if (btn) {
      await user.click(btn);
      expect(onClose).toHaveBeenCalled();
    }
  });
});
