import { describe, expect, it } from "vitest";
import { PRODUCT_NAME_MAX } from "@eddi/app-kit/lib/brand-validation";
import corpus from "./qute-literal-corpus.json";
import { BODY_APP_CONTEXT } from "../context-block";
import { escapeQuteLiterals, findUnescapedBraces } from "../qute-literal";
import { buildOperatorSystemPrompt, defaultOperatorPromptBody } from "../system-prompt";
import type { OperatorScope } from "../tool-scopes";

/**
 * The Operator's system prompt is rendered as a Qute template by EDDI on every
 * turn, and it is full of text that looks like a Qute expression
 * (`eddi_turn_rejected_total{reason}`, `/agents/{agentId}/profile`, `{input}`).
 * 6.7.0 shipped one that did not parse — every turn logged a render ERROR and
 * the model got the raw prompt — and a render that DOES parse still drops the
 * span silently. See `qute-literal.ts`.
 *
 * Two halves, on purpose:
 *
 * 1. The corpus. `qute-literal-corpus.json` is checked here against this
 *    module's output AND, in `OperatorPromptQuteCorpusTest`, against EDDI's real
 *    Qute engine, which has to render the escaped form back to what was typed.
 * 2. The real prompts. Every prompt the Manager can send, for both scopes and
 *    the longest brand name, is held to "no brace left for Qute to read, except
 *    the Manager's own context block". A prompt section added tomorrow by any of
 *    the open branches that edit `system-prompt.ts` is covered without anyone
 *    remembering to escape it.
 */

type Kind = "expression" | "inert" | "mention" | "raw" | "live" | "context";
const cases = corpus.cases as { name: string; text: string; kind: Kind; escaped: string }[];

describe("qute-literal corpus", () => {
  it.each(cases)("$name: escapes to the recorded form", ({ text, escaped }) => {
    expect(escapeQuteLiterals(text)).toBe(escaped);
  });

  it.each(cases)("$name: leaves no brace outside the places it keeps", ({ escaped }) => {
    expect(findUnescapedBraces(escaped)).toEqual([]);
  });

  it("is idempotent", () => {
    for (const { text } of cases) {
      const once = escapeQuteLiterals(text);
      expect(escapeQuteLiterals(once)).toBe(once);
    }
  });

  it("covers every kind, so a rule cannot quietly lose its case", () => {
    expect(new Set(cases.map((c) => c.kind))).toEqual(
      new Set(["expression", "inert", "mention", "raw", "live", "context"]),
    );
  });

  it("the live cases carry exactly the Manager's context block", () => {
    const live = cases.filter((c) => c.kind === "live");
    expect(live.length).toBeGreaterThan(1);
    for (const { text, escaped } of live) {
      expect(text).toContain(BODY_APP_CONTEXT);
      expect(escaped).toContain(BODY_APP_CONTEXT);
    }
  });

  it("splits around a reference mention instead of wrapping it", () => {
    // LlmTask.escapeConfigReferenceMentions wraps the mention itself; a wrap here would nest the blocks.
    expect(escapeQuteLiterals("{a: ${vault:key}}")).toBe("{|{|}a: ${vault:key}}");
    expect(escapeQuteLiterals("{a: ${vault:key}}")).not.toContain("{|{vault");
  });
});

