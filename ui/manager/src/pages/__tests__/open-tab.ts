import { expect } from "vitest";
import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { AgentTab } from "@/components/agents/use-agent-tabs";

/** Opens a tab of the agent page the way a user does. */
export async function openTab(id: AgentTab) {
  const tab = await screen.findByTestId(`agent-tab-${id}`);
  await userEvent.click(tab);
  expect(tab).toHaveAttribute("aria-selected", "true");
}
