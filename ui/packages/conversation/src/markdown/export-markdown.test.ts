import { fromMarkdown } from "mdast-util-from-markdown";
import { gfmFromMarkdown } from "mdast-util-gfm";
import { gfm } from "micromark-extension-gfm";
import { describe, expect, it } from "vitest";
import { exportableMarkdown } from "./export-markdown";

interface Node {
  type: string;
  value?: string;
  url?: string;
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
    ["a picture inside a link", `[![a](${URL})](https://docs.example)`, `[a](https://docs.example) ([a](${URL}))`],
    ["a picture and text inside a link", `[see **![a](${URL})** now](https://docs.example "t")`, `[see **a** now](https://docs.example "t") ([a](${URL}))`],
    ["a picture by reference inside a link", `[![a][ref]](https://docs.example)\n\n[ref]: ${URL}`, `[a](https://docs.example) ([a][ref])\n\n[ref]: ${URL}`],
    ["a picture without a description inside a link", `[![](${URL})](https://docs.example)`, `[image](https://docs.example) ([image](${URL}))`],
    ["a picture with a link in its description", `![see [docs](https://docs.example)](${URL})`, `[see docs](${URL})`],
    ["a picture with brackets in its description", `![a [1] b](${URL})`, `[a \\[1\\] b](${URL})`],
    ["a picture with a blank description", `![  ](${URL})`, `[image](${URL})`],
    ["a picture by reference without a description", `![][ref]\n\n[ref]: ${URL}`, `[image][ref]\n\n[ref]: ${URL}`],
    ["a picture whose name is the reference", `![ref]\n\n[ref]: ${URL}`, `[ref]\n\n[ref]: ${URL}`],
    ["a picture named by an address", `![<https://docs.example>]\n\n[<https://docs.example>]: ${URL}`, `[https://docs.example][<https://docs.example>]\n\n[<https://docs.example>]: ${URL}`],
    ["the same with empty brackets", `![<https://docs.example>][]\n\n[<https://docs.example>]: ${URL}`, `[https://docs.example][<https://docs.example>]\n\n[<https://docs.example>]: ${URL}`],
    ["a picture named by a tag", `![<img src=x>]\n\n[<img src=x>]: ${URL}`, `[&lt;img src=x>][<img src=x>]\n\n[<img src=x>]: ${URL}`],
    ["a mark inside an address", "![chart](https://x.example/![v1].png)", "[chart](https://x.example/![v1].png)"],
    ["a mark inside a title", `![chart](${URL} "![v1](x)")`, `[chart](${URL} "![v1](x)")`],
    ["an escaped mark before a picture", `\\!![a](${URL})`, `\\![a](${URL})`],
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
    ["a linked picture in a table", `| a |\n| --- |\n| [![x \\| y](${URL})](https://docs.example) |`],
    ["a linked picture over quoted lines", `> [![a\n> b](${URL}\n> "t")](https://docs.example)`],
    ["a picture in a picture in a link", `[![![a](${URL})](${URL})](https://docs.example)`],
    ["HTML in a description", `![<img src=x> & \`c\` [y]](${URL})`],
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

  it("keeps every address of a linked picture a working link", () => {
    const urls = nodes(exportableMarkdown(`[![a](${URL})](https://docs.example) ![b](${URL}?2)`)).filter((n) => n.type === "link").map((n) => n.url);
    expect(urls).toEqual(["https://docs.example", URL, `${URL}?2`]);
  });
});
