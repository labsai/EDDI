## fix(tools): model-supplied httpcall arguments cannot change the JSON around them (2026-11-18)

**Repo:** EDDI (`fix/tool-arguments-and-builtin-tool-answers`)

### What changed and why

Review finding P2, and its independent review (M1-M3, S2-S4, S7, S10). On the LLM tool path a
model-supplied string was substituted raw into the JSON request body, so with body `{"name":"{name}"}`
the argument `x","role":"admin` sent two fields with the agent's credentials. A schema cannot forbid the
quote (`pattern` and `format` are not enforced). A first fix rewrote *references* to an argument in the
template; the review showed the value still arrived raw through every other route (`{data:name}`,
`{#let}`/`{#each}`/`{#for}` aliases, `forEach` items, map keys, a map's `toString()`, `{id ?: 0}` in a
bare position). The redesign makes the property hold by construction:

- **The data is escaped, not the references** (`ToolArgumentBodyEscaper`, `modules/apicalls/impl`). The
  body of a tool call is rendered against a copy of the template data in which every model argument is an
  escaped twin of itself: every string, every map key and the printed text of every map or list is
  JSON-string-escaped. Whatever expression reads the value, inside a string literal it stays content.
- **A bare position receives only what the escaper serialised.** A plain `{name}` outside a string is
  rewritten to the argument's canonical JSON: on a typed call the value exactly as the schema check
  validated it (type arrays, `anyOf`, `enum`-only all work: the validator decides, not a re-guess);
  without a schema, valid JSON text as that JSON and anything else as a quoted string. Non-finite
  numbers are refused; numbers keep their digits (the schema validator now parses decimals as
  `BigDecimal`, and typed arguments render in plain notation).
- **Structural check as the backstop.** Anything else that can carry an argument outside a string is
  judged by rendering the body a second time against inert stand-ins (same shapes and lengths, every
  string that could form JSON structure replaced by private-use characters) and requiring both renders
  to parse as JSON of the same structure. A body that is not JSON once the arguments are in is refused.
  Cost: one extra render plus two parses per tool call whose JSON body names an argument; nothing
  otherwise.
- **Headers** are judged on the rendered value: a control character refuses the call however the
  template read the value.
- **Plumbing.** `HttpCallToolsProvider.templateDataFor` builds a `Guard` once per call (shared by the
  approval-gate resolution and the execution, so the pinned fingerprint is the body sent) and passes it
  to new `IApiCallExecutor.execute/resolve` overloads; the rewritten template no longer travels inside
  the template data. `forEach` and batch items over an argument array are guarded like the array. A
  refusal raised while the approval gate resolves the call refuses it before a human is asked
  (`ToolLoopRunner`, one catch block). Refusals count in `eddi.httpcalls.tool.argument.refused`.
- **Deploy time** (`ApiCallsTask`): the "unescaped splice" warning skips declared arguments only where
  the escaper runs (the same JSON predicate, escaping not opted out), and a new warning names every
  construct that reads an argument outside a string other than as a plain `{name}`.
- New call field `escapeToolArguments` (default `true`); `false` restores raw substitution.

Proof: `ToolArgumentInjectionTest` drives the real `HttpCallToolsProvider` → `ApiCallExecutor` →
templating path for 47 template × value cases plus forEach, headers, gate fingerprint, opt-out,
non-JSON and rule-path cases.

### Review follow-ups (2026-11-25)

- The reference comparison (`referencesComeFromTheTemplate`) now visits each `${namespace:` span as it is found and stops at the first one the template did not write; it used to collect every overlapping suffix first, which a value of thousands of openers turned into hundreds of millions of characters.
- The `eddi.httpcalls.tool.argument.refused` series are registered at zero for every reason at startup (`ApiCallsModule`), so `rate()` can show the first refusal of each reason, provided Prometheus has scraped the zero before it. A refusal that lands before the first scrape is still a series whose first sample is already `1`.
- A tool refusal is no longer left in the result cache when an httpcall tool opts into `toolCacheScopes`: the next identical call reaches the tool again and is judged and counted as refused again.
- The HTML encoding prescan skips quoted tag attributes before it recognises a comment opener, so `<html data-note="<!--">` no longer hides the real `<meta charset>`.
- A Wikipedia answer whose `query.search` is missing, `null` or not an array is a failed search; only an array with no hits means "nothing found".

