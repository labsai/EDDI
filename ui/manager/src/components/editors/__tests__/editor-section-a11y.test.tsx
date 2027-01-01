import { describe, it, expect } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { EditorSection } from "@eddi/app-kit/components/editors/editor-section";

describe("EditorSection — accessibility", () => {
  it("card variant: the heading wraps the button, which reports its state", async () => {
    render(
      <EditorSection label="Security" variant="card" defaultOpen={false}>
        <p>body</p>
      </EditorSection>,
    );
    const button = screen.getByRole("button", { name: "Security" });
    expect(button.closest("h2")).not.toBeNull();
    expect(button.querySelector("h2")).toBeNull();
    expect(button).toHaveAttribute("aria-expanded", "false");

    await userEvent.setup().click(button);
    expect(button).toHaveAttribute("aria-expanded", "true");
    const panel = document.getElementById(button.getAttribute("aria-controls")!);
    expect(panel).toHaveTextContent("body");
  });

  it("inline variant reports its state too", async () => {
    render(
      <EditorSection label="Advanced" defaultOpen>
        <p>body</p>
      </EditorSection>,
    );
    const button = screen.getByRole("button", { name: "Advanced" });
    expect(button).toHaveAttribute("aria-expanded", "true");
    await userEvent.setup().click(button);
    expect(button).toHaveAttribute("aria-expanded", "false");
  });
});
