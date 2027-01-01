/* `parseConversationControls`: the profile's `conversationControls` (B4),
   with every default applied — and `rawHtml` off unless explicitly on (D9). */

import { describe, it, expect } from "vitest";
import { parseAgentAppearance, parseConversationControls } from "./conversation";

describe("parseConversationControls", () => {
  it("offers every control and renders no HTML when the server says nothing", () => {
    const expected = {
      undo: true,
      redo: true,
      attachments: true,
      rating: true,
      quickReplies: true,
      streaming: true,
      rawHtml: false,
    };
    expect(parseConversationControls(undefined)).toEqual(expected);
    expect(parseConversationControls(null)).toEqual(expected);
    expect(parseConversationControls("rawHtml")).toEqual(expected);
    expect(parseConversationControls({})).toEqual(expected);
  });

  it("switches a control off only on an explicit false", () => {
    const controls = parseConversationControls({
      undo: false,
      redo: "false",
      attachments: false,
      rating: 0,
      quickReplies: false,
      streaming: false,
    });
    expect(controls.undo).toBe(false);
    expect(controls.redo).toBe(true);
    expect(controls.attachments).toBe(false);
    expect(controls.rating).toBe(true);
    expect(controls.quickReplies).toBe(false);
    expect(controls.streaming).toBe(false);
  });

  it("renders raw HTML only on an explicit true", () => {
    expect(parseConversationControls({ rawHtml: true }).rawHtml).toBe(true);
    expect(parseConversationControls({ rawHtml: "true" }).rawHtml).toBe(false);
    expect(parseConversationControls({ rawHtml: 1 }).rawHtml).toBe(false);
    expect(parseConversationControls({ rawHtml: false }).rawHtml).toBe(false);
  });
});

describe("parseAgentAppearance", () => {
  it("reads the name, accent and starters the profile reports", () => {
    expect(
      parseAgentAppearance({ displayName: " Ava ", accentColor: "#0a7d55", starters: ["Hi", "Help me"] }),
    ).toEqual({ displayName: "Ava", accentColor: "#0a7d55", starters: ["Hi", "Help me"] });
  });

  it("drops what is missing or malformed: the accent ends up in CSS", () => {
    expect(parseAgentAppearance(null)).toEqual({ displayName: null, accentColor: null, starters: [] });
    expect(
      parseAgentAppearance({ displayName: "  ", accentColor: "red;background:url(x)", starters: ["a", 3, "", "b"] }),
    ).toEqual({ displayName: null, accentColor: null, starters: ["a", "b"] });
    expect(parseAgentAppearance({ starters: ["1", "2", "3", "4", "5", "6", "7"] }).starters).toHaveLength(6);
  });
});
