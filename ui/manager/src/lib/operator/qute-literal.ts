import { BODY_APP_CONTEXT } from "./context-block";

/**
 * Literal braces in the operator's system prompt.
 *
 * The prompt is stored as an LLM task's `systemMessage`, and EDDI renders every
 * `systemMessage` as a Qute template on every turn (`LlmTask`). The prompt is
 * documentation: it names metric labels (`eddi_turn_rejected_total{reason}`),
 * path templates (`/agents/{agentId}/profile`) and guardrail variables
 * (`{input}`, `{output}`). To Qute each of those is an EXPRESSION, and it
 * fails in one of two ways:
 *
 * - it does not parse (`forEach {pathToTargetArray (…), …}` — "invalid virtual
 *   method"): the render throws, `LlmTask` logs an ERROR on every turn and sends
 *   the whole prompt UNRENDERED, `{#if}` sections and all. 6.7.0 shipped this.
 * - it parses and resolves to nothing: no error, no warning, the text just
 *   vanishes (`quarkus.qute.property-not-found-strategy=NOOP`). The operator is
 *   then told that a guardrail template is "rendered with , and" — and writes
 *   its own templates accordingly. This is the worse one, because nothing
 *   reports it.
 *
 * The rule is deliberately NOT "escape what Qute's lexer treats as an
 * expression". That rule has to be mirrored (letters, `! # / |`, underscores,
 * Unicode identifiers, `{@…}` declarations, `{0}`, backslash escapes …), a
 * mirror drifts, and what it gets wrong is dropped silently. The rule is the
 * conservative one instead: every `{` is escaped, except in exactly three places.
 *
 * - the Manager's per-turn context: its current block ({@link BODY_APP_CONTEXT}),
 *   matched as that exact text, and wherever else the body has them, the exact
 *   expressions a shipped block reads (`{context.screen}`, `{#if context.agentId}`
 *   with its `{/if}`, … — see `keepContextExpressions`). An upgrade keeps a
 *   customized body, older block or edited prose included, and its context has to
 *   stay live. Any other `{context.…}` or `{#if …}` typed into the instructions is
 *   literal text;
 * - a reference mention (`${vault:…}`, `${vars:…}`, `${connection:…}`,
 *   `${caller:…}`, legacy `${eddivault:…}`): `LlmTask.escapeConfigReferenceMentions`
 *   wraps those itself, and a second wrap would nest raw blocks and render their
 *   markers. The escape therefore splits AROUND a mention and never wraps it;
 * - an unparsed block (`{|…|}`) the author already wrote, which is safe for any
 *   content.
 *
 * An escaped brace is `{|{|}`: an unparsed block holding the brace. Per brace,
 * not per span, so no span can contain the `|}` that would end the block early
 * and nothing has to decide where an "expression" stops. A run of backslashes in
 * front of a brace goes inside the block with it, because Qute reads `\{` and
 * `\}` as escapes and eats the backslash.
 *
 * `qute-literal-corpus.json` records the outcome, case by case, and
 * `OperatorPromptQuteCorpusTest` (Java) renders every case through EDDI's real
 * templating engine, the way `LlmTask` does, and fails if the escaped text does
 * not come back exactly as typed.
 */

/** A reference mention, which the backend escapes itself. Same shape as `LlmTask`'s. */
const MENTION = String.raw`\{(?:vault|eddivault|vars|connection|caller):[^}]*\}`;
/** An unparsed block the author already wrote: opened by one or more pipes, closed by the same number. */
const RAW_BLOCK = String.raw`\{(\|+)[\s\S]*?\1\}`;
/** Spans the escape leaves exactly as it found them (the context block is matched separately). */
const KEPT = new RegExp(`${RAW_BLOCK}|${MENTION}`, "g");
/** What gets wrapped: an opener (with any backslashes before it), or a backslash-escaped closer. */
const BRACE = /\\*\{|\\+\}/g;

/** One piece of the text, in order: left alone, or subject to the escape. */
interface Segment {
  text: string;
  /** True when the piece is left exactly as written. */
  kept: boolean;
}

/**
 * True when the brace at `index` is backslash-escaped: preceded by an ODD number
 * of backslashes. Qute consumes only the last one, and reads an even run
 * (`\\{`) as plain backslashes in front of a live brace; the corpus records both.
 */
function isEscaped(text: string, index: number): boolean {
  let slashes = 0;
  while (index - slashes > 0 && text[index - slashes - 1] === "\\") slashes++;
  return slashes % 2 === 1;
}

/** `text` cut at the spans the escape never touches. */
function segments(text: string): Segment[] {
  const out: Segment[] = [];
  let rest = text;
  while (rest.length > 0) {
    const at = rest.indexOf(BODY_APP_CONTEXT);
    const head = at < 0 ? rest : rest.slice(0, at);
    let last = 0;
    const kept = new RegExp(KEPT.source, "g");
    for (let match = kept.exec(head); match; match = kept.exec(head)) {
      if (isEscaped(head, match.index)) {
        // `\{` is a literal brace to Qute, so this is not an opener: look again one character on.
        kept.lastIndex = match.index + 1;
        continue;
      }
      if (match.index > last) out.push({ text: head.slice(last, match.index), kept: false });
      out.push({ text: match[0], kept: true });
      last = match.index + match[0].length;
      kept.lastIndex = last;
    }
    if (last < head.length) out.push({ text: head.slice(last), kept: false });
    if (at < 0) break;
    out.push({ text: BODY_APP_CONTEXT, kept: true });
    rest = rest.slice(at + BODY_APP_CONTEXT.length);
  }
  return keepContextExpressions(out);
}