describe("the operator system prompt", () => {
  const SCOPES: readonly OperatorScope[] = ["read_only", "read_write"];
  const LONGEST_BRAND = "B".repeat(PRODUCT_NAME_MAX);

  it.each(SCOPES)("%s: the BODY holds braces the engine would read, so the escape is doing work", (scope) => {
    // Guards the guard. If the documentation stopped containing any, the check
    // below would pass vacuously and a later section would be unprotected.
    const outsideContext = defaultOperatorPromptBody(scope).split(BODY_APP_CONTEXT).join("");
    expect(findUnescapedBraces(outsideContext).length).toBeGreaterThan(5);
  });

  it.each(SCOPES)("%s: no brace is left for Qute to read, except the context block", (scope) => {
    for (const brand of [undefined, LONGEST_BRAND]) {
      const prompt = buildOperatorSystemPrompt(defaultOperatorPromptBody(scope), scope, brand);
      expect(findUnescapedBraces(prompt)).toEqual([]);
    }
  });

  it.each(SCOPES)("%s: still delivers the per-turn context block live", (scope) => {
    const prompt = buildOperatorSystemPrompt(defaultOperatorPromptBody(scope), scope);
    expect(prompt).toContain(BODY_APP_CONTEXT);
  });

  it.each(SCOPES)("%s: documentation braces survive as written once rendered", (scope) => {
    const body = defaultOperatorPromptBody(scope);
    const prompt = buildOperatorSystemPrompt(body, scope);
    // What the engine does with an unparsed block is output its content, so
    // unwrapping them must give back the body's own spans.
    const unwrapped = prompt.replace(/\{\|([\s\S]*?)\|\}/g, "$1");
    for (const span of body.split(BODY_APP_CONTEXT).join("").match(/\{[^{}]*\}/g) ?? []) {
      expect(unwrapped).toContain(span);
    }
  });

  it("an edited body is literal text: only the context expressions a shipped block reads are evaluated", () => {
    // Pins a decision. Nothing documents template expressions in the operator
    // instructions (the editor hint says the text is sent as written), so every
    // brace an admin types is escaped, any other `{context.*}` and `{#if …}`
    // included. The exception is the context a shipped block reads: an upgrade
    // keeps a customized body, and its context rendered before the escape existed.
    const body =
      "Hi {properties.x} {snippets.s} {vars.v} {userInfo.userId} {memory.current.input} {context.event} {#if properties.ready}OK{/if}";
    const prompt = buildOperatorSystemPrompt(body, "read_only");
    expect(findUnescapedBraces(prompt)).toEqual([]);
    for (const span of body.match(/\{[^{}]+\}/g) ?? []) expect(prompt).toContain(`{|{|}${span.slice(1)}`);
    expect(prompt).toContain("{|{|}context.event}");
  });

  it("an edited body ending in a backslash cannot leave the prompt ending in one", () => {
    // Qute reads a trailing backslash as an unfinished escape and rejects the template.
    for (const body of ["Use C:\\", "Use C:\\\\", "Use C:\\\\\\"]) {
      const prompt = buildOperatorSystemPrompt(body, "read_only");
      expect(prompt.endsWith("\\")).toBe(false);
      expect(findUnescapedBraces(prompt)).toEqual([]);
    }
  });

  it("an edited body with a stray opener cannot break the render", () => {
    const prompt = buildOperatorSystemPrompt("Use the {forEach object", "read_only");
    expect(findUnescapedBraces(prompt)).toEqual([]);
    expect(prompt).toContain("{|{|}forEach object");
  });
});

