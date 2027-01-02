import type { TFunction } from "i18next";
import { getErrorMessage } from "./api-client";
import { libraryErrorCode, teamLabel, type LibraryDocument } from "./api/document-library";

/** What the person was doing when the library refused, for the refusals that depend on it. */
export type LibraryAction = "list" | "download" | "change" | "move" | "save";

/** Who can see `doc`, in one sentence. */
export function visibilityText(t: TFunction, doc: LibraryDocument, agentName?: string | null): string {
  switch (doc.scope) {
    case "team": {
      const team = teamLabel(doc.team ?? "");
      return doc.removedAt
        ? t("documentLibrary.visibility.teamRemoved", { team })
        : t("documentLibrary.visibility.team", { team });
    }
    case "global":
      return t("documentLibrary.visibility.global");
    default:
      return agentName
        ? t("documentLibrary.visibility.self", { agent: agentName })
        : t("documentLibrary.visibility.selfUnknown");
  }
}

/** How far the text of `doc` was read, or null when there is nothing to say. */
export function readingText(t: TFunction, state: string | undefined): string | null {
  switch (state) {
    case "queued":
    case "running":
      return t("documentLibrary.reading.running");
    case "ready":
      return t("documentLibrary.reading.ready");
    case "partial":
      return t("documentLibrary.reading.partial");
    case "failed":
      return t("documentLibrary.reading.failed");
    case "cancelled":
      return t("documentLibrary.reading.cancelled");
    case "none":
      return t("documentLibrary.reading.none");
    default:
      return null;
  }
}

/**
 * A refusal in the person's language. The API answers 404 for everything the
 * caller may not do, so what a 404 means depends on what was asked. Anything
 * without a sentence of its own shows the server's.
 */
export function libraryErrorText(t: TFunction, error: unknown, action: LibraryAction, team?: string | null): string {
  switch (libraryErrorCode(error)) {
    case "NOT_FOUND":
      if (action === "list") {
        return team
          ? t("documentLibrary.errors.teamUnavailable", { team: teamLabel(team) })
          : t("documentLibrary.errors.unavailable");
      }
      if (action === "save") return t("documentLibrary.errors.saveNotFound");
      if (action === "move") return t("documentLibrary.errors.moveNotFound");
      return team && action === "change"
        ? t("documentLibrary.errors.notContributor")
        : t("documentLibrary.errors.notFound");
    case "LIBRARY_FULL":
      return t("documentLibrary.errors.full");
    case "SCOPE_NOT_OFFERED":
      return t("documentLibrary.errors.scopeNotOffered");
    case "WITHHELD":
      return t("documentLibrary.errors.withheld");
    case "STILL_READING":
      return t("documentLibrary.errors.stillReading");
    case "PROCESSING_RESTRICTED":
      return t("documentLibrary.errors.processingRestricted");
    case "A2A_CONVERSATION":
      return t("documentLibrary.errors.agentConversation");
    case "SAME_TEAM":
      return t("documentLibrary.errors.sameTeam");
    case "REMOVED":
      return t("documentLibrary.errors.removed");
    case "UNAVAILABLE":
      return action === "save" ? t("documentLibrary.errors.busy") : t("documentLibrary.errors.tryLater");
    default:
      return getErrorMessage(error);
  }
}
