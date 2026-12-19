import { describe, expect, it } from "vitest";
import { useState } from "react";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { SecretValueField } from "@eddi/app-kit/components/shared/secret-value-field";

function Host() {
  const [value, setValue] = useState("");
  return (
    <>
      <SecretValueField value={value} onChange={setValue} testId="v" ariaLabel="Value" />
      <button type="button" onClick={() => setValue("")} data-testid="reset">reset</button>
    </>
  );
}

describe("SecretValueField", () => {
  it("keeps the text area while the person empties it, and resets on the host's reset", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(screen.getByTestId("v"));
    await user.paste("line one\nline two");
    const area = screen.getByTestId("v");
    expect(area.tagName).toBe("TEXTAREA");
    await user.clear(area);
    // Emptied by hand: still the text area, still focused.
    expect(screen.getByTestId("v").tagName).toBe("TEXTAREA");
    await user.type(screen.getByTestId("v"), "x");
    await user.click(screen.getByTestId("reset"));
    expect(screen.getByTestId("v").tagName).toBe("INPUT");
    expect(screen.getByTestId("v")).toHaveAttribute("type", "password");
  });
});
