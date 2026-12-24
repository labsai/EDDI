import { beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { screen, fireEvent, within } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { DiscussionTranscript } from "../discussion-transcript";
import type { GroupConversation } from "@eddi/app-kit/lib/api/groups";
import type { GroupStreamState } from "@eddi/app-kit/hooks/use-group-discussion-stream";

const mockConversation: GroupConversation = {
  id: "conv-1",
  groupId: "group-1",
  userId: "user-1",
  state: "COMPLETED",
  originalQuestion: "Is AI ready for safety-critical systems?",
  transcript: [
    {
      speakerAgentId: "agent-1",
      speakerDisplayName: "Safety AI",
      content: "No, it lacks deterministic guarantees.",
      phaseIndex: 0,
      phaseName: "Opinion",
      type: "OPINION",
      timestamp: "2026-06-09T12:00:00Z",
      errorReason: null,
      targetAgentId: null,
    },
    {
      speakerAgentId: "agent-2",
      speakerDisplayName: "Optimist AI",
      content: "Yes, probabilistic safety is sufficient.",
      phaseIndex: 0,
      phaseName: "Opinion",
      type: "OPINION",
      timestamp: "2026-06-09T12:01:00Z",
      errorReason: null,
      targetAgentId: null,
    },
    {
      speakerAgentId: "agent-1",
      speakerDisplayName: "Safety AI",
      content: "We must synthesize a hybrid architecture.",
      phaseIndex: 2,
      phaseName: "Synthesis",
      type: "SYNTHESIS",
      timestamp: "2026-06-09T12:05:00Z",
      errorReason: null,
      targetAgentId: null,
    },
  ],
  memberConversationIds: {},
  currentPhaseIndex: 2,
  currentPhaseName: "Synthesis",
  synthesizedAnswer: "### Hybrid Systems\nWe need both deterministic guardrails and LLMs.",
  depth: 0,
  taskList: null,
  dynamicMembers: [],
  createdAgentIds: [],
  retainedAgentIds: [],
  created: "2026-06-09T12:00:00.000Z",
  lastModified: "2026-06-09T12:05:00.000Z",
};

describe("DiscussionTranscript", () => {
  const mockWriteText = vi.fn();

  beforeAll(() => {
    window.HTMLElement.prototype.scrollIntoView = vi.fn();
    window.HTMLElement.prototype.scrollTo = vi.fn();
    
    if (typeof navigator !== "undefined") {
      if (!navigator.clipboard) {
        Object.defineProperty(navigator, "clipboard", {
          value: { writeText: mockWriteText },
          writable: true,
          configurable: true,
        });
      } else {
        vi.spyOn(navigator.clipboard, "writeText").mockImplementation(mockWriteText);
      }
    }
  });

  beforeEach(() => {
    mockWriteText.mockReset();
  });

  it("renders ready to discuss empty state when conversation is null", () => {
    renderWithProviders(<DiscussionTranscript conversation={null} />);

    expect(screen.getByText("Ready to discuss")).toBeInTheDocument();
    expect(screen.getByText(/Select a past discussion/)).toBeInTheDocument();
  });

  it("renders skeleton loader when isLoading is true", () => {
    const { container } = renderWithProviders(
      <DiscussionTranscript conversation={null} isLoading={true} />
    );

    // Skeletons should be rendered
    const skeletons = container.querySelectorAll(".animate-pulse");
    expect(skeletons.length).toBeGreaterThan(0);
  });

  it("renders static conversation question header and metadata", () => {
    renderWithProviders(
      <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />
    );

    expect(screen.getByText("Is AI ready for safety-critical systems?")).toBeInTheDocument();
    expect(screen.getByText("Completed")).toBeInTheDocument();
  });

  it("renders phase flow steps and highlights current phase progress", () => {
    renderWithProviders(
      <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />
    );

    // Checks breadcrumb steps (Opinion, Discussion, Synthesis)
    expect(screen.getAllByText("Opinion").length).toBeGreaterThan(0);
    expect(screen.getAllByText("Discussion").length).toBeGreaterThan(0);
    expect(screen.getAllByText("Synthesis").length).toBeGreaterThan(0);
  });

  it("groups entries by phase and renders agent responses", () => {
    renderWithProviders(
      <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />
    );

    // Checks agent response details
    expect(screen.getAllByText("Safety AI").length).toBeGreaterThan(0);
    expect(screen.getByText("No, it lacks deterministic guarantees.")).toBeInTheDocument();
    expect(screen.getByText("Optimist AI")).toBeInTheDocument();
    expect(screen.getByText("Yes, probabilistic safety is sufficient.")).toBeInTheDocument();
  });

  it("renders synthesized answer card and supports copying content", async () => {
    renderWithProviders(
      <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />
    );

    expect(screen.getByTestId("synthesis-card")).toBeInTheDocument();
    expect(screen.getByText("Hybrid Systems")).toBeInTheDocument();

    const copyBtn = screen.getByRole("button", { name: "Copy" });
    fireEvent.click(copyBtn);

    expect(mockWriteText).toHaveBeenCalledWith("### Hybrid Systems\nWe need both deterministic guardrails and LLMs.");
  });

  it("renders the approval banner for an AWAITING_APPROVAL conversation and wires the decision callbacks", () => {
    const onApprove = vi.fn();
    const onCancelDiscussion = vi.fn();
    const conv: GroupConversation = {
      ...mockConversation,
      id: "gc-1",
      state: "AWAITING_APPROVAL",
    };
    renderWithProviders(
      <DiscussionTranscript
        conversation={conv}
        discussionStyle="ROUND_TABLE"
        onApprove={onApprove}
        onCancelDiscussion={onCancelDiscussion}
      />,
    );

    expect(screen.getByTestId("approval-banner")).toBeInTheDocument();

    // Approve/Cancel now require confirming in a dialog before firing.
    fireEvent.click(screen.getByTestId("approve-button"));
    fireEvent.click(
      within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" }),
    );
    expect(onApprove).toHaveBeenCalledWith("gc-1", "APPROVED", undefined, undefined);

    fireEvent.click(screen.getByTestId("cancel-button"));
    fireEvent.click(
      within(screen.getByRole("dialog")).getByRole("button", {
        name: "Cancel discussion",
      }),
    );
    expect(onCancelDiscussion).toHaveBeenCalledWith("gc-1");
  });

  it("renders live streaming state and speaking indicators", () => {
    const mockStreamState: GroupStreamState = {
      conversationId: "conv-test-1", isStreaming: true,
      state: "IN_PROGRESS",
      startedAt: "2026-06-09T12:00:00.000Z",
      transcript: [
        {
          speakerAgentId: "agent-1",
          speakerDisplayName: "Safety AI",
          content: "I am drafting safety guidelines.",
          phaseIndex: 0,
          phaseName: "Opinion",
          type: "OPINION",
          timestamp: "2026-06-09T12:01:00Z",
          errorReason: null,
          targetAgentId: null,
        },
        {
          speakerAgentId: "agent-2",
          speakerDisplayName: "Optimist AI",
          content: null, // Still speaking
          phaseIndex: 0,
          phaseName: "Opinion",
          type: "OPINION",
          timestamp: "2026-06-09T12:02:00Z",
          errorReason: null,
          targetAgentId: null,
        },
      ],
      currentPhase: { index: 0, name: "Opinion", type: "OPINION" },
      activeSpeakers: new Set(["agent-2"]),
      synthesizedAnswer: null,
      decision: null,
      convergence: new Map(),
      error: null,
      errorKind: null,
      taskPlan: null,
      taskVerifications: new Map(),
      tasksInProgress: new Set(),
      tasksCompleted: new Set(),
      hitlPause: null,
      hitlResume: null,
      cancelInfo: null,
      humanInputRequest: null,
      retroRecorded: [],
      artifactUpdates: [],
      teamHandoffs: [],
      memberCosts: new Map(),
      stances: new Map(),
      memberToolCalls: new Map(),
      interrupted: false,
      connected: true,
      cancelRequested: false,
      cancelError: null,
      roundStartIndex: 0,
    };

    renderWithProviders(
      <DiscussionTranscript
        conversation={null}
        streamState={mockStreamState}
        discussionStyle="ROUND_TABLE"
      />
    );

    // Live badge
    expect(screen.getByText("● LIVE")).toBeInTheDocument();
    expect(screen.getByText("Agents are discussing…")).toBeInTheDocument();
    expect(screen.getByText("1 speaking")).toBeInTheDocument();

    // Check typing indicator for active speaker (agent-2 / Optimist AI)
    // The response card is rendered but isSpeaking prop is true.
    expect(screen.getByText("Optimist AI")).toBeInTheDocument();
  });

  it("renders stream error banner", () => {
    const mockStreamStateWithError: GroupStreamState = {
      conversationId: "conv-test-1", isStreaming: false,
      state: "FAILED",
      startedAt: "2026-06-09T12:00:00.000Z",
      transcript: [],
      currentPhase: null,
      activeSpeakers: new Set(),
      synthesizedAnswer: null,
      decision: null,
      convergence: new Map(),
      error: "SSE Connection Aborted",
      errorKind: "generic",
      taskPlan: null,
      taskVerifications: new Map(),
      tasksInProgress: new Set(),
      tasksCompleted: new Set(),
      hitlPause: null,
      hitlResume: null,
      cancelInfo: null,
      humanInputRequest: null,
      retroRecorded: [],
      artifactUpdates: [],
      teamHandoffs: [],
      memberCosts: new Map(),
      stances: new Map(),
      memberToolCalls: new Map(),
      interrupted: false,
      connected: true,
      cancelRequested: false,
      cancelError: null,
      roundStartIndex: 0,
    };

    renderWithProviders(
      <DiscussionTranscript
        conversation={null}
        streamState={mockStreamStateWithError}
        discussionStyle="ROUND_TABLE"
      />
    );

    expect(screen.getByText("⚠️ SSE Connection Aborted")).toBeInTheDocument();
  });

  // I9 — transcript windowing indicator.
  it("shows the windowing indicator once the persisted conversation carries a rolling summary", () => {
    renderWithProviders(
      <DiscussionTranscript
        conversation={{ ...mockConversation, summaryUpToIndex: 12, transcriptSummary: "Earlier: the group debated X and Y." }}
        discussionStyle="ROUND_TABLE"
      />,
    );

    const badge = screen.getByTestId("transcript-window-summary");
    expect(badge).toHaveTextContent("12");
    expect(badge).toHaveAttribute("title", "Earlier: the group debated X and Y.");
  });

  it("hides the windowing indicator when the conversation was never windowed", () => {
    renderWithProviders(
      <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />,
    );

    expect(screen.queryByTestId("transcript-window-summary")).not.toBeInTheDocument();
  });

  // The pinned question header: "Show more" could not be undone without a reload.
  //
  // Expanding removed the line clamp and nothing replaced it, so a long brief grew
  // the `shrink-0` header past the bottom of an `overflow-hidden` pane and took the
  // "Show less" button with it. The transcript below is the scroll container, not the
  // header, so nothing could be scrolled back to reach the toggle.
  describe("long question header", () => {
    const longQuestion = "A very long grant brief. ".repeat(40);

    function renderLongQuestion() {
      return renderWithProviders(
        <DiscussionTranscript
          conversation={{ ...mockConversation, originalQuestion: longQuestion }}
          discussionStyle="ROUND_TABLE"
        />,
      );
    }

    it("clamps the question and offers a toggle", () => {
      renderLongQuestion();

      expect(screen.getByTestId("discussion-question")).toHaveClass("line-clamp-4");
      expect(screen.getByTestId("discussion-question-toggle")).toHaveTextContent("Show more");
    });

    it("bounds the expanded question so its own toggle stays reachable", () => {
      renderLongQuestion();

      fireEvent.click(screen.getByTestId("discussion-question-toggle"));

      const question = screen.getByTestId("discussion-question");
      expect(question).not.toHaveClass("line-clamp-4");
      // The property that was broken: expanded text is height-bounded AND scrolls
      // itself, so the header cannot grow past the pane and hide the toggle.
      expect(question.className).toMatch(/max-h-\[[^\]]+\]/);
      expect(question).toHaveClass("overflow-y-auto");
    });

    it("can be collapsed again without a reload", () => {
      renderLongQuestion();

      const toggle = screen.getByTestId("discussion-question-toggle");
      fireEvent.click(toggle);
      expect(screen.getByTestId("discussion-question-toggle")).toHaveTextContent("Show less");

      fireEvent.click(screen.getByTestId("discussion-question-toggle"));

      expect(screen.getByTestId("discussion-question")).toHaveClass("line-clamp-4");
      expect(screen.getByTestId("discussion-question-toggle")).toHaveTextContent("Show more");
    });

    it("leaves a short question unclamped and unbounded", () => {
      renderWithProviders(
        <DiscussionTranscript conversation={mockConversation} discussionStyle="ROUND_TABLE" />,
      );

      const question = screen.getByTestId("discussion-question");
      expect(question).not.toHaveClass("line-clamp-4");
      expect(question).not.toHaveClass("overflow-y-auto");
      expect(screen.queryByTestId("discussion-question-toggle")).not.toBeInTheDocument();
    });
  });
});

