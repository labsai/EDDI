/* Comparing a streamed reply with its final one (agent-conversation.ts). */

/**
 * Every `<think>…</think>` block (also `thinking`, `reasoning`) as one space; a
 * tag that never closes stays. One pass: a tag with no closing tag after it is
 * skipped without reading the rest of the text, so a reply of nothing but
 * opening tags costs no more than another of its size.
 */
export function withoutReasoning(text: string): string {
  const lastClose = new Map<string, number>();
  for (const close of text.matchAll(/<\/(think|thinking|reasoning)>/gi)) lastClose.set(close[1]!.toLowerCase(), close.index);
  if (lastClose.size === 0) return text;
  const opening = /<(think|thinking|reasoning)>/gi;
  let out = "";
  let done = 0;
  for (let open = opening.exec(text); open; open = opening.exec(text)) {
    const name = open[1]!.toLowerCase();
    if ((lastClose.get(name) ?? -1) < open.index) continue;
    const closing = new RegExp(`</${name}>`, "gi");
    closing.lastIndex = opening.lastIndex;
    closing.exec(text);
    out += `${text.slice(done, open.index)} `;
    done = opening.lastIndex = closing.lastIndex;
  }
  return out + text.slice(done);
}

/**
 * A text for comparing a streamed reply with its final one: reasoning blocks
 * (`<think>…</think>`, `<reasoning>…</reasoning>`) and the difference in
 * whitespace and case do not count as a difference.
 */
export function comparable(text: string): string {
  return withoutReasoning(text).replace(/\s+/g, " ").trim().toLowerCase();
}
