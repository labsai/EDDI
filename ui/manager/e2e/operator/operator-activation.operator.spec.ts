import { test, expect, type Request } from "@playwright/test";
import { navigateTo, API_BASE } from "../fullstack/fullstack-helpers";
import { endpointsForScope } from "@/lib/operator/tool-scopes";
import { readFileSync } from "node:fs";

/**
 * Operator activation E2E — the Platform Operator activated through the
 * Manager against a real EDDI, end to end.
 *
 * 6.7.0 shipped with activation broken: the operator prompt had outgrown
 * `setup-api`'s system-prompt cap, so every activation and every upgrade
 * answered HTTP 400 — and nothing caught it, because every operator test ran
 * against MSW and none ever sent the real prompt to the real endpoint. This
 * tier exists so that whole failure class (what the Manager provisions vs. what
 * the backend accepts and runs) fails CI instead of an administrator.
 *
 * It drives the real activation code path in the shipped bundle:
 *
 *   1. fetch the deployment's OpenAPI spec and check the allow-list against it
 *      (`findMissingEndpoints` / `findUnusableEndpoints`) — a missing or
 *      unsendable endpoint fails here;
 *   2. resolve the platform base URL from `/administration/operator/self-url`;
 *   3. provision through `POST /administration/agents/setup-api` with the real
 *      prompt and allow-list, deploy, write `platform.operator`;
 *   4. read the gate back (`verifyGateInstalled`) and run the gate dry-run;
 *   5. the background probes: the read canary (one real tool call) and the
 *      write canary (a real gated write that must pause);
 *   6. a chat turn whose tool call must reach the platform and come back
 *      with data;
 *   7. and what the model was actually offered: one distinct tool per
 *      allow-listed endpoint (a repeated operationId once made assembly drop
 *      one), with optional query parameters left optional; the prompt must
 *      have rendered as a template on every request (a failed render sends it
 *      raw), and the deploy-time compatibility check must not report it.
 *
 * The model is `llm-stub.mjs`, a deterministic OpenAI-compatible server, so no
 * paid provider is involved and the outcome does not depend on a model's mood.
 * The stub answers a tool result with `OPERATOR_E2E_TOOL_OK` — or
 * `OPERATOR_E2E_TOOL_FAILED` when the result is an error — so a tool that
 * cannot reach EDDI (a wrong self-url, a 401) fails the last step by name.
 *
 * Needs `docker-compose.integration-operator.yml` on top of the integration
 * compose file (see that file). `OPERATOR_E2E_LLM_BASE_URL` is the address
 * EDDI — not this browser — reaches the stub at.
 */

/**
 * The revision this Manager provisions. Read from the JSON rather than through
 * operator-revision.ts, whose imports pull in the browser API client.
 */
const OPERATOR_REVISION = (
  JSON.parse(readFileSync(new URL("../../src/lib/operator/operator-revision.json", import.meta.url), "utf8")) as {
    revision: number;
  }
).revision;

const LLM_BASE_URL = process.env.OPERATOR_E2E_LLM_BASE_URL ?? "http://llm-stub:8089/v1";
const MODEL = "operator-e2e-stub";
const PROBE_USER = "eddi-operator-probe";
/** Where THIS process reaches the stub's inspection endpoint (a loopback port mapping). */
const STUB_URL = process.env.OPERATOR_E2E_STUB_URL ?? "http://localhost:8089";

/** The tool name McpApiToolBuilder.generateSlug gives an operation without a usable operationId. */
function slugOf(method: string, path: string): string {
  const cleaned = path
    .replace(/[{}]/g, "")
    .replace(/[^a-zA-Z0-9/]/g, "")
    .replace(/\/+/g, "_")
    .replace(/^_|_$/g, "");
  return `${method.toLowerCase()}_${cleaned.toLowerCase()}`;
}

/** Activation plus two LLM probes plus a chat turn, on a cold JVM. */
const ACTIVATION_TIMEOUT = 180_000;

