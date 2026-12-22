import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { CreateGroupDialog } from "../create-group-dialog";

/**
 * A config the backend rejects used to reach it anyway, and its specific 400
 * came back as a generic "Something went wrong".
 */
describe("CreateGroupDialog — what the backend would reject is stopped at review", () => {
  it("holds Create back, and says why, for a debate with no sides and no agents", async () => {
    let posted = false;
    server.use(
      http.post("*/groupstore/groups", () => {
        posted = true;
        return new HttpResponse(null, { status: 201, headers: { Location: "/groupstore/groups/x?version=1" } });
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(<CreateGroupDialog open={true} onClose={vi.fn()} />);

    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("group-name-input"), "One-sided Debate");
    await user.click(screen.getByText("Pro/Con Debate"));
    await user.click(screen.getByRole("button", { name: /Next/i }));
    await user.click(screen.getByRole("button", { name: /Add Member/i }));
    await user.click(screen.getByRole("button", { name: /Add Member/i }));
    const names = screen.getAllByPlaceholderText("Agent Name");
    await user.type(names[0]!, "Alpha");
    await user.type(names[1]!, "Beta");
    await user.click(screen.getByRole("button", { name: /Next/i }));

    const problems = screen.getByTestId("dialog-save-problems");
    expect(problems).toHaveTextContent(/role PRO and one with the role CON/);
    expect(problems).toHaveTextContent(/2 members have no agent assigned/);
    const create = screen.getByTestId("create-group-submit");
    expect(create).toBeDisabled();
    await user.click(create);
    expect(posted).toBe(false);
  });
});

/**
 * A row's id names an agent or a nested group, by its type. Switching the type
 * with an id already chosen kept that id: the other picker has no option for
 * it and showed its placeholder, while every check still saw an assigned
 * member, so a GROUP member pointing at an agent id was saved.
 */
describe("CreateGroupDialog: switching a member between Agent and Group", () => {
  async function twoAgentsChosen() {
    const posted: unknown[] = [];
    server.use(
      http.post("*/groupstore/groups", async ({ request }) => {
        posted.push(await request.json());
        return new HttpResponse(null, { status: 201, headers: { Location: "/groupstore/groups/x?version=1" } });
      }),
    );
    const user = userEvent.setup();
    renderWithProviders(<CreateGroupDialog open={true} onClose={vi.fn()} />);
    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("group-name-input"), "Mixed team");
    await user.click(screen.getByRole("button", { name: /Next/i }));
    await user.click(screen.getByRole("button", { name: /Add Member/i }));
    await user.click(screen.getByRole("button", { name: /Add Member/i }));
    const names = screen.getAllByPlaceholderText("Agent Name");
    await user.type(names[0]!, "Alpha");
    await user.type(names[1]!, "Beta");

    const pick = async (row: number) => {
      const select = screen.getByTestId(`member-agent-select-${row}`) as HTMLSelectElement;
      // The agents load after the dialog opens.
      await waitFor(() => expect(select.options.length).toBeGreaterThan(1));
      await user.selectOptions(select, select.options[1]!.value);
      return select.value;
    };
    const first = await pick(0);
    const second = await pick(1);
    expect(second).not.toBe("");
    expect(second).not.toBe(first);
    return { user, posted, second };
  }

  it("drops the agent chosen for the row, so the member is unassigned until a group is picked", async () => {
    const { user, posted } = await twoAgentsChosen();

    await user.click(screen.getByTestId("member-type-group-1"));
    await user.click(screen.getByRole("button", { name: /Next/i }));

    // Not a green check over a seat nobody can fill.
    expect(screen.getByTestId("dialog-save-problems")).toHaveTextContent(/no agent assigned/);
    expect(screen.getByTestId("create-group-submit")).toBeDisabled();
    expect(posted).toEqual([]);
  });

  it("does not bring the old agent back when the row is switched to Group and back", async () => {
    const { user } = await twoAgentsChosen();

    await user.click(screen.getByTestId("member-type-group-1"));
    await user.click(screen.getByTestId("member-type-agent-1"));

    expect(screen.getByTestId("member-agent-select-1")).toHaveValue("");
  });

  it("keeps the agent when the type that is already selected is clicked again", async () => {
    const { user, second } = await twoAgentsChosen();
    await user.click(screen.getByTestId("member-type-agent-1"));
    expect(screen.getByTestId("member-agent-select-1")).toHaveValue(second);
  });
});