/**
 * Every `context.*` key a context block the Manager has shipped reads. An
 * upgrade keeps an admin-customized body, which can hold an older block (the
 * 2026-09 one read `groupId`) or the current one with its prose edited; neither
 * is {@link BODY_APP_CONTEXT} verbatim, and before the escape existed both
 * rendered. Exact strings, not a pattern: `{context}` and `{context.event}`
 * appear in the documentation and must stay literal.
 */
const CONTEXT_KEYS = [
  "screen",
  "agentId",
  "workflowId",
  "viewedGroupId",
  "groupId",
  "resourceId",
  "resourceType",
  "conversationId",
  "channelId",
  "boardId",
] as const;
const CONTEXT_VALUES = new Set<string>(CONTEXT_KEYS.map((key) => `{context.${key}}`));
const CONTEXT_OPENERS = new Set<string>(CONTEXT_KEYS.map((key) => `{#if context.${key}}`));
const IF_CLOSER = "{/if}";
/** Any `{#if …}` opener, an `{/if}`, or a `{context.…}` value; only allow-listed ones can stay live. */
const CONTEXT_CANDIDATE = /\{#if\s[^{}]*\}|\{\/if\}|\{context\.[A-Za-z]+\}/g;

interface Candidate {
  segment: number;
  index: number;
  text: string;
  /** After an odd run of backslashes: a literal brace to Qute, never a tag (an even run is plain backslashes). */
  escaped: boolean;
  live: boolean;
}

/**
 * The context expressions a shipped context block uses, kept live wherever the
 * body has them, and nothing else: an allow-listed `{context.<key>}`, and an
 * allow-listed `{#if context.<key>}` together with the `{/if}` that closes it.
 * Sections are paired across the whole text first, every `{#if …}` taking part,
 * so a live opener whose `{/if}` is missing, a stray `{/if}`, and the `{/if}` of
 * an admin's own `{#if properties.x}` are all escaped: a half-live section does
 * not parse, and the whole prompt would go out unrendered.
 */
function keepContextExpressions(parts: Segment[]): Segment[] {
  const candidates: Candidate[] = [];
  parts.forEach((segment, index) => {
    if (segment.kept) return;
    for (const match of segment.text.matchAll(CONTEXT_CANDIDATE)) {
      const at = match.index ?? 0;
      const escaped = isEscaped(segment.text, at);
      candidates.push({ segment: index, index: at, text: match[0], escaped, live: !escaped && CONTEXT_VALUES.has(match[0]) });
    }
  });
  const open: Candidate[] = [];
  for (const candidate of candidates) {
    if (candidate.escaped) continue;
    if (candidate.text === IF_CLOSER) {
      const opener = open.pop();
      if (opener && CONTEXT_OPENERS.has(opener.text)) {
        opener.live = true;
        candidate.live = true;
      }
    } else if (candidate.text.startsWith("{#if")) {
      open.push(candidate);
    }
  }
  const live = candidates.filter((candidate) => candidate.live);
  if (live.length === 0) return parts;
  const out: Segment[] = [];
  parts.forEach((segment, index) => {
    let last = 0;
    let split = false;
    for (const candidate of live) {
      if (candidate.segment !== index) continue;
      split = true;
      if (candidate.index > last) out.push({ text: segment.text.slice(last, candidate.index), kept: false });
      out.push({ text: candidate.text, kept: true });
      last = candidate.index + candidate.text.length;
    }
    if (!split) out.push(segment);
    else if (last < segment.text.length) out.push({ text: segment.text.slice(last), kept: false });
  });
  return out;
}

/** A run of backslashes at the very end of the text. */
const TRAILING_BACKSLASHES = /\\+$/;

/**
 * Every brace of `text` the engine would still read as syntax: each `{` (with
 * its backslashes) and each backslash-escaped `}` outside the places the
 * escape leaves alone, and a bare run of backslashes at the very end. Empty
 * means the text renders exactly as written, apart from the context block. Fed
 * `escapeQuteLiterals`' output, it is empty.
 */
export function findUnescapedBraces(text: string): string[] {
  const found: string[] = [];
  const parts = segments(text);
  parts.forEach((segment, index) => {
    if (segment.kept) return;
    for (const match of segment.text.matchAll(BRACE)) found.push(match[0]);
    // The engine rejects a template that ends in an escape (`Use C:\`), and the whole prompt goes out unrendered.
    const trailing = index === parts.length - 1 ? TRAILING_BACKSLASHES.exec(segment.text) : null;
    if (trailing) found.push(trailing[0]);
  });
  return found;
}

/**
 * `text` with every brace outside the three exceptions wrapped in an unparsed
 * block, so the engine outputs it unchanged. A run of backslashes at the very
 * end is wrapped too: Qute reads a trailing backslash as the start of an escape,
 * finds none and rejects the template (`Use C:\`). Idempotent: what it wrote is an
 * unparsed block, which is left alone.
 */
export function escapeQuteLiterals(text: string): string {
  const parts = segments(text);
  return parts
    .map((segment, index) => {
      if (segment.kept) return segment.text;
      const wrapped = segment.text.replace(BRACE, (brace) => `{|${brace}|}`);
      return index === parts.length - 1 ? wrapped.replace(TRAILING_BACKSLASHES, (run) => `{|${run}|}`) : wrapped;
    })
    .join("");
}
