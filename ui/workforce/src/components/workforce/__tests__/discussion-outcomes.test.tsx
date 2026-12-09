import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { BoardTranscript } from "@/components/workforce/board-transcript";
import { SessionHistory } from "@/components/workforce/session-history";
import { ConversationViewer } from "@/components/workforce/conversation-viewer";
import { generateMarkdown } from "@/lib/group-transcript-export";
import type { DecisionRecord, GroupConversation, TranscriptEntry } from "@eddi/app-kit/lib/api/groups";

/*
 * The group-discussion outcome contract (labsai/EDDI#1479) on the Workforce
 * board, its history viewer and the session list: a COMPLETED discussion whose
 * latest round did not answer must not look like a success, and a turn that did
 * not answer is rendered by its outcome — whatever its entry type.
 */

const entry = (over: Partial<TranscriptEntry> = {}): TranscriptEntry => ({
  speakerAgentId: "agent-1",
  speakerDisplayName: "Analyst",
  type: "OPINION",
  content: "My position.",
  timestamp: "2026-11-20T10:00:00Z",
  phaseIndex: 0,
  phaseName: "Opinions",
  errorReason: null,
  targetAgentId: null,
  ...over,
});

const conversation = (over: Partial<GroupConversation> = {}): GroupConversation => ({
  id: "gc-1",
  groupId: "g-1",
  userId: "u-1",
  state: "COMPLETED",
  originalQuestion: "Ship it?",
  transcript: [entry()],
  memberConversationIds: {},
  currentPhaseIndex: 1,
  currentPhaseName: "Synthesis",
  synthesizedAnswer: null,
  depth: 0,
  taskList: null,
  dynamicMembers: [],
  createdAgentIds: [],
  retainedAgentIds: [],
  created: "2026-11-20T10:00:00Z",
  lastModified: "2026-11-20T10:05:00Z",
  ...over,
});

describe("BoardTranscript — turn outcomes", () => {
  it("renders a timed-out OPINION turn as a failure notice with its reason, never its content", () => {
    renderWithProviders(
      <BoardTranscript
        boardId="g-1"
        transcript={[entry({ outcome: "TIMED_OUT", content: "leftover", errorReason: "Timeout after 60s" })]}
      />,
    );
    const notice = screen.getByTestId("board-error-entry");
    expect(notice).toHaveTextContent("Timed out — Timeout after 60s");
    expect(screen.queryByText(/leftover/)).not.toBeInTheDocument();
  });

  it("renders a skipped turn of any type as skipped", () => {
    renderWithProviders(
      <BoardTranscript
        boardId="g-1"
        transcript={[entry({ type: "CRITIQUE", outcome: "SKIPPED", content: null, errorReason: "Agent not deployed" })]}
      />,
    );
    expect(screen.getByText(/Skipped/)).toBeInTheDocument();
    expect(screen.getByText(/Agent not deployed/)).toBeInTheDocument();
  });

  it("keeps rendering legacy entries without an outcome as before", () => {
    renderWithProviders(
      <BoardTranscript boardId="g-1" transcript={[entry(), entry({ type: "ERROR", content: null, errorReason: "Agent unavailable" })]} />,
    );
    expect(screen.getByText("My position.")).toBeInTheDocument();
    expect(screen.getByTestId("board-error-entry")).toHaveTextContent("Agent unavailable");
  });
});

describe("BoardTranscript — discussion outcome", () => {
  it("says a COMPLETED round has no answer, in words", () => {
    renderWithProviders(
      <BoardTranscript
        boardId="g-1"
        transcript={[entry()]}
        state="COMPLETED"
        outcome="NO_ANSWER"
        outcomeReason="SYNTHESIS_FAILED"
      />,
    );
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "noAnswer");
    expect(screen.getByTestId("discussion-outcome-reason")).toHaveTextContent("The synthesis turn failed");
  });

  it("shows no notice while the discussion is live, or for a plain answer", () => {
    const { rerender } = renderWithProviders(
      <BoardTranscript boardId="g-1" transcript={[entry()]} isLive state="COMPLETED" outcome="FAILED" />,
    );
    expect(screen.queryByTestId("discussion-outcome-notice")).not.toBeInTheDocument();
    rerender(<BoardTranscript boardId="g-1" transcript={[entry()]} state="COMPLETED" outcome="ANSWERED" />);
    expect(screen.queryByTestId("discussion-outcome-notice")).not.toBeInTheDocument();
  });
});

describe("BoardTranscript — a failed synthesis turn", () => {
  it("renders it as a failure and still shows the decision card", () => {
    const decision = {
      type: "VERDICT",
      outcome: "Ship",
      winner: "Pro",
      tally: {},
      dissents: [],
      decidedAt: "2026-11-20T10:05:00Z",
    } as unknown as DecisionRecord;
    renderWithProviders(
      <BoardTranscript
        boardId="g-1"
        decision={decision}
        transcript={[
          entry(),
          entry({ type: "SYNTHESIS", outcome: "FAILED", content: null, errorReason: "Agent execution failed" }),
        ]}
      />,
    );
    expect(screen.getByTestId("board-error-entry")).toHaveTextContent("Failed — Agent execution failed");
    expect(screen.getByTestId("decision-record")).toBeInTheDocument();
  });
});

