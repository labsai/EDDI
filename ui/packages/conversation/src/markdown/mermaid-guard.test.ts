import { describe, expect, it } from "vitest";
import {
  assertDrawableLength, assertNoCssAddress, assertNoPictures, assertNoRemoteContent, DiagramRefusedError, DiagramTooLongError, loadsThroughCss,
  MAX_DIAGRAM_CHARS,
} from "./mermaid-guard";

const HOST = "https://pictures.example/a.png";

describe("assertNoCssAddress", () => {
  it.each([
    ["a style statement", `flowchart LR\nA-->B\nstyle A fill:url(${HOST})`],
    ["a class definition", `flowchart LR\nA-->B\nclassDef c background:URL( '${HOST}' )`],
    ["a configuration block", `%%{init: {"themeCSS": ".node { background: url(${HOST}) }"}}%%\nflowchart LR\nA-->B`],
    ["an image set", `flowchart LR\nA-->B\nstyle A background:image-set("data:image/png;base64,AA==" 1x, "${HOST}" 2x)`],
    ["a protocol-relative address", "flowchart LR\nA-->B\nstyle A fill:url(//pictures.example/a.png)"],
    ["a CSS escape", `flowchart LR\nA-->B\nstyle A fill:\\75 rl(${HOST})`],
    ["a JSON escape", `%%{init: {"themeCSS": ".node { background: \\u0075rl(${HOST}) }"}}%%\nflowchart LR\nA-->B`],
    ["a folded YAML string", `---\nconfig:\n  themeCSS: ".node { background: u\\\n    rl(${HOST}) }"\n---\nflowchart LR\nA-->B`],
    ["a CSS escape inside JSON", `%%{init: {"themeCSS": ".node { background: \\\\75 rl(${HOST}) }"}}%%\nflowchart LR\nA-->B`],
  ])("refuses an address in %s", (_, source) => {
    expect(() => assertNoCssAddress(source)).toThrow(DiagramRefusedError);
  });

  // A label cannot be told from a style reliably across the diagram kinds, so the text is refused as a whole; the note says "may".
  it("refuses an address function in a label too", () => {
    expect(() => assertNoCssAddress('flowchart LR\nA["url(resource)"] --> B')).toThrow(DiagramRefusedError);
  });

  it.each([
    ["plain styles", "flowchart LR\nA-->B\nstyle A fill:#f9f,stroke:#333\nclassDef c fill:red"],
    ["a label with a web address", `flowchart LR\nA["see ${HOST}"]-->B`],
    ["a name that ends in url", "sequenceDiagram\nA->>B: call getUrl(id), then fetch_url(id)"],
    ["an empty call", "sequenceDiagram\nA->>B: url()"],
    ["a reference inside the drawing", "flowchart LR\nA-->B\nstyle A fill:url(#gradient)"],
    ["a line break in a label", "flowchart LR\nA[one\\ntwo]-->B"],
  ])("accepts %s", (_, source) => {
    expect(() => assertNoCssAddress(source)).not.toThrow();
  });
});

