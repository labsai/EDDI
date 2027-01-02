## 🔒 fix(guardrails): tool-call patterns see the JSON inside a string argument decoded (2027-01-02)

**Repo:** EDDI (`fix/tool-call-guardrails-decoded-arguments`)

### What changed and why

A `toolCallGuardrails` entry of a pattern type (`regex-filter`, `pii-redaction`, `prompt-injection`)
screened an argument that holds a JSON document as raw text. A letter written as a unicode escape
inside that document hid a word from the pattern, and the executor or the API then decoded it: a
`block` did not block, a `redact` did not redact, a `require_approval` did not pause. Now the strings
and member names such a document decodes to are screened as well, without `fields` and for a pointer
that ends at the string or around it, before and after an approval.

**Stricter matching: calls that used to pass may now be blocked, redacted or paused** by an existing
entry, because it also matches escaped text, member names (also of object arguments) and JSON nested
in JSON. Of the top-level argument names, those the tool does not declare are screened.

### Design decisions

- Both forms are screened. The decoded values come first, so a redaction changes a value and the
  document stays valid JSON; the string as written follows, for patterns that match JSON syntax, and
  once more with its unicode escapes written out, so that `"amount":\s*9999` also finds an escaped
  `amount`.
- A member name is not renamed: a `redact` finding on one blocks the call, and so does a rewrite that
  would leave broken JSON.
- Text that is not one strict document (repeated name, trailing text, cut off) is read token by token,
  so both values of a repeated name are seen. Then it is screened with every JSON escape decoded
  wherever it stands, because a receiver's parser may accept what EDDI's refuses (`NaN`, comments, a
  code fence). A pointer into text that starts like a document but is not one cannot decide; into any
  other text, a pattern type screens all of it.
- Undecidability the arguments themselves cause (malformed, past a bound, too deep, text that makes
  the patterns time out) no longer follows `failMode`, and the refusal names it in `code`: `block`, `redact` and `reprompt` refuse, `require_approval` pauses. A model could switch
  a `redact` off with a trailing comma, which the built-in tools' executor repairs. `failMode` still
  decides when the check itself fails.
- A document is encoded once after all its redactions, and redactions of one field for one reason are
  recorded once, with a count.
- Bounds: three levels, 10,000 decoded texts, 4 MiB of them, five seconds per call and entry. The
  pattern types now take 10,000 fields and 1 MiB of arguments (before: 256 and 256 KiB), since past
  the bound a `redact` refuses.
- The Platform Operator's prompt describes the new rule.
- Only the three pattern types read the parts. A custom type opts in with
  `ContentGuardrail.screensDecodedText()`.

Not covered here: a secret written with unicode escapes inside an encoded argument is not recognised
on approval cards, traces and audit samples (`JsonArgumentRedactor`); fixed on another branch.

**Files:** [`ArgumentFields.java`](../../src/main/java/ai/labs/eddi/modules/llm/guardrails/ArgumentFields.java),
[`ToolCallGuardrails.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ToolCallGuardrails.java),
[`tool-call-guardrails.md`](../tool-call-guardrails.md)
