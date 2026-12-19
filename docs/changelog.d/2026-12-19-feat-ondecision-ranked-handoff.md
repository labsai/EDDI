## Ranked decision handoff: `onDecision[].topN` (2026-12-19)

**Repo:** EDDI · **Branch:** `feat/ondecision-ranked-handoff`

A `handoffConfig.onDecision` rule filed one task, from the decision's winner. A research team that
votes over accounts could not hand its top five to the account desk as five tasks. The rule now takes an
optional `topN` (1 to 10). Without it, behaviour is unchanged, including the dedupe key.

- **The ranking comes from the vote's own tally** (`decision.tally.totals`, written by
  `VoteTallyEngine`). No new voting mechanism is added. Rank 1 is always `decision.winner`, which a
  moderator or human tie-break may have chosen among tied options. The other options with a positive
  weighted total follow by total, highest first, with ties ordered by option text. The order is
  therefore the same however a store returned the tally map (the PostgreSQL store keeps documents as
  JSONB, which does not preserve key order). Below rank 1, options nobody voted for are never filed. If fewer than N
  options were voted for, the rule files what exists. Only VOTE tallies are ranked; any other decision
  type a ranked rule matches files the same single task, under the same key, as without `topN`.
- **A tie for first place files nothing** under the default `tiePolicy: NO_DECISION`: the tally is a
  `NONE` decision, which no rule matches (unchanged from single-task rules). `MODERATOR_DECIDES` or
  the human tie-break turns it into a VOTE with a winner, and then the rule files the top N.
- **Templates.** The closed placeholder set gains `{decision.candidate}`, `{decision.rank}` and
  `{decision.votes}`, still substituted in one pass as data. Without `topN` they render the winner, `1`
  and the winner's total.
- **Idempotent per candidate.** A ranked task's dedupe key is the rule's
  `decision:<discussion>:<round>:<index>` followed by a 16-hex SHA-256 prefix of the candidate. A
  reprocessed completion therefore files each candidate once, even if a rank shifted.
- **The receiving team's limits are not bypassed.** Each candidate goes through
  `TeamHandoffService.file` on its own, in rank order: consent, `maxPerDay` (edge and team-wide), inbox,
  backlog, admission, `REVIEW` vs `AUTO`. The first refusal that would also refuse every later
  candidate (`NOT_ACCEPTED`, `LOOP`, `RUN_CAPPED`, `DAY_CAPPED`, `INBOX_FULL`, `BACKLOG_FULL`,
  `UNAVAILABLE`) ends the rule. That refusal is recorded and streamed, and the top ranks keep the
  remaining slots.
- **Save-time validation** (`HandoffConfigValidator`): a 400 that names the field when `topN` is
  outside 1 to 10, when the rule's `decisionTypes` lacks `VOTE`, or when `subjectTemplate` does not use
  `{decision.candidate}` within its first 100 characters (the receiving team dedupes open tasks by subject,
  so ranks 2..N would otherwise be dropped as duplicates). The record does not clamp `topN`, so the
  validator sees what the author wrote. The runtime clamps as a backstop for configs that bypassed the
  validator.

**Files.** `HandoffPolicies` (`DecisionRule.topN`, `MAX_TOP_N`), `HandoffConfigValidator`,
`DecisionHandoffs`. Manager (`ui/packages/app-kit`): `team-handoffs.ts` (type, `HANDOFF_MAX_TOP_N`,
`ruleTopN` problem) and `handoff-config-section.tsx` (a number field per rule; emptying it drops the
key), with the new `teamHandoff.config.topN` and `teamHandoff.config.problemRuleTopN` keys in all 11
locales.

**Docs.** [`team-handoff.md`](../team-handoff.md) gets a new "Ranked handoff: `topN`" section, the new
placeholders, and the rule's fields in the table. The old "file every approved option ... is not built"
note is replaced. [`group-conversations.md`](../group-conversations.md) links to the new section from
the standing-teams paragraph.

**Tests.** `DecisionHandoffsTest` gains 17 ranked cases. Several are built from real
`VoteTallyEngine.tally` output (an APPROVAL vote over six accounts, and a tie for first), and one from
a round-trip of the discussion through the production serializer. The cases cover the unchanged default and its key, rank order, a short list, an
unvoted option, a tie-broken winner that does not sort first, map-order and number-type independence,
reprocessing, a shifted rank, the day cap stopping the rule, REVIEW intake, a non-VOTE decision with
and without a winner, a top tie filing nothing,
hostile candidate text, and the runtime clamp. `HandoffConfigValidatorTest`, `HandoffPoliciesTest` and
`HandoffConfigRoundTripTest` cover the validation, the unclamped record and an old document without
the field. The Manager's `handoff-config-section.test.tsx` covers the field and the problem code.
