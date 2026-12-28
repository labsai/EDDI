import { expect } from "vitest";
import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";

export type TabName = "Overview" | "Behavior" | "Memory" | "Safety & approvals" | "Publishing" | "Quality" | "Advanced";

/** Opens a tab of the agent page the way a user does. */
export async function openTab(name: TabName) {
  const tab = await screen.findByRole("tab", { name: new RegExp(`^${name}`) });
  await userEvent.click(tab);
  expect(tab).toHaveAttribute("aria-selected", "true");
}
