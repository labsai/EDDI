import { describe, it, expect, vi, afterEach } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { toast } from "sonner";
import { userEvent } from "@eddi/app-kit/test/test-utils";
import { GrantRequiredDialogHost } from "@eddi/app-kit/components/secrets/grant-required-host";
import { requestGrantDecision, type GrantRequest } from "@eddi/app-kit/hooks/use-deploy-with-grants";

const DIALOG = "@eddi/app-kit/components/secrets/grant-required-dialog";

const ask = (agentName: string): GrantRequest => ({
  agentId: agentName,
  agentName,
  version: 1,
  environment: "production",
  enforcement: "WARN",
  source: "preflight",
  issues: [],
});

function mount() {
  return render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <GrantRequiredDialogHost />
    </QueryClientProvider>,
  );
}

afterEach(() => {
  vi.doUnmock(DIALOG);
  vi.restoreAllMocks();
});

describe("GrantRequiredDialogHost — the dialog is fetched at the first question", () => {
  // First: a module that once loaded stays loaded for the rest of the file.
  it("answers cancel and says so when the dialog cannot be fetched", async () => {
    vi.doMock(DIALOG, () => {
      throw new Error("Failed to fetch dynamically imported module");
    });
    const error = vi.spyOn(toast, "error");
    mount();
    let decision: Promise<unknown> | undefined;
    act(() => void (decision = requestGrantDecision(ask("alpha"))));
    await expect(decision).resolves.toBe("cancel");
    expect(error).toHaveBeenCalledTimes(1);
    expect(screen.queryByTestId("grant-required-dialog")).not.toBeInTheDocument();
  });

  it("keeps a question asked before the dialog is there, and shows only the newest, once", async () => {
    let arrive = () => {};
    const gate = new Promise<void>((resolve) => (arrive = resolve));
    vi.doMock(DIALOG, async (original) => {
      await gate;
      return await original();
    });
    mount();
    let first: Promise<unknown> | undefined;
    let second: Promise<unknown> | undefined;
    act(() => void (first = requestGrantDecision(ask("alpha"))));
    act(() => void (second = requestGrantDecision(ask("beta"))));
    await expect(first).resolves.toBe("cancel");
    expect(screen.queryByTestId("grant-required-dialog")).not.toBeInTheDocument();

    await act(async () => arrive());
    const dialog = await screen.findByTestId("grant-required-dialog");
    expect(screen.getAllByTestId("grant-required-dialog")).toHaveLength(1);
    await waitFor(() => expect(dialog).toContainElement(document.activeElement as HTMLElement));
    await userEvent.click(screen.getByTestId("grant-required-cancel"));
    await expect(second).resolves.toBe("cancel");
    expect(screen.queryByTestId("grant-required-dialog")).not.toBeInTheDocument();
  });
});