### Review follow-ups (2026-11-29)

- `{data:x}` under a section that declares an alias `x` (`{#let x=...}`) reads the argument, because `data:` reads the template data and not the section's locals. The analysis applied the alias check to it anyway, so a body whose only argument read was such an expression counted as not mentioning an argument and was rendered raw, unescaped and unchecked. A `data:` read is now matched against the argument names without the alias check (`expression`, `expressionRootIsArgument`, `mentionsAny`); in a bare position it is rewritten to the canonical slot like `{data:x}` elsewhere.
- The reference scan is bounded on both renders. Author data (a client context value, say) is in the inert render as well, so a run of `${vars:` openers sharing one closing brace there was materialised as overlapping spans, which is quadratic in the run's length. `eachReference` now hands out at most twice the text's length (plus 1 KiB) of span characters and refuses (`reason=reference`) past it. Spans that do not overlap never come near that.
- An argument can no longer write a `${ns:…}` reference that a resolver run after rendering expands, even when the two renders take different branches. The reference comparison counts references across the sent and the inert render, and with an argument-dependent `{#if}` (a value holding `:` is not kept in the inert render) the inert render's other branch could supply the reference the argument wrote: `{"q":"{#if mode == 'x:'}{name}{#else}${vars:greeting}{name}{/if}"}` with `mode="x:"` and `name="${vars:greeting}"` expanded the variable, and a bare `{name}` next to a branch writing `${vault:key}` received the secret. Now every opening brace of an argument goes out as the JSON escape `\u007b`: in the escaped twin (`escapeContent`, so strings, map keys and container text) and in a bare slot's canonical JSON (a `CharacterEscapes` writer, strings and keys only). The receiver decodes the same text; no resolver sees an opener. An argument holding `${…}` in a string or bare slot is therefore sent, escaped, instead of refused. An argument read raw by `{json:…}` is the one route left unescaped, and it is refused up front (`reason=reference`) when it could form a reference there (`holdsRawReference`). `json:serialize` output starts with a quote, a bracket, `{"` or a scalar, so no `$` outside it can join it and only a whole `${name:` inside counts. `json:deserialize` prints the decoded value, whole or by a property path, so every string the argument holds that is JSON is decoded (up to four encodings, deeper is refused), and no text it prints may hold an opener or start with the `{name:` part, which a `$` printed in front would complete. The count comparison stays as the backstop for what is left, an argument `$` in front of a `{name:` the author wrote or argument text after a `${` the author wrote literally, and it holds only where both renders take the same branches. `docs/secrets-vault.md` and the `ApiCall` Javadoc say that such a reference is now sent as text.
- A call an httpcall tool refuses before sending (`RefusalAwareToolExecutor`) is no longer charged or counted as a success. The refusal used to come back to `ToolExecutionService.executeToolWrapped` as an ordinary result: the wrapper charged the tool's price, counted `eddi.tool.execution.success` and cached the refusal before the loop marked the call not executed. The loop now throws `ToolExecutionService.RefusedBeforeRunning`, which the wrapper treats as a failure that never ran: not charged, not cached, quota reservation released, counted under `eddi.tool.execution.failure`, and the model receives the refusal text unchanged. `discardCachedResult` is gone, because nothing caches a refusal any more.

### Upgrade note

Stored configs keep deploying (warnings only). On the tool path, with a JSON body that names an
argument: an untyped argument in a plain bare position that is not valid JSON is now a quoted string
(`abc` → `"abc"`, `1,2` → `"1,2"`); a map printed inside a string is its escaped JSON instead of Java's
`{k=v}`; `{json:serialize(name)}` is unchanged unless the argument holds a `${name:` opener, which is refused; a compound expression or alias that puts a value of more
than one JSON token outside a string, and a body that is not valid JSON after substitution, now refuse
the call instead of sending it; a header value with a control character is refused. String methods on an
argument inside a string operate on the escaped text. A value a `preRequest` property instruction copies
from an argument into a property is author data from then on and is not escaped. The rule-triggered path
and `escapeToolArguments:false` render byte for byte as before.

