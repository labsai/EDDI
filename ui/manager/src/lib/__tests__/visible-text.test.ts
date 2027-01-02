import { describe, expect, it } from "vitest";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";

describe("showHiddenCharacters", () => {
  it.each([
    [0x202a, "\\u202A"],
    [0x202b, "\\u202B"],
    [0x202c, "\\u202C"],
    [0x202d, "\\u202D"],
    [0x202e, "\\u202E"],
    [0x2066, "\\u2066"],
    [0x2067, "\\u2067"],
    [0x2068, "\\u2068"],
    [0x2069, "\\u2069"],
    [0x200b, "\\u200B"],
    [0x200c, "\\u200C"],
    [0x200d, "\\u200D"],
    [0x200e, "\\u200E"],
    [0x200f, "\\u200F"],
    [0x2060, "\\u2060"],
    [0xfeff, "\\uFEFF"],
    [0x00ad, "\\u00AD"],
    [0x2028, "\\u2028"],
    [0x3164, "\\u3164"],
    [0x0000, "\\u0000"],
    [0xe0041, "\\u{E0041}"],
  ])("writes U+%s out as its escape", (code, escape) => {
    expect(showHiddenCharacters(`a${String.fromCodePoint(code)}b`)).toBe(`a${escape}b`);
  });

  it("makes a reversed host name readable as what will be sent", () => {
    expect(showHiddenCharacters("https://good.example/\u202Eelpmaxe.live//:sptth")).toBe(
      "https://good.example/\\u202Eelpmaxe.live//:sptth",
    );
  });

  it("leaves ordinary text alone: line breaks, tabs, scripts, emoji and their joiners", () => {
    const text = "line\r\n\tمرحبا ١٢ 你好 สวัสดี नमस्ते é 👩‍💻 👨‍👩‍👧 ❤️‍🔥 👍🏽 \u06DD";
    expect(showHiddenCharacters(text)).toBe(text);
  });
});
