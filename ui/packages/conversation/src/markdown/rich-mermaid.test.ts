/* What Mermaid is asked for. The drawing itself needs a browser: see
   ui/manager/e2e/diagram-content.spec.ts. */

import { beforeEach, describe, expect, it, vi } from "vitest";

const mermaid = vi.hoisted(() => ({
  initialize: vi.fn(),
  render: vi.fn(),
  mermaidAPI: { getDiagramFromText: vi.fn() },
}));
vi.mock("mermaid", () => ({ default: mermaid }));

import DOMPurify from "dompurify";
import { DiagramRefusedError, DiagramTooLongError, MAX_DIAGRAM_CHARS } from "./mermaid-guard";
import { renderMermaid } from "./rich-mermaid";

beforeEach(() => {
  vi.clearAllMocks();
  mermaid.mermaidAPI.getDiagramFromText.mockResolvedValue({ type: "flowchart-v2", text: "", db: {} });
  mermaid.render.mockResolvedValue({ svg: "<svg></svg>" });
});

describe("renderMermaid", () => {
  it("cleans labels of anything that loads, and lets no diagram change that", async () => {
    await renderMermaid("flowchart LR\nA-->B", false);
    const config = mermaid.initialize.mock.calls[0]![0];
    expect(config).toMatchObject({ securityLevel: "strict", startOnLoad: false, suppressErrorRendering: true });
    expect(config.dompurifyConfig.FORBID_TAGS).toEqual(expect.arrayContaining(["img", "image", "style", "video", "use"]));
    expect(config.dompurifyConfig.FORBID_ATTR).toEqual(expect.arrayContaining(["src", "srcset"]));
    // Mermaid's own list, which `secure` replaces, and what is added to it.
    expect(config.secure).toEqual(
      expect.arrayContaining([
        "secure", "securityLevel", "startOnLoad", "maxTextSize", "suppressErrorRendering", "maxEdges",
        "dompurifyConfig", "htmlLabels", "themeCSS", "fontFamily", "altFontFamily",
      ]),
    );
  });

  it("does not hand a refused diagram to Mermaid's renderer", async () => {
    await expect(renderMermaid("flowchart LR\nstyle A fill:url(//x.example/a)", false)).rejects.toBeInstanceOf(DiagramRefusedError);
    expect(mermaid.mermaidAPI.getDiagramFromText).not.toHaveBeenCalled();

    const db = { getData: () => ({ nodes: [{ img: "//x.example/a" }] }) };
    mermaid.mermaidAPI.getDiagramFromText.mockResolvedValueOnce({ type: "flowchart-v2", text: "", db });
    await expect(renderMermaid("flowchart LR\nA", false)).rejects.toBeInstanceOf(DiagramRefusedError);
    expect(mermaid.render).not.toHaveBeenCalled();
  });

  it("refuses a source above the limit before any other check reads it", async () => {
    // It names an address too: the length is what is reported, so it was judged first.
    const source = "flowchart LR\nstyle A fill:url(//x.example/a)\n".padEnd(MAX_DIAGRAM_CHARS + 1);
    await expect(renderMermaid(source, false)).rejects.toBeInstanceOf(DiagramTooLongError);
    expect(mermaid.mermaidAPI.getDiagramFromText).not.toHaveBeenCalled();
    await expect(renderMermaid("flowchart LR\nA-->B".padEnd(MAX_DIAGRAM_CHARS), false)).resolves.toBe("<svg></svg>");
  });

  it("reads the styles again as Mermaid does, once comments and configuration are taken out", async () => {
    mermaid.mermaidAPI.getDiagramFromText.mockResolvedValueOnce({ type: "state", text: "classDef k fill:url(//x.example/a)", db: {} });
    await expect(renderMermaid("stateDiagram-v2\nclassDef k fill:u%%{init: {}}%%rl(//x.example/a)", false)).rejects.toBeInstanceOf(DiagramRefusedError);
    expect(mermaid.render).not.toHaveBeenCalled();
  });

  it("keeps a style attribute in a label unless it would load something", () => {
    const clean = (style: string) => DOMPurify.sanitize(`<b style="${style}">x</b>`);
    expect(clean("fill: #fff; stroke-width: 2px")).toContain("stroke-width");
    expect(clean("background:u&#114;l(//x.example/a)")).toBe("<b>x</b>");
    expect(DOMPurify.sanitize('<svg><rect mask="u&#114;l(//x.example/a)"></rect></svg>')).not.toContain("mask");
  });

  it("does not return a drawing that would load something, and draws the next one", async () => {
    mermaid.render.mockResolvedValueOnce({ svg: '<svg><image href="//x.example/a"/></svg>' });
    const refused = renderMermaid("flowchart LR\nA", false);
    const next = renderMermaid("flowchart LR\nB", false);
    await expect(refused).rejects.toBeInstanceOf(DiagramRefusedError);
    await expect(next).resolves.toBe("<svg></svg>");
  });
});
