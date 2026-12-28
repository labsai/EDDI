import { describe, it, expect, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { GroupConfigPanel } from "@eddi/app-kit/components/groups/group-config-panel";
import type { AgentGroupConfiguration } from "@eddi/app-kit/lib/api/groups";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

const mockConfig: AgentGroupConfiguration = {
  name: "Product Design Council",
  description: "Discusses product design and user experience aspects.",
  style: "ROUND_TABLE",
  maxRounds: 3,
  moderatorAgentId: "agent-mod",
  members: [
    {
      agentId: "agent-mod",
      displayName: "Moderator Agent",
      speakingOrder: 0,
      role: "Moderator",
      memberType: "AGENT",
    },
    {
      agentId: "agent-peer",
      displayName: "Peer Reviewer Agent",
      speakingOrder: 1,
      role: "Reviewer",
      memberType: "AGENT",
    },
    {
      agentId: "agent-group-sub",
      displayName: "Nested Council Group",
      speakingOrder: 2,
      role: "Subgroup",
      memberType: "GROUP",
    },
  ],
  phases: null,
  protocol: {
    agentTimeoutSeconds: 30,
    onAgentFailure: "SKIP",
    maxRetries: 2,
    onMemberUnavailable: "SKIP",
  },
};

describe("GroupConfigPanel", () => {
  it("renders group configuration metadata correctly", () => {
    renderWithProviders(<GroupConfigPanel config={mockConfig} />);

    expect(screen.getByText("Product Design Council")).toBeInTheDocument();
    expect(screen.getByText("Discusses product design and user experience aspects.")).toBeInTheDocument();
    expect(screen.getByText("Round Table")).toBeInTheDocument();
    expect(
      screen.getByText("Everyone gives their view, then builds on the others over several rounds"),
    ).toBeInTheDocument();
  });

  it("renders members list with initials, role badges, and moderator highlight", () => {
    renderWithProviders(<GroupConfigPanel config={mockConfig} />);

    expect(screen.getByText("Moderator Agent")).toBeInTheDocument();
    expect(screen.getByText("Peer Reviewer Agent")).toBeInTheDocument();
    expect(screen.getByText("Nested Council Group")).toBeInTheDocument();

    // Check initials
    expect(screen.getByText("MA")).toBeInTheDocument();
    expect(screen.getByText("PR")).toBeInTheDocument();
    expect(screen.getByText("NC")).toBeInTheDocument();

    // Badges
    expect(screen.getByText("Moderator")).toBeInTheDocument();
    expect(screen.getByText("Reviewer")).toBeInTheDocument();
    expect(screen.getByText("Subgroup")).toBeInTheDocument();

    // Mod star badge
    expect(screen.getByText("⭐ Mod")).toBeInTheDocument();

    // Nested Group badge
    expect(screen.getByText("Agent team")).toBeInTheDocument();
  });

  it("renders protocol configuration details", () => {
    renderWithProviders(<GroupConfigPanel config={mockConfig} />);

    expect(screen.getByText("Timeout")).toBeInTheDocument();
    expect(screen.getByText("30s")).toBeInTheDocument();
    expect(screen.getByText("On Failure")).toBeInTheDocument();
    expect(screen.getAllByText("Skip")).toHaveLength(2);
    expect(screen.getByText("Max Retries")).toBeInTheDocument();
    expect(screen.getByText("2")).toBeInTheDocument();
    expect(screen.getByText("Max Rounds")).toBeInTheDocument();
    expect(screen.getByText("3")).toBeInTheDocument();
  });

  it("handles soft-delete workflow of the group and member agents", async () => {
    const user = userEvent.setup();

    const deletedAgents: string[] = [];
    const agentPermanentFlags: (string | null)[] = [];
    let groupDeleted = false;
    let groupDeleteUrl: URL | null = null;

    server.use(
      http.get("*/agentstore/agents/:agentId/currentversion", () => {
        return HttpResponse.json(1);
      }),
      http.delete("*/agentstore/agents/:agentId", ({ params, request }) => {
        agentPermanentFlags.push(new URL(request.url).searchParams.get("permanent"));
        deletedAgents.push(params.agentId as string);
        return new HttpResponse(null, { status: 204 });
      }),
      http.delete("*/groupstore/groups/:groupId", ({ request }) => {
        // Recorded and asserted OUTSIDE the handler: an `expect` that throws in
        // here only turns into a 500, which the test would read as "deleted".
        groupDeleteUrl = new URL(request.url);
        groupDeleted = true;
        return new HttpResponse(null, { status: 204 });
      })
    );

    renderWithProviders(
      <GroupConfigPanel config={mockConfig} groupId="grp-1" groupVersion={1} />
    );

    const deleteBtn = screen.getByText("Delete team and all its agents");
    expect(deleteBtn).toBeInTheDocument();

    await user.click(deleteBtn);

    // Warning should show up, with the hard-delete option unticked
    expect(screen.getByTestId("group-delete-warning")).toBeInTheDocument();
    expect(screen.getByTestId("permanent-delete-checkbox")).not.toBeChecked();

    // Cancel deletes
    const cancelBtn = screen.getByRole("button", { name: "Cancel" });
    await user.click(cancelBtn);

    expect(screen.queryByTestId("group-delete-warning")).not.toBeInTheDocument();

    // Open again and confirm deletion
    const deleteBtnFresh = screen.getByRole("button", { name: "Delete team and all its agents" });
    await user.click(deleteBtnFresh);
    const confirmBtn = screen.getByRole("button", { name: "Confirm" });
    await user.click(confirmBtn);

    await waitFor(() => {
      expect(groupDeleted).toBe(true);
      // It should delete both agent-mod and agent-peer (but not agent-group-sub as memberType is GROUP)
      expect(deletedAgents).toContain("agent-mod");
      expect(deletedAgents).toContain("agent-peer");
      expect(deletedAgents).not.toContain("agent-group-sub");
    });
    expect(groupDeleteUrl!.searchParams.get("permanent")).toBe("false");
    expect(groupDeleteUrl!.searchParams.get("version")).toBe("1");
    // Soft for the agents too — deleteAgent only sends the flag when it is true.
    expect(agentPermanentFlags.every((f) => f === null)).toBe(true);
  });

  describe("Delete Group Only (review 2026-10-02 #7)", () => {
    function captureGroupDelete() {
      const urls: URL[] = [];
      server.use(
        http.delete("*/groupstore/groups/:groupId", ({ request }) => {
          urls.push(new URL(request.url));
          return new HttpResponse(null, { status: 204 });
        }),
      );
      return urls;
    }

    it("soft-deletes by default — it used to send permanent=true and take the workspace with it", async () => {
      const user = userEvent.setup();
      const urls = captureGroupDelete();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="grp-1" groupVersion={4} />);

      await user.click(screen.getByTestId("group-delete-only-btn"));
      expect(screen.getByTestId("permanent-delete-checkbox")).not.toBeChecked();
      await user.click(screen.getByTestId("group-delete-confirm-btn"));

      await waitFor(() => expect(urls).toHaveLength(1));
      expect(urls[0]!.searchParams.get("permanent")).toBe("false");
      expect(urls[0]!.searchParams.get("version")).toBe("4");
    });

    it("hard-deletes only when 'Delete permanently' is ticked, and says so on the button", async () => {
      const user = userEvent.setup();
      const urls = captureGroupDelete();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="grp-1" groupVersion={4} />);

      await user.click(screen.getByTestId("group-delete-only-btn"));
      await user.click(screen.getByTestId("permanent-delete-checkbox"));
      expect(screen.getByTestId("group-delete-confirm-btn")).toHaveTextContent("Delete permanently");
      await user.click(screen.getByTestId("group-delete-confirm-btn"));

      await waitFor(() => expect(urls).toHaveLength(1));
      expect(urls[0]!.searchParams.get("permanent")).toBe("true");
    });

    it("forgets the permanent choice when the confirmation is cancelled", async () => {
      const user = userEvent.setup();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="grp-1" groupVersion={4} />);

      await user.click(screen.getByTestId("group-delete-only-btn"));
      await user.click(screen.getByTestId("permanent-delete-checkbox"));
      await user.click(screen.getByRole("button", { name: "Cancel" }));
      await user.click(screen.getByTestId("group-delete-only-btn"));
      expect(screen.getByTestId("permanent-delete-checkbox")).not.toBeChecked();
    });
  });

  describe("group collaboration parity", () => {
    it("shows the cost ceiling and its policy", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            protocol: { ...mockConfig.protocol!, maxCostPerDiscussion: 2.5, onCostExceeded: "ABORT" },
          }}
        />,
      );
      expect(screen.getByText("$2.50")).toBeInTheDocument();
      expect(screen.getByText("Abort")).toBeInTheDocument();
    });

    it("omits the cost rows when there is no ceiling", () => {
      renderWithProviders(<GroupConfigPanel config={mockConfig} />);
      expect(screen.queryByText("Cost Ceiling")).not.toBeInTheDocument();
    });

    it("summarizes the deliberation settings that are on", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            recordDissents: true,
            taskListConfig: {
              allowAgentTaskCreation: true,
              maxAgentAddedTasksPerDiscussion: 12,
              maxPerTurn: 2,
            },
          }}
        />,
      );
      expect(screen.getByText("Minority report")).toBeInTheDocument();
      expect(screen.getByText("12 / discussion · 2 / turn")).toBeInTheDocument();
    });

    it("says nothing about deliberation when neither setting is on", () => {
      renderWithProviders(<GroupConfigPanel config={mockConfig} />);
      expect(screen.queryByText("Minority report")).not.toBeInTheDocument();
    });

    /**
     * Every preset ends in a phase restricted to the moderator, and the backend
     * only ever wrote this warning to its own log.
     */
    it("warns about a phase restricted to a moderator the group lacks", () => {
      renderWithProviders(<GroupConfigPanel config={{ ...mockConfig, moderatorAgentId: null }} />);
      expect(screen.getByTestId("group-moderatorless-warning")).toHaveTextContent("Synthesis");
    });

    /**
     * Two or more member roles plus argument phases put the SYNTHESIS on the
     * debate-judgment prompt: it answers with a winner/scores JSON and the
     * moderator's own synthesis instruction is not used. A grant board whose
     * members carried PRO and CON found that out by running it.
     */
    it("notes that a debate synthesis answers with a scoring verdict", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            style: "DEBATE",
            moderatorAgentId: "chair",
            members: [
              { agentId: "a", displayName: "For", speakingOrder: 1, role: "PRO", memberType: "AGENT" },
              { agentId: "b", displayName: "Against", speakingOrder: 2, role: "CON", memberType: "AGENT" },
            ],
          }}
        />,
      );

      expect(screen.getByTestId("group-debate-verdict-note")).toHaveTextContent("Judgment");
    });

    it("says nothing about a verdict for a group with one side", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            style: "DEBATE",
            moderatorAgentId: "chair",
            members: [
              { agentId: "a", displayName: "For", speakingOrder: 1, role: "PRO", memberType: "AGENT" },
              { agentId: "b", displayName: "Also for", speakingOrder: 2, role: "PRO", memberType: "AGENT" },
            ],
          }}
        />,
      );

      expect(screen.queryByTestId("group-debate-verdict-note")).not.toBeInTheDocument();
    });

    it("says nothing about a verdict on an ordinary round table", () => {
      renderWithProviders(<GroupConfigPanel config={mockConfig} />);
      expect(screen.queryByTestId("group-debate-verdict-note")).not.toBeInTheDocument();
    });

    it("stays quiet when a moderator is named", () => {
      renderWithProviders(<GroupConfigPanel config={mockConfig} />);
      expect(screen.queryByTestId("group-moderatorless-warning")).not.toBeInTheDocument();
    });

    it("normalizes the backend's hyphenated lifecycle policy for display", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            dynamicAgents: {
              enabled: true, allowCreation: false, allowRecruitment: true, allowDelegation: true,
              maxCreatedAgentsPerDiscussion: 5, maxRecruitedAgentsPerDiscussion: 10,
              maxDelegationsPerTask: 3, delegationTimeoutSeconds: 90,
              allowedProviders: [], allowedModels: {}, inheritParentModel: true,
              // The wire form Jackson's @JsonValue actually writes.
              lifecyclePolicy: "keep-deployed" as never,
            },
          }}
        />,
      );
      expect(screen.getByText("keep deployed")).toBeInTheDocument();
      // Delegation guardrails, with the backend default filled in for the depth
      // this config leaves unset. Scoped to its own row: "3" is also the group's
      // maxRounds and its maxDelegationsPerTask.
      const depthRow = screen.getByText("Max Depth").parentElement!;
      expect(depthRow).toHaveTextContent("3");
      expect(screen.getByText("90s")).toBeInTheDocument();
    });

    it("renders a template group whose dynamic-agent block has no provider or model lists", () => {
      // Exactly what EDDI's `ops-task-force` template stores. Reading
      // `allowedProviders.length` on it took the whole group page down.
      const templateDynamicAgents = {
        enabled: true, allowCreation: false, allowRecruitment: true, allowDelegation: true,
        maxCreatedAgentsPerDiscussion: 5, maxRecruitedAgentsPerDiscussion: 3,
        maxDelegationsPerTask: 3, maxDelegationDepth: 3, delegationTimeoutSeconds: 60,
        inheritParentModel: true, lifecyclePolicy: "ephemeral",
      } as unknown as NonNullable<AgentGroupConfiguration["dynamicAgents"]>;
      renderWithProviders(<GroupConfigPanel config={{ ...mockConfig, dynamicAgents: templateDynamicAgents }} />);
      expect(screen.getByText("Product Design Council")).toBeInTheDocument();
      expect(screen.queryByText("Providers")).not.toBeInTheDocument();
      expect(screen.queryByText("Models")).not.toBeInTheDocument();
    });

    /**
     * The inline editors write the whole config at the same version, so only one
     * may be open — but opening a second used to close the first and discard
     * what was typed into it. The others' Edit buttons are disabled instead.
     */
    it("does not offer the phase editor while the approval editor is open, and keeps its draft", async () => {
      const user = userEvent.setup();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="g1" groupVersion={2} />);

      await user.click(screen.getByTestId("group-hitl-edit"));
      expect(screen.getByTestId("group-hitl-editor")).toBeInTheDocument();

      expect(screen.getByTestId("group-phase-edit")).toBeDisabled();
      await user.click(screen.getByTestId("group-phase-edit"));
      expect(screen.queryByTestId("group-phase-editor")).not.toBeInTheDocument();
      expect(screen.getByTestId("group-hitl-editor")).toBeInTheDocument();
    });

    it("reports whether an editor is open, and clears the report on unmount", async () => {
      const user = userEvent.setup();
      const onEditingChange = vi.fn();
      const { unmount } = renderWithProviders(
        <GroupConfigPanel
          config={mockConfig}
          groupId="g1"
          groupVersion={2}
          onEditingChange={onEditingChange}
        />,
      );
      expect(onEditingChange).toHaveBeenLastCalledWith(false);
      await user.click(screen.getByTestId("group-hitl-edit"));
      expect(onEditingChange).toHaveBeenLastCalledWith(true);
      unmount();
      expect(onEditingChange).toHaveBeenLastCalledWith(false);
    });

    it("points at the Workforce settings for name, members and the rest", () => {
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="g1" groupVersion={2} />);
      expect(screen.getByTestId("group-edit-basics")).toHaveAttribute(
        "href",
        "/workforce/g1/settings?version=2",
      );
    });

    /**
     * The advanced block used to render only once one of its features was
     * already set — which no group reaches through the UI, because setting them
     * IS what this section is for. It stayed hidden on every group, so the five
     * features behind it were invisible and unreachable at once.
     */
    it("offers the advanced section on a group that has none of it configured", async () => {
      const user = userEvent.setup();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="g1" groupVersion={2} />);

      expect(screen.getByTestId("group-advanced-none")).toBeInTheDocument();
      await user.click(screen.getByTestId("group-advanced-edit"));
      expect(screen.getByTestId("group-advanced-editor")).toBeInTheDocument();
    });

    it("shows the advanced summary instead of the empty state once something is on", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{ ...mockConfig, contextWindow: { enabled: true, maxRecentEntries: 12 } }}
          groupId="g1"
          groupVersion={2}
        />,
      );

      expect(screen.queryByTestId("group-advanced-none")).not.toBeInTheDocument();
      expect(screen.getByText("Transcript window")).toBeInTheDocument();
    });

    it("summarizes an enabled document split and member sharing instead of the empty state", () => {
      renderWithProviders(
        <GroupConfigPanel
          config={{
            ...mockConfig,
            documentSplit: { enabled: true },
            attachmentConfig: { allowMemberSharing: true, maxSharedPerDiscussion: 4 },
          }}
          groupId="g1"
          groupVersion={2}
        />,
      );

      expect(screen.queryByTestId("group-advanced-none")).not.toBeInTheDocument();
      expect(screen.getByTestId("group-summary-document-split")).toHaveTextContent("one task per chapter, 6 per member");
      expect(screen.getByTestId("group-summary-member-sharing")).toHaveTextContent("max 4 files/discussion");
    });

    it("keeps the advanced editor open when another editor is requested", async () => {
      const user = userEvent.setup();
      renderWithProviders(<GroupConfigPanel config={mockConfig} groupId="g1" groupVersion={2} />);

      await user.click(screen.getByTestId("group-advanced-edit"));
      expect(screen.getByTestId("group-advanced-editor")).toBeInTheDocument();

      expect(screen.getByTestId("group-hitl-edit")).toBeDisabled();
      await user.click(screen.getByTestId("group-hitl-edit"));
      expect(screen.getByTestId("group-advanced-editor")).toBeInTheDocument();
    });
  });
});

