/* A transcript that leaves EDDI as a Markdown file is opened in viewers with
   rules of their own: many load a picture the moment the file is opened, and
   some render raw HTML. The text was written by models and users, so the file
   follows the rule the renderer applies on screen (Markdown.tsx): a picture is a
   link (after the link it stood in, if any), and HTML is text. Everything else — headings, lists, tables, code, links
   — stays as written.

   The text is parsed as Markdown to find the places to change, and changed in
   place rather than written anew, so the rest is kept to the character. Give it
   the FINISHED document: whether a line is code depends on what stands before
   it. */

import { fromMarkdown } from "mdast-util-from-markdown";
import { gfmFromMarkdown } from "mdast-util-gfm";
import { gfm } from "micromark-extension-gfm";

interface Node {
  type: string;
  alt?: string | null;
  url?: string;
  children?: Node[];
  position?: { start: { offset?: number }; end: { offset?: number } };
}

/** Formatting tags that load nothing, kept when they carry no attribute (`<br>` in a table cell, `H<sub>2</sub>O`). */
const PLAIN_TAG = /^<\/?(?:br|b|i|u|s|em|strong|sub|sup|kbd|mark|del|ins|small|details|summary)\s*\/?>/i;
/** Elements that load or run something, escaped even where this parser reads plain text and another may not. */
const ACTIVE_TAG =
  /^<\/?(?:img|image|picture|source|video|audio|track|iframe|frame|object|embed|link|style|script|svg|math|input|form|button|base|meta|body|table|td|th)(?=[\s/>])/i;

type Change = [from: number, to: number, text: string];

const escaped = (text: string, at: number): boolean => {
  let slashes = 0;
  while (text[at - 1 - slashes] === "\\") slashes++;
  return slashes % 2 === 1;
};

/** Plain text as Markdown that reads the same, on one line. */
const asMarkdown = (text: string): string =>
  text.replace(/\s+/g, " ").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/[\\`*_~[\]|]/g, "\\$&");

/** Markdown that may hold a link, a picture or HTML of its own, which a link's text cannot or must not. */
const MAY_NEST = /\[|<\S/;

/** One pass; `null` when there is nothing to change. */
function rewrite(text: string): string | null {
  /** Where a link's or a picture's description ends, by where it starts. */
  const labelEnds = new Map<number, number>();
  const labels = {
    enter: {
      labelText(token: { start: { offset: number }; end: { offset: number } }) {
        labelEnds.set(token.start.offset, token.end.offset);
      },
    },
  };
  const tree = fromMarkdown(text, { extensions: [gfm()], mdastExtensions: [gfmFromMarkdown(), labels] }) as unknown as Node;
  const changes: Change[] = [];

  /** Picture brackets this parser reads as text, but another may not. */
  const marks = (from: number, to: number) => {
    for (let at = text.indexOf("![", from); at !== -1 && at < to; at = text.indexOf("![", at + 2)) {
      if (!escaped(text, at)) changes.push([at, at + 2, "!\\["]);
    }
  };
  const tags = (from: number, to: number, isHtml: boolean) => {
    for (let at = text.indexOf("<", from); at !== -1 && at < to; at = text.indexOf("<", at + 1)) {
      const rest = text.slice(at, at + 40);
      if (isHtml ? !PLAIN_TAG.test(rest) : ACTIVE_TAG.test(rest)) changes.push([at, at + 1, "&lt;"]);
    }
  };
  /** A picture as a link: its description, and its address or reference exactly as written. */
  const picture = (node: Node, from: number, to: number): { label: string; target: string } => {
    const end = labelEnds.get(from + 2) ?? to - 1;
    const written = text.slice(from + 2, end);
    // Without a description the link would have no text.
    const label = !node.alt?.trim() ? "image" : MAY_NEST.test(written) ? asMarkdown(node.alt) : written;
    const target = text.slice(end + 1, to);
    // `![name]` and `![name][]` find their address by the description: once that changes, the name is written out.
    const implicit = node.type === "imageReference" && (target === "" || target === "[]");
    return { label, target: implicit && label !== written ? `[${written}]` : target };
  };

  /** `linked` collects the pictures inside a link: a link cannot hold another, so theirs follow it. */
  const visit = (node: Node, linked: string[] | null) => {
    const from = node.position?.start.offset ?? 0;
    const to = node.position?.end.offset ?? 0;
    switch (node.type) {
      case "image":
      case "imageReference": {
        const { label, target } = picture(node, from, to);
        const link = `[${label}]${target}`;
        if (linked) {
          linked.push(link);
          changes.push([from, to, label]);
        } else if (text[from - 1] === "!" && !escaped(text, from - 1)) {
          // `!![` would become a picture again once one mark is gone.
          changes.push([from - 1, to, `\\!${link}`]);
        } else {
          changes.push([from, to, link]);
        }
        return;
      }
      case "link":
      case "linkReference": {
        const pictures: string[] = [];
        node.children?.forEach((child) => visit(child, pictures));
        if (pictures.length > 0) changes.push([to, to, pictures.map((link) => ` (${link})`).join("")]);
        return;
      }
      case "html":
        tags(from, to, true);
        marks(from, to);
        return;
      case "text":
        tags(from, to, false);
        marks(from, to);
        return;
      default:
        node.children?.forEach((child) => visit(child, linked));
    }
  };
  visit(tree, null);

  if (changes.length === 0) return null;
  let out = "";
  let done = 0;
  for (const [from, to, replacement] of changes.sort((a, b) => a[0] - b[0])) {
    if (from < done) continue;
    out += text.slice(done, from) + replacement;
    done = to;
  }
  return out + text.slice(done);
}

/** How often the text is read again: a change can end an HTML block, whose lines then read as Markdown. */
const MAX_PASSES = 8;

/** `text` with every picture as a link and every HTML tag as text (plain formatting tags excepted). */
export function exportableMarkdown(text: string): string {
  let current = text;
  for (let pass = 0; pass < MAX_PASSES; pass++) {
    const next = rewrite(current);
    if (next === null || next === current) return current;
    current = next;
  }
  // Text built to keep changing: give up its formatting rather than let something through.
  return current.replace(/</g, "&lt;").replace(/!\[/g, "!\\[");
}