```decision-log
| 2026-11-18 | Tool-argument escaping escapes the data, rewrites only a plain bare `{name}` to canonical JSON, and backs both with a structural check against an inert render | The first fix rewrote references to an argument and missed every alias, namespace and nested route | Patching each bypass in the reference rewriter; refusing every argument inside a section tag (would break working `{#each}` bodies) |
```

## fix(httpcalls): tool-argument guard closes late reference expansion, hyphenated forEach paths and stale typed values (2026-11-18)

**Repo:** EDDI (`fix/tool-arguments-and-builtin-tool-answers`), CodeRabbit review 5966230979 of PR #1491.

### What changed and why

- **References written by an argument are refused** (`ToolArgumentBodyEscaper.referencesComeFromTheTemplate`).
  `${vars:…}` (and the other `${ns:…}` references) are resolved after the structural check, and a variable's
  value is not escaped when it expands: a model argument `${vars:greeting}` inside a string literal passed the
  check and then expanded to `Welcome "back"`, breaking the JSON. A reference in the sent body that the inert
  render does not also hold (counted with multiplicity) was written by an argument and refuses the call.
- **Header check after `${vars:…}` expansion** (`ApiCallExecutor.buildRequest`), so a variable an argument
  names cannot carry a line break into a header (CWE-113).
- **`forEach` provenance by the selector's grammar** (`Guard.forIteration`, `rootKey`): `order-items` is one
  key, as `PathNavigator` reads it; the identifier scan read `order` and left an `{item}`-only body raw.
- **A typed value is used only while its binding is unchanged** (`Guard.typedFor`): a retry whose saved
  response replaced the argument sent the stale validated value, and a binding a `scope: "secret"`
  instruction scrubbed got its plaintext back. `templateValueOf` is the one definition the provider renders
  typed arguments with.
- **An empty render is refused** on the guarded path: a model-chosen boolean could switch off the section
  holding the document and send the request without a body.
- **Branch-preserving inert stand-ins**: any value without a character that can form JSON structure (quote,
  backslash, brace, bracket, comma, colon, `$`, control characters) is kept in the inert render, so
  `{#if mode == 'express delivery'}` takes the same branch in both renders (`isStructureFree`, replaces
  `isSingleToken`). A space or a non-ASCII letter cannot join JSON tokens, so the guarantee is unchanged.
- **Retries and `forEach`**: a refusal on a retry after a sent attempt keeps that attempt's outcome and adds
  `retryNotSent` instead of claiming nothing was sent; a refused `forEach` item refuses the whole call before
  any item is dispatched.
- **Performance**: the guard caches its template analysis, and in a `forEach` the guarded twins of bindings
  shared by every item (the array itself) are built once per call, not per item (identity cache).
- **Not executed means not executed** (`RefusalAwareToolExecutor`, `ToolLoopRunner`): an httpcall tool that
  refuses its arguments (guard, schema, unparseable body) reports it explicitly, the call counts as not
  executed, and the allowed-call observer (sampled audit) no longer records it.
- **Deploy-time warning** (`ApiCallsTask`): a call with `actions` can run on the rule path without escaping, so
  its argument expressions are warned about again.
- Built-in tools: `calculateDateDifference` counts elapsed time between zoned values (`Instant`, not calendar
  days); the scraper's `<meta charset>` prescan skips HTML comments; an overflowing calculator literal is an
  error, not an infinity that divides to 0; a Wikipedia answer without a `query` result (an `error` envelope, warnings alone) is a failed search.
- Docs: `ApiCall` Javadoc of `argumentSchema`/`escapeToolArguments` (no raw-rendering promise without a
  schema; the switch also covers the header check), `docs/httpcalls.md`, `docs/langchain.md`,
  `docs/metrics.md` (new reasons `empty`, `reference`); dashboard target for
  `eddi.httpcalls.tool.argument.refused` on the "Tool calls refused by argument schema" panel;
  `ReservedPrincipalsTest` classifies the `attachment:` provenance label.

Review round (CodeRabbit on `9782c836`):
- **Hyphenated argument names** (`ToolArgumentBodyEscaper`): Qute reads a non-whitespace run as one
  identifier, so `{order-items}` is the argument `order-items`. The scan stopped at the hyphen, found no
  argument and rendered the body raw, past the escaping and the structure check. A declared name that is
  not a plain identifier is now a mention wherever its text appears, and it is matched whole as an
  expression root (bare rewrite, `data:`, `json:` reads, `isArgumentExpression`). A tag starting with a
  digit (`{2fa}`) is an expression too, as in Qute; it was skipped as text, with the same raw render.
  The `structure` refusal and the deploy-time warning no longer call a plain word a valid bare value.
- **The guarded render fails closed** (independent review of `301dce49f5`): whether it runs no longer
  rests on the template analysis alone. `{"msg":"{#let a='}' b=name}{b}{/let}"}` (the tag scan ended at
  the quoted `}`) and `{"msg":"{#let a='q name=z'}{name}{/let}"}` (the let parameters were split inside
  the quoted value, so `name` looked like an alias) were read as naming no argument and rendered raw,
  injecting a key. Any standalone occurrence of an argument name in the body (not a property after a
  dot) now runs the guarded render, and the tag scan and the `let`/`set` parameter split skip quoted
  literals as Qute does. A body that names no argument still renders as configured. A
  `json:serialize(x)` with a method chained after it is no longer treated as a lone serialize.
- **The raw argument is never reachable** (second review of `099dde0b92`): at the template root `this`
  is the data map, so `{this.name}`, `{this.get(properties.k)}`, `{#each this}…{it.value}`,
  `{#for v in this.values}` or `{this}` read an argument without spelling its name, and the body was
  rendered against the raw data. A guarded body the analysis finds no argument in is now rendered
  against the escaped twins too (it reads none, so its output is unchanged), and a body that names
  `this` gets the full check: escaped render, inert render, structure and reference comparison.
  So does any body containing `data:` (third review of `2f008a71c7`): `{#for v in data:values}` and
  `{#each data:entrySet}` reach the same map, and `name="1,2"` added array elements, `name="1}"` went
  out as invalid JSON, both unchecked.
- **Quote state per branch**: each alternative of an `{#if}`, `{#when}`/`{#switch}` or loop starts at the
  string state of the section's entry, and the state after the section is the one the alternatives agree
  on (an `{#if}` without `{#else}` and a loop include the entry). Where they disagree the state is unknown
  and no expression after it is rewritten as a bare slot. `{"label":{#if flag}"A {#else}"B {/if}{value}"}`
  is accepted again instead of being refused as invalid JSON.
- **`{data:x}` inside `{#with}`** is rewritten to `{data:eddiJsonVal_x}`: `data:` reads the root data, so
  a typed string keeps its quotes there; an unqualified `{x}` inside `{#with}` is still not rewritten.
- **`json:serialize` reads** are refused only for a whole `${name:` opener in the argument's JSON, not for
  its decode depth: serialize never decodes. An argument any other `json:` expression reads (a
  `json:deserialize`, or a nested one) keeps the full check.
- Docs: `docs/httpcalls.md` no longer lists a plain word as a valid bare JSON value and qualifies the
  `json:serialize` line under "Not changed"; `docs/secrets-vault.md` separates ordinary substitutions
  (literal text) from raw `{json:…}` reads (refused); the dashboard says the refused attempt was not
  sent, not that nothing was (regenerated with `scripts/sync-monitoring-assets.py`).
- Not changed: `typedFor` still compares the live value with the validated one by value. Telling a
  saved response with the same text apart from the original binding needs an invalidation rule on the
  response-saving path, which is a design choice left open.

### Upgrade note

On the tool path only: an argument containing a `${name:…}` reference in a guarded JSON body is sent as
literal text with its brace JSON-escaped (before, a `${vars:…}` was expanded), and refused when a `{json:…}`
expression reads it; a guarded body that renders empty is refused; a typed argument
replaced by a saved response or a scrub renders its live value. A call with `actions` gets the unescaped-splice
warning for its argument expressions again. Rule path unchanged.

```decision-log
| 2026-11-18 | Argument-written `${…}` references are found by comparing the sent body with the inert render, not by escaping `$` | One check covers every emission route, `{json:…}` included, and keeps author-written references and auto-vaulted properties working | Escaping `$` as `$` in the escaped twin (misses the raw `json:` path) |
| 2026-11-29 | Supersedes the row above: an argument's opening brace is JSON-escaped in strings and bare slots, `json:` reads that could form a reference are refused up front, and the count comparison is only the backstop | Counting references across two renders cannot prove where one came from once an argument-dependent condition sends the renders down different branches (CodeRabbit PRRT_kwDOBDh3Hs69G3JD) | Escaping `$` too (a condition comparing an argument with a `$` literal would silently take the other branch); a branch-aware comparison (refuse whenever a condition reads an argument whose inert stand-in differs, which also refuses valid calls) |
```

## 📝 docs(httpcalls): two limits of the tool-argument guard written down (2026-12-01)

Repo: EDDI, branch `fix/tool-arguments-and-builtin-tool-answers`. Docs and Javadoc only.

- `docs/httpcalls.md` now states the known limit CodeRabbit found: a condition comparing an argument with a literal that
  holds a JSON structure character, or a lookup into a map argument by such a literal key
  (`{meta['sku:retail'] ?: 'unknown'}`), can take a different path in the inert render, and the safe call is refused
  (`reason=structure`). It fails closed; the workaround is `escapeToolArguments: false` on that call. Answering lookups
  by the original key in the inert map is deferred to a follow-up.
- The retry bullet and the `Guard.typedFor` Javadoc say what the code does: a typed argument's validated value (and its
  declared JSON type) is reused while the live binding still *equals* it, so a replacement with the same text keeps the
  schema's type.

