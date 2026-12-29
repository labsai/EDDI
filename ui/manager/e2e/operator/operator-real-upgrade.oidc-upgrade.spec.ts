import { test, expect, type APIRequestContext, type Page } from "@playwright/test";
import { API_BASE, authHeaders, signIn, tokenFor, waitForBackend } from "../auth/auth-helpers";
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
 * The real operator upgrade with login ON: activated on the previous release
 * under Keycloak with `authMode: "caller-identity"`, then upgraded by the image
 * under test on the same MongoDB volume.
 *
 * `operator-real-upgrade.upgrade.spec.ts` runs without authentication, where a
 * tool call that carries no credential still succeeds, so it cannot show that an
 * upgraded operator still calls EDDI as the signed-in user. Here such a call is
 * refused with 401, and the stub answers a refused call with
 * OPERATOR_E2E_TOOL_FAILED. What an upgrade does to the instructions and to the
 * vault grant is that spec's subject, not this one's.
 *
 * The spec drives its own compose stack (docker-compose.integration-keycloak.yml
 * with the operator overlay), which needs the realm from `npm run realm:test`,
 * the ports 7070, 8089 and 8180 free, PORT=7070, and `EDDI_IMAGE` naming the
 * image under test. CI runs it at the end of the `Auth E2E (Keycloak)` job.
 */

const stack = new UpgradeStack(
  "eddi-operator-oidc-upgrade",
  ["docker-compose.integration-keycloak.yml", "docker-compose.integration-operator.yml"],
  waitForBackend,
);

const LLM_BASE_URL = process.env.OPERATOR_E2E_LLM_BASE_URL ?? "http://llm-stub:8089/v1";
const MODEL = "operator-e2e-stub";
/** Activation (old or new) plus its background probes, on a cold JVM. */
const ACTIVATION_TIMEOUT = 180_000;

type StoredOperator = { agentId: string; provisionedRevision?: number; authMode?: string; scope?: string };

/** The stored operator config, read as the administrator with a token of its own. */
async function readOperator(request: APIRequestContext): Promise<StoredOperator> {
  const res = await request.get(`${API_BASE}/variablestore/variables/default/platform.operator`, {
    headers: authHeaders(await tokenFor(request, "admin")),
  });
  expect(res.ok(), `platform.operator is not readable (${res.status()})`).toBe(true);
  return JSON.parse(((await res.json()) as { value: string }).value) as StoredOperator;
}

/** Activate the operator through the previous release's Manager, calling as the signed-in user. */
async function activateOnOldRelease(page: Page) {
  await page.getByTestId("empty-state").getByRole("button").click();
  await page.getByTestId("operator-provider").selectOption("openai-compatible");
  await page.getByTestId("operator-model").fill(MODEL);
  await page.getByTestId("operator-base-url").fill(LLM_BASE_URL);
  await page.getByTestId("operator-auth-caller-identity").check();
  await page.getByTestId("operator-next").click();
  await page.getByTestId("operator-scope-read_write").check();
  await page.getByTestId("operator-activate").click();

  const ready = page.getByTestId("operator-status-ready");
  const failed = page.getByTestId("operator-activation-error");
  await expect(ready.or(failed).first()).toBeVisible({ timeout: ACTIVATION_TIMEOUT });
  if (await failed.isVisible()) throw new Error(`Activation on ${PREVIOUS_IMAGE} failed: ${await failed.innerText()}`);
  await expect(page.getByTestId("operator-gate-verified")).toBeVisible({ timeout: 60_000 });
}

test.describe("Platform Operator upgraded from the previous release, with login on", () => {
  // No retries, for the reason the sibling upgrade spec gives.
  test.describe.configure({ timeout: 900_000, retries: 0 });

  test.beforeAll(assertImageUnderTest);

  test("keeps calling EDDI as the signed-in user after the upgrade", async ({ browser, request }) => {
    try {
      // ── The previous release, activated by a signed-in administrator ──
      await stack.startOldRelease(request, PREVIOUS_IMAGE);
      const old = await freshPage(browser);
      await signIn(old.page, `${API_BASE}/manage/operator`);
      await activateOnOldRelease(old.page);
      await assertToolCallAnswers(old.page, `the ${PREVIOUS_IMAGE} operator`);
      await old.context.close();
      const before = await readOperator(request);
      expect(before.authMode).toBe("caller-identity");

      // ── The container swap ──
      await stack.swapToImageUnderTest(request, PREVIOUS_IMAGE);
      await ensureOlderRevision(request, before, PREVIOUS_IMAGE, authHeaders(await tokenFor(request, "admin")));

      // ── The upgrade, by an administrator who signs in again ──
      const current = await freshPage(browser);
      const page = current.page;
      const canaryReports: Record<string, unknown>[] = [];
      page.on("request", (req) => {
        if (req.method() === "POST" && req.url().endsWith("/administration/operator/canary-result")) {
          canaryReports.push(JSON.parse(req.postData() ?? "{}") as Record<string, unknown>);
        }
      });
      await signIn(page, `${API_BASE}/manage/operator`);
      await expect(page.getByTestId("operator-upgrade-notice"), "no upgrade banner for the older operator").toBeVisible({
        timeout: 30_000,
      });
      await page.getByTestId("operator-upgrade-start").click();
      await page.getByRole("button", { name: /upgrade now/i }).click();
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
      await expect(page.getByTestId("operator-gate-verified")).toBeVisible({ timeout: 60_000 });

      const after = await readOperator(request);
      expect(after.agentId, "the upgrade did not replace the agent").not.toBe(before.agentId);
      expect(after.provisionedRevision).toBe(readOperatorRevision());
      expect(after.authMode, "the upgrade lost the caller-identity setting").toBe("caller-identity");
      expect(after.scope).toBe("read_write");

      // ── Both canaries, and a tool call that would answer 401 without the caller's token ──
      await expect
        .poll(() => canaryReports.length, { message: "the write canary never reported", timeout: ACTIVATION_TIMEOUT })
        .toBeGreaterThanOrEqual(1);
      expect(canaryReports.at(-1)?.outcome, `write canary: ${JSON.stringify(canaryReports.at(-1))}`).toBe("pass");
      await expect(page.getByTestId("operator-page"), "the upgraded operator's read canary did not pass").toHaveAttribute(
        "data-read-canary",
        "pass",
        { timeout: ACTIVATION_TIMEOUT },
      );
      await assertToolCallAnswers(page, "the upgraded operator");

      const gone = await request.get(`${API_BASE}/agentstore/agents/${before.agentId}/currentversion`, {
        headers: authHeaders(await tokenFor(request, "admin")),
      });
      expect(gone.status(), "the old operator agent was not deleted by the upgrade").toBe(404);
      await current.context.close();
    } finally {
      stack.tearDown("oidc");
    }
  });
});
