import { isolateReferences } from "@eddi/app-kit/components/shared/isolate-references";
import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useQuery } from "@tanstack/react-query";
import { ShieldAlert, Loader2 } from "lucide-react";
import { detectEscalationFlags } from "@/lib/operator/escalation-flags";
import { resolveConfigWriteTarget, bodyHasRedactions } from "@/lib/operator/config-write-target";
import { parseJsonPatchBody } from "@/lib/operator/json-patch";
import { parseLeadingJson, parseRedactedJson } from "@/lib/redacted-json";
import { CascadeSummary } from "@/components/operator/cascade-summary";
import { ResourceDiffViewer } from "@/components/agents/resource-diff-viewer";
import { getResource } from "@eddi/app-kit/lib/api/resources";
import { useAuth } from "@eddi/app-kit/hooks/use-auth";
import { showHiddenCharacters } from "@eddi/app-kit/lib/visible-text";
import type { ResolvedRequestPreview } from "@eddi/app-kit/lib/api/hitl";

/** Approver-facing text per escalating setting — see `escalation-flags.ts`. */
const ESCALATION_TEXT: Record<string, string> = {
  dynamicAgentCreation:
    "This team may create new agents while it runs. Those agents are not themselves approval-gated.",
  dynamicAgentRecruitment: "This team may pull other existing agents into its discussions.",
  autoApproveOnTimeout:
    "Approvals for this resource are granted automatically when they time out, with nobody watching.",
  agentCreatedWithoutGate:
    "This agent is being created without an approval gate on every write method. Writes it does not gate will execute unsupervised.",
  agentCreatedWithBroadEndpoints:
    "This agent is being created with write access to its API — not limited to reads.",
  agentCreatedWithExternalTools:
    "This agent is being created with every tool an external MCP server offers. That server decides what those are, and can change them later.",
  agentGrantedSecrets:
    "This agent is added to the access list of every restricted secret its configuration names. Approving lets it use those stored credentials from its first run.",
  agentSecretHostsChosen:
    "This request itself lists the hosts that may receive the credentials it stores, instead of {{productName}} working them out. Approving allows the credentials to be sent to every host in that list.",
  agentSecretHostsUnrestricted:
    "This request stores its credentials without any limit on where they may be sent. Approving means whoever can edit the agent could send them to any server.",
  inlineCredential:
    "This request embeds what looks like a credential literal instead of a ${vault:…} reference. A written-in secret is stored in plain text and cannot be rotated from the vault — reject and ask for the vault reference.",
};

interface RequestPreviewProps {
  preview: ResolvedRequestPreview;
  /** Whether this preview is re-checked immediately before execution — see
   *  `PendingToolCallView.requestPinned`. Controls which badge is shown; the
   *  preview content itself renders identically either way. */
  pinned: boolean;
  callId: string;
}

/**
 * The approver's honest view of what a gated call actually resolves to.
 *
 * Backend-verified (`IApiCallExecutor#resolve`), as opposed to
 * `reconstructEndpoint`'s client-side `operationId` guess — used as this
 * component's fallback only when a call carries no preview at all (see
 * `OperatorPage.renderCallExtra`).
 */