describe("DiscussionTranscript — the group approval card", () => {
  const paused = (over: Partial<GroupConversation> = {}): GroupConversation => ({
    ...mockConversation,
    id: "gc-1",
    state: "AWAITING_APPROVAL",
    pausedAt: "2026-06-09T12:05:00Z",
    pausedPhaseName: "Review",
    hitlPauseType: "PHASE",
    ...over,
  });

  it("holds Approve while only the stream says AWAITING_APPROVAL (the pause is not stored yet), Reject stays available", () => {
    const streamOnly = {
      conversationId: "gc-1",
      isStreaming: false,
      state: "AWAITING_APPROVAL",
      transcript: [],
      activeSpeakers: new Set<string>(),
      convergence: new Map(),
      taskVerifications: new Map(),
      tasksInProgress: new Set<string>(),
      tasksCompleted: new Set<string>(),
      hitlPause: { reason: "Needs sign-off", phaseName: "Review", granularity: "TASK" },
      memberCosts: new Map(),
      stances: new Map(),
      memberToolCalls: new Map(),
      retroRecorded: [],
      artifactUpdates: [],
      teamHandoffs: [],
    } as unknown as GroupStreamState;
    renderWithProviders(
      <DiscussionTranscript conversation={null} streamState={streamOnly} discussionStyle="ROUND_TABLE" onApprove={vi.fn()} />,
    );
    expect(screen.getByTestId("approval-details-pending")).toBeInTheDocument();
    expect(screen.getByTestId("approve-button")).toBeDisabled();
    expect(screen.getByTestId("reject-button")).not.toBeDisabled();
  });

  it("PHASE: Approve + confirm (two steps), then collapses into a receipt naming the phase", () => {
    const onApprove = vi.fn();
    const { rerender } = renderWithProviders(
      <DiscussionTranscript conversation={paused()} discussionStyle="ROUND_TABLE" onApprove={onApprove} />,
    );
    expect(screen.getByTestId("approve-button")).toBeEnabled();
    fireEvent.click(screen.getByTestId("approve-button"));
    fireEvent.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" }));
    expect(onApprove).toHaveBeenCalledWith("gc-1", "APPROVED", undefined, undefined);
    rerender(
      <DiscussionTranscript conversation={paused()} discussionStyle="ROUND_TABLE" onApprove={onApprove} isDeciding />,
    );
    expect(screen.getByTestId("approval-decision-summary")).toHaveAttribute("data-verdict", "APPROVED");
    expect(screen.getByTestId("approval-decision-summary-phase")).toHaveTextContent("Review");
  });

  it("TASK: per-task toggles are optional; the receipt lists per-task outcomes", () => {
    const tasks = {
      ...mockConversation.taskList,
      tasks: [
        { id: "t1", status: "AWAITING_APPROVAL" },
        { id: "t2", status: "AWAITING_APPROVAL" },
      ],
    } as unknown as GroupConversation["taskList"];
    const conv = paused({ hitlPauseType: "TASK", taskList: tasks });
    const onApprove = vi.fn();
    const { rerender } = renderWithProviders(
      <DiscussionTranscript conversation={conv} discussionStyle="ROUND_TABLE" onApprove={onApprove} />,
    );
    fireEvent.click(screen.getByTestId("task-reject-t2"));
    fireEvent.click(screen.getByTestId("approve-button"));
    fireEvent.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" }));
    expect(onApprove).toHaveBeenCalledWith("gc-1", "APPROVED", undefined, { t1: "APPROVED", t2: "REJECTED" });
    rerender(<DiscussionTranscript conversation={conv} discussionStyle="ROUND_TABLE" onApprove={onApprove} isDeciding />);
    expect(screen.getByTestId("approval-decision-summary-call-t1")).toHaveAttribute("data-outcome", "APPROVED");
    expect(screen.getByTestId("approval-decision-summary-call-t2")).toHaveAttribute("data-outcome", "REJECTED");
  });
});