describe("ConversationViewer — discussion outcome", () => {
  it("passes the stored outcome to the transcript", async () => {
    server.use(
      http.get("*/groups/:groupId/conversations/:convId", () =>
        HttpResponse.json(conversation({ outcome: "FAILED", outcomeReason: "NO_MEMBER_ANSWERED" })),
      ),
    );
    renderWithProviders(<ConversationViewer groupId="g-1" conversationId="gc-1" />);
    await waitFor(() =>
      expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "failed"),
    );
    expect(screen.getByTestId("discussion-outcome-reason")).toHaveTextContent("No member answered.");
  });
});

describe("SessionHistory — state badge", () => {
  it("does not badge a COMPLETED session without an answer as Completed", async () => {
    server.use(
      http.get("*/groups/:groupId/conversations", () =>
        HttpResponse.json([
          conversation({ id: "gc-ok", originalQuestion: "Answered one", outcome: "ANSWERED" }),
          conversation({ id: "gc-none", originalQuestion: "Unanswered one", outcome: "NO_ANSWER", outcomeReason: "SYNTHESIS_FAILED" }),
          conversation({ id: "gc-fail", originalQuestion: "Failed round", outcome: "FAILED", outcomeReason: "NO_MEMBER_ANSWERED" }),
          conversation({ id: "gc-legacy", originalQuestion: "Legacy one" }),
        ]),
      ),
    );
    renderWithProviders(<SessionHistory groupId="g-1" selectedId={null} onSelect={() => {}} />);

    const rowOf = async (question: string) => (await screen.findByText(question)).closest("button")!;
    expect(await rowOf("Answered one")).toHaveTextContent("Completed");
    expect(await rowOf("Unanswered one")).toHaveTextContent("No answer");
    expect(await rowOf("Unanswered one")).not.toHaveTextContent("Completed");
    expect(await rowOf("Failed round")).toHaveTextContent("Round failed");
    expect(await rowOf("Legacy one")).toHaveTextContent("Completed");
  });
});

describe("generateMarkdown — outcomes", () => {
  it("states an unanswered outcome and leaves a failed turn's content out", () => {
    const md = generateMarkdown(
      conversation({
        outcome: "NO_ANSWER",
        outcomeReason: "SYNTHESIS_NOT_RUN",
        transcript: [entry({ outcome: "TIMED_OUT", content: "leftover", errorReason: "Timeout after 60s" })],
      }),
    );
    expect(md).toContain("**Round result:** No answer — The synthesis phase never ran, so there is no final answer.");
    expect(md).toContain("Analyst (Timed out)");
    expect(md).toContain("> Timeout after 60s");
    expect(md).not.toContain("leftover");
  });

  it("exports a failed synthesis as a failure with its reason, not as an empty Synthesis", () => {
    const md = generateMarkdown(
      conversation({
        transcript: [entry({ type: "SYNTHESIS", outcome: "FAILED", content: null, errorReason: "Agent execution failed" })],
      }),
    );
    expect(md).not.toContain("## Synthesis");
    expect(md).toContain("Analyst (Failed)");
    expect(md).toContain("> Agent execution failed");
  });

  it("titles a failed round of a discussion that answered before as a round failure", () => {
    const md = generateMarkdown(
      conversation({ state: "CLOSED", outcome: "FAILED", outcomeReason: "NO_MEMBER_ANSWERED", answeredRounds: 2 }),
    );
    expect(md).toContain("**Round result:** This round failed — No member answered.");
  });
});

describe("BoardTranscript — decision card per round", () => {
  it("does not attach this round's decision to an earlier round's synthesis", () => {
    const decision = {
      type: "VERDICT",
      outcome: "Ship",
      winner: "Pro",
      tally: {},
      dissents: [],
      decidedAt: "2026-11-20T10:05:00Z",
    } as unknown as DecisionRecord;
    const { container } = renderWithProviders(
      <BoardTranscript
        boardId="g-1"
        decision={decision}
        transcript={[
          entry({ type: "QUESTION", content: "Round 1?", speakerAgentId: "user", phaseIndex: -1 }),
          entry({ type: "SYNTHESIS", content: "Round 1 answer." }),
          entry({ type: "QUESTION", content: "Round 2?", speakerAgentId: "user", phaseIndex: -1 }),
          entry({ content: "Round 2 opinion." }),
        ]}
      />,
    );
    const card = screen.getByTestId("decision-record");
    const text = container.textContent ?? "";
    // The card trails the current round instead of sitting above round 1's synthesis.
    expect(text.indexOf("Round 2 opinion.")).toBeLessThan(text.indexOf(card.textContent ?? "\u0000"));
  });
});