export function RequestPreview({ preview, pinned, callId }: RequestPreviewProps) {
  const { t } = useTranslation();
  const queryEntries = Object.entries(preview.queryParams ?? {});
  const headerEntries = Object.entries(preview.headers ?? {});
  // Above the body, not inside it: the point is that an approver skimming JSON
  // misses exactly these lines.
  const escalations = detectEscalationFlags(preview.body);
  // A truncated body cannot be scanned to the end — and for THIS warning,
  // showing nothing would read as "nothing to worry about". A group config can
  // exceed the preview cap (up to 100 members), which would put a capability
  // grant past the cut and silently unflagged. Say so instead.
  //
  // Truncation alone decides it: this used to also require an EMPTY flag list,
  // on the reading that a warning already shown means the approver has been
  // warned. That is wrong once any check can fire early — an embedded
  // credential in the first line makes the list non-empty and silently
  // withdrew the "the rest was never scanned" notice, which is exactly when a
  // capability grant past the cut is most likely to be missed. The two say
  // different things and both are true.
  const escalationCheckIncomplete = preview.bodyTruncated;

  /**
   * Whole-document `PUT`s get a diff against what is currently stored.
   *
   * NOT offered for a truncated body: diffing a body that was cut mid-document
   * reports every line after the cut as deleted. That is not a degraded diff,
   * it is a wrong one, and it points the wrong way — toward "this write removes
   * most of the config".
   */
  const writeTarget = preview.bodyTruncated ? null : resolveConfigWriteTarget(preview);
  /**
   * A `PATCH` of a stored configuration (RFC 6902) is listed operation by
   * operation, with the document and version it applies to. The body IS the diff,
   * so there is nothing to fetch and compare against — which is also why it is
   * the credential-safe way to edit: it never carries the stored credentials.
   *
   * Not offered for a truncated body (a cut list reads as a shorter one) or for a
   * PATCH whose body is not a patch, e.g. the descriptor metadata edit — those
   * keep the raw body below.
   */
  const patchTarget = preview.bodyTruncated ? null : resolveConfigWriteTarget(preview, "PATCH");
  const parsedPatch =
    preview.bodyTruncated || preview.method?.toUpperCase() !== "PATCH" ? null : parseJsonPatchBody(preview.body);
  const patchOps = parsedPatch?.ok ? parsedPatch.ops : null;
  // A whole-document config write has to be JSON. When it is not, the capability
  // scan can say nothing and the diff can only line text up — both quiet
  // failures an approver would read as "looks fine". Observed: the operator sent
  // an LLM config with one closing brace too many. A non-JSON body on any other
  // call is ordinary (a form post), so this stays scoped to document writes.
  //
  // Two different outcomes, so two different warnings. Broken inside the
  // document, the write fails. Complete but followed by more text, Jackson's
  // default reader stops at the end of the document and never reads the rest —
  // the write can succeed with the tail silently dropped.
  const bodyIssue: "trailingText" | "notJson" | "notJsonRedacted" | null =
    !writeTarget || !preview.body || parseRedactedJson(preview.body).ok
      ? null
      : parseLeadingJson(preview.body).ok
        ? "trailingText"
        : bodyHasRedactions(preview.body)
          ? "notJsonRedacted"
          : "notJson";
  // Reading the stored document needs eddi-admin/eddi-editor, and this surface
  // is used by eddi-approver — whose entire job is approving. Gate the fetch
  // rather than firing a 403 on every pause, and say plainly that the
  // comparison is unavailable instead of showing a broken one.
  const { method: authMethod, roles } = useAuth();
  const canReadStoredDocument =
    authMethod === "none" || roles.includes("eddi-admin") || roles.includes("eddi-editor");

  const currentDocument = useQuery({
    queryKey: [
      "operator-config-diff",
      writeTarget?.resourceType.slug,
      writeTarget?.id,
      writeTarget?.version,
    ],
    queryFn: () => getResource(writeTarget!.resourceType, writeTarget!.id, writeTarget!.version),
    enabled: Boolean(writeTarget) && canReadStoredDocument,
    staleTime: Infinity, // The base version is immutable; EDDI writes version+1.
    retry: false,
  });

  const diffUnavailable = Boolean(writeTarget) && (!canReadStoredDocument || currentDocument.isError);
  const showDiff = Boolean(writeTarget) && currentDocument.isSuccess;
  const [showFullBody, setShowFullBody] = useState(false);
  // Whether a structured view (the diff, or the patch's operation list) stands in
  // for the raw body, which then sits behind a toggle.
  const structured = showDiff || Boolean(patchOps);

  return (
    <div className="mb-1.5 space-y-1" data-testid={`request-preview-${callId}`}>
      <p className="flex flex-wrap items-center gap-1.5 font-mono text-[11px] text-foreground">
        <span
          className={
            pinned
              ? "rounded bg-emerald-500/10 px-1 py-0.5 font-sans text-[10px] font-medium text-emerald-600"
              : "rounded bg-warn-500/10 px-1 py-0.5 font-sans text-[10px] font-medium text-warn-600"
          }
          title={
            pinned
              ? t(
                  "operator.approval.verifiedTitle",
                  "Resolved from the actual API call config; re-checked immediately before execution — if the request changes before then, execution is refused.",
                )
              : t(
                  "operator.approval.previewOnlyTitle",
                  "This call runs additional setup steps before executing, so this is a best-effort preview — the actual request may differ and is not re-checked before execution.",
                )
          }
          data-testid={`request-preview-badge-${callId}`}
        >
          {pinned ? t("operator.approval.verified", "verified") : t("operator.approval.previewOnly", "preview")}
        </span>
        <span className="min-w-0 break-all" data-testid={`request-preview-uri-${callId}`}>
          {showHiddenCharacters(`${preview.method} ${preview.uri}`)}
        </span>
      </p>
      {queryEntries.length > 0 && (
        <p className="font-mono text-[11px] text-muted-foreground">
          {t("operator.approval.query", "Query")}: {showHiddenCharacters(queryEntries.map(([k, v]) => `${k}=${v}`).join(", "))}
        </p>
      )}
      {headerEntries.length > 0 && (
        <p className="font-mono text-[11px] text-muted-foreground">
          {t("operator.approval.headers", "Headers")}: {showHiddenCharacters(headerEntries.map(([k, v]) => `${k}: ${v}`).join(", "))}
        </p>
      )}
      <CascadeSummary preview={preview} callId={callId} />
      {escalations.length > 0 && (
        <div
          className="rounded border border-destructive/40 bg-destructive/10 p-2"
          data-testid={`request-preview-escalations-${callId}`}
          role="alert"
        >
          <p className="flex items-center gap-1 text-[11px] font-medium text-destructive">
            <ShieldAlert className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
            {t("operator.approval.escalation.heading", "This request grants further capability")}
          </p>
          <ul className="mt-1 space-y-0.5">
            {escalations.map((flag) => (
              <li key={flag.id} className="text-[11px] text-destructive">
                <span className="font-mono">{showHiddenCharacters(flag.path)}</span>
                {" — "}
                {isolateReferences(t(`operator.approval.escalation.${flag.id}`, ESCALATION_TEXT[flag.id] ?? flag.path))}
              </li>
            ))}
          </ul>
        </div>
      )}
      {escalationCheckIncomplete && (
        <p
          className="flex items-center gap-1 rounded border border-warn-500/40 bg-warn-500/10 p-2 text-[11px] text-warn-700 dark:text-warn-400"
          data-testid={`request-preview-escalation-unchecked-${callId}`}
          role="alert"
        >
          <ShieldAlert className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          {t(
            "operator.approval.escalation.unchecked",
            "The body was too long to scan for capability grants — read it in full before approving.",
          )}
        </p>
      )}
      {bodyIssue && (
        <p
          className="flex items-start gap-1 rounded border border-warning/40 bg-warning/10 p-2 text-[11px] text-warning"
          data-testid={`request-preview-body-issue-${callId}`}
          data-issue={bodyIssue}
          role="alert"
        >
          <ShieldAlert className="mt-px h-3.5 w-3.5 shrink-0" aria-hidden="true" />
          {bodyIssue === "trailingText"
            ? t(
                "operator.approval.proposedTrailingText",
                "The proposed document has extra text after its end. {{productName}} may store only the document before it and silently drop the rest, and only that part was scanned for capability grants — reject it and ask for a corrected request.",
              )
            : bodyIssue === "notJsonRedacted"
              ? t(
                  "operator.approval.proposedNotJsonRedacted",
                  "The proposed document is not valid JSON, even allowing for the credentials redacted in this preview, so {{productName}} will most likely reject this write. It could not be scanned for capability grants either — reject it and ask for a corrected request.",
                )
              : t(
                  "operator.approval.proposedNotJson",
                  "The proposed document is not valid JSON, so {{productName}} will reject this write. It could not be scanned for capability grants either — reject it and ask for a corrected request.",
                )}
        </p>
      )}
      {patchOps && (
        <div data-testid={`request-preview-patch-${callId}`}>
          <p className="mb-1 text-[10px] font-medium text-muted-foreground" data-testid={`request-preview-patch-heading-${callId}`}>
            {patchTarget
              ? t(
                  "operator.approval.patchHeading",
                  "Patch to {{type}} {{id}} — applied to version {{version}}, stored as version {{next}}",
                  {
                    type: patchTarget.resourceType.slug,
                    id: showHiddenCharacters(patchTarget.id),
                    version: patchTarget.version,
                    next: patchTarget.version + 1,
                  },
                )
              : t("operator.approval.patchHeadingBare", "Patch operations")}
          </p>
          <ol className="space-y-0.5">
            {patchOps.map((op, index) => (
              <li
                key={index}
                className="break-all font-mono text-[11px] text-foreground"
                data-testid={`request-preview-patch-op-${callId}-${index}`}
              >
                <span className="font-semibold uppercase">{op.op}</span> <span>{op.path === "" ? t("operator.approval.patchWholeDocument", "(whole document)") : showHiddenCharacters(op.path)}</span>
                {op.from !== undefined && (
                  <>
                    {" ← "}
                    <span>{showHiddenCharacters(op.from)}</span>
                  </>
                )}
                {op.value !== undefined && (
                  <>
                    {" = "}
                    <span className="text-muted-foreground">{showHiddenCharacters(JSON.stringify(op.value))}</span>
                  </>
                )}
              </li>
            ))}
          </ol>
        </div>
      )}
      {showDiff && (
        <div data-testid={`request-preview-diff-${callId}`}>
          <p className="mb-1 text-[10px] font-medium text-muted-foreground">
            {t("operator.approval.diffHeading", "Changes against the stored version {{version}}", {
              version: writeTarget!.version,
            })}
          </p>
          <ResourceDiffViewer
            sourceContent={preview.body ?? ""}
            targetContent={JSON.stringify(currentDocument.data)}
            labels={{
              target: t("operator.approval.diffStored", "Stored v{{version}}", { version: writeTarget!.version }),
              source: t("operator.approval.diffProposed", "Proposed"),
            }}
            showRawComparisonNotice={!bodyIssue}
          />
          {bodyHasRedactions(preview.body) && (
            <p
              className="mt-1 text-[10px] text-warn-700 dark:text-warn-400"
              data-testid={`request-preview-diff-redaction-note-${callId}`}
            >
              {t(
                "operator.approval.diffRedactionNote",
                "Credential values are redacted in the proposed version, so they appear as changes here even when unchanged.",
              )}
            </p>
          )}
        </div>
      )}
      {currentDocument.isLoading && writeTarget && (
        <p className="flex items-center gap-1 text-[10px] text-muted-foreground">
          <Loader2 className="h-3 w-3 animate-spin" aria-hidden="true" />
          {t("operator.approval.diffLoading", "Loading the stored version to compare against…")}
        </p>
      )}
      {diffUnavailable && (
        <p className="text-[10px] text-muted-foreground" data-testid={`request-preview-diff-unavailable-${callId}`}>
          {canReadStoredDocument
            ? t(
                "operator.approval.diffFailed",
                "Couldn't load the stored version to compare against — the full proposed document is below.",
              )
            : t(
                "operator.approval.diffForbidden",
                "Comparing against the stored version needs editor access — the full proposed document is below.",
              )}
        </p>
      )}

      {preview.body != null && preview.body !== "" && (
        <>
          {/* Always reachable, never replaced by the diff: the diff is a
              reading aid, but approval covers the whole document, and the old
              fixed 128px box made "read it in full before approving" advice
              the UI could not actually support. */}
          {structured && (
            <button
              type="button"
              onClick={() => setShowFullBody((open) => !open)}
              className="text-[10px] font-medium text-primary underline hover:no-underline"
              aria-expanded={showFullBody}
              data-testid={`request-preview-body-toggle-${callId}`}
            >
              {patchOps
                ? showFullBody
                  ? t("operator.approval.hideRawPatch", "Hide the raw patch")
                  : t("operator.approval.showRawPatch", "Show the raw patch")
                : showFullBody
                  ? t("operator.approval.hideFullRequest", "Hide the full proposed document")
                  : t("operator.approval.showFullRequest", "Show the full proposed document")}
            </button>
          )}
          {(!structured || showFullBody) && (
            <>
              <pre
                className={`${showFullBody ? "max-h-[32rem]" : "max-h-32"} overflow-auto rounded bg-muted/60 p-2 text-[11px] leading-relaxed text-foreground`}
                data-testid={`request-preview-body-${callId}`}
              >
                {showHiddenCharacters(preview.body)}
              </pre>
              {!structured && !showFullBody && (
                <button
                  type="button"
                  onClick={() => setShowFullBody(true)}
                  className="text-[10px] font-medium text-primary underline hover:no-underline"
                  data-testid={`request-preview-body-expand-${callId}`}
                >
                  {t("operator.approval.expandBody", "Expand")}
                </button>
              )}
            </>
          )}
        </>
      )}
      {preview.bodyTruncated && (
        <p className="text-[10px] text-muted-foreground">
          {t(
            "operator.approval.bodyTruncated",
            "Body shown truncated for display — approval still covers the full request.",
          )}
        </p>
      )}
    </div>
  );
}
