import { test, expect, type APIRequestContext, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { navigateTo, API_BASE, waitForBackend } from "../fullstack/fullstack-helpers";
import { readOperatorRevision } from "./operator-revision";
import {
  PREVIOUS_IMAGE,
  UpgradeStack,
  assertImageUnderTest,
  assertToolCallAnswers,
  ensureOlderRevision,
  freshPage,
} from "./upgrade-stack";

/**
 * Operator REAL-upgrade E2E — the Platform Operator activated by the previous
 * EDDI release, then upgraded by the image under test, the way an administrator
 * actually upgrades a deployment.
 *
 * `operator-activation.operator.spec.ts` covers an upgrade too, but a synthetic
 * one: it rewrites a current operator's stored config to claim an older
 * revision. That cannot reproduce what a real older operator leaves behind —
 * the older Manager's stored fields, the older tool shapes and gate baked into
 * the agent, the older grant prompt's result in the vault. This spec makes the
 * real one:
 *
 *   1. start the PREVIOUS release's image (`previous-release.json`) on a fresh
 *      MongoDB volume, beside the model stub;
 *   2. activate the operator through THAT release's own Manager bundle
 *      (read_write, the stub model, a vault-held key restricted to another
 *      agent, so its own grant prompt runs), and see it answer one tool call;
 *   3. stop that container and start the image under test on the same volume;
 *   4. upgrade through the current Manager and assert: the banner appears; the
 *      instructions choice is preselected correctly; no grant prompt and no
 *      "allow every agent"; the new agent is deployed with no stale banner and
 *      no reload; the deleted agent is gone from the grant (and the bystander
 *      agent is not); a real tool call answers through the stub.
 *
 * From the previous release it runs twice: once with the default instructions
 * untouched (replaced, no choice offered) and once with a line of the
 * administrator's own added in the old Manager (Keep preselected, and the line
 * reaches the model afterwards). Then once from each release in
 * `older-releases.json`, which says what is particular about its operators.
 *
 * The spec drives the compose stack itself (`upgrade-stack.ts`), because the
 * container swap is in the middle of it: `docker compose` with the integration, operator and
 * operator-upgrade files under a project of its own, torn down with `down -v`.
 * `EDDI_IMAGE` must name the image under test (CI: labsai/eddi:ci).
 */

const stack = new UpgradeStack(
  process.env.OPERATOR_UPGRADE_PROJECT ?? "eddi-operator-upgrade",
  [
    "docker-compose.integration.yml",
    "docker-compose.integration-operator.yml",
    "docker-compose.integration-operator-upgrade.yml",
  ],
  waitForBackend,
);

/** One upgrade: what the older release's operator looked like when it was left behind. */
interface Scenario {
  label: string;
  image: string;
  provider: "openai-compatible" | "ollama";
  /**
   * `default`: untouched. `edited`: plus a line of the administrator's own.
   * `trimmed`: the default with its end cut off, nothing added.
   */
  instructions: "default" | "edited" | "trimmed";
  /** Set up before the Manager stamped the operator marker (EDDI 6.5 and earlier). */
  preMarker?: boolean;
}

const SCENARIOS: Scenario[] = [
  { label: "default", image: PREVIOUS_IMAGE, provider: "openai-compatible", instructions: "default" },
  { label: "edited", image: PREVIOUS_IMAGE, provider: "openai-compatible", instructions: "edited" },
  // A one-off run against another release (OPERATOR_UPGRADE_FROM_IMAGE) is about that release only.
  ...(process.env.OPERATOR_UPGRADE_FROM_IMAGE
    ? []
    : (
        JSON.parse(readFileSync(new URL("./older-releases.json", import.meta.url), "utf8")) as {
          releases: (Omit<Scenario, "label"> & { version: string })[];
        }
      ).releases.map(({ version, ...release }) => ({ ...release, label: `${version}-${release.instructions}` }))),
];

/** The revision this Manager provisions (base revision plus revision notes). */
const OPERATOR_REVISION = readOperatorRevision();

const LLM_BASE_URL = process.env.OPERATOR_E2E_LLM_BASE_URL ?? "http://llm-stub:8089/v1";
/** The same stub, spoken to as an Ollama server. */
const OLLAMA_BASE_URL = LLM_BASE_URL.replace(/\/v1\/?$/, "");
const STUB_URL = process.env.OPERATOR_E2E_STUB_URL ?? "http://localhost:8089";
const MODEL = "operator-e2e-stub";
const KEY = "operator-e2e-model-key";
const VAR = `${API_BASE}/variablestore/variables/default/platform.operator`;
const SECRET = `${API_BASE}/secretstore/secrets/default/${KEY}`;
/** The administrator's own line, added in the old Manager. No braces: the prompt is a Qute template. */
const ADMIN_LINE = "Site rule added by the administrator: OPERATOR_E2E_ADMIN_LINE keep answers short.";

/** Characters a trimmed body keeps: with the rest of the prompt, well below 6.7.0's 100,000 cap. */
const TRIMMED_LENGTH = 50_000;

/** Activation (old or new) plus its background probes, on a cold JVM. */
const ACTIVATION_TIMEOUT = 180_000;

type StoredOperator = {
  agentId: string;
  provisionedRevision?: number;
  promptBody?: string;
  promptBodyIsDefault?: boolean;
  credentialKey?: string;
  scope?: string;
};

// ── Backend reads ──────────────────────────────────────────────────────────

async function readOperator(request: APIRequestContext): Promise<StoredOperator> {
  const res = await request.get(VAR);
  expect(res.ok(), `platform.operator is not readable (${res.status()})`).toBe(true);
  const variable = (await res.json()) as { value: unknown };
  return JSON.parse(typeof variable.value === "string" ? variable.value : JSON.stringify(variable.value)) as StoredOperator;
}

async function allowedAgents(request: APIRequestContext): Promise<string[]> {
  const res = await request.get(SECRET);
  expect(res.ok(), `the vault secret is not readable (${res.status()})`).toBe(true);
  return ((await res.json()) as { allowedAgents: string[] }).allowedAgents;
}

/** Whether an agent's descriptor carries the operator marker (`operator-marker.ts`). */
async function hasMarker(request: APIRequestContext, agentId: string): Promise<boolean> {
  const current = await request.get(`${API_BASE}/agentstore/agents/${agentId}/currentversion`);
  expect(current.ok(), `no current version of ${agentId} (${current.status()})`).toBe(true);
  const res = await request.get(`${API_BASE}/descriptorstore/descriptors/${agentId}?version=${(await current.text()).trim()}`);
  expect(res.ok(), `the descriptor of ${agentId} is not readable (${res.status()})`).toBe(true);
  return (((await res.json()) as { description?: string }).description ?? "").includes("[eddi-platform-operator]");
}

/** An agent that is not the operator, so the grant is restricted to something real. */
async function createBystanderAgent(request: APIRequestContext): Promise<string> {
  const res = await request.post(`${API_BASE}/agentstore/agents`, { data: { workflows: [] } });
  expect(res.status(), `could not create the bystander agent: ${await res.text()}`).toBe(201);
  const location = res.headers()["location"] ?? "";
  const id = /\/agents\/([0-9a-f]+)/i.exec(location)?.[1];
  expect(id, `no agent id in Location: ${location}`).toBeTruthy();
  return id!;
}

// ── The browser ────────────────────────────────────────────────────────────

/**
 * Activate the operator through the OLDER release's own Manager.
 *
 * Written against that release's UI as it actually renders (checked by running
 * it), not against the current source: the steps that might differ — the grant
 * prompt for a restricted key — are waited for rather than assumed.
 */
async function activateOnOldRelease(page: Page, request: APIRequestContext, scenario: Scenario) {
  const { image, provider, instructions } = scenario;
  const selfUrl = (await (await request.get(`${API_BASE}/administration/operator/self-url`)).json()) as {
    baseUrl?: string;
  };

  await navigateTo(page, "/manage/operator");
  await page.getByTestId("empty-state").getByRole("button").click();
  await page.getByTestId("operator-provider").selectOption(provider);
  await page.getByTestId("operator-model").fill(MODEL);
  if (provider === "ollama") {
    // A local model server: no key, so no vault grant either.
    await page.getByTestId("operator-base-url").fill(OLLAMA_BASE_URL);
  } else {
    await page.getByTestId("operator-base-url").fill(LLM_BASE_URL);
    // The key picker accepts a typed vault reference and then shows the key as picked.
    await page.getByTestId("operator-api-key-input").fill(`\${vault:${KEY}}`);
    await expect(page.getByTestId("operator-key-restricted"), "the old Manager did not see the key as restricted").toBeVisible();
  }
  await expect(page.getByTestId("operator-platform-base-url")).toHaveValue(selfUrl.baseUrl ?? "", { timeout: 15_000 });
  await page.getByTestId("operator-next").click();

  await page.getByTestId("operator-scope-read_write").check();
  if (instructions !== "default") {
    const body = page.getByTestId("operator-prompt-body");
    const current = await body.inputValue();
    expect(current.length, "the old Manager did not prefill the default instructions").toBeGreaterThan(1000);
    if (instructions === "edited") {
      await body.fill(`${current}\n${ADMIN_LINE}`);
    } else {
      // Whole lines only, as an administrator deleting sections leaves them.
      expect(current.length, "the default is short enough already; nothing is trimmed").toBeGreaterThan(TRIMMED_LENGTH);
      await body.fill(current.slice(0, current.lastIndexOf("\n", TRIMMED_LENGTH)));
    }
  }
  await page.getByTestId("operator-activate").click();

  // The old release asks to add the new agent to the restricted key's grant.
  const ready = page.getByTestId("operator-status-ready");
  const failed = page.getByTestId("operator-activation-error");
  const grantConfirm = page.getByTestId("grant-required-confirm");
  await expect(ready.or(failed).or(grantConfirm).first()).toBeVisible({ timeout: ACTIVATION_TIMEOUT });
  if (await grantConfirm.isVisible()) {
    await expect(page.getByTestId("grant-required-allow-all")).not.toBeChecked();
    await grantConfirm.click();
    await expect(ready.or(failed).first()).toBeVisible({ timeout: ACTIVATION_TIMEOUT });
  }
  if (await failed.isVisible()) throw new Error(`Activation on ${image} failed: ${await failed.innerText()}`);
  await expect(page.getByTestId("operator-gate-verified")).toBeVisible({ timeout: 60_000 });

  await assertToolCallAnswers(page, `the ${image} operator`);
}

/** Record every appearance of the given test ids from now on, so a banner that flashed is not missed. */
async function watchFor(page: Page, ids: string[]) {
  await page.evaluate((watched) => {
    const seen = new Set<string>();
    const record = () => {
      for (const id of watched) if (document.querySelector(`[data-testid="${id}"]`)) seen.add(id);
    };
    new MutationObserver(record).observe(document.body, { childList: true, subtree: true, attributes: true });
    record();
    (window as unknown as { __operatorUpgradeSeen: Set<string> }).__operatorUpgradeSeen = seen;
  }, ids);
}

/** What `watchFor` recorded, or `null` when the document it was installed in has been replaced (a reload). */
async function seenSoFar(page: Page): Promise<string[] | null> {
  return page.evaluate(() => {
    const seen = (window as unknown as { __operatorUpgradeSeen?: Set<string> }).__operatorUpgradeSeen;
    return seen ? [...seen] : null;
  });
}

// ── The test ───────────────────────────────────────────────────────────────

test.describe("Platform Operator upgraded from an older release", () => {
  // No retries: each run starts from a fresh volume, and a deterministic model
  // leaves a retry nothing to recover — it would only hide a flake's first report.
  test.describe.configure({ mode: "default", timeout: 900_000, retries: 0 });

  test.beforeAll(assertImageUnderTest);

  for (const scenario of SCENARIOS) {
    const { label, image, preMarker = false } = scenario;
    const edited = scenario.instructions === "edited";
    const trimmed = scenario.instructions === "trimmed";
    const keyed = scenario.provider !== "ollama";
    test(`${label}: activated on ${image.split("@")[0]}, upgraded on this image`, async ({ browser, request }) => {
      try {
        // ── 1. The older release ──
        await stack.startOldRelease(request, image);

        const bystander = await createBystanderAgent(request);
        if (keyed) {
          const created = await request.put(SECRET, {
            data: {
              value: "fixturefixturefixture",
              description: "operator upgrade E2E",
              allowedAgents: [bystander],
              allowedHosts: ["llm-stub:8089", "llm-stub"],
            },
          });
          expect(created.ok(), `could not create the vault secret: ${created.status()} ${await created.text()}`).toBe(true);
        }

        // ── 2. Activation through that release's own Manager ──
        const old = await freshPage(browser);
        await activateOnOldRelease(old.page, request, scenario);
        await old.context.close();

        const before = await readOperator(request);
        const oldAgentId = before.agentId;
        expect(oldAgentId).toBeTruthy();
        expect(before.scope).toBe("read_write");
        expect(before.credentialKey ?? null, "the old Manager did not record the vault key").toBe(keyed ? KEY : null);
        expect(before.promptBodyIsDefault, "the old Manager recorded the wrong instructions provenance").toBe(!edited && !trimmed);
        if (keyed) {
          expect(await allowedAgents(request), "the old Manager's grant prompt did not add its agent").toEqual(
            expect.arrayContaining([bystander, oldAgentId]),
          );
        }
        expect(await hasMarker(request, oldAgentId), "this release does not mark its operator as the scenario says").toBe(!preMarker);

        // ── 3. The container swap ──
        await stack.swapToImageUnderTest(request, image);

        await ensureOlderRevision(request, before, image);

        // ── 4. The upgrade through the current Manager ──
        const current = await freshPage(browser);
        const page = current.page;
        const canaryReports: Record<string, unknown>[] = [];
        let conversationEnds = 0;
        page.on("request", (req) => {
          if (req.method() === "POST" && req.url().endsWith("/endConversation")) conversationEnds += 1;
          if (req.method() === "POST" && req.url().endsWith("/administration/operator/canary-result")) {
            try {
              canaryReports.push(JSON.parse(req.postData() ?? "{}") as Record<string, unknown>);
            } catch {
              canaryReports.push({ unparseable: req.postData() });
            }
          }
        });
        await navigateTo(page, "/manage/operator");
        await expect(page.getByTestId("operator-upgrade-notice"), "no upgrade banner for the older operator").toBeVisible({
          timeout: 30_000,
        });
        if (preMarker) {
          // Upgradeable, but not chatted with until it has been replaced.
          await expect(page.getByTestId("operator-pre-marker")).toBeVisible();
          await expect(page.getByTestId("operator-untrusted")).toHaveCount(0);
          await expect(page.getByTestId("operator-input")).toHaveCount(0);
        }
        // Installed in this document: a reload replaces the document, and the record with it.
        await watchFor(page, [
          "operator-registered-undeployed",
          "operator-registered-missing",
          "grant-required-dialog",
          "grant-required-allow-all",
        ]);

        await page.getByTestId("operator-upgrade-start").click();
        if (edited) {
          // A line found in no shipped default is the administrator's: Keep.
          await expect(page.getByTestId("operator-upgrade-lineage")).toHaveAttribute("data-lineage", "edited");
          await expect(page.getByTestId("operator-upgrade-keep-current")).toBeChecked();
          await expect(page.getByTestId("operator-upgrade-use-default")).not.toBeChecked();
          // Keeping stored text means reading it first; the added line is in the diff.
          await expect(page.getByTestId("operator-upgrade-diff").locator('[data-diff="added"]', { hasText: ADMIN_LINE })).toHaveCount(1);
          await page.getByTestId("operator-upgrade-review-confirm").check();
        } else if (trimmed) {
          // Every line is one the Manager shipped: a shortened default, so Replace.
          await expect(page.getByTestId("operator-upgrade-lineage")).toHaveAttribute("data-lineage", /^(only-removes|older-default)$/);
          await expect(page.getByTestId("operator-upgrade-use-default")).toBeChecked();
        } else {
          // An untouched default is simply replaced: no choice is offered at all.
          await expect(page.getByTestId("operator-upgrade-instructions")).toHaveCount(0);
        }
        await page.getByRole("button", { name: /upgrade now/i }).click();

        const errorBox = page.getByTestId("operator-upgrade-error");
        const grantDialog = page.getByTestId("grant-required-dialog");
        await expect
          .poll(
            async () => {
              if (await errorBox.isVisible()) return `failed: ${await errorBox.innerText()}`;
              // Named rather than waited out: the upgrade would sit on this dialog until the timeout.
              if (await grantDialog.isVisible()) return "stopped on the vault grant dialog";
              return (await page.getByTestId("operator-upgrade-notice").count()) === 0 ? "upgraded" : "running";
            },
            { message: "the upgrade did not finish", timeout: ACTIVATION_TIMEOUT },
          )
          .toBe("upgraded");
        await expect(page.getByTestId("operator-status-ready")).toBeVisible({ timeout: 60_000 });
        await expect(page.getByTestId("operator-gate-verified")).toBeVisible({ timeout: 60_000 });

        // ── What the upgrade recorded ──
        const after = await readOperator(request);
        expect(after.agentId, "the upgrade did not replace the agent").not.toBe(oldAgentId);
        expect(after.provisionedRevision).toBe(OPERATOR_REVISION);
        expect(after.credentialKey ?? null, "the upgrade lost the vault key").toBe(keyed ? KEY : null);
        expect(await hasMarker(request, after.agentId), "the upgraded operator carries no marker").toBe(true);
        expect(after.promptBodyIsDefault).toBe(!edited);
        if (edited) expect(after.promptBody, "the administrator's line did not survive the upgrade").toContain(ADMIN_LINE);
        else expect(after.promptBody ?? "").not.toContain(ADMIN_LINE);

        // The write canary of the upgraded operator ran and passed.
        await expect
          .poll(() => canaryReports.length, { message: "the upgraded operator's write canary never reported", timeout: ACTIVATION_TIMEOUT })
          .toBeGreaterThanOrEqual(1);
        expect(canaryReports.at(-1)?.outcome, `write canary: ${JSON.stringify(canaryReports.at(-1))}`).toBe("pass");
        // Both probes ended their conversations before the read canary's silence counts.
        await expect
          .poll(() => conversationEnds, { message: "the upgraded operator's probes did not finish", timeout: 60_000 })
          .toBeGreaterThanOrEqual(2);
        // The read canary reports a pass silently; the page records when it settled.
        await expect(page.getByTestId("operator-page"), "the upgraded operator's read canary never finished")
          .toHaveAttribute("data-read-canary", /^(pass|fail)$/, { timeout: ACTIVATION_TIMEOUT });
        await expect(page.getByTestId("operator-canary-warning")).toHaveCount(0);

        // ── A real tool call through the upgraded operator ──
        await assertToolCallAnswers(page, "the upgraded operator");
        const prompt = (await (await request.get(`${STUB_URL}/__e2e/system-prompt?contains=${encodeURIComponent(ADMIN_LINE)}`)).json()) as {
          contains: boolean;
          length: number;
        };
        expect(prompt.length, "the stub saw no system prompt").toBeGreaterThan(0);
        expect(prompt.contains, edited ? "the kept line never reached the model" : "a line of the old text reached the model").toBe(edited);

        // ── No prompt, no stale banner, no reload ──
        const seen = await seenSoFar(page);
        expect(seen, "the page reloaded during the upgrade (the watcher installed before it is gone)").not.toBeNull();
        expect(seen!.filter((id) => id.startsWith("grant-required")), "the upgrade asked for the vault grant").toEqual([]);
        expect(seen!.filter((id) => id.startsWith("operator-registered")), "a stale operator banner was shown").toEqual([]);

        // ── The grant follows the operator; the bystander keeps its place ──
        if (keyed) {
          const grant = await allowedAgents(request);
          expect(grant, "the new operator agent was not added to the grant").toContain(after.agentId);
          expect(grant, "the deleted operator agent is still on the grant").not.toContain(oldAgentId);
          expect(grant, "the upgrade removed an unrelated agent from the grant").toContain(bystander);
        }
        await expect(page.getByTestId("operator-superseded-warning")).toHaveCount(0);
        const gone = await request.get(`${API_BASE}/agentstore/agents/${oldAgentId}/currentversion`);
        expect(gone.status(), "the old operator agent was not deleted by the upgrade").toBe(404);

        await current.context.close();
      } finally {
        stack.tearDown(label);
      }
    });
  }
});
