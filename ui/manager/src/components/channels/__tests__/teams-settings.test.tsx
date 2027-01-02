import { describe, it, expect, vi } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { TeamsPlatformFields } from "@/components/channels/teams-settings";

describe("teams settings", () => {
  it("labels answers as AI-generated unless aiLabel is false", () => {
    const { rerender } = renderWithProviders(<TeamsPlatformFields platformConfig={{}} onChange={() => {}} />);
    expect((screen.getByTestId("teams-aiLabel") as HTMLInputElement).checked).toBe(true);
    // The backend reads the value trimmed and in any case, so the form must too.
    for (const aiLabel of ["false", "FALSE", " False "]) {
      rerender(<TeamsPlatformFields platformConfig={{ aiLabel }} onChange={() => {}} />);
      expect((screen.getByTestId("teams-aiLabel") as HTMLInputElement).checked).toBe(false);
    }
  });

  it("stores only the opt-out: unchecking writes false, checking removes the key", async () => {
    const onChange = vi.fn();
    const { rerender } = renderWithProviders(<TeamsPlatformFields platformConfig={{ appId: "a" }} onChange={onChange} />);
    await userEvent.click(screen.getByTestId("teams-aiLabel"));
    expect(onChange).toHaveBeenLastCalledWith({ appId: "a", aiLabel: "false" });

    rerender(<TeamsPlatformFields platformConfig={{ appId: "a", aiLabel: "false" }} onChange={onChange} />);
    await userEvent.click(screen.getByTestId("teams-aiLabel"));
    expect(onChange).toHaveBeenLastCalledWith({ appId: "a" });
  });
});