describe("GroupConfigPanel — role coverage", () => {
  it("warns when a DEBATE has nobody on one side", () => {
    renderWithProviders(
      <GroupConfigPanel
        config={{
          ...mockConfig,
          style: "DEBATE",
          maxRounds: 1,
          members: mockConfig.members.map((m) => ({ ...m, role: "PRO" })),
        }}
      />,
    );
    const warnings = screen.getAllByTestId("group-role-coverage-warning");
    expect(warnings).toHaveLength(1);
    expect(warnings[0]).toHaveTextContent("CON");
    expect(warnings[0]).toHaveTextContent("Opening Arguments (Con)");
  });

  it("stays silent when every addressed role is covered", () => {
    renderWithProviders(
      <GroupConfigPanel
        config={{
          ...mockConfig,
          style: "DEBATE",
          maxRounds: 1,
          members: [
            { ...mockConfig.members[0]!, role: "PRO" },
            { ...mockConfig.members[1]!, role: "CON" },
          ],
        }}
      />,
    );
    expect(screen.queryByTestId("group-role-coverage-warning")).not.toBeInTheDocument();
  });

  it("warns for a DEVIL_ADVOCATE group without the advocate", () => {
    renderWithProviders(
      <GroupConfigPanel
        config={{ ...mockConfig, style: "DEVIL_ADVOCATE", maxRounds: 1 }}
      />,
    );
    expect(screen.getByTestId("group-role-coverage-warning")).toHaveTextContent(
      "DEVIL_ADVOCATE",
    );
  });
});

