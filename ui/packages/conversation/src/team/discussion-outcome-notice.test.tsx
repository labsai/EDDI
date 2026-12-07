import { describe, expect, it } from "vitest";
import { render, screen } from "@testing-library/react";
import { createInstance } from "i18next";
import { I18nextProvider, initReactI18next } from "react-i18next";
import type { ReactNode } from "react";
import { TEAM_ENGLISH } from "./i18n";
import { DiscussionOutcomeNotice } from "./discussion-outcome-notice";
import { outcomeReasonText, turnOutcomeLabel } from "./outcome-labels";

/*
 * A COMPLETED discussion is not necessarily an answered one (backend contract of
 * labsai/EDDI#1479): the notice is what keeps a round without an answer from
 * reading as a success, in both apps.
 */

const i18n = createInstance();
void i18n.use(initReactI18next).init({
  lng: "en",
  resources: { en: { translation: TEAM_ENGLISH } },
  interpolation: { escapeValue: false },
});
const wrap = (ui: ReactNode) => render(<I18nextProvider i18n={i18n}>{ui}</I18nextProvider>);
const t = i18n.t.bind(i18n) as unknown as (key: string, fallback: string) => string;

describe("DiscussionOutcomeNotice", () => {
  it("says a COMPLETED round without an answer has none, and why, in words", () => {
    wrap(<DiscussionOutcomeNotice state="COMPLETED" outcome="NO_ANSWER" outcomeReason="SYNTHESIS_FAILED" />);
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "noAnswer");
    expect(screen.getByTestId("discussion-outcome-title")).toHaveTextContent("No answer");
    expect(screen.getByTestId("discussion-outcome-reason")).toHaveTextContent(
      "The synthesis turn failed, so there is no final answer.",
    );
    expect(screen.queryByText("SYNTHESIS_FAILED")).not.toBeInTheDocument();
  });

  it("calls a failed round of a COMPLETED discussion a round failure that can be continued", () => {
    wrap(<DiscussionOutcomeNotice state="COMPLETED" outcome="FAILED" outcomeReason="NO_MEMBER_ANSWERED" />);
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "failed");
    expect(screen.getByTestId("discussion-outcome-title")).toHaveTextContent("This round failed");
    expect(screen.getByText(/you can continue the discussion/)).toBeInTheDocument();
  });

  it("calls a FAILED discussion failed, without offering to continue", () => {
    wrap(<DiscussionOutcomeNotice state="FAILED" outcome="FAILED" outcomeReason="DISCUSSION_ERROR" />);
    expect(screen.getByTestId("discussion-outcome-title")).toHaveTextContent("The discussion failed");
    expect(screen.queryByText(/you can continue the discussion/)).not.toBeInTheDocument();
  });

  it("calls a failed round of a CLOSED discussion that answered before a round failure, without a continue line", () => {
    wrap(
      <DiscussionOutcomeNotice state="CLOSED" outcome="FAILED" outcomeReason="NO_MEMBER_ANSWERED" answeredRounds={2} />,
    );
    expect(screen.getByTestId("discussion-outcome-title")).toHaveTextContent("This round failed");
    expect(screen.queryByText(/you can continue the discussion/)).not.toBeInTheDocument();
  });

  it("goes by answeredRounds over the state: none answered is a failed discussion", () => {
    wrap(<DiscussionOutcomeNotice state="COMPLETED" outcome="FAILED" outcomeReason="NO_MEMBER_ANSWERED" answeredRounds={0} />);
    expect(screen.getByTestId("discussion-outcome-title")).toHaveTextContent("The discussion failed");
  });

  it("notes an answer the turn limit cut short", () => {
    wrap(<DiscussionOutcomeNotice state="COMPLETED" outcome="ANSWERED" outcomeReason="TURN_LIMIT_REACHED" />);
    expect(screen.getByTestId("discussion-outcome-notice")).toHaveAttribute("data-verdict", "answeredCutShort");
  });

  it("renders nothing for a plain answer, no outcome (legacy, running, cancelled) or a rejection", () => {
    const { container } = wrap(
      <>
        <DiscussionOutcomeNotice state="COMPLETED" outcome="ANSWERED" outcomeReason={null} />
        <DiscussionOutcomeNotice state="COMPLETED" outcome={null} outcomeReason={null} />
        <DiscussionOutcomeNotice state="CANCELLED" outcome={undefined} outcomeReason={undefined} />
        <DiscussionOutcomeNotice state="REJECTED" outcome="NO_ANSWER" outcomeReason="REJECTED_BY_HUMAN" />
      </>,
    );
    expect(container).toBeEmptyDOMElement();
  });
});

describe("outcome labels", () => {
  it("humanizes a reason code this build does not know rather than dropping it", () => {
    expect(outcomeReasonText(t, "SOMETHING_NEW")).toBe("Something new");
    expect(outcomeReasonText(t, null)).toBeNull();
  });

  it("labels the three ways a turn can produce nothing", () => {
    expect(turnOutcomeLabel(t, "TIMED_OUT")).toBe("Timed out");
    expect(turnOutcomeLabel(t, "FAILED")).toBe("Failed");
    expect(turnOutcomeLabel(t, "SKIPPED")).toBe("Skipped");
    expect(turnOutcomeLabel(t, "ANSWERED")).toBeNull();
  });
});
