import { describe, it, expect, beforeEach } from "vitest";
import { screen } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { WorkforceDashboard } from "@/pages/workforce/workforce-dashboard";

/**
 * Home's order for an author, and that an end user never sees the author
 * section.
 */

const home = (roles: string[]) => renderAs(roles, "/workforce", [["/workforce", <WorkforceDashboard />]]);

const follows = (a: Element, b: Element) => Boolean(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING);

describe("Workforce Home by role", () => {
  beforeEach(() => localStorage.clear());

  it("an author gets composer, recent, agents, agent teams, then the author section", async () => {
    home(["eddi-editor"]);
    const section = await screen.findByTestId("home-author-section");
    const order = [
      await screen.findByTestId("home-composer"),
      await screen.findByTestId("home-recent"),
      await screen.findByRole("region", { name: "Agents" }),
      screen.getByRole("region", { name: "Agent teams" }),
      section,
    ];
    order.slice(1).forEach((el, i) => expect(follows(order[i]!, el)).toBe(true));
    // The old tiles repeated the sidebar and the page headings.
    expect(screen.queryByText("Quick Actions")).toBeNull();
  });

  it("an end user never sees the author section, even with it remembered as open", async () => {
    localStorage.setItem("workforce-home-author-open", "true");
    home(["eddi-user"]);
    await screen.findByTestId("home-composer");
    expect(screen.queryByTestId("home-author-section")).toBeNull();
    expect(screen.queryByTestId("catalog-preview")).toBeNull();
  });

  it("keeps the composer on a Home with no agent teams yet, so New chat has somewhere to land", async () => {
    server.use(
      http.get("*/groupstore/groups/descriptors", () => HttpResponse.json([])),
      http.get("*/catalog/groups", () => HttpResponse.json([])),
    );
    home(["eddi-editor"]);
    expect(await screen.findByTestId("home-composer")).toBeInTheDocument();
    expect(await screen.findByText("Welcome to the Workforce")).toBeInTheDocument();
  });
});