## 🔒 fix(httpcalls): nine review findings on the tool-argument guard (2026-12-02)

Repo: EDDI, branch `fix/tool-arguments-and-builtin-tool-answers`. CodeRabbit's review of `0c6332869f`.

- **`json:` through a section variable is refused** (`reason=raw_alias`, new): `{#let v=name}{json:serialize(v)}`,
  a `{#for}`/`{#each}` item over an argument, a name inside a `{#with}` over an argument (or any argument name inside
  a `{#with}`) and `{json:serialize(this.name)}` serialised the escaped twin, so the receiver decoded extra
  backslashes and the structural check could not see it. Refused for every call of the template, in `validate()` and
  `renderBody()`, with a deploy-time finding naming the expression. Chosen over binding the alias to the raw value,
  which would make the same alias raw inside a string too. Taint follows alias chains, `this` and `data:`.
  `{json:serialize(data:name)}` is now read raw inside `{#with}` and under a same-named alias, as `data:` reads the root.
- **A number beyond a double is refused outside a string in every form**: the inert render gives such a value (text or
  `BigInteger`/`BigDecimal`) a stand-in that is not a JSON number, so `{n ?: 0}` with `1e400` is refused
  (`reason=structure`) as `{n}` already was (`bare_value`). Inside a string it is still text. Not covered: two arguments
  concatenated into one number.
