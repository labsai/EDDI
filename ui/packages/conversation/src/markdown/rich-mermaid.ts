/* Mermaid, in its own chunk: loaded the first time a reply holds a ```mermaid
   block, never in any app's first load. The source is model output:
   `securityLevel: "strict"` (§2.5) sanitises labels and disables click handlers,
   and a diagram that would load content from elsewhere is refused
   (mermaid-guard.ts). */

import DOMPurify from "dompurify";
import mermaid, { type MermaidConfig } from "mermaid";
import { CSS_ATTRIBUTES, assertDrawableLength, assertNoCssAddress, assertNoPictures, assertNoRemoteContent, loadsThroughCss } from "./mermaid-guard";

/** What every diagram is drawn with, whatever its own configuration says. */
const LOCKED: MermaidConfig = {
  startOnLoad: false,
  securityLevel: "strict",
  // A source that does not parse (a reply still streaming its diagram) throws,
  // and MermaidDiagram keeps the code block; without it Mermaid also appends its
  // error diagram to document.body.
  suppressErrorRendering: true,
  // Applied to every label on top of "strict", which keeps pictures.
  dompurifyConfig: {
    FORBID_TAGS: ["style", "img", "image", "video", "audio", "source", "picture", "input", "feimage", "use"],
    FORBID_ATTR: ["src", "srcset", "background", "poster"],
  },
  // What a diagram's own configuration may not change. Setting this replaces
  // Mermaid's default list, so the defaults (the first two lines) are repeated.
  secure: [
    "secure", "securityLevel", "startOnLoad", "maxTextSize",
    "suppressErrorRendering", "maxEdges",
    "htmlLabels", "dompurifyConfig", "themeCSS", "fontFamily", "altFontFamily",
  ],
};

// A style in a label stays (Mermaid's own icons and formulas are drawn with one)
// unless it would load something. Mermaid cleans with this same DOMPurify: ui/
// pins one version, and the browser test notices if that ever changes.
DOMPurify.addHook("uponSanitizeAttribute", (_, attribute) => {
  if (CSS_ATTRIBUTES.includes(attribute.attrName) && loadsThroughCss(attribute.attrValue)) attribute.keepAttr = false;
});

let initialisedFor: "dark" | "default" | null = null;
let counter = 0;
/** One diagram at a time: Mermaid's parsers share state, and each is parsed here and again by `render`. */
let queue: Promise<unknown> = Promise.resolve();

/**
 * Render one diagram's source to SVG markup. Throws on a syntax error, a
 * `DiagramRefusedError` for a diagram that would load something, and a
 * `DiagramTooLongError` for a source above the limit.
 */
export function renderMermaid(source: string, dark: boolean): Promise<string> {
  const drawn = queue.then(() => draw(source, dark));
  queue = drawn.catch(() => undefined);
  return drawn;
}

async function draw(source: string, dark: boolean): Promise<string> {
  assertDrawableLength(source);
  assertNoCssAddress(source);
  const theme = dark ? "dark" : "default";
  if (initialisedFor !== theme) {
    mermaid.initialize({ ...LOCKED, theme });
    initialisedFor = theme;
  }
  const parsed = await mermaid.mermaidAPI.getDiagramFromText(source);
  assertNoCssAddress(parsed.text);
  assertNoPictures(parsed);
  counter += 1;
  const { svg } = await mermaid.render(`eddi-mermaid-${counter}`, source);
  assertNoRemoteContent(svg);
  return svg;
}