describe("DiscussionTranscript — the card survives the stream taking over", () => {
  const tasks = {
    tasks: [
      { id: "t1", status: "AWAITING_APPROVAL" },
      { id: "t2", status: "AWAITING_APPROVAL" },
    ],
  } as unknown as GroupConversation["taskList"];
  const conv: GroupConversation = {
    ...mockConversation,
    id: "gc-1",
    state: "AWAITING_APPROVAL",
    pausedAt: "2026-06-09T12:05:00Z",
    hitlPauseType: "TASK",
    taskList: tasks,
  };
  const stream = (state: string, isStreaming: boolean) =>
    ({
      conversationId: "gc-1",
      isStreaming,
      state,
      transcript: [],
      activeSpeakers: new Set<string>(),
      convergence: new Map(),
      taskVerifications: new Map(),
      tasksInProgress: new Set<string>(),
      tasksCompleted: new Set<string>(),
      hitlPause: null,
      memberCosts: new Map(),
      stances: new Map(),
      memberToolCalls: new Map(),
      retroRecorded: [],
      artifactUpdates: [],
      teamHandoffs: [],
    }) as unknown as GroupStreamState;

  it("keeps the per-task toggles when the resumed stream fails", () => {
    const onApprove = vi.fn();
    const ui = (c: GroupConversation | null, s: GroupStreamState | undefined, deciding: boolean) => (
      <DiscussionTranscript conversation={c} streamState={s} discussionStyle="ROUND_TABLE" onApprove={onApprove} isDeciding={deciding} />
    );
    const { rerender } = renderWithProviders(ui(conv, undefined, false));
    fireEvent.click(screen.getByTestId("task-reject-t2"));
    fireEvent.click(screen.getByTestId("approve-button"));
    fireEvent.click(within(screen.getByRole("dialog")).getByRole("button", { name: "Approve" }));

    // Approving hands the transcript to the live stream: no stored conversation, state IN_PROGRESS.
    rerender(ui(null, stream("IN_PROGRESS", true), true));
    expect(screen.getByTestId("approval-decision-summary-call-t2")).toHaveAttribute("data-outcome", "REJECTED");
    expect(screen.getByTestId("group-approval-slot").className).toContain("hidden");

    // The resume failed.
    rerender(ui(null, stream("FAILED", false), false));
    expect(screen.queryByTestId("approval-decision-summary")).not.toBeInTheDocument();
    expect(screen.getByTestId("group-approval-slot").className).not.toContain("hidden");
    expect(screen.getByTestId("task-reject-t2")).toHaveAttribute("aria-pressed", "true");
    expect(screen.getByTestId("task-approve-t1")).toHaveAttribute("aria-pressed", "false");
  });
});