- **Distinct argument strings get distinct inert stand-ins** (equal ones equal ones, per guard, also across cached
  `forEach` twins), so `{"{first}":1,"{second}":2}` with `a:b`/`c:d` is no longer refused as a duplicate key; equal keys
  still are. A seed collision past 4096 values of length one can only refuse.
- **`{#when}`/`{#switch}`**: the text before the first `{#is}`/`{#case}` is not rendered by Qute, so its end state is
  no longer joined as a branch; a bare slot after a when whose blocks agree stays bare.
- **`{#let count?=42}`** declares `count`, not `count?`, and reads `count` as well, so the conditional default
  applies; `{data:count}` still reads the argument.
- **Unescaped-splice warning** (`ApiCallsTask.unescapedSplices`): an argument's name read in a string inside a
  `{#with}`, or under a same-named alias, keeps the warning; it may resolve to unescaped author data.
- Docs: the validation cost is stated per guarded body render (each `forEach` item and retry pays it), and only a call
  refused before its first attempt counts as not executed; a refused retry keeps the attempt that was sent.
  `raw_alias` added to `docs/httpcalls.md`, `docs/metrics.md` and the dashboard (synced).
- Tests: `ToolArgumentBodyEscaperTest` gains one test per finding; the whole-map test asserts each body per renderer.

