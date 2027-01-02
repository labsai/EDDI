import { describe, expect, it } from "vitest";
import { comparable, withoutReasoning } from "./comparable-text";

// The pattern this replaced, kept only as the reference answer.
const reference = (text: string) => text.replace(/<(think|thinking|reasoning)>[\s\S]*?<\/\1>/gi, " ");

describe("withoutReasoning", () => {
  it("answers what the regex answered, for every short sequence of tags", () => {
    const tokens = ["a", "<think>", "</think>", "</THINK>", "<reasoning>", "</reasoning>"];
    let texts = [""];
    for (let length = 1; length <= 6; length++) {
      texts = texts.flatMap((text) => tokens.map((token) => text + token));
      const differing = texts.filter((text) => withoutReasoning(text) !== reference(text));
      expect(differing).toEqual([]);
    }
  });

  it("reads a reply of nothing but opening tags in linear time", () => {
    const hostile = `${"</think>"}${"<think><reasoning>".repeat(10_000)}`;
    const start = performance.now();
    expect(withoutReasoning(hostile)).toBe(hostile);
    expect(performance.now() - start).toBeLessThan(500);
  });
});

describe("comparable", () => {
  it("drops reasoning, whitespace and case", () => {
    expect(comparable("<Think>why\nso</think>  The\n\nANSWER ")).toBe("the answer");
  });
});
