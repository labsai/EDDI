import { describe, expect, it, vi } from "vitest";
import { fireEvent, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import type { Agent } from "@eddi/app-kit/lib/api/agents";
import type { AgentHitlConfig, HitlReviewConfig, OversightConfig } from "@eddi/app-kit/lib/api/hitl";
import { gatedToolCategories, hasPauseSettings, oversightProblems, reviewProblems, withoutPauseSettings } from "@/lib/hitl-oversight-config";
import { HitlOversightSection } from "../hitl-oversight-section";
import { HitlConfigSection } from "../agent-config-sections";

function Harness({ initial, onValidity, disabled }: { initial?: AgentHitlConfig; onValidity?: (invalid: boolean) => void; disabled?: boolean }) {
  const [agent, setAgent] = useState<Agent>({ workflows: [], ...(initial && { hitlConfig: initial }) } as Agent);
  return (
    <>
      <HitlOversightSection agent={agent} onChange={setAgent} onValidityChange={onValidity} disabled={disabled} />
      <pre data-testid="draft">{JSON.stringify(agent.hitlConfig ?? null)}</pre>
    </>
  );
}
const draft = () => JSON.parse(screen.getByTestId("draft").textContent ?? "null");
const type = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

/** Every field of the backend's three classes, as it serializes them. */
const review: HitlReviewConfig = {
  allowAnswerEdits: true,
  screenEdits: "OUTPUT_GUARDRAILS",
  maxEditChars: 16000,
  approvalCategory: "github.reply",
  reasonCodes: { FALSE_CLAIM: "States something untrue", OTHER: "Other" },
};
const oversight: OversightConfig = {
  sampledAudit: { rules: [{ match: "http.get:/crm/*", rate: 0.05, category: "crm.read" }], maxSamplesPerCategoryPerDay: 50, reviewWithin: "P3D", includeResult: false },
  autonomyPolicy: {
    defaults: {
      promoteAfter: 30,
      minUneditedRate: 0.9,
      window: "P30D",
      demoteOnReasonCodes: ["FALSE_CLAIM"],
      demoteOnFlaggedSamples: 1,
      promotedSampleRate: 0.1,
      cooldownAfterDemotion: "P14D",
      evidenceChannels: ["MANAGER", "SLACK"],
    },
    categories: { "tool:http.post:*": {} },
  },
};

describe("the server's rules", () => {
  it("accepts a full and an absent configuration", () => {
    expect(reviewProblems(review)).toEqual({});
    expect(oversightProblems(oversight, review)).toEqual({});
    expect({ ...reviewProblems(null), ...oversightProblems(undefined) }).toEqual({});
    expect(oversightProblems({ autonomyPolicy: { defaults: { cooldownAfterDemotion: "P0D", evidenceChannels: ["slack"], window: "P365D" } } })).toEqual({});
  });

  it.each<[HitlReviewConfig, string]>([
    [{ maxEditChars: 0 }, "review.maxEditChars"],
    [{ maxEditChars: 65537 }, "review.maxEditChars"],
    [{ approvalCategory: "GitHub" }, "review.approvalCategory"],
    [{ reasonCodes: {} }, "review.reasonCodes"],
    [{ reasonCodes: { bad: "x" } }, "review.reasonCodes.bad"],
    [{ reasonCodes: { OK_CODE: " " } }, "review.reasonCodes.OK_CODE"],
    [{ reasonCodes: Object.fromEntries(Array.from({ length: 31 }, (_, i) => [`CODE_${i}`, "x"])) }, "review.reasonCodes"],
  ])("refuses review %j", (config, path) => {
    expect(Object.keys(reviewProblems(config))).toEqual([path]);
  });

  it.each<[OversightConfig, string]>([
    [{ sampledAudit: { rules: [{ match: "", rate: 0.1 }] } }, "audit.rules.0.match"],
    [{ sampledAudit: { rules: [{ match: "a", rate: 0.1 }, { match: "a", rate: 0.2 }] } }, "audit.rules.1.match"],
    [{ sampledAudit: { rules: [{ match: "a", rate: 1.1 }] } }, "audit.rules.0.rate"],
    [{ sampledAudit: { rules: [{ match: "a" }] } }, "audit.rules.0.rate"],
    [{ sampledAudit: { rules: [{ match: "a", rate: 0, category: "a b" }] } }, "audit.rules.0.category"],
    [{ sampledAudit: { maxSamplesPerCategoryPerDay: 1001 } }, "audit.maxSamplesPerCategoryPerDay"],
    [{ sampledAudit: { reviewWithin: "PT30M" } }, "audit.reviewWithin"],
    [{ sampledAudit: { reviewWithin: "P31D" } }, "audit.reviewWithin"],
    [{ autonomyPolicy: { defaults: { promoteAfter: 4 } } }, "policy.defaults.promoteAfter"],
    [{ autonomyPolicy: { defaults: { promotedSampleRate: 0 } } }, "policy.defaults.promotedSampleRate"],
    [{ autonomyPolicy: { defaults: { window: "PT12H" } } }, "policy.defaults.window"],
    [{ autonomyPolicy: { defaults: { evidenceChannels: [] } } }, "policy.defaults.evidenceChannels"],
    [{ autonomyPolicy: { defaults: { evidenceChannels: ["TIMEOUT"] } } }, "policy.defaults.evidenceChannels"],
    [{ autonomyPolicy: { categories: { "a b": {} } } }, "policy.categories.a b"],
    [{ autonomyPolicy: { categories: { x: { demoteOnFlaggedSamples: 101 } } } }, "policy.categories.x.demoteOnFlaggedSamples"],
  ])("refuses oversight %j", (config, path) => {
    expect(Object.keys(oversightProblems(config))).toEqual([path]);
  });

  it("checks serious reasons against the agent's own list", () => {
    const config = { autonomyPolicy: { defaults: { demoteOnReasonCodes: ["TONE"] } } };
    expect(oversightProblems(config)).toEqual({});
    expect(Object.keys(oversightProblems(config, review))).toEqual(["policy.defaults.demoteOnReasonCodes"]);
  });
});

describe("pause settings and oversight share one object", () => {
  it("tells them apart", () => {
    expect(hasPauseSettings(undefined)).toBe(false);
    expect(hasPauseSettings({})).toBe(true);
    expect(hasPauseSettings({ review })).toBe(false);
    // What the backend stores for an agent that has only review and oversight.
    expect(hasPauseSettings({ review, oversight, timeoutPolicy: "WAIT_INDEFINITELY", onRejection: "SKIP" })).toBe(false);
    expect(hasPauseSettings({ timeoutPolicy: "WAIT_INDEFINITELY", onRejection: "SKIP" })).toBe(true);
    expect(hasPauseSettings({ review, timeoutPolicy: "AUTO_REJECT", approvalTimeout: "PT1H" })).toBe(true);
    expect(hasPauseSettings({ review, pauseReason: "Refund" })).toBe(true);
  });
  it("switching pauses off keeps review and oversight", () => {
    expect(withoutPauseSettings({ timeoutPolicy: "WAIT_INDEFINITELY" })).toBeUndefined();
    expect(withoutPauseSettings({ timeoutPolicy: "WAIT_INDEFINITELY", oversight })).toEqual({ oversight });
  });
  it("so the Human-in-the-Loop switch leaves them alone", () => {
    const onChange = vi.fn();
    renderWithProviders(<HitlConfigSection agent={{ hitlConfig: { pauseReason: "Refund", oversight } } as Agent} onChange={onChange} />);
    expect(screen.getByTestId("hitl-config-enabled")).toBeChecked();
    fireEvent.click(screen.getByTestId("hitl-config-enabled"));
    expect(onChange).toHaveBeenLastCalledWith({ hitlConfig: { oversight } });
  });
  it("stays on when switched on next to review or oversight", () => {
    function Page() {
      const [agent, setAgent] = useState<Agent>({ hitlConfig: { oversight, timeoutPolicy: "WAIT_INDEFINITELY" } } as Agent);
      return <HitlConfigSection agent={agent} onChange={setAgent} />;
    }
    renderWithProviders(<Page />);
    fireEvent.click(screen.getByTestId("hitl-config-toggle"));
    const toggle = () => screen.getByTestId("hitl-config-enabled");
    expect(toggle()).not.toBeChecked();
    fireEvent.click(toggle());
    expect(toggle()).toBeChecked();
    fireEvent.click(toggle());
    expect(toggle()).not.toBeChecked();
  });
  it("names the categories gated calls are recorded under", () => {
    expect(
      gatedToolCategories({ toolApprovals: { requireApproval: ["http.post:*", "delete_*"], rules: [{ match: "delete_*", approvalCategory: "crm.delete" }] } }),
    ).toEqual(["tool:http.post:*", "tool:delete_*", "crm.delete"]);
  });
});

describe("HitlOversightSection", () => {
  it("is collapsed without a configuration, opens on #oversight and writes nothing by itself", () => {
    const { unmount } = renderWithProviders(<Harness />);
    expect(screen.queryByTestId("hitl-oversight-section")).toBeNull();
    unmount();
    renderWithProviders(<Harness />, { initialRoute: "/manage/agentview/a1#oversight" });
    expect(screen.getByTestId("hitl-oversight-section")).toBeInTheDocument();
    expect(draft()).toBeNull();
  });

  it("lets reviewers edit, and keeps every other key of hitlConfig", () => {
    renderWithProviders(<Harness initial={{ timeoutPolicy: "AUTO_REJECT", approvalTimeout: "PT1H", oversight, future: 1 } as AgentHitlConfig} />);
    expect(screen.queryByTestId("hitl-review-max-chars")).toBeNull();
    fireEvent.click(screen.getByTestId("hitl-review-allow-edits"));
    expect(screen.getByTestId("hitl-review-screen-edits")).toBeChecked();
    fireEvent.click(screen.getByTestId("hitl-review-screen-edits"));
    type("hitl-review-max-chars", "500");
    expect(draft()).toEqual({
      timeoutPolicy: "AUTO_REJECT",
      approvalTimeout: "PT1H",
      future: 1,
      oversight,
      review: { allowAnswerEdits: true, screenEdits: "NONE", maxEditChars: 500 },
    });
  });

  it("starts an own reason list from the standard one and asks for a description", async () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ review: {} }} onValidity={onValidity} />);
    type("hitl-review-reasons", "own");
    expect(Object.keys(draft().review.reasonCodes)).toEqual(["FALSE_CLAIM", "FACTUAL_ERROR", "TONE", "OFF_POLICY", "FORMAT", "SCOPE", "OTHER"]);
    await userEvent.type(screen.getByTestId("hitl-review-reason-input"), "wrong recipient{Enter}");
    expect(screen.getByTestId("hitl-review-reason-error-WRONG_RECIPIENT")).toBeInTheDocument();
    expect(onValidity).toHaveBeenLastCalledWith(true);
    type("hitl-review-reason-WRONG_RECIPIENT", "Wrong recipient");
    expect(onValidity).toHaveBeenLastCalledWith(false);
    // Standard and back: what was written is still there.
    type("hitl-review-reasons", "standard");
    expect(draft().review.reasonCodes).toBeNull();
    type("hitl-review-reasons", "own");
    expect(draft().review.reasonCodes.WRONG_RECIPIENT).toBe("Wrong recipient");
  });

  it("sets up spot checks: percent in the form, a share in the draft", () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ review: {} }} onValidity={onValidity} />);
    fireEvent.click(screen.getByTestId("hitl-audit-enabled"));
    expect(draft().oversight).toEqual({ sampledAudit: { rules: [{ match: "*", rate: 0.05 }] } });
    expect(screen.getByTestId("hitl-audit-rate-0")).toHaveValue(5);
    type("hitl-audit-rate-0", "7");
    expect(draft().oversight.sampledAudit.rules[0].rate).toBe(0.07);
    type("hitl-audit-rate-0", "");
    expect(screen.getByTestId("hitl-audit-rate-0-error")).toBeInTheDocument();
    expect(onValidity).toHaveBeenLastCalledWith(true);
    type("hitl-audit-rate-0", "2.5");
    type("hitl-audit-match-0", "http.get:/crm/*");
    type("hitl-audit-review-within", "12");
    expect(onValidity).toHaveBeenLastCalledWith(false);
    type("hitl-audit-review-within-unit", "H");
    expect(draft().oversight.sampledAudit).toEqual({ rules: [{ match: "http.get:/crm/*", rate: 0.025 }], reviewWithin: "PT12H" });
    // Off and on again keeps the rules.
    fireEvent.click(screen.getByTestId("hitl-audit-enabled"));
    expect(draft().oversight.sampledAudit).toBeNull();
    fireEvent.click(screen.getByTestId("hitl-audit-enabled"));
    expect(draft().oversight.sampledAudit.rules).toHaveLength(1);
  });

  it("offers the gated tool calls as categories, which follow the shared conditions", () => {
    renderWithProviders(<Harness initial={{ toolApprovals: { requireApproval: ["http.post:*"] }, oversight: { autonomyPolicy: { defaults: { promoteAfter: 50 } } } }} />);
    expect(screen.getByTestId("hitl-autonomy-empty")).toBeInTheDocument();
    fireEvent.click(screen.getByTestId("hitl-autonomy-suggest-tool:http.post:*"));
    expect(draft().oversight.autonomyPolicy).toEqual({ defaults: { promoteAfter: 50 }, categories: { "tool:http.post:*": {} } });
    expect(screen.queryByTestId("hitl-autonomy-suggested")).toBeNull();
    const own = within(screen.getByTestId("hitl-autonomy-settings-tool:http.post:*"));
    expect(own.getByTestId("hitl-autonomy-tool:http.post:*-promote-after")).toHaveAttribute("placeholder", "50");
    fireEvent.change(own.getByTestId("hitl-autonomy-tool:http.post:*-min-unedited"), { target: { value: "95" } });
    expect(draft().oversight.autonomyPolicy.categories["tool:http.post:*"].minUneditedRate).toBe(0.95);
    // Not following the shared channels starts from them.
    fireEvent.click(own.getByTestId("hitl-autonomy-tool:http.post:*-same-channels"));
    expect(draft().oversight.autonomyPolicy.categories["tool:http.post:*"].evidenceChannels).toEqual(["MANAGER", "REST", "SLACK"]);
  });

  it("flags a serious reason the agent's list no longer has, and lets it be cleared", () => {
    const onValidity = vi.fn();
    renderWithProviders(<Harness initial={{ review, oversight }} onValidity={onValidity} />);
    expect(onValidity).toHaveBeenLastCalledWith(false);
    fireEvent.click(screen.getByTestId("hitl-review-reason-remove-FALSE_CLAIM"));
    expect(screen.getByTestId("hitl-autonomy-defaults-reasons-error")).toBeInTheDocument();
    expect(onValidity).toHaveBeenLastCalledWith(true);
    fireEvent.click(screen.getByTestId("hitl-autonomy-defaults-reasons-FALSE_CLAIM"));
    expect(onValidity).toHaveBeenLastCalledWith(false);
  });

  it("offers no change to a reader", () => {
    renderWithProviders(<Harness initial={{ review, oversight }} disabled />);
    expect(screen.getByTestId("hitl-audit-enabled")).toBeDisabled();
    expect(screen.queryByTestId("hitl-audit-add-rule")).toBeNull();
    expect(screen.queryByTestId("hitl-audit-remove-0")).toBeNull();
  });

  it("asks for a pattern in a rule that has none, instead of calling it a wrong one", () => {
    renderWithProviders(<Harness initial={{ oversight: { sampledAudit: { rules: [{ match: "", rate: 0.1 }] } } }} />);
    expect(screen.getByTestId("hitl-audit-match-error-0")).toBeInTheDocument();
  });
});

describe("oversightProblems — cooldown", () => {
  const problems = (cooldownAfterDemotion: string) =>
    Object.keys(oversightProblems({ autonomyPolicy: { defaults: { cooldownAfterDemotion } } }));

  // What `Duration.parse` reads as zero, which the server accepts.
  it.each(["P0D", "PT0H0M", "P0DT0S", "-PT0S", "PT+0H-0M", "PT0.000000000S", "P1DT-24H", "pt0m"])("accepts %s", (text) => {
    expect(problems(text)).toEqual([]);
  });

  it.each(["P", "PT", "P0DT", "PT0.0000000000S", "0"])("refuses %s", (text) => {
    expect(problems(text)).toEqual(["policy.defaults.cooldownAfterDemotion"]);
  });

  it("still holds a minimum above zero against zero", () => {
    expect(Object.keys(oversightProblems({ autonomyPolicy: { defaults: { window: "PT0H0M" } } }))).toEqual(["policy.defaults.window"]);
  });
});
