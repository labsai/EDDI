import { beforeAll, describe, expect, it, vi } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { AgentResponseCard } from "@/components/groups/agent-response-card";
import { DiscussionTranscript } from "../discussion-transcript";
import type { GroupConversation, TranscriptEntry } from "@eddi/app-kit/lib/api/groups";
import { freshGroupStreamState } from "@eddi/conversation/team";

/*
 * The group-discussion outcome contract (labsai/EDDI#1479) in the Manager: a
 * COMPLETED discussion whose latest round did not answer must not look like a
 * success, and a member turn that did not answer must not look like something
 * the member said — whatever its entry type.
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

beforeAll(() => {
  window.HTMLElement.prototype.scrollIntoView = vi.fn();
  window.HTMLElement.prototype.scrollTo = vi.fn();
});

describe("AgentResponseCard — turn outcomes", () => {
  it("renders a timed-out OPINION turn as a notice with its reason, never as content", () => {
    renderWithProviders(
      <AgentResponseCard
        entry={entry({ outcome: "TIMED_OUT", content: null, errorReason: "Timeout after 60s" })}
      />,
    );
    const notice = screen.getByTestId("transcript-unanswered-turn");
    expect(notice).toHaveAttribute("data-outcome", "TIMED_OUT");
    expect(notice).toHaveTextContent("Timed out");
    expect(notice).toHaveTextContent("Timeout after 60s");
    expect(screen.queryByText("No response")).not.toBeInTheDocument();
  });

  it("drops the content of a non-answered turn even if a document still carries it", () => {
    renderWithProviders(
      <AgentResponseCard entry={entry({ outcome: "FAILED", content: "stale text", errorReason: "Agent execution failed" })} />,
    );
    expect(screen.getByTestId("transcript-unanswered-turn")).toHaveTextContent("Agent execution failed");
    expect(screen.queryByText("stale text")).not.toBeInTheDocument();
  });

  it("reads a legacy ERROR entry without an outcome as failed", () => {
    renderWithProviders(<AgentResponseCard entry={entry({ type: "ERROR", content: null, errorReason: "Agent unavailable" })} />);
    expect(screen.getByTestId("transcript-unanswered-turn")).toHaveAttribute("data-outcome", "FAILED");
  });

  it("keeps an answered entry with a reviewer-edit marker as content", () => {
    renderWithProviders(<AgentResponseCard entry={entry({ outcome: "ANSWERED", errorReason: "reviewer-edit" })} />);
    expect(screen.queryByTestId("transcript-unanswered-turn")).not.toBeInTheDocument();
    expect(screen.getByText("My position.")).toBeInTheDocument();
  });

  it("shows a live placeholder still speaking as speaking, not as failed", () => {
    renderWithProviders(<AgentResponseCard entry={entry({ content: null })} isSpeaking />);
    expect(screen.queryByTestId("transcript-unanswered-turn")).not.toBeInTheDocument();
  });
});

describe("DiscussionTranscript — discussion outcomes", () => {
  it("does not call a COMPLETED round without an answer completed, and says why", () => {
    renderWithProviders(
      <DiscussionTranscript
        conversation={conversation({ outcome: "NO_ANSWER", outcomeReason: "SYNTHESIS_NOT_RUN" })}
        discussionStyle="ROUND_TABLE"
      />,
    );
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "noAnswer");
    expect(screen.getByTestId("discussion-outcome-reason")).toHaveTextContent("The synthesis phase never ran");
    expect(screen.queryByText("Completed")).not.toBeInTheDocument();
    // The state chip and the notice's title both say so.
    expect(screen.getAllByText("No answer").length).toBe(2);
  });

  it("shows a failed round of a continuable discussion as a round failure", () => {
    renderWithProviders(
      <DiscussionTranscript
        conversation={conversation({ outcome: "FAILED", outcomeReason: "NO_MEMBER_ANSWERED" })}
        discussionStyle="ROUND_TABLE"
      />,
    );
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "failed");
    expect(screen.getAllByText("Round failed").length).toBeGreaterThan(0);
  });

  it("renders a legacy document without an outcome as before", () => {
    renderWithProviders(
      <DiscussionTranscript conversation={conversation({ synthesizedAnswer: "Yes." })} discussionStyle="ROUND_TABLE" />,
    );
    expect(screen.queryByTestId("discussion-outcome-notice")).not.toBeInTheDocument();
    expect(screen.getByText("Completed")).toBeInTheDocument();
  });

  it("reads the live outcome from group_complete", () => {
    const stream = {
      ...freshGroupStreamState(),
      conversationId: "gc-1",
      state: "COMPLETED" as const,
      transcript: [entry({ type: "QUESTION", content: "Ship it?", speakerAgentId: "user", phaseIndex: -1 })],
      outcome: "NO_ANSWER" as const,
      outcomeReason: "NO_DECISION",
    };
    renderWithProviders(<DiscussionTranscript conversation={null} streamState={stream} discussionStyle="ROUND_TABLE" />);
    expect(screen.getByTestId("discussion-outcome-reason")).toHaveTextContent("without a decision");
  });
});
