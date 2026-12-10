import { describe, it, expect, vi } from "vitest";
import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { EmailHeldMailFields } from "@/components/channels/email-held-settings";

describe("EmailHeldMailFields reviewers", () => {
  it("reports an edit while the field still has focus, so the unsaved-changes guard sees it", async () => {
    const onChange = vi.fn();
    render(<EmailHeldMailFields emailControl={null} onChange={onChange} />);
    await userEvent.setup().type(screen.getByTestId("email-held-reviewers"), "alice");
    expect(onChange).toHaveBeenLastCalledWith({ review: { reviewers: ["alice"] } });
  });
});
