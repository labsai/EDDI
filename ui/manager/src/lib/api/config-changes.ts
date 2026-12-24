import { api } from "@eddi/app-kit/lib/api-client";
import { seg } from "@eddi/app-kit/lib/api/path-segment";

/** `ChangeKind` as the backend records it (`NONE` is never stored). */
export type ConfigChangeKind =
  | "CREATE"
  | "UPDATE"
  | "DELETE"
  | "DELETE_PERMANENT"
  | "RENAME"
  | "SHARING"
  | "IMPORT"
  | "SYNC"
  | "ROLLBACK";

/** `ChangeOrigin`: how the change arrived, established by the server. */
export type ConfigChangeOrigin = "API" | "MCP" | "CASCADE" | "IMPORT" | "SYNC" | "AGENT" | "SYSTEM";

/**
 * One row of a resource's change history (`ConfigChangeView`). A field the
 * caller may not see, and one the row does not have, is absent; `redacted`
 * tells the two apart.
 */
export interface ConfigChange {
  resourceVersion?: number;
  kind: ConfigChangeKind;
  /** ISO instant, server time. */
  at: string;
  origin: ConfigChangeOrigin;
  /** The directory's name for the author, or the literals `system` / `anonymous`. */
  actorLabel?: string;
  /** Set when the author is the server's own marker and not a person, whose name could read the same. */
  syntheticActor?: "system" | "anonymous";
  /** The raw principal; administrators only. */
  actor?: string;
  /** The author's own words. Plain text: never render it as markup. */
  note?: string;
  client?: string;
  via?: string;
  changesetId?: string;
  basedOnVersion?: number;
  restoredFrom?: number;
  compatible?: boolean;
  /** The caller may read the resource but not edit it: note and details are withheld. */
  redacted: boolean;
}

/** A configuration collection, e.g. `{ store: "agentstore", plural: "agents" }`. */
export interface ConfigCollection {
  store: string;
  plural: string;
}

/** One page of a resource's changes, newest first. `index` is the page number. */
export function getConfigChanges(
  { store, plural }: ConfigCollection,
  id: string,
  index: number,
  limit: number,
): Promise<ConfigChange[]> {
  return api.get<ConfigChange[]>(`/${store}/${plural}/${seg(id)}/changes?index=${index}&limit=${limit}`);
}
