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
in JSON. Top-level argument names are not screened.

### Design decisions

- Both forms are screened. The decoded values come first, so a redaction changes a value and the
  document stays valid JSON; the string as written follows, for patterns that match JSON syntax.
- A member name is not renamed: a `redact` finding on one blocks the call, and so does a rewrite that
  would leave broken JSON.
- Text that is not one strict document (repeated name, trailing text, cut off) is read token by token,
  so both values of a repeated name are seen. A pointer into a document that repeats a name cannot
  decide.
- Bounds: three levels, 10,000 texts, 1 MiB of characters, five seconds per call and entry. Past one,
  "could not decide", and `failMode` applies.
- Only the three pattern types read the parts. A custom type opts in with
  `ContentGuardrail.screensDecodedText()`.

**Files:** [`ArgumentFields.java`](../../src/main/java/ai/labs/eddi/modules/llm/guardrails/ArgumentFields.java),
[`ToolCallGuardrails.java`](../../src/main/java/ai/labs/eddi/modules/llm/impl/ToolCallGuardrails.java),
[`tool-call-guardrails.md`](../tool-call-guardrails.md)
