/* What a diagram may not do: load anything. The source is model output, so a
   picture or a stylesheet address in it would be a request to a place the model
   chose, made the moment the reply is shown (the rule the renderer applies to
   markdown images, Markdown.tsx).

   Three checks, because Mermaid draws into the live page and a request can leave
   while it draws:

   - assertNoCssAddress: the source, before anything is parsed, and again as
     Mermaid reads it (its comments and configuration taken out). Style
     statements and configuration reach the page as CSS. The whole text is read,
     labels included: which part of it becomes a style differs between Mermaid's
     diagram kinds, so a label that only mentions `url(…)` is refused as well.
   - assertNoPictures: the diagram as Mermaid's own parser understood it. The
     parsed model is judged, not the text, since YAML and JSON offer many
     spellings of one key.
   - assertNoRemoteContent: the finished SVG, before it is put on the page.

   Labels are HTML and are cleaned by Mermaid itself, with the configuration in
   rich-mermaid.ts. */

/** The diagram asks for content from elsewhere; it is shown as source, with a note. */
export class DiagramRefusedError extends Error {
  constructor(what: string) {
    super(`Diagram not drawn: it would load content from elsewhere (${what})`);
    this.name = "DiagramRefusedError";
  }
}

const codePoint = (hex: string): string => {
  const value = parseInt(hex, 16);
  return value > 0 && value <= 0x10ffff ? String.fromCodePoint(value) : "\ufffd";
};

/** CSS escapes resolved: `\75 rl` and `\u\r\l` both read `url`. */
function resolveCssEscapes(text: string): string {
  return text.replace(/\\(?:([0-9a-f]{1,6})\s?|([^\n]))/gi, (_, hex: string | undefined, char: string) => (hex ? codePoint(hex) : char));
}

/** JSON and YAML escapes and line continuations resolved, as the configuration blocks may hold them. */
function resolveStringEscapes(text: string): string {
  return text.replace(/\\\r?\n[ \t]*/g, "").replace(/\\(?:x([0-9a-f]{2})|u([0-9a-f]{4})|U([0-9a-f]{8})|\\)/gi, (_, x?: string, u?: string, long?: string) => {
    const hex = x ?? u ?? long;
    return hex ? codePoint(hex) : "\\";
  });
}

/** A CSS function that loads something: an address other than `#…` (this document), `data:` or nothing, or an image set, which may list several. */
const LOADING_CSS = /(?<![\w-])(?:url\(\s*(?!["']?\s*(?:#|data:|\)))|(?:-webkit-)?image-set\()/i;

/** Whether a piece of CSS, or a text holding some, would load something. */
export function loadsThroughCss(text: string): boolean {
  if (LOADING_CSS.test(text)) return true;
  if (!text.includes("\\")) return false;
  const strings = resolveStringEscapes(text);
  return [resolveCssEscapes(text), strings, resolveCssEscapes(strings)].some((variant) => LOADING_CSS.test(variant));
}

/** Refuse a source whose styles or configuration name an address. */
export function assertNoCssAddress(source: string): void {
  if (loadsThroughCss(source)) throw new DiagramRefusedError("a style address");
}

/** The parts of Mermaid's parsed diagram that are read here; every diagram kind has its own `db`. */
export interface ParsedDiagram {
  type: string;
  /** The source as the parser got it, without comments and configuration. */
  text: string;
  db: unknown;
}

interface DiagramDb {
  getData?: () => { nodes?: unknown };
  getActors?: () => unknown;
}

/** Refuse a parsed diagram with a picture in it. */
export function assertNoPictures(diagram: ParsedDiagram): void {
  const db = (diagram.db ?? {}) as DiagramDb;
  const nodes = db.getData?.().nodes;
  if (Array.isArray(nodes) && nodes.some((node: { img?: unknown } | null) => Boolean(node?.img))) {
    throw new DiagramRefusedError("a picture node");
  }
  const actors = db.getActors?.();
  if (actors instanceof Map && [...actors.values()].some((actor: { properties?: { icon?: unknown } } | null) => Boolean(actor?.properties?.icon))) {
    throw new DiagramRefusedError("a participant icon");
  }
  // The one kind whose text Mermaid puts on the page without cleaning it: markup other than a line break is refused.
  if (diagram.type === "eventmodeling" && /<(?!br\s*\/?>)[a-z/!?]/i.test(diagram.text)) {
    throw new DiagramRefusedError("markup");
  }
}

const ADDRESS_ATTRIBUTES = ["src", "srcset", "href", "xlink:href", "poster", "background", "data", "action", "formaction"];
/** Attributes whose value is read as CSS, `url(…)` included. */
export const CSS_ATTRIBUTES: readonly string[] = [
  "style", "fill", "stroke", "filter", "mask", "clip-path", "cursor", "marker", "marker-start", "marker-mid", "marker-end",
];

/** Refuse a finished SVG that would load something once it is on the page. Links stay: they load on a click. */
export function assertNoRemoteContent(svg: string): void {
  // An inert document: parsing it loads nothing.
  const parsed = new DOMParser().parseFromString(svg, "text/html");
  for (const element of parsed.querySelectorAll("*")) {
    const name = element.localName.toLowerCase();
    if (name === "style" && (loadsThroughCss(element.textContent ?? "") || /@import/i.test(resolveCssEscapes(element.textContent ?? "")))) {
      throw new DiagramRefusedError("a style address");
    }
    for (const attribute of CSS_ATTRIBUTES) {
      if (loadsThroughCss(element.getAttribute(attribute) ?? "")) throw new DiagramRefusedError("a style address");
    }
    if (name === "a") continue;
    for (const attribute of ADDRESS_ATTRIBUTES) {
      const value = element.getAttribute(attribute)?.trim();
      if (value && !/^(?:#|data:)/i.test(value)) throw new DiagramRefusedError(`${name} ${attribute}`);
    }
  }
}
