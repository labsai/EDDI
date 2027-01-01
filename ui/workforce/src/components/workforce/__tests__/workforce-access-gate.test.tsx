import { afterEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderAs } from "@eddi/app-kit/test/test-utils";
import { pageNavigation } from "@eddi/app-kit/lib/app-paths";
import { WorkforceAccessGate } from "@/components/workforce/workforce-access-gate";

/**
 * Workforce reads /catalog/*, which admits admin, editor and user. The shipped
 * realm's `viewer` (eddi-viewer alone) opened /workforce and met "Couldn't load
 * your workspace", which no retry could fix.
 */
describe("WorkforceAccessGate", () => {
  afterEach(() => vi.restoreAllMocks());

  const page = <WorkforceAccessGate><div data-testid="workforce-page" /></WorkforceAccessGate>;

  it("sends a dedicated eddi-viewer to the Manager screen its role is for", async () => {
    const replace = vi.spyOn(pageNavigation, "replace").mockImplementation(() => {});
    renderAs(["eddi-viewer", "offline_access"], "/workforce", [["/workforce", page]]);
    expect(screen.queryByTestId("workforce-page")).not.toBeInTheDocument();
    await waitFor(() => expect(replace).toHaveBeenCalledWith("/manage/coordinator"));
  });

  it("sends a dedicated eddi-approver to the approvals inbox", async () => {
    const replace = vi.spyOn(pageNavigation, "replace").mockImplementation(() => {});
    renderAs(["eddi-approver"], "/workforce", [["/workforce", page]]);
    await waitFor(() => expect(replace).toHaveBeenCalledWith("/manage/approvals"));
  });

  it("lets in an eddi-user, and a viewer who also holds eddi-user", () => {
    renderAs(["eddi-viewer", "eddi-user"], "/workforce", [["/workforce", page]]);
    expect(screen.getByTestId("workforce-page")).toBeInTheDocument();
  });
});