## 🔒 fix(httpcalls): second review round on the tool-argument guard (2026-12-02)

Repo: EDDI, branch `fix/tool-arguments-and-builtin-tool-answers`. CodeRabbit and CodeQL on `142e9ce275`.

- **A typed string in an unclassifiable position is refused**: a plain `{arg}` after sections that leave it inside a
  string in one branch and outside in another (`{#if q}"{/if}{count}{#if q}"{/if}`) is not rewritten, so a
  schema string `"2"` could go out as `2`. It is now refused (`reason=structure`) when the schema declares the argument
  a string, with advice to split the quoted and bare reads into branches; untyped values and typed numbers are
  unchanged. Chosen over a quote-state-aware rewrite (a heavy lift with the same outcome for valid templates).
- **`raw_alias` taint is per `let` assignment** (`{#let v=name label=properties.label}` taints only `v`), and a
  `data:` read of a named root that is not an argument is author data. `data:this`, `data:values`, `data:entrySet`,
  `data:get(…)` and the other views of the whole map stay tainted, and `json:` reading one of them directly is refused.
- **Deploy advice**: `raw_alias` findings get their own warning (`ApiCallsTask.rawAliasFindings`), recommending
  `{json:serialize(name)}` or `{json:serialize(data:name)}`, instead of the single-JSON-token advice.
- **Splice warning**: a section tag inside a Qute comment `{! !}` no longer opens or closes a scope.
- `beyondDouble` catches `NumberFormatException` (CodeQL; unreachable after the pattern).
- Docs: `docs/httpcalls.md` states that two finite fragments joined into one out-of-range number are not caught, and
  the ambiguous-placement refusal; `docs/metrics.md` describes the counter as refused request attempts (retries
  included, `raw_alias` regardless of value) labelled by `reason`, not `tool`.

## 🔒 fix(httpcalls): third review round, hyphenated variables and named data: reads (2026-12-02)

Repo: EDDI, branch `fix/tool-arguments-and-builtin-tool-answers`. CodeRabbit on `7e870368fa`.

- **Hyphenated section variables are matched whole**: Qute reads `item-label` as one identifier (a part runs to
  whitespace, a dot, a bracket, a parenthesis or a comma), but the taint scans split it into `item` and `label`, so
  `{#let item-label=name}{json:serialize(item-label)}` escaped the argument twice unrefused. Every enclosing variable
  whose name is not a plain identifier is now searched for whole, in `json:` expressions and in section reads (alias
  chains), and a `{#for}` alias is the whole first token. A match inside a quoted literal also counts, which can only
  refuse.
- **A named `data:` read ignores local taint**: `data:properties.label` inside a tainted `{#with}` resolves against the
  root data, so it no longer taints the `let` variable bound from it. Whole-map views stay tainted.
- The function name after a namespace (`serialize` in `json:serialize`, `concat` in `str:concat`) is no longer taken for
  a variable, which inside a tainted `{#with}` refused every `json:` read, `json:serialize(data:x)` included.
- A non-plain variable is matched only between Qute name delimiters on both sides, so a tainted `item-label` no
  longer matches inside `other-item-label` (a false `raw_alias` refusal); `item-label` alone is still refused.
