import { describe, it, expect } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { DiscussionInsights } from "@eddi/conversation/team";
import type { GroupConversation, SharedArtifact } from "@eddi/app-kit/lib/api/groups";

function conversation(overrides: Partial<GroupConversation> = {}): GroupConversation {
  return {
    id: "gc-1", groupId: "g1", userId: "u1", state: "COMPLETED",
    originalQuestion: "q", transcript: [], memberConversationIds: {},
    currentPhaseIndex: 0, currentPhaseName: null, synthesizedAnswer: null,
    depth: 0, taskList: null, dynamicMembers: [], createdAgentIds: [],
    retainedAgentIds: [], created: "2026-06-01T00:00:00Z", lastModified: "2026-06-01T00:00:00Z",
    ...overrides,
  } as GroupConversation;
}

const artifact: SharedArtifact = {
  id: "art-1", groupConversationId: "gc-1", ownerUserId: "u1",
  name: "notes.md", type: "MARKDOWN", content: "# Notes", version: 2,
  lastEditorAgentId: "agent-1", status: "DRAFT", history: [],
  createdAt: "2026-06-01T00:00:00Z", updatedAt: "2026-06-01T00:00:00Z",
};

describe("DiscussionInsights", () => {
  it("renders nothing when there is nothing to show", () => {
    const { container } = renderWithProviders(
      <DiscussionInsights conversation={conversation()} />,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("renders nothing for a null conversation and no live payloads", () => {
    const { container } = renderWithProviders(<DiscussionInsights conversation={null} />);
    expect(container).toBeEmptyDOMElement();
  });

  it("renders the artifacts panel from a persisted conversation", () => {
    renderWithProviders(
      <DiscussionInsights conversation={conversation({ artifacts: [artifact] })} />,
    );
    expect(screen.getByTestId("artifacts-panel")).toHaveTextContent("notes.md");
  });

  it("renders the negotiation ledger when the conversation carries one", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({
          negotiation: {
            proposals: [
              { id: "p1", byAgentId: "a", round: 1, terms: "50/50", status: "OPEN", acceptedBy: [], acceptanceEntryIndices: {} },
            ],
            concessions: [],
          },
        })}
      />,
    );
    expect(screen.getByTestId("negotiation-ledger")).toHaveTextContent("50/50");
  });

  it("stays silent for a negotiation object with two empty lists", () => {
    const { container } = renderWithProviders(
      <DiscussionInsights
        conversation={conversation({ negotiation: { proposals: [], concessions: [] } })}
      />,
    );
    expect(container).toBeEmptyDOMElement();
  });

  it("renders the windowing summary and exposes the rolling summary on hover", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({ summaryUpToIndex: 12, transcriptSummary: "Earlier: X and Y." })}
      />,
    );
    const badge = screen.getByTestId("transcript-window-summary");
    expect(badge).toHaveTextContent("12");
    expect(badge).toHaveAttribute("title", "Earlier: X and Y.");
  });

  it("renders live retro and artifact-write badges, distinguishing create from update", () => {
    renderWithProviders(
      <DiscussionInsights
        retroRecorded={[{ groupId: "g1", phaseName: "Retro", lessonsStored: 3 }]}
        artifactUpdates={[
          { artifactId: "a1", name: "notes.md", type: "MARKDOWN", version: 1, editorAgentId: "x", status: "DRAFT", created: true },
          { artifactId: "a1", name: "notes.md", type: "MARKDOWN", version: 2, editorAgentId: "y", status: "DRAFT", created: false },
        ]}
      />,
    );
    expect(screen.getByTestId("retro-recorded-summary")).toHaveTextContent("Retro");
    const updates = screen.getByTestId("artifact-updates-summary");
    expect(updates).toHaveTextContent("created");
    expect(updates).toHaveTextContent("updated");
  });

  it("says when another team's member started the discussion", () => {
    renderWithProviders(<DiscussionInsights conversation={conversation({ delegated: true })} />);
    expect(screen.getByTestId("delegated-discussion")).toHaveTextContent("A member of another team started this discussion");
  });

  it("lists each task a ranked vote handed over in order, and why one was not", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({
          handoffState: {
            filed: [
              { handoffId: "h1", targetAlias: "account-desk", targetGroupId: "g2", outcome: "FILED", subject: "Acme" },
              { handoffId: "h2", targetAlias: "account-desk", targetGroupId: "g2", outcome: "QUEUED_FOR_REVIEW", subject: "Globex" },
              { handoffId: null, targetAlias: "account-desk", targetGroupId: "g2", outcome: "BACKLOG_FULL", subject: "Initech" },
            ],
          },
        })}
      />,
    );
    expect(screen.getByTestId("team-handoff-0")).toHaveTextContent("Acmeto account-deskOn their backlog");
    expect(screen.getByTestId("team-handoff-1")).toHaveTextContent("Waiting for their review");
    expect(screen.getByTestId("team-handoff-2")).toHaveTextContent("Not handed over: that team's list is full");
  });

  // A duplicate refusal files nothing: the other item only has the same subject.
  it("marks a duplicate neutrally, not like work the other team received", () => {
    const row = { targetAlias: "desk", targetGroupId: "g2", subject: "Acme" };
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({ handoffState: { filed: [{ ...row, handoffId: "h1", outcome: "FILED" }] } })}
        teamHandoffs={[{ ...row, handoffId: null, outcome: "DUPLICATE", mode: "AUTO", trigger: "TOOL" }]}
      />,
    );
    expect(screen.getByTestId("team-handoff-outcome-0")).toHaveAttribute("data-received", "true");
    expect(screen.getByTestId("team-handoff-outcome-1")).toHaveAttribute("data-received", "false");
  });

  it("shows a live handoff once, also when the stored discussion already has it", () => {
    const filed = { handoffId: "h1", targetAlias: "desk", targetGroupId: "g2", outcome: "FILED", subject: "Acme" };
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({ handoffState: { filed: [filed] } })}
        teamHandoffs={[
          { ...filed, mode: "AUTO", trigger: "DECISION" },
          { ...filed, handoffId: "h2", subject: "Globex", mode: "AUTO", trigger: "TOOL" },
        ]}
      />,
    );
    expect(screen.getAllByTestId(/^team-handoff-\d/)).toHaveLength(2);
    expect(screen.getByTestId("team-handoff-0")).toHaveTextContent("Acme");
    expect(screen.getByTestId("team-handoff-1")).toHaveTextContent("Globex");
  });

  it("names who shared a file, its pages, and who has received it", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({
          memberConversationIds: { a1: "c1", a2: "c2" },
          memberDisplayNames: { a1: "Ann", a2: "Ben" },
          memberShares: [
            { selector: { storageRef: "ref", pages: "4-9" }, sharedByConversationId: "c1", deliveredTo: ["c1", "c2"] },
            { selector: { storageRef: "ref2" }, sharedByConversationId: "c2", deliveredTo: ["c2"] },
          ],
        })}
      />,
    );
    expect(screen.getByTestId("member-share-0")).toHaveTextContent("pages 4-9");
    expect(screen.getByTestId("member-share-0")).toHaveTextContent("shared by Ann");
    expect(screen.getByTestId("member-share-0")).toHaveTextContent("Received by Ben");
    expect(screen.getByTestId("member-share-1")).toHaveTextContent("No other member has received it yet");
  });

  it("does not name the engine's own conversations as receivers of a shared file", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({
          memberConversationIds: { a1: "c1", a2: "c2", "__dissent__a1": "c3", __convergence_judge: "c4" },
          memberDisplayNames: { a1: "Ann", a2: "Ben" },
          memberShares: [
            { selector: { storageRef: "ref" }, sharedByConversationId: "c1", deliveredTo: ["c1", "c2", "c3", "c4"] },
            { selector: { storageRef: "ref2" }, sharedByConversationId: "c1", deliveredTo: ["c1", "c3"] },
          ],
        })}
      />,
    );
    expect(screen.getByTestId("member-share-0")).toHaveTextContent(/Received by Ben$/);
    expect(screen.getByTestId("member-share-1")).toHaveTextContent("No other member has received it yet");
  });

  it("counts concessions a full ledger did not record", () => {
    renderWithProviders(
      <DiscussionInsights
        conversation={conversation({
          negotiation: {
            proposals: [],
            concessions: [{ byAgentId: "a", gaveUp: "price", inReturnFor: "time", refProposalId: "p1", round: 1 }],
            droppedConcessions: 4,
          },
        })}
      />,
    );
    expect(screen.getByTestId("negotiation-not-recorded")).toHaveTextContent("ledger was full: 4");
  });
});
