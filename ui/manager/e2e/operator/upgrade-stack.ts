import { test, expect, type APIRequestContext, type Browser, type BrowserContext, type Page } from "@playwright/test";
import { spawnSync } from "node:child_process";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { readOperatorRevision } from "./operator-revision";

/**
 * The compose stack of an operator upgrade E2E: an older release's image on a
 * fresh MongoDB volume, then the image under test on the same volume. The specs
 * drive it themselves because the container swap is in the middle of the test.
 */

const MANAGER_DIR = fileURLToPath(new URL("../..", import.meta.url));

/** The latest published release (`previous-release.json`), or the one-off override. */
export const PREVIOUS_IMAGE: string =
  process.env.OPERATOR_UPGRADE_FROM_IMAGE ??
  (JSON.parse(readFileSync(new URL("./previous-release.json", import.meta.url), "utf8")) as { image: string }).image;

/** The image under test (CI: labsai/eddi:ci). */
export const IMAGE_UNDER_TEST = process.env.EDDI_IMAGE ?? "";

/** Fail early when there is nothing to upgrade to: the "upgrade" would start the published image again. */
export function assertImageUnderTest(): void {
  expect(IMAGE_UNDER_TEST, "EDDI_IMAGE must name the image under test (CI: labsai/eddi:ci)").toBeTruthy();
  expect(IMAGE_UNDER_TEST, "the image under test is the previous release itself").not.toBe(PREVIOUS_IMAGE);
}

export class UpgradeStack {
  constructor(
    private readonly project: string,
    private readonly files: string[],
    private readonly waitForBackend: (request: APIRequestContext, timeoutMs?: number) => Promise<void>,
  ) {}

  /** Run `docker compose` against this stack's project, with EDDI_IMAGE set to `image`. */
  private compose(args: string[], image: string): string {
    const res = spawnSync("docker", ["compose", "-p", this.project, ...this.files.flatMap((f) => ["-f", f]), ...args], {
      cwd: MANAGER_DIR,
      env: { ...process.env, EDDI_IMAGE: image },
      encoding: "utf8",
      timeout: 480_000,
    });
    if (res.status !== 0) {
      throw new Error(`docker compose ${args.join(" ")} failed (${res.status ?? res.signal}):\n${res.stdout}\n${res.stderr}`);
    }
    return res.stdout;
  }

  /** The image the running `eddi` container was created from. */
  private runningEddiImage(): string {
    const id = this.compose(["ps", "-q", "eddi"], IMAGE_UNDER_TEST).trim();
    const res = spawnSync("docker", ["inspect", "--format", "{{.Config.Image}}", id], { encoding: "utf8" });
    return res.stdout.trim();
  }

  /** A fresh stack on the older release: new volumes, new stub. */
  async startOldRelease(request: APIRequestContext, image: string): Promise<void> {
    this.compose(["down", "-v"], image);
    this.compose(["up", "-d", "--wait"], image);
    await this.waitForBackend(request, 180_000);
    expect(this.runningEddiImage()).toBe(image);
  }

  /** Stop the older release's container and start the image under test on the same volume. */
  async swapToImageUnderTest(request: APIRequestContext, oldImage: string): Promise<void> {
    this.compose(["stop", "eddi"], oldImage);
    this.compose(["rm", "-f", "eddi"], oldImage);
    this.compose(["up", "-d", "--wait", "--no-deps", "eddi"], IMAGE_UNDER_TEST);
    await this.waitForBackend(request, 180_000);
    expect(this.runningEddiImage(), "the eddi container was not recreated from the image under test").toBe(IMAGE_UNDER_TEST);
  }

  /** Keep the stack's logs beside the report, then remove it with its volumes. */
  tearDown(label: string): void {
    try {
      const logs = this.compose(["logs", "--no-color"], IMAGE_UNDER_TEST);
      const dir = `${MANAGER_DIR}/test-results`;
      mkdirSync(dir, { recursive: true });
      writeFileSync(`${dir}/operator-upgrade-${label}-logs.txt`, logs);
    } catch {
      // Logs are a convenience; the teardown below is not.
    }
    if (process.env.OPERATOR_UPGRADE_KEEP !== "1") this.compose(["down", "-v"], IMAGE_UNDER_TEST);
  }
}

/**
 * A browser context of its own per release: the two Managers are different
 * bundles on the same origin, and nothing of the old one's session (its query
 * cache, its in-memory probe state) may carry into the new one.
 */
export async function freshPage(browser: Browser): Promise<{ context: BrowserContext; page: Page }> {
  const use = test.info().project.use;
  const context = await browser.newContext({ baseURL: use.baseURL, storageState: use.storageState });
  return { context, page: await context.newPage() };
}

/** One chat turn that must make a real tool call and get data back through the stub. */
export async function assertToolCallAnswers(page: Page, label: string) {
  await page.getByTestId("operator-input").fill("OPERATOR_E2E: list the agents on this platform.");
  await page.getByTestId("operator-send").click();
  const transcript = page.getByTestId("operator-messages");
  await expect(transcript.getByText(/OPERATOR_E2E_TOOL_(OK|FAILED)/).first(), `${label}: no tool result came back`).toBeVisible({
    timeout: 90_000,
  });
  const text = await transcript.innerText();
  expect(text, `${label}: the operator's tool call reached the platform but failed`).not.toContain("OPERATOR_E2E_TOOL_FAILED");
}

/**
 * Make sure the current Manager has an upgrade to offer.
 *
 * The older release normally provisioned an older revision. Right after a
 * release whose operator matches this one, it did not, and there would be no
 * banner: say so, and lower only the revision number — every other stored field
 * stays the old Manager's.
 */
export async function ensureOlderRevision(
  request: APIRequestContext,
  stored: { provisionedRevision?: number },
  image: string,
  headers: Record<string, string> = {},
): Promise<void> {
  const revision = readOperatorRevision();
  if ((stored.provisionedRevision ?? 0) < revision) return;
  test.info().annotations.push({
    type: "same-revision",
    description: `${image} provisioned revision ${stored.provisionedRevision}, this Manager ${revision}: the stored revision was lowered by one`,
  });
  const url = `http://localhost:${Number(process.env.PORT) || 7070}/variablestore/variables/default/platform.operator`;
  const variable = (await (await request.get(url, { headers })).json()) as Record<string, unknown>;
  const res = await request.put(url, {
    headers,
    data: { ...variable, value: JSON.stringify({ ...stored, provisionedRevision: revision - 1 }) },
  });
  expect(res.ok(), `could not lower the stored revision (${res.status()})`).toBe(true);
}