/**
 * `ProtocolConfig` types both member policies as required, but the backend
 * serialises only what the stored document carries — a group created over the
 * API rather than through the wizard arrives without them. The panel formatted
 * them by indexing the value directly, so one such group replaced the entire
 * board with the error boundary: "Cannot read properties of undefined (reading
 * 'charAt')".
 *
 * `normalizeGroupConfig` fills them on the way in, so the real path never
 * reaches here undefined. These pin the panel itself anyway, because it takes a
 * config as a PROP and nothing stops a caller passing one that never went
 * through the fetch boundary.
 */
describe("GroupConfigPanel — a protocol the backend left incomplete", () => {
  const withProtocol = (protocol: Record<string, unknown>) =>
    ({
      ...mockConfig,
      protocol,
    }) as unknown as AgentGroupConfiguration;

  it("renders rather than throwing when both policies are missing", () => {
    renderWithProviders(
      <GroupConfigPanel config={withProtocol({ agentTimeoutSeconds: 180, maxRetries: 2 })} />,
    );
    // The section is on screen, so the panel rendered past the two rows that
    // used to throw.
    expect(screen.getByText("180s")).toBeInTheDocument();
  });

  it("renders when only onMemberUnavailable is missing", () => {
    renderWithProviders(
      <GroupConfigPanel
        config={withProtocol({ agentTimeoutSeconds: 45, maxRetries: 1, onAgentFailure: "RETRY" })}
      />,
    );
    expect(screen.getByText("45s")).toBeInTheDocument();
    expect(screen.getByText("Retry")).toBeInTheDocument();
  });

  it("labels the policies it does have", () => {
    renderWithProviders(
      <GroupConfigPanel
        config={withProtocol({
          agentTimeoutSeconds: 30,
          maxRetries: 2,
          onAgentFailure: "ABORT",
          onMemberUnavailable: "FAIL",
        })}
      />,
    );
    expect(screen.getByText("Abort")).toBeInTheDocument();
    expect(screen.getByText("Fail")).toBeInTheDocument();
  });
});