describe("loadsThroughCss — linear time", () => {
  // The pattern as it was while it took quadratic time, kept only as the reference answer.
  const REFERENCE = /(?<![\w-])(?:url\(\s*(?!["']?\s*(?:#|data:|\)))|(?:-webkit-)?image-set\()/i;

  it("answers what the quadratic pattern answered, for every short argument", () => {
    const tokens = [" ", "\u00a0", "\n", '"', "'", "#", "data:", ")", "x", "-", "url(", "image-set("];
    let texts = ["url(", "-url(", "URL("];
    for (let length = 1; length <= 4; length++) {
      texts = texts.flatMap((text) => tokens.map((token) => text + token));
      const differing = texts.filter((text) => loadsThroughCss(text) !== REFERENCE.test(text));
      expect(differing).toEqual([]);
    }
  });

  it.each([
    ["an address", 'url(', "//x.example/a)", true],
    ["nothing", "url(", ")", false],
    ["a reference inside the drawing", "url(", "#a)", false],
    ["a quoted reference after blanks", "url(", '"#a")', true],
    ["a quoted reference before blanks", 'url("', '#a")', false],
    ["an unclosed call", "url(", "", true],
  ])("reads %s behind 100,000 blanks as behind three, and at once", (_, before, after, loads) => {
    const withBlanks = (count: number, prefix = "") => `${prefix}${before}${" ".repeat(count)}${after}`;
    const start = performance.now();
    for (const prefix of ["", "\\ "]) {
      expect(loadsThroughCss(withBlanks(3, prefix))).toBe(loads);
      expect(loadsThroughCss(withBlanks(100_000, prefix))).toBe(loads);
    }
    // Each of these took seconds.
    expect(performance.now() - start).toBeLessThan(500);
  });

  it("reads many runs of blanks, and the payload that froze the page, at once", () => {
    const start = performance.now();
    expect(loadsThroughCss(`url(${" ".repeat(10_000)})`.repeat(10))).toBe(false);
    expect(loadsThroughCss(`${`url(${" ".repeat(10_000)})`.repeat(10)}url(x)`)).toBe(true);
    expect(loadsThroughCss(`graph TD\nA["\\url(${" ".repeat(49_900)})"]`)).toBe(false);
    expect(performance.now() - start).toBeLessThan(500);
  });
});

describe("assertDrawableLength", () => {
  it("accepts a source up to the limit and refuses a longer one", () => {
    expect(() => assertDrawableLength("x".repeat(MAX_DIAGRAM_CHARS))).not.toThrow();
    expect(() => assertDrawableLength("x".repeat(MAX_DIAGRAM_CHARS + 1))).toThrow(DiagramTooLongError);
  });
});

describe("assertNoPictures", () => {
  const nodes = (...list: object[]) => ({ type: "flowchart-v2", text: "", db: { getData: () => ({ nodes: list }) } });
  const actors = (...list: object[]) => ({ type: "sequence", text: "", db: { getActors: () => new Map(list.map((a, i) => [String(i), a])) } });

  it("refuses a node with a picture and a participant with an icon", () => {
    expect(() => assertNoPictures(nodes({ id: "A" }, { id: "B", img: HOST }))).toThrow(DiagramRefusedError);
    expect(() => assertNoPictures(actors({}, { properties: { icon: HOST } }))).toThrow(DiagramRefusedError);
  });

  it("refuses markup only in the kind of diagram that shows it uncleaned", () => {
    const source = `eventmodeling\n tf 01 evt Start { <img src=x> }`;
    expect(() => assertNoPictures({ type: "eventmodeling", db: {}, text: source })).toThrow(DiagramRefusedError);
    expect(() => assertNoPictures({ type: "eventmodeling", db: {}, text: "eventmodeling\n tf 01 evt Start<br/>x" })).not.toThrow();
    expect(() => assertNoPictures({ type: "pie", db: {}, text: source })).not.toThrow();
  });

  it("accepts ordinary nodes and participants, and a diagram that has neither", () => {
    expect(() => assertNoPictures(nodes({ id: "A", shape: "rect", icon: "fa:user" }))).not.toThrow();
    expect(() => assertNoPictures(actors({ properties: { class: "x" } }, {}))).not.toThrow();
    expect(() => assertNoPictures({ type: "pie", text: "", db: undefined })).not.toThrow();
  });
});

describe("assertNoRemoteContent", () => {
  it.each([
    ["a picture", `<image href="${HOST}"/>`],
    ["a picture under the old attribute", `<image xlink:href="${HOST}"/>`],
    ["an HTML picture in a label", `<foreignObject><div><img src="${HOST}"></div></foreignObject>`],
    ["a source set", `<foreignObject><div><img srcset="${HOST} 1x"></div></foreignObject>`],
    ["an outside symbol", `<use href="https://pictures.example/s.svg#a"/>`],
    ["a style element", `<style>.a{fill:url(${HOST})}</style>`],
    ["an import", `<style>@import "${HOST}";</style>`],
    ["a style attribute", `<rect style="fill:url(&quot;${HOST}&quot;)"/>`],
    ["an escaped style attribute", `<rect style="fill:\\75 rl(${HOST})"/>`],
    ["a presentation attribute", `<rect fill="url(${HOST})"/>`],
  ])("refuses %s", (_, inner) => {
    expect(() => assertNoRemoteContent(`<svg xmlns="http://www.w3.org/2000/svg">${inner}</svg>`)).toThrow(DiagramRefusedError);
  });

  it("accepts markers, embedded data and links", () => {
    const svg =
      `<svg xmlns="http://www.w3.org/2000/svg"><style>.a{fill:#fff;filter:url(#shadow)}</style>` +
      `<path marker-end="url(#arrow)"/><use href="#arrow"/><image href="data:image/png;base64,AA=="/>` +
      `<a href="https://docs.example/"><text>docs</text></a></svg>`;
    expect(() => assertNoRemoteContent(svg)).not.toThrow();
  });
});
