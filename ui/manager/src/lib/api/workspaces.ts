import { api, ApiClientError } from "@eddi/app-kit/lib/api-client";

/** One space the caller can reach, as the server describes it. */
export interface SpaceInfo {
  /**
   * The wire id to send back as `?space=`. **Opaque** — it carries escaping
   * that must not be re-derived here.
   */
  id: string;
  kind: "personal" | "team";
  /** The decoded name to show a human. Never the raw id. */
  label: string;
}

/** What workspaces mean for the calling user on this deployment. */
export interface WorkspaceInfo {
  /**
   * Whether the backend actually enforces workspaces.
   *
   * This is the field the UI gates on. It cannot be inferred from the data: a
   * deployment with workspaces off returns descriptors that look exactly like
   * one where everything predates ownership.
   */
  enabled: boolean;
  /**
   * The caller's principal name, or absent when anonymous.
   *
   * This — not the token's display name — is what the backend stamps as
   * `ownerId`, so it is what "is this mine?" must compare against.
   *
   * Optional because EDDI's REST mapper serialises with `NON_NULL`: a null
   * principal is *missing from the payload*, not `null` in it. Typing it as
   * `string | null` would make a future `=== null` check silently never match.
   */
  principal?: string | null;
  /** The space new resources land in, or absent when anonymous. */
  defaultSpace?: string | null;
  /** Every space the caller can reach, personal first. */
  spaces: SpaceInfo[];
  /** Whether this caller's reach is unlimited (admin, or enforcement off). */
  seesEverything: boolean;
  /**
   * Whether a configuration change carries a reason. Absent from an EDDI older
   * than 6.8.
   */
  changeNotes?: ChangeNoteRules;
}

export interface ChangeNoteRules {
  /** `off`: reasons are ignored. `required`: a write without one is refused. */
  mode: "off" | "optional" | "required";
  /** The longest reason accepted, in code points. */
  maxLength: number;
}

/**
 * A deployment that has never heard of workspaces.
 *
 * Returned when the endpoint 404s, which is exactly what an EDDI older than
 * this feature does. Everything degrades to today's behaviour: no switcher, no
 * sharing, no badges.
 */
export const WORKSPACES_UNAVAILABLE: WorkspaceInfo = {
  enabled: false,
  principal: null,
  defaultSpace: null,
  spaces: [],
  seesEverything: true,
};

/** Normalises the absent-vs-null difference away for consumers. */
export function principalOf(info: WorkspaceInfo): string | null {
  return info.principal ?? null;
}

/**
 * Reads the caller's workspace context.
 *
 * Resolves to {@link WORKSPACES_UNAVAILABLE} on 404 rather than rejecting: an
 * older backend is a supported deployment, not an error worth showing anybody.
 * Every other failure — 401, 403, a network fault — is rethrown, because those
 * mean "we could not find out", and quietly answering "workspaces are off"
 * would hide a real problem behind a plausible-looking UI.
 */
export async function getWorkspaceInfo(): Promise<WorkspaceInfo> {
  try {
    return await api.get<WorkspaceInfo>("/workspaces");
  } catch (e) {
    if (e instanceof ApiClientError && e.status === 404) {
      return WORKSPACES_UNAVAILABLE;
    }
    throw e;
  }
}

/** One suggestion for a share box. */
export interface DirectoryMatch {
  /** What to send back as the share's `subject`. */
  subject: string;
  kind: "user" | "team";
  /** A person's name or a team's name. */
  label: string;
  /** A secondary line — email for a person, when the deployment shows emails. */
  detail?: string | null;
}

/**
 * People and teams whose name, username or email starts with `query`.
 *
 * People appear only after signing in to EDDI once — the directory is built
 * from sign-ins, not from the identity provider.
 */
export function searchDirectory(query: string, limit = 8): Promise<DirectoryMatch[]> {
  const params = new URLSearchParams({ q: query, limit: String(limit) });
  return api.get<DirectoryMatch[]>(`/workspaces/directory?${params.toString()}`);
}

/** Where a workspace setting's value comes from. */
export type SettingSource = "PINNED" | "STORED" | "DEFAULT";

export interface WorkspaceSetting {
  value?: string | null;
  source: SettingSource;
  /** The property that pins it — what to ask an operator for when it is pinned. */
  property: string;
}

/** The workspace settings in effect. Administrators only. */
export interface WorkspaceSettings {
  enforcing: boolean;
  groupsClaim: string;
  defaultSpace: WorkspaceSetting;
  legacyVisibility: WorkspaceSetting;
  updatedAt?: string | null;
  updatedBy?: string | null;
  warnings: string[];
}

export function getWorkspaceSettings(): Promise<WorkspaceSettings> {
  return api.get<WorkspaceSettings>("/workspaces/settings");
}

/** A null field unsets the stored value; a pinned one cannot be changed. */
export function updateWorkspaceSettings(update: {
  defaultSpace: string | null;
  legacyVisibility: "shared" | "admin-only" | null;
}): Promise<WorkspaceSettings> {
  return api.put<WorkspaceSettings>("/workspaces/settings", update);
}

/** Something about sharing that happened to the signed-in user. */
export interface WorkspaceNotification {
  id: string;
  /**
   * `UPDATE_AVAILABLE` is the deployment's own notice, not a share: `resourceName`
   * is the new version, `resourceUri` the release page, `actor` is `system` and
   * `level` is empty.
   */
  type: "SHARED_WITH_YOU" | "ACCESS_REQUESTED" | "UPDATE_AVAILABLE";
  resourceId: string;
  resourceUri?: string | null;
  resourceName?: string | null;
  /** The principal who shared, or who asked. */
  actor: string;
  actorLabel?: string | null;
  level: "USE" | "VIEW" | "EDIT" | "OWN";
  message?: string | null;
  createdAt: string;
  readAt?: string | null;
}

export function getNotifications(unreadOnly = false, limit = 30): Promise<WorkspaceNotification[]> {
  const params = new URLSearchParams({ unreadOnly: String(unreadOnly), limit: String(limit) });
  return api.get<WorkspaceNotification[]>(`/workspaces/notifications?${params.toString()}`);
}

export async function getUnreadNotificationCount(): Promise<number> {
  const result = await api.get<{ unread: number }>("/workspaces/notifications/count");
  return result?.unread ?? 0;
}

/** Marks the given notifications read, or all of the caller's when `ids` is omitted. */
export function markNotificationsRead(ids?: string[]): Promise<{ marked: number }> {
  return api.post<{ marked: number }>("/workspaces/notifications/read", ids ? { ids } : {});
}
