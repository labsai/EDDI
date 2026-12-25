/**
 * What a diagram in a reply may load: nothing. Only a real browser shows it —
 * jsdom loads no pictures and cannot lay a diagram out — so the shared renderer
 * module (packages/conversation) is run here in an empty page served by the dev
 * server. Every request to another host is answered by the test and recorded.
 */
import { fileURLToPath } from "node:url";
import { expect, test } from "@playwright/test";

const MODULE = `/@fs/${fileURLToPath(
  new URL("../../packages/conversation/src/markdown/rich-mermaid.ts", import.meta.url),
).replace(/\\/g, "/").replace(/^\//, "")}`;
const OUTSIDE = "https://pictures.example/a.png";

// The app's mock worker would answer the requests this test counts.
test.use({ serviceWorkers: "block" });

test.beforeEach(async ({ page, baseURL }) => {
  await page.route("**/diagram-test-page", (route) => route.fulfill({ contentType: "text/html", body: "<!doctype html><body></body>" }));
  await page.goto(`${baseURL}/diagram-test-page`);
  // The dev server may bundle Mermaid on the first import and ask for a second one.
  await expect(async () => {
    await page.evaluate((url) => import(`${url}?t=${Date.now()}`).then(() => undefined), MODULE);
  }).toPass({ timeout: 90_000 });
});
test.setTimeout(120_000);

/** Draw as MermaidDiagram does; what was drawn or why not, and the outside requests made. */
async function draw(page: import("@playwright/test").Page, source: string) {
  const requests: string[] = [];
  await page.route(
    (url) => url.hostname.endsWith(".example"),
    (route) => {
      requests.push(route.request().url());
      return route.fulfill({ contentType: "image/png", body: "" });
    },
  );
  const result = await page.evaluate(
    async ([url, text]) => {
      const { renderMermaid } = (await import(url!)) as { renderMermaid: (source: string, dark: boolean) => Promise<string> };
      try {
        const host = document.createElement("div");
        host.innerHTML = await renderMermaid(text!, false);
        document.body.append(host);
        await new Promise((resolve) => setTimeout(resolve, 300));
        return { text: host.textContent ?? "", shapes: host.querySelectorAll("path,rect,line,circle,polygon").length, error: null };
      } catch (error) {
        await new Promise((resolve) => setTimeout(resolve, 300));
        return { text: "", shapes: 0, error: error instanceof Error ? error.name : String(error) };
      }
    },
    [MODULE, source],
  );
  return { ...result, requests };
}

const REFUSED: [string, string][] = [
  ["a picture node", `flowchart LR\n  A@{ img: "${OUTSIDE}", label: "x", w: 60, h: 60 } --> B`],
  ["a picture node with an escaped key", `flowchart LR\n  A@{ "\\x69mg": "${OUTSIDE}", label: "x" } --> B`],
  ["a picture node over several lines", `flowchart LR\n  A@{\n    label: "x"\n    img: "${OUTSIDE}"\n  }\n  A --> B`],
  ["a participant icon", `sequenceDiagram\n  participant A\n  properties A: {"icon": "${OUTSIDE}"}\n  A->>A: hi`],
  ["a style statement", `flowchart LR\n  A --> B\n  style A fill:url(${OUTSIDE})`],
  ["a class definition", `flowchart LR\n  A:::c --> B\n  classDef c background-image:url(${OUTSIDE})`],
  ["a class definition written around a configuration block", `stateDiagram-v2\n  [*] --> s\n  classDef k fill:u%%{init: {}}%%rl(${OUTSIDE})\n  class s k`],
  ["a style sheet in the configuration", `%%{init: {"themeCSS": ".node rect { mask-image: url(${OUTSIDE}) }"}}%%\nflowchart LR\n  A --> B`],
];

for (const [name, source] of REFUSED) {
  test(`${name} is not drawn and asks for nothing`, async ({ page }) => {
    const drawn = await draw(page, source);
    expect(drawn.requests).toEqual([]);
    expect(drawn.error).toBe("DiagramRefusedError");
  });
}

for (const [name, source] of [
  ["a flowchart label", `flowchart LR\n  A["one <img src='${OUTSIDE}'> two"] --> B`],
  ["a styled flowchart label", `flowchart LR\n  A["<div style='background:u&#114;l(${OUTSIDE})'>one two</div>"] --> B`],
  ["a drawing inside a label", `flowchart LR\n  A["<svg><rect mask='u&#114;l(${OUTSIDE}#m)' filter='u&#114;l(${OUTSIDE}#f)' width='9' height='9'/></svg>"] --> B`],
  ["a class member", `classDiagram\n  class A["one <img src='${OUTSIDE}'> two"]`],
  ["an architecture icon text", `architecture-beta\n  service a "<img src='${OUTSIDE}'>"[one]`],
  ["an event", `eventmodeling\n  tf 01 evt Start "<img src='${OUTSIDE}'>"`],
] as const) {
  test(`HTML in ${name} asks for nothing`, async ({ page }) => {
    expect((await draw(page, source)).requests).toEqual([]);
  });
}

const DRAWN: [string, string, string[]][] = [
  ["flowchart", `flowchart LR\n  A[Start] -->|yes| B(End)\n  style A fill:#f9f,stroke:#333\n  classDef c fill:#fee\n  class B c`, ["Start", "yes", "End"]],
  ["flowchart with shapes", `flowchart LR\n  A@{ shape: rect, label: "Hello" } --> B@{ shape: cyl, label: "Store" }`, ["Hello", "Store"]],
  ["flowchart with formatted labels", `flowchart LR\n  A["one<br/><b>two</b>"] --> B["see https://docs.example/a?b=c"]`, ["one", "two", "docs.example"]],
  ["sequence", `sequenceDiagram\n  participant A as Alice\n  A->>Bob: call getUrl(id)\n  Note over A,Bob: done`, ["Alice", "Bob", "getUrl(id)", "done"]],
  ["class", `classDiagram\n  class Shop {\n    +properties: Map\n    +open() void\n  }\n  Shop <|-- Bakery`, ["Shop", "properties", "Bakery"]],
  ["state", `stateDiagram-v2\n  [*] --> Idle\n  Idle --> Busy: work`, ["Idle", "Busy", "work"]],
  ["entity relationship", `erDiagram\n  CUSTOMER ||--o{ ORDER : places`, ["CUSTOMER", "ORDER", "places"]],
  ["gantt", `gantt\n  title Plan\n  section One\n  Task A :a1, 2026-01-01, 3d`, ["Plan", "Task A"]],
  ["pie", `pie title Pets\n  "Dogs" : 3\n  "Cats" : 2`, ["Pets", "Dogs", "Cats"]],
  ["mindmap", `mindmap\n  root((Core))\n    Branch`, ["Core", "Branch"]],
];

test("Mermaid's own icons keep their colours", async ({ page }) => {
  await draw(page, `architecture-beta\n  service a(server)[one]`);
  await expect(page.locator('svg rect[style*="fill"]').first()).toBeAttached();
});

for (const [name, source, texts] of DRAWN) {
  test(`an ordinary ${name} is drawn`, async ({ page }) => {
    const drawn = await draw(page, source);
    expect(drawn.error).toBeNull();
    for (const text of texts) expect(drawn.text).toContain(text);
    expect(drawn.shapes).toBeGreaterThan(0);
    expect(drawn.requests).toEqual([]);
  });
}