describe("a customized body kept across an upgrade", () => {
  /** The block as it shipped on 2026-09-15: `groupId`, before it became `viewedGroupId`. */
  const SEPTEMBER_BLOCK = `{#if context.screen}
The administrator is currently viewing: {context.screen}{#if context.agentId} (agent {context.agentId}){/if}{#if context.workflowId} (workflow {context.workflowId}){/if}{#if context.groupId} (group {context.groupId}){/if}{#if context.boardId} (workforce board {context.boardId}){/if}.
{/if}`;
  const EDITED_BLOCK = BODY_APP_CONTEXT.replace("assume this one unless told otherwise", "prefer this one");
  const unwrap = (text: string) => text.replace(/\{\|([\s\S]*?)\|\}/g, "$1");

  it("keeps an older context block live", () => {
    const body = `Be brief.\n${SEPTEMBER_BLOCK}\nAnswer in English.`;
    const prompt = buildOperatorSystemPrompt(body, "read_only");
    expect(prompt).toContain(body);
    expect(findUnescapedBraces(prompt)).toEqual([]);
  });

  it("keeps the current block live when its prose was edited, and leaves the admin's text alone", () => {
    expect(EDITED_BLOCK).not.toBe(BODY_APP_CONTEXT);
    const body = `Use {a} here.\n${EDITED_BLOCK}\nThen {b}.`;
    const escaped = escapeQuteLiterals(body);
    expect(escaped).toContain(EDITED_BLOCK);
    expect(escaped).toContain("{|{|}a} here.");
    expect(escaped).toContain("Then {|{|}b}.");
    expect(unwrap(escaped)).toBe(body);
    expect(findUnescapedBraces(escaped)).toEqual([]);
  });

  it("escapes the whole section when the block lost its closing {/if}", () => {
    // Half a live section does not parse, and the whole prompt would go out unrendered.
    const body = SEPTEMBER_BLOCK.slice(0, -"{/if}".length);
    const escaped = escapeQuteLiterals(body);
    expect(escaped.startsWith("{|{|}#if context.screen}")).toBe(true);
    // The inner pairs are complete, so they stay live; the outer opener does not.
    expect(escaped).toContain("{#if context.agentId} (agent {context.agentId}){/if}");
    expect(findUnescapedBraces(escaped)).toEqual([]);
    expect(unwrap(escaped)).toBe(body);
  });

  it("escapes a stray {/if} and the closer of an admin's own section", () => {
    expect(escapeQuteLiterals("done {/if}")).toBe("done {|{|}/if}");
    expect(escapeQuteLiterals("{#if properties.ready}OK{/if}")).toBe("{|{|}#if properties.ready}OK{|{|}/if}");
    // An admin section wrapped around a context one: only the context pair is live.
    expect(escapeQuteLiterals("{#if properties.x}{#if context.screen}S{/if}{/if}")).toBe(
      "{|{|}#if properties.x}{#if context.screen}S{/if}{|{|}/if}",
    );
    // A context opener around an admin section is not closed by the admin's {/if}.
    expect(escapeQuteLiterals("{#if context.screen}{#if properties.x}{/if}")).toBe(
      "{|{|}#if context.screen}{|{|}#if properties.x}{|{|}/if}",
    );
  });

  it("matches only the exact expressions, not lookalikes", () => {
    for (const text of ["{context.foo}", "{context.screen }", "{ context.screen}", "{context}", "{#if context.foo}x{/if}"]) {
      const escaped = escapeQuteLiterals(text);
      expect(escaped.startsWith("{|{|}")).toBe(true);
      expect(findUnescapedBraces(escaped)).toEqual([]);
    }
    // Backslash parity, as Qute reads it: an odd run escapes the brace, an even run is plain backslashes.
    expect(escapeQuteLiterals("\\{context.screen}")).toBe("{|\\{|}context.screen}");
    expect(escapeQuteLiterals("\\\\{context.screen}")).toBe("\\\\{context.screen}");
    expect(escapeQuteLiterals("\\\\\\{context.screen}")).toBe("{|\\\\\\{|}context.screen}");
    expect(escapeQuteLiterals("\\\\{#if context.screen}S\\\\{/if}")).toBe(
      "\\\\{#if context.screen}S\\\\{/if}",
    );
    expect(escapeQuteLiterals("\\{#if context.screen}S{/if}")).toBe(
      "{|\\{|}#if context.screen}S{|{|}/if}",
    );
  });

  it("is idempotent", () => {
    for (const body of [SEPTEMBER_BLOCK, EDITED_BLOCK, "{#if context.screen}{#if properties.x}{/if}", "{#if properties.x}{#if context.screen}S{/if}{/if}"]) {
      const once = escapeQuteLiterals(body);
      expect(escapeQuteLiterals(once)).toBe(once);
    }
  });
});
