import type { GroupConversation, TranscriptEntry } from "@eddi/app-kit/lib/api/groups";
import { entryTypeInfo } from "@eddi/app-kit/lib/api/groups";
import { hasDisplayableDecision } from "@eddi/app-kit/lib/group-config";
import { describeDecision, outcomeReasonText, turnOutcomeLabel, verdictTitle } from "@eddi/conversation/team";
import { discussionVerdict, entryTurnOutcome, hasAnsweredRound, isUnansweredEntry } from "@eddi/core/groups";
import {
  entryBodyToMarkdown,
  interpolateFallback,
  readEntryBody,
  type BodyT,
} from "@eddi/conversation/team";
import { parseTranscriptContent } from "@eddi/conversation/team";
import { exportableMarkdown } from "@eddi/conversation/export-markdown";

/**
 * The caller's translator, narrowed to what this module needs.
 *
 * Passed in rather than imported: this is a plain module with no React context,
 * and both call sites are components that already hold `t`. It forwards
 * interpolation options, because the structured bodies it writes ("80%
 * confident", "in return for …") are the same localized strings the cards show.
 */
export type ExportT = BodyT;

/** Used when a caller has no translator — the English the export always had. */
const IDENTITY_T: ExportT = (_key, fallback, options) => interpolateFallback(fallback, options);

/**
 * The one Markdown rendering of a group discussion.
 *
 * There used to be two: this one, behind the board's export menu, and a second
 * hand-rolled copy inside the history viewer's own toolbar. The code comment on
 * the copy already acknowledged the duplication ("a second, parallel markdown
 * export"), and the two had drifted — the copy titled every file
 * "# Task Force Discussion" whatever the discussion style, and omitted the
 * group name, the structured decision, the minority report and the unparsed
 * judgment. Both toolbars now call this.
 *
 * The finished document goes through `exportableMarkdown`: it holds what models
 * and users wrote, and a viewer outside EDDI would load its pictures.
 */

/** A body as a reader should see it, never as the wire shape. */
function readable(content: string | null | undefined): string {
  return content ? parseTranscriptContent(content) : "";
}

/**
 * An entry's body read exactly as the transcripts read it — a ballot, bid
 * sheet or task plan exports as the list the card shows, not as the backend's
 * field names.
 */
function entryMarkdown(
  entry: Pick<TranscriptEntry, "type" | "content">,
  t: ExportT,
  memberNames?: Record<string, string>,
): string {
  return entryBodyToMarkdown(readEntryBody(entry, { memberNames }), t);
}

