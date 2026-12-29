import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { render, screen } from "@testing-library/react";
import type { TFunction } from "i18next";
import { afterEach, describe, expect, it } from "vitest";
import type { Reason } from "@eddi/app-kit/lib/api/health";
import i18n from "@/i18n/config";
import { hintText, reasonText } from "../messages";
import { StatusRing } from "../status-ring";

/** The bundles load on demand; `changeLanguage` resolves once the chosen one is in. */
async function inLanguage(lang: string): Promise<TFunction> {
  await i18n.changeLanguage(lang);
  return i18n.t.bind(i18n) as TFunction;
}

afterEach(async () => {
  await i18n.changeLanguage("en");
});

/** What the backend sends for a change since a deployment, with its English. */
const CHANGE: Reason = {
  measureId: "resolutionRate",
  severity: "RED",
  text: "Resolution 41 % (−12 pp since v8 on 3 Nov)",
  markerId: "m-1",
  code: "MEASURE_CHANGE_SINCE",
  params: { label: "Resolution", unit: "ratio", value: 0.41, delta: -0.12, sinceVersion: 8, sinceDay: "2026-11-03" },
};

/** The text without the invisible isolates and with plain spaces, as a reader sees it. */
const plain = (s: string) => s.replace(/[\u2066\u2068\u2069]/g, "").replace(/[\u00a0\u202f]/g, " ");

