import { fromMarkdown } from "mdast-util-from-markdown";
import { gfmFromMarkdown } from "mdast-util-gfm";
import { gfm } from "micromark-extension-gfm";
import { describe, expect, it } from "vitest";
import { exportableMarkdown } from "./export-markdown";

interface Node {
  type: string;
  value?: string;
  children?: Node[];
}

/** Every node of the text as another Markdown viewer reads it. */
function nodes(text: string): Node[] {
  const flat = (node: Node): Node[] => [node, ...(node.children ?? []).flatMap(flat)];
  return flat(fromMarkdown(text, { extensions: [gfm()], mdastExtensions: [gfmFromMarkdown()] }) as unknown as Node);
}
const PLAIN = /^<\/?(?:br|b|i|sub|sup|details|summary)\s*\/?>$/i;

const URL = "https://pictures.example/a.png";

describe("exportableMarkdown", () => {
  it.each([
    ["a picture", `see ![a chart](${URL}) here`, `see [a chart](${URL}) here`],
    ["a picture with a title", `![a](${URL} "t")`, `[a](${URL} "t")`],
    ["a picture without a description", `![](${URL})`, `[image](${URL})`],
    ["a picture by reference", `![a][ref]\n\n[ref]: ${URL}`, `[a][ref]\n\n[ref]: ${URL}`],
    ["a picture inside a link", `[![a](${URL})](https://docs.example)`, `[[a](${URL})](https://docs.example)`],
    ["an HTML picture", `x <img src="${URL}"> y`, `x &lt;img src="${URL}"> y`],
    ["a tag with an attribute", `<b style="background:url(${URL})">x</b>`, `&lt;b style="background:url(${URL})">x</b>`],
  ])("%s becomes a link or text", (_, text, expected) => {
    expect(exportableMarkdown(text)).toBe(expected);
  });

  it("keeps ordinary formatting to the character", () => {
    const text = [
      "# Title", "", "Some **bold**, *soft*, ~~gone~~ and `![code](x) <img>`.", "",
      "- [ ] a [link](https://docs.example \"title\")", "- <https://auto.example>", "",
      "| a | b |", "| --- | --- |", "| 1<br>2 | H<sub>2</sub>O |", "",
      "> quoted", "", "```html", `<img src="${URL}">`, `![a](${URL})`, "```", "",
      "    ![indented](code)", "", "a < b && c > d, done! [1]", "", "[ref]: https://docs.example",
    ].join("\n");
    expect(exportableMarkdown(text)).toBe(text);
  });

  it.each([
    ["doubled marks", `!![a](${URL})`],
    ["many marks", `!!!![a](${URL})`],
    ["pictures in a picture", `![![a](${URL})](${URL})`],
    ["a picture in an HTML block", `<div>\n![a](${URL})\n</div>`],
    ["a picture after an HTML block", `<div>\n<p>\n\n![a](${URL})\n\n</div>`],
    ["a comment", `<!-- x -->\n<!-- ![a](${URL}) -->`],
    ["a tag split over lines", `<img\nsrc="${URL}"\n>`],
    ["an unclosed tag", `<img src="${URL}"`],
    ["a fence inside HTML", `<div>\n\`\`\`\n</div>\n\n![a](${URL})\n<img src=x>`],
    ["an escaped mark", `\\![a](${URL}) \\\\![b](${URL})`],
    ["a processing instruction", `<?x ![a](${URL}) ?>\n![b](${URL})`],
    ["a script", "<script>\nalert(1)\n</script>"],
    ["a style", `<style>body{background:url(${URL})}</style>`],
  ])("leaves no picture and no active HTML: %s", (_, text) => {
    const out = exportableMarkdown(text);
    const left = nodes(out);
    expect(left.filter((n) => n.type === "image" || n.type === "imageReference")).toEqual([]);
    expect(left.filter((n) => n.type === "html" && !PLAIN.test(n.value ?? ""))).toEqual([]);
    expect(exportableMarkdown(out)).toBe(out);
  });
});
