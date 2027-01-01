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
  // A key copied with a trailing line break (triple-click, terminal, a password
  // manager) went to the text area and was stored as "sk-…\n", failing every call.
  it("pastes a single-line value with a trailing line break as one line, without the break", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(screen.getByTestId("v"));
    await user.paste("sk-test-123\r\n");
    const field = screen.getByTestId("v");
    expect(field.tagName).toBe("INPUT");
    expect(field).toHaveValue("sk-test-123");
    expect(screen.getByTestId("v-multiline")).not.toBeChecked();
  });

  it("keeps a PEM exactly as pasted, trailing break included", async () => {
    const pem = "-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----\n";
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(screen.getByTestId("v"));
    await user.paste(pem);
    expect(screen.getByTestId("v").tagName).toBe("TEXTAREA");
    expect(screen.getByTestId("v")).toHaveValue(pem);
  });

  it("keeps the focus in the field when a paste turns it into a text area", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(screen.getByTestId("v"));
    await user.paste("line one\nline two");
    expect(screen.getByTestId("v").tagName).toBe("TEXTAREA");
    expect(screen.getByTestId("v")).toHaveFocus();
  });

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