describe("health reasons and hints in the app's language", () => {
  it("translates a reason and formats its numbers and day for the locale", async () => {
    const t = await inLanguage("de");
    expect(plain(reasonText(t, CHANGE))).toBe("Lösung: 41 % (−12 PP seit v8 am 3. Nov.)");
  });

  it("renders the translated reason on the status ring", async () => {
    await inLanguage("de");
    render(<StatusRing status="NEEDS_ATTENTION" reasons={[CHANGE]} />);
    expect(screen.getByTestId("health-reasons")).toHaveTextContent("Lösung: 41 % (−12 PP seit v8 am 3. Nov.)");
    expect(screen.queryByText(CHANGE.text)).not.toBeInTheDocument();
  });

  it("shows the server's English for a code it does not know", async () => {
    const t = await inLanguage("de");
    expect(reasonText(t, { ...CHANGE, code: "SOMETHING_NEW" })).toBe(CHANGE.text);
    render(<StatusRing status="WATCH" reasons={[{ ...CHANGE, code: "SOMETHING_NEW" }]} />);
    expect(screen.getByTestId("health-reasons")).toHaveTextContent(CHANGE.text);
  });

  it("shows the server's English from an older backend, which sends no code", async () => {
    const t = await inLanguage("de");
    expect(reasonText(t, { measureId: "resolutionRate", severity: "RED", text: CHANGE.text })).toBe(CHANGE.text);
    expect(hintText(t, "No data in this period", undefined)).toBe("No data in this period");
  });

  it("shows the server's English when a parameter is missing, never a raw placeholder", async () => {
    const t = await inLanguage("de");
    expect(reasonText(t, { ...CHANGE, params: { label: "Resolution", unit: "ratio", value: 0.41 } })).toBe(CHANGE.text);
    expect(hintText(t, "server text", [{ code: "FEW_SAMPLES", params: { sample: "turns" } }])).toBe("server text");
  });

  it("never translates half a hint", async () => {
    const t = await inLanguage("de");
    expect(hintText(t, "server text", [{ code: "NO_DATA" }, { code: "SOMETHING_NEW" }])).toBe("server text");
    expect(hintText(t, "server text", [{ code: "NO_DATA" }, { code: "OUTCOMES_PENDING" }])).toBe(
      "Keine Daten in diesem Zeitraum · Die Ergebnisse werden noch ausgewertet",
    );
  });

  it("carries a hint into the 'not enough data' reason", async () => {
    const t = await inLanguage("de");
    const reason: Reason = {
      measureId: "resolutionRate",
      severity: "INFO",
      text: "Not enough data: fewer than 30 engaged sessions in this period",
      code: "NOT_ENOUGH_DATA",
      params: { hints: [{ code: "FEW_SAMPLES", params: { minimum: 30, sample: "engagedSessions" } }] },
    };
    expect(reasonText(t, reason)).toBe("Nicht genügend Daten: Weniger als 30 aktive Sitzungen in diesem Zeitraum");
  });

  // Text and parameters as HealthReasonCodesTest asserts them on the backend: the English built here
  // says what the server's says, apart from number and day formatting.
  it.each<[string, Record<string, unknown>, string]>([
    ["MEASURE_TARGET", { value: 0.08, target: 0.01, higherIsBetter: false }, "Agent-caused failures 8 % (target ≤ 1 %)"],
    ["MEASURE_BAND", { value: 0.004 }, "Agent-caused failures 0.4 %"],
    ["MEASURE_CHANGE_SINCE", { value: 0.08, delta: 0.07, sinceVersion: 8, sinceDay: "2026-11-03" }, "Agent-caused failures 8 % (+7 pp since v8 on 3 Nov)"],
    ["MEASURE_CHANGE_SINCE", { value: 0.08, delta: 0.07, sinceLabel: "Rolled out" }, "Agent-caused failures 8 % (+7 pp since Rolled out)"],
    ["MEASURE_CHANGE_PREVIOUS", { value: 0.08, delta: 0.07 }, "Agent-caused failures 8 % (+7 pp vs. the previous period)"],
    ["RESOLUTION_MOSTLY_SILENCE", { share: 0.64 }, "Resolution rests mostly on silence: 64 % of resolved sessions are assumed because people went quiet"],
    ["NOT_ENOUGH_DATA", { hints: [{ code: "FEW_SAMPLES", params: { minimum: 30, sample: "turns" } }] }, "Not enough data: Fewer than 30 turns in this period"],
  ])("says what the server says for %s %j", async (code, params, server) => {
    const t = await inLanguage("en");
    const said = reasonText(t, {
      measureId: "agentFailureRate",
      severity: "RED",
      text: "SERVER",
      code,
      params: { label: "Agent-caused failures", unit: "ratio", ...params },
    });
    // The UI writes one decimal below 10 %, as the measure cards do ("8.0%").
    const same = (s: string) => s.replace(/ %/g, "%").replace(/\.0%/g, "%").replace("3 Nov", "Nov 3").replace("data: F", "data: f");
    expect(same(said)).toBe(same(server));
  });

  it("says the dated and the plural hints as the server does", async () => {
    const t = await inLanguage("en");
    expect(hintText(t, "SERVER", [{ code: "OUTCOMES_PENDING_THROUGH", params: { through: "2026-11-02" } }])).toBe(
      "Outcomes are still being evaluated (through Nov 2)",
    );
    expect(hintText(t, "SERVER", [{ code: "FEW_SAMPLES", params: { minimum: 30, sample: "engagedSessions" } }])).toBe(
      "Fewer than 30 engaged sessions in this period",
    );
  });

  it.each([
    [0.494, 0.495, "49%", "50%"],
    [0.499, 0.5, "49.9%", "50%"],
    [0.49996, 0.5, "49.9%", "50%"],
    [0.32, 0.5, "32%", "50%"],
  ])("never says an outcome coverage of %s reaches the %s it needs", async (coverage, required, covered, needed) => {
    const t = await inLanguage("en");
    expect(hintText(t, "SERVER", [{ code: "LOW_OUTCOME_COVERAGE", params: { coverage, required } }])).toContain(
      `Outcome coverage ${covered} is below the ${needed} this rate needs`,
    );
  });

  it("does not round a target just under 100 % up to 100 %", async () => {
    const t = await inLanguage("en");
    const reason: Reason = {
      measureId: "agentFailureRate",
      severity: "AMBER",
      text: "server text",
      code: "MEASURE_TARGET",
      params: { label: "Agent-caused failures", unit: "ratio", value: 0.9967, target: 0.995, higherIsBetter: true },
    };
    expect(reasonText(t, reason)).toBe("Agent-caused failures 99.67% (target ≥ 99.5%)");
  });

  it("uses the plural form of the language", async () => {
    const t = await inLanguage("ar");
    const few = (minimum: number) =>
      plain(hintText(t, "x", [{ code: "FEW_SAMPLES", params: { minimum, sample: "sessions" } }])!);
    expect(few(3)).toContain("جلسات");
    expect(few(30)).toContain("30 جلسة");
    expect(few(2)).toContain("جلستين");
  });

  it("isolates values in a right-to-left sentence", async () => {
    const t = await inLanguage("ar");
    expect(reasonText(t, CHANGE)).toContain("\u2068v8\u2069");
    // The sign stays with its number: left-to-right around "−12" alone, the unit outside.
    expect(reasonText(t, CHANGE)).toContain("\u2066−12\u2069 ");
  });

  // The codes are the backend's: read them from its enum, so a new one without a translation fails here.
  const source = readFileSync(
    resolve(process.cwd(), "../../src/main/java/ai/labs/eddi/engine/health/report/HealthMessageCode.java"),
    "utf8",
  );
  const body = source.slice(source.indexOf("public enum HealthMessageCode {")).replace(/\/\*[\s\S]*?\*\/|\/\/.*/g, "");
  const codes = body.match(/\b[A-Z][A-Z_]{3,}\b/g) ?? [];
  const reasonCodes = new Set(["MEASURE_BAND", "MEASURE_TARGET", "MEASURE_CHANGE_SINCE", "MEASURE_CHANGE_PREVIOUS", "RESOLUTION_MOSTLY_SILENCE", "NOT_ENOUGH_DATA"]);
  const params = {
    label: "Resolution", unit: "ratio", value: 0.4, target: 0.7, higherIsBetter: true, delta: -0.1, sinceVersion: 8, sinceDay: "2026-11-03",
    share: 0.6, minimum: 30, sample: "turns", coverage: 0.3, required: 0.5, through: "2026-11-02", until: "2026-11-14", reason: "CRM outage",
  };

  it.each(codes)("has a German sentence for the backend code %s", async (code) => {
    const t = await inLanguage("de");
    const said = reasonCodes.has(code)
      ? reasonText(t, { measureId: "resolutionRate", severity: "RED", text: "SERVER", code, params })
      : hintText(t, "SERVER", [{ code, params }]);
    expect(said).not.toBe("SERVER");
    expect(said).not.toContain("{{");
  });

  it("finds the backend's codes", () => {
    expect(codes.length).toBe(24);
  });

  it.each(["turns", "timedTurns", "sessions", "engagedSessions", "resolvedSessions", "conversationRatings", "ratedReplies", "users"])(
    "has a sentence for too few %s",
    async (sample) => {
      const t = await inLanguage("de");
      expect(hintText(t, "SERVER", [{ code: "FEW_SAMPLES", params: { minimum: 30, sample } }])).not.toBe("SERVER");
    },
  );
});
