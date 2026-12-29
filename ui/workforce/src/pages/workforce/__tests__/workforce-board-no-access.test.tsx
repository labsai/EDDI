import { describe, expect, it } from "vitest";
import { screen } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderAs } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { WorkforceBoard } from "@/pages/workforce/workforce-board";

/**
 * A team the caller may not open: the store answers 403, and the board used to
 * show an empty, usable-looking page with a composer.
 */
describe("WorkforceBoard without access to the team", () => {
  it("says so instead of offering a board", async () => {
    const refuse = () => HttpResponse.json({ message: "forbidden" }, { status: 403 });
    server.use(http.get("*/groupstore/groups/grp1", refuse), http.get("*/groupstore/groups/grp1/currentversion", refuse));

    renderAs(["eddi-editor"], "/workforce/grp1", [["/workforce/:boardId", <WorkforceBoard />]]);

    expect(await screen.findByTestId("board-no-access")).toHaveTextContent("You don't have access to this agent team");
    expect(screen.getByRole("link", { name: "Back to Workforce" })).toBeInTheDocument();
    expect(screen.queryByTestId("board-team-name")).not.toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  });
});