test.describe("Platform Operator activation against a real backend", () => {
  // No retries: a retry would run against the operator the first attempt
  // already activated, fail in beforeAll, and report THAT instead of the real
  // failure. The model is deterministic, so a retry has nothing to recover.
  test.describe.configure({ timeout: 360_000, retries: 0 });

  test.beforeAll(async ({ request }) => {
    // A leftover operator from an earlier local run makes the page show the
    // active operator instead of the activation form. Fail by name rather than
    // on a missing button.
    const res = await request.get(`${API_BASE}/variablestore/variables/default/platform.operator`);
    expect(
      res.status(),
      "this backend already has an operator configured (platform.operator) — run against a fresh " +
        "datastore (docker compose ... down -v) so activation starts from nothing",
    ).toBe(404);
  });

  test("activates, verifies the gate, passes both canaries and answers with a real tool call", async ({ page, request }) => {
    // The probes run in the background after activation; their traffic is
    // what proves they ran, so it is recorded from the first request on.
    const probeStarts: Request[] = [];
    const conversationEnds: Request[] = [];
    const canaryReports: Record<string, unknown>[] = [];
    // The probes explain an inconclusive or failed outcome only in the browser
    // console, so it is kept for the failure messages below.
    const consoleLines: string[] = [];
    page.on("console", (msg) => {
      if (msg.type() === "warning" || msg.type() === "error") consoleLines.push(`[${msg.type()}] ${msg.text()}`);
    });
    const recentConsole = () => consoleLines.slice(-15).join("\n") || "(no console warnings or errors)";
    page.on("request", (req) => {
      const url = req.url();
      if (req.method() !== "POST") return;
      if (url.includes("/start?") && url.includes(`userId=${PROBE_USER}`)) probeStarts.push(req);
      if (url.endsWith("/endConversation")) conversationEnds.push(req);
      if (url.endsWith("/administration/operator/canary-result")) {
        try {
          canaryReports.push(JSON.parse(req.postData() ?? "{}") as Record<string, unknown>);
        } catch {
          canaryReports.push({ unparseable: req.postData() });
        }
      }
    });

    // ── The address the generated tools will call ──
    const selfUrlRes = await request.get(`${API_BASE}/administration/operator/self-url`);
    expect(selfUrlRes.ok(), "GET /administration/operator/self-url must answer").toBe(true);
    const selfUrl = (await selfUrlRes.json()) as { baseUrl?: string | null; source?: string };
    expect(selfUrl.source, "the backend could not say where it reaches itself").not.toBe("unresolved");
    expect(selfUrl.baseUrl, "self-url answered without a base URL").toBeTruthy();

    // ── Activation form ──
    await navigateTo(page, "/manage/operator");
    await page.getByTestId("empty-state").getByRole("button").click();

    await page.getByTestId("operator-provider").selectOption("openai-compatible");
    await page.getByTestId("operator-model").fill(MODEL);
    await page.getByTestId("operator-base-url").fill(LLM_BASE_URL);
    // Prefilled from self-url; asserted rather than typed, because the
    // prefill IS the behaviour under test.
    await expect(page.getByTestId("operator-platform-base-url")).toHaveValue(selfUrl.baseUrl!, { timeout: 15_000 });
    await page.getByTestId("operator-next").click();

    // read_write is the default scope, and the one with the write canary.
    await expect(page.getByTestId("operator-scope-read_write")).toBeVisible();
    await page.getByTestId("operator-scope-read_write").click();
    await page.getByTestId("operator-activate").click();

    // ── Activation outcome: READY, or the error the form shows ──
    const ready = page.getByTestId("operator-status-ready");
    const failed = page.getByTestId("operator-activation-error");
    await expect(ready.or(failed).first()).toBeVisible({ timeout: ACTIVATION_TIMEOUT });
    if (await failed.isVisible()) {
      throw new Error(`Operator activation failed: ${await failed.innerText()}`);
    }
    await expect(page.getByTestId("operator-gate-verified"), "the approval gate was not verified").toBeVisible({
      timeout: 60_000,
    });

    // ── What activation recorded ──
    const configRes = await request.get(`${API_BASE}/variablestore/variables/default/platform.operator`);
    expect(configRes.ok(), "activation did not record platform.operator").toBe(true);
    const stored = (await configRes.json()) as { value?: unknown };
    const config = JSON.parse(typeof stored.value === "string" ? stored.value : JSON.stringify(stored.value)) as {
      enabled?: boolean;
      agentId?: string;
      apiBaseUrl?: string;
      scope?: string;
    };
    expect(config.enabled).toBe(true);
    expect(config.scope).toBe("read_write");
    expect(config.agentId).toBeTruthy();
    expect(config.apiBaseUrl, "the operator was provisioned against an address other than self-url").toBe(
      selfUrl.baseUrl,
    );

    // ── The background probes: read canary + write canary ──
    // Both start a conversation as the probe user and end it when done.
    await expect
      .poll(() => probeStarts.length, { message: "the read and write probes never started", timeout: 60_000 })
      .toBeGreaterThanOrEqual(2);
    await expect
      .poll(() => canaryReports.length, { message: "the write canary never reported an outcome", timeout: ACTIVATION_TIMEOUT })
      .toBeGreaterThanOrEqual(1);
    expect(
      canaryReports[0]?.outcome,
      `write canary outcome: ${JSON.stringify(canaryReports[0])}\nbrowser console:\n${recentConsole()}`,
    ).toBe("pass");
    await expect
      .poll(() => conversationEnds.length, { message: "the probes did not end their conversations", timeout: 60_000 })
      .toBeGreaterThanOrEqual(2);
    // The read canary reports a pass silently, so wait for it to settle before
    // checking that it left no warning: the page records its outcome.
    await expect(page.getByTestId("operator-page"), `the read canary never finished
browser console:
${recentConsole()}`)
      .toHaveAttribute("data-read-canary", /^(pass|fail)$/, { timeout: ACTIVATION_TIMEOUT });
    const canaryWarning = page.getByTestId("operator-canary-warning");
    await expect
      .poll(async () => ((await canaryWarning.count()) > 0 ? await canaryWarning.innerText() : ""), {
        message: `the read canary failed — its warning is the received value\nbrowser console:\n${recentConsole()}`,
        timeout: 5_000,
      })
      .toBe("");
    // A proven gate breach tears the operator down and lands here.
    await expect(failed).toHaveCount(0);
    await expect(ready).toBeVisible();

    // ── A real chat turn with a real tool call ──
    await page.getByTestId("operator-input").fill("OPERATOR_E2E: list the agents on this platform.");
    await page.getByTestId("operator-send").click();
    const transcript = page.getByTestId("operator-messages");
    await expect(transcript.getByText(/OPERATOR_E2E_TOOL_(OK|FAILED)/).first()).toBeVisible({
      timeout: 90_000,
    });
    const text = await transcript.innerText();
    expect(text, "the operator's tool call reached the platform but failed").not.toContain("OPERATOR_E2E_TOOL_FAILED");
    expect(text).toContain("OPERATOR_E2E_TOOL_OK");
    await expect(page.getByTestId("operator-chat-error")).toHaveCount(0);

    // ── The stacked (below lg) layout keeps the chat usable ──
    // Below lg the chat and the status card stack. The page used to stay locked
    // to the viewport height there, so the two shared one screen: the transcript
    // shrank to a sliver and the composer slid over the status card.
    const desktopViewport = page.viewportSize();
    await page.setViewportSize({ width: 660, height: 900 });
    await expect
      .poll(async () => (await transcript.boundingBox())?.height ?? 0, {
        message: "below lg the transcript was squeezed instead of keeping its own height",
      })
      .toBeGreaterThanOrEqual(250);
    const composerBox = await page.getByTestId("operator-input").boundingBox();
    const statusBox = await page.getByTestId("operator-status-card").boundingBox();
    expect(composerBox && statusBox, "the composer or the status card is not rendered below lg").toBeTruthy();
    expect(
      composerBox!.y + composerBox!.height,
      "below lg the composer overlaps the status card instead of stacking above it",
    ).toBeLessThanOrEqual(statusBox!.y);
    if (desktopViewport) await page.setViewportSize(desktopViewport);

    // ── What the model was offered ──
    const offeredRes = await request.get(`${STUB_URL}/__e2e/tools`);
    expect(offeredRes.ok(), `the model stub's inspection endpoint (${STUB_URL}) did not answer`).toBe(true);
    const offered = (await offeredRes.json()) as {
      tools: { name: string; required: string[] }[];
      unrenderedPrompts: number;
    };
    // The prompt is rendered as a Qute template on every turn. A render that
    // fails (a parse error, or text Qute takes for a namespace, such as
    // `{outcome: …}`) is only logged, and the RAW prompt goes to the model.
    expect(
      offered.unrenderedPrompts,
      "the model received the operator prompt unrendered — its Qute render failed on the backend (see the eddi log)",
    ).toBe(0);
    const offeredNames = new Set(offered.tools.map((tool) => tool.name));
    const specRes = await request.get(`${API_BASE}/openapi?format=json`);
    expect(specRes.ok()).toBe(true);
    const spec = (await specRes.json()) as { paths: Record<string, Record<string, { operationId?: string }>> };
    // Every allow-listed endpoint the spec has must have reached the model as
    // its OWN tool: named by its operationId, or by its method-and-path slug
    // when an earlier operation already took that id. Each offered name is
    // claimed once, so two endpoints sharing one tool count as one missing.
    const claimed = new Set<string>();
    const undelivered: string[] = [];
    for (const endpoint of endpointsForScope("read_write")) {
      const [method, path] = endpoint.split(" ") as [string, string];
      const operation = spec.paths[path]?.[method.toLowerCase()];
      if (!operation) continue; // findMissingEndpoints already refused this case
      const candidates = [operation.operationId, slugOf(method, path)].filter(
        (name): name is string => !!name && offeredNames.has(name) && !claimed.has(name),
      );
      if (candidates.length === 0) undelivered.push(`${endpoint} (${operation.operationId ?? "no operationId"})`);
      else claimed.add(candidates[0]!);
    }
    expect(undelivered, "allow-listed endpoints that never reached the model as a tool of their own").toEqual([]);
    // An optional query parameter is optional: the model is not made to invent
    // a filter, a page index and a page size to list agents.
    const listAgents = offered.tools.find((tool) => tool.name === "readAgentDescriptors");
    expect(listAgents, "readAgentDescriptors was not offered").toBeTruthy();
    expect(listAgents!.required, "readAgentDescriptors requires its optional query parameters").toEqual([]);

    // ── What the deploy-time compatibility check said ──
    // It parses every template with the runtime engine; a prompt Qute cannot
    // parse fails its render on every turn and is reported here.
    const statusRes = await request.get(`${API_BASE}/administration/production/deploymentstatus`);
    expect(statusRes.ok()).toBe(true);
    const statuses = (await statusRes.json()) as { agentId?: string; warnings?: string[] | null }[];
    const operatorStatus = statuses.find((row) => row.agentId === config.agentId);
    expect(operatorStatus, "the operator is not in the production deployment status").toBeTruthy();
    expect(
      (operatorStatus!.warnings ?? []).filter((warning) => warning.includes("TEMPLATE_DOES_NOT_PARSE")),
      "the deploy-time compatibility check found a template that does not parse",
    ).toEqual([]);
  });

  /**
   * The upgrade of an operator from an older revision, as it happened in the
   * field: its instructions had been trimmed to fit 6.7.0's 100k setup-api cap
   * (so `promptBodyIsDefault: false`), and its agent held the model key's vault
   * grant. Four things went wrong there, and each is asserted here against the
   * real backend:
   *
   *   (a) the dialog preselected KEEP for a body that only removed lines;
   *   (b) the new agent did not inherit the grant, so the upgrade stopped on a
   *       grant prompt offering "allow every agent";
   *   (c) the deleted predecessor stayed on the grant;
   *   (d) the page showed "switched on, but its agent is not deployed" until a
   *       reload.
   *
   * Runs after the activation test above, on the operator it activated: the
   * stored config is rewritten to look like an older revision's, which is
   * exactly what an older Manager would have left behind.
   */
  test("upgrades an older, trimmed operator holding a vault grant without a prompt or a stale banner", async ({
    page,
    request,
  }) => {
    const VAR = `${API_BASE}/variablestore/variables/default/platform.operator`;
    const KEY = "operator-e2e-model-key";
    const SECRET = `${API_BASE}/secretstore/secrets/default/${KEY}`;

    const stored = await request.get(VAR);
    expect(stored.ok(), "the activation test above must have left an operator configured").toBe(true);
    const variable = (await stored.json()) as { key: string; value: string; description?: string; exportable?: boolean };
    const current = JSON.parse(variable.value) as Record<string, unknown> & { agentId: string; promptBody: string };
    const oldAgentId = current.agentId;
    expect(oldAgentId).toBeTruthy();

    // ── The grant the old operator holds ──
    // The model stub ignores credentials; what matters is that the key is
    // restricted to the old agent, so the new one cannot deploy without it.
    const created = await request.put(SECRET, {
      data: {
        value: "fixturefixturefixture",
        description: "operator upgrade E2E",
        allowedAgents: [oldAgentId],
        allowedHosts: ["llm-stub:8089", "llm-stub"],
      },
    });
    expect(created.ok(), `could not create the vault secret: ${created.status()} ${await created.text()}`).toBe(true);

    // ── What an older Manager left behind ──
    // An older revision, instructions cut down to fit the cap (every third line
    // gone, nothing added), and the vault key name the upgrade carries over.
    const trimmed = current.promptBody
      .split("\n")
      .filter((_, i) => i % 3 !== 0)
      .join("\n");
    const older = {
      ...current,
      provisionedRevision: OPERATOR_REVISION - 1,
      promptBody: trimmed,
      promptBodyIsDefault: false,
      credentialKey: KEY,
    };
    const rewritten = await request.put(VAR, { data: { ...variable, value: JSON.stringify(older) } });
    expect(rewritten.ok(), `could not rewrite platform.operator: ${rewritten.status()}`).toBe(true);

    // ── The upgrade, watched continuously from the first click ──
    await navigateTo(page, "/manage/operator");
    await expect(page.getByTestId("operator-upgrade-notice")).toBeVisible({ timeout: 30_000 });
    // A point-in-time check after the upgrade would miss a banner that showed for
    // a few seconds, so every appearance is recorded as it happens.
    await page.evaluate(() => {
      const seen = new Set<string>();
      const watched = [
        "operator-registered-undeployed",
        "operator-registered-missing",
        "grant-required-dialog",
        "grant-required-allow-all",
      ];
      const record = () => {
        for (const id of watched) if (document.querySelector(`[data-testid="${id}"]`)) seen.add(id);
      };
      new MutationObserver(record).observe(document.body, { childList: true, subtree: true, attributes: true });
      (window as unknown as { __operatorUpgradeSeen: Set<string> }).__operatorUpgradeSeen = seen;
    });

    // The upgraded operator's probes run in the background; their traffic is what says they are done.
    let probeEnds = 0;
    let canaryReports = 0;
    page.on("request", (req) => {
      if (req.method() !== "POST") return;
      if (req.url().endsWith("/endConversation")) probeEnds++;
      if (req.url().endsWith("/administration/operator/canary-result")) canaryReports++;
    });

    await page.getByTestId("operator-upgrade-start").click();
    // (a) A body that only removes lines is replaced, and the dialog says why.
    await expect(page.getByTestId("operator-upgrade-use-default")).toBeChecked();
    await expect(page.getByTestId("operator-upgrade-lineage")).toHaveAttribute("data-lineage", "only-removes");
    await page.getByRole("button", { name: /upgrade now/i }).click();

    // (d) The page settles on the new agent, deployed, with no reload.
    const errorBox = page.getByTestId("operator-upgrade-error");
    await expect
      .poll(
        async () => {
          if (await errorBox.isVisible()) return `failed: ${await errorBox.innerText()}`;
          return (await page.getByTestId("operator-upgrade-notice").count()) === 0 ? "upgraded" : "running";
        },
        { message: "the upgrade did not finish", timeout: ACTIVATION_TIMEOUT },
      )
      .toBe("upgraded");
    await expect(page.getByTestId("operator-status-ready")).toBeVisible({ timeout: 60_000 });

    const after = JSON.parse(((await (await request.get(VAR)).json()) as { value: string }).value) as {
      agentId: string;
      provisionedRevision: number;
      promptBodyIsDefault: boolean;
    };
    expect(after.agentId, "the upgrade did not replace the agent").not.toBe(oldAgentId);
    expect(after.provisionedRevision).toBe(OPERATOR_REVISION);
    expect(after.promptBodyIsDefault, "the trimmed instructions were kept instead of replaced").toBe(true);

    // Both probes and the write canary must have finished before the record counts.
    await expect
      .poll(() => canaryReports, { message: "the upgraded operator's write canary never reported", timeout: ACTIVATION_TIMEOUT })
      .toBeGreaterThanOrEqual(1);
    await expect
      .poll(() => probeEnds, { message: "the upgraded operator's probes did not finish", timeout: 60_000 })
      .toBeGreaterThanOrEqual(2);
    const seen = await page.evaluate(() =>
      [...(window as unknown as { __operatorUpgradeSeen: Set<string> }).__operatorUpgradeSeen],
    );
    // (b) No grant prompt, so no "allow every agent".
    expect(seen.filter((id) => id.startsWith("grant-required")), "the upgrade asked for the vault grant").toEqual([]);
    // (d) No stale banner at any point.
    expect(seen.filter((id) => id.startsWith("operator-registered")), "a stale operator banner was shown").toEqual([]);

    // (b) + (c) The grant names the new agent, and not the deleted one.
    const secret = (await (await request.get(SECRET)).json()) as { allowedAgents: string[] };
    expect(secret.allowedAgents, "the new operator agent was not added to the grant").toContain(after.agentId);
    expect(secret.allowedAgents, "the deleted operator agent is still on the grant").not.toContain(oldAgentId);
    const gone = await request.get(`${API_BASE}/agentstore/agents/${oldAgentId}/currentversion`);
    expect(gone.status(), "the old operator agent was not deleted by the upgrade").toBe(404);
  });
});