export function generateMarkdown(
  conversation: GroupConversation,
  groupName?: string,
  t: ExportT = IDENTITY_T,
): string {
  const lines: string[] = [];
  lines.push(`# ${groupName ?? t("groups.export.discussion", "Discussion")}`);
  lines.push(``);
  lines.push(`**${t("groups.export.date", "Date")}:** ${new Date(conversation.created).toLocaleString()}`);
  // The state is a label, not the wire enum: an export headed
  // "AWAITING_HUMAN_INPUT" reads as a leak, and every other surface has shown a
  // localized state for a long time.
  lines.push(
    `**${t("groups.export.status", "Status")}:** ${t(`groups.state.${conversation.state}`, conversation.state)}`,
  );
  // A COMPLETED discussion is not necessarily an answered one: say how the
  // latest round ended when it did not simply answer.
  const verdict = discussionVerdict(conversation.outcome, conversation.outcomeReason);
  if (verdict && verdict.kind !== "answered" && conversation.state !== "REJECTED") {
    const title = verdictTitle(t, verdict, hasAnsweredRound(conversation.answeredRounds, conversation.state));
    const reason = outcomeReasonText(t, verdict.reason);
    // Its own label: "Outcome" is the decision card's headline further down.
    lines.push(`**${t("groups.export.roundResult", "Round result")}:** ${[title, reason].filter(Boolean).join(" — ")}`);
  }
  if (conversation.originalQuestion) {
    lines.push(``);
    lines.push(`> **${t("groups.export.question", "Question")}:** ${conversation.originalQuestion}`);
  }
  lines.push(``);
  lines.push(`---`);
  lines.push(``);

  // Phase separators, which the history viewer's own renderer emitted and this
  // one did not: without them a multi-phase discussion exports as an
  // undifferentiated run of speaker headings.
  let lastPhaseIndex = -1;
  for (const entry of conversation.transcript ?? []) {
    if (
      entry.phaseIndex >= 0 &&
      entry.phaseIndex !== lastPhaseIndex &&
      entry.type !== "QUESTION"
    ) {
      lastPhaseIndex = entry.phaseIndex;
      lines.push(`## ${t("groups.export.phase", "Phase")} ${entry.phaseIndex + 1}: ${entry.phaseName ?? entry.type}`);
      lines.push(``);
    }
    if (entry.type === "QUESTION") {
      lines.push(`> **${t("groups.export.question", "Question")}:** ${readable(entry.content)}`);
      lines.push(``);
    } else if (entry.type === "SYNTHESIS" && !isUnansweredEntry(entry)) {
      // A synthesis that failed or timed out falls through to the notice below:
      // an empty "Synthesis" heading would read as an answer with no text.
      lines.push(`## ${t("groups.export.synthesis", "Synthesis")}`);
      lines.push(``);
      lines.push(entryMarkdown(entry, t, conversation.memberDisplayNames));
      lines.push(``);
    } else if (isUnansweredEntry(entry)) {
      // A turn that did not answer said nothing: how it ended and why, no body.
      const outcome = entryTurnOutcome(entry);
      if (outcome !== "SKIPPED") {
        const label = turnOutcomeLabel(t, outcome) ?? t("groups.export.error", "Error");
        lines.push(`### ⚠️ ${entry.speakerDisplayName} (${label})`);
        if (entry.errorReason) lines.push(`> ${entry.errorReason}`);
        lines.push(``);
      }
    } else {
      // The entry type as its label, not the wire enum — the same reasoning as
      // the state above.
      const typeLabel = t(`groups.entryType.${entry.type}`, entryTypeInfo(entry.type).label);
      const body =
        entry.type === "ABSTAINED" && !entry.content?.trim()
          ? `_${t("groups.abstainedBody", "Declined to add anything new this round.")}_`
          : entryMarkdown(entry, t, conversation.memberDisplayNames);
      lines.push(`### ${entry.speakerDisplayName} (${typeLabel})`);
      lines.push(``);
      lines.push(body);
      lines.push(``);
    }
  }

  // Structured decision (F3) — without it the export keeps "who won" only as
  // prose, which is the gap the decision record exists to close.
  if (hasDisplayableDecision(conversation.decision)) {
    const d = conversation.decision;
    const view = describeDecision(d);
    lines.push(`---`);
    lines.push(``);
    // The decision's own name is the heading, as it is on the card this export
    // mirrors. "Decision (No structured decision)" was the alternative.
    lines.push(`## ${t(`groups.decisionType.${d.type}`, d.type)}`);
    lines.push(``);
    if (view.showWinner) {
      lines.push(`**${t("groups.export.winner", "Winner")}:** ${d.winner}`);
      lines.push(``);
    } else if (view.showTie) {
      lines.push(`**${t("groups.decisionTie", "Tie")}**`);
      lines.push(``);
    }
    if (view.headline) {
      lines.push(`**${t("groups.export.outcome", "Outcome")}:** ${view.headline}`);
      lines.push(``);
    }
    if (view.body) {
      lines.push(view.body);
      lines.push(``);
    }
    // A NONE decision that carries `raw` means a judgment WAS produced but
    // could not be parsed — the card shows it verbatim, so the export must too
    // or the section is an empty heading.
    if (d.type === "NONE" && d.raw?.trim()) {
      lines.push(`### ${t("groups.export.unparsedJudgment", "Unparsed judgment")}`);
      lines.push(``);
      lines.push(d.raw);
      lines.push(``);
    }
    if (view.scores.length > 0) {
      for (const [key, value] of view.scores) lines.push(`- ${key}: ${value}`);
      lines.push(``);
    }
    if (view.ballots) {
      lines.push(t("groups.decisionBallots", "{{valid}} of {{participants}} ballots valid", view.ballots));
      lines.push(``);
    }
    if (view.terms) {
      lines.push(`**${t("groups.decisionTerms", "Agreed terms")}:** ${view.terms}`);
      lines.push(``);
    }
    if (view.concessions.length > 0) {
      for (const c of view.concessions) {
        lines.push(`- ${c.gaveUp} → ${t("groups.payload.inReturnFor", "in return for {{received}}", { received: c.inReturnFor })}`);
      }
      lines.push(``);
    }
    if (view.details) {
      lines.push(view.details);
      lines.push(``);
    }
    const dissents = d.dissents ?? [];
    if (dissents.length > 0) {
      lines.push(`**${t("groups.export.minorityReport", "Minority report")}:**`);
      for (const dis of dissents) {
        lines.push(`- ${dis.displayName || dis.agentId}: ${dis.position}`);
      }
      lines.push(``);
    }
  }

  // Read the same way as the entries above. A verdict reaches this field
  // rather than a SYNTHESIS entry whenever the discussion carries no synthesis
  // element, so exporting it raw put the blob back under a different heading —
  // and a verdict that was only a tally leaves nothing to print at all.
  // Skipped when a SYNTHESIS entry already carried it: the viewer's renderer
  // guarded this and the board's did not, so consolidating without the guard
  // wrote the same text twice, under two headings.
  const finalAnswer = entryMarkdown({ type: "SYNTHESIS", content: conversation.synthesizedAnswer ?? null }, t);
  // Suppressed only when the SAME text is already in the file. Presence of a
  // SYNTHESIS entry is not enough on either side of it: an entry with no body
  // writes nothing, and an entry whose text differs from the final answer is a
  // second piece of content, not a duplicate of this one. Both were dropping
  // `synthesizedAnswer` out of the export entirely.
  const synthesisAlreadyWritten = (conversation.transcript ?? []).some(
    (entry) => entry.type === "SYNTHESIS" && entryMarkdown(entry, t, conversation.memberDisplayNames).trim() === finalAnswer.trim(),
  );
  if (finalAnswer.trim() && !synthesisAlreadyWritten) {
    lines.push(`---`);
    lines.push(``);
    lines.push(`## ${t("groups.export.finalAnswer", "Final Answer")}`);
    lines.push(``);
    lines.push(finalAnswer);
  }

  return exportableMarkdown(lines.join("\n"));
}

export function downloadFile(content: string, filename: string, mimeType: string) {
  const blob = new Blob([content], { type: mimeType });
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(url);
}
