/**
 * Text written by a model or a user, with the characters that do not show made
 * visible.
 *
 * A right-to-left override (U+202E) makes `moc.live//:sptth` read as a URL it is
 * not; a zero-width character makes two different names look the same. React
 * escapes markup, not these, so an approval card could read differently from the
 * request it approves. Each one is written out as the escape JSON uses for it
 * (`\u202E`).
 *
 * Display only, and only at the last step: apply it to the string being rendered,
 * never to a value that is parsed, compared or sent. Parsing would turn the
 * escape back into the character.
 */

/**
 * Format and control characters, line and paragraph separators, and the Hangul
 * fillers, which are letters that render as nothing.
 */
const HIDDEN = /[\p{Cf}\p{Cc}\p{Zl}\p{Zp}\u115F\u1160\u3164\uFFA0]/gu;

/** Arabic, Syriac and Kaithi number and verse signs: format characters by class, but visible. */
const VISIBLE_FORMAT = /[\u0600-\u0605\u06DD\u070F\u0890\u0891\u08E2\u{110BD}\u{110CD}]/u;

/** `text` with every bidi control, zero-width and other invisible character shown as its escape. */
export function showHiddenCharacters(text: string): string {
  return text.replace(HIDDEN, (match: string, offset: number) => {
    if (match === "\n" || match === "\t" || match === "\r" || VISIBLE_FORMAT.test(match)) return match;
    if (match === "\u200D" && isEmojiJoiner(text, offset)) return match;
    const code = match.codePointAt(0)!;
    const hex = code.toString(16).toUpperCase();
    return code > 0xffff ? `\\u{${hex}}` : `\\u${hex.padStart(4, "0")}`;
  });
}

const PICTOGRAPHIC_BEFORE = /\p{Extended_Pictographic}(?:\u{FE0F}|[\u{1F3FB}-\u{1F3FF}])?$/u;
const PICTOGRAPHIC_AFTER = /^\p{Extended_Pictographic}/u;

/** Whether the U+200D at `offset` joins two emoji (a family, a profession), which is ordinary text. */
function isEmojiJoiner(text: string, offset: number): boolean {
  return (
    PICTOGRAPHIC_BEFORE.test(text.slice(Math.max(0, offset - 4), offset)) &&
    PICTOGRAPHIC_AFTER.test(text.slice(offset + 1, offset + 3))
  );
}
