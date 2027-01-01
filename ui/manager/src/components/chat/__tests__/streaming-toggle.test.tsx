import { describe, it, expect, afterEach } from "vitest";
import { act } from "@testing-library/react";
import { useChatStore } from "@eddi/app-kit/hooks/use-chat";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { StreamingToggle } from "@eddi/app-kit/components/chat/streaming-toggle";

describe("StreamingToggle", () => {
  afterEach(() => act(() => useChatStore.getState().setAgentStreaming(true)));

  // An agent with conversationControls.streaming:false answers unstreamed
  // whatever the toggle says; it stayed pressed and misled.
  it("shows off and cannot be pressed when the agent switched streaming off", async () => {
    act(() => {
      if (!useChatStore.getState().streamingEnabled) useChatStore.getState().toggleStreaming();
      useChatStore.getState().setAgentStreaming(false);
    });
    renderWithProviders(<StreamingToggle />);
    const toggle = screen.getByTestId("streaming-toggle");
    expect(toggle).toHaveAttribute("aria-pressed", "false");
    expect(toggle).toBeDisabled();
    expect(toggle).toHaveAttribute("aria-label", "This agent answers without streaming");
  });

  it("renders the toggle button", () => {
    renderWithProviders(<StreamingToggle />);
    expect(screen.getByTestId("streaming-toggle")).toBeInTheDocument();
  });

  it("has aria-pressed attribute", () => {
    renderWithProviders(<StreamingToggle />);
    const toggle = screen.getByTestId("streaming-toggle");
    expect(toggle).toHaveAttribute("aria-pressed");
  });

  it("has aria-label", () => {
    renderWithProviders(<StreamingToggle />);
    const toggle = screen.getByTestId("streaming-toggle");
    expect(toggle).toHaveAttribute("aria-label");
  });

  it("toggles state on click", async () => {
    const user = userEvent.setup();
    renderWithProviders(<StreamingToggle />);

    const toggle = screen.getByTestId("streaming-toggle");
    const initialState = toggle.getAttribute("aria-pressed");

    await user.click(toggle);

    const newState = toggle.getAttribute("aria-pressed");
    expect(newState).not.toBe(initialState);
  });

  it("shows Zap or ZapOff icon", () => {
    const { container } = renderWithProviders(<StreamingToggle />);
    // One of these icons should be present
    const zap = container.querySelector("svg.lucide-zap");
    const zapOff = container.querySelector("svg.lucide-zap-off");
    expect(zap || zapOff).not.toBeNull();
  });
});
