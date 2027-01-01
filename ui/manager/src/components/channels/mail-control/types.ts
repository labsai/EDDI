import type { ComponentType } from "react";
import type { LucideIcon } from "lucide-react";
import type { ChannelIntegrationConfiguration } from "@/lib/api/channels";

/** What the signed-in user may do in the Mail control tab. */
export interface MailControlAccess {
  /** Read the integration (every section shows its values). */
  canView: boolean;
  /** Change it: a section offers its controls only with this. */
  canEdit: boolean;
  /** Decide approvals (`eddi-admin` or `eddi-approver`): the waiting-for-a-human section. */
  isApprover: boolean;
}

/** What every section gets from the tab. */
export interface MailControlContext {
  integrationId: string;
  /**
   * The stored document at `version`. A section without a targeted endpoint of
   * its own builds its save from this (never from the page's draft), changing
   * only its own fields, and sends `version` as the version it expects.
   */
  config: ChannelIntegrationConfiguration;
  version: number;
  access: MailControlAccess;
  /**
   * Whether `access` is the answer: `loading` while it is still being asked,
   * `unknown` when it could not be determined (the descriptor failed to load or
   * is missing). Absent means known.
   */
  accessState?: "known" | "loading" | "unknown";
  /** Asks for the access again (`accessState: "unknown"`). */
  onRetryAccess?: () => void;
  /**
   * The page holds unsaved changes, or another section is being applied: no
   * section applies anything meanwhile.
   */
  disabled: boolean;
  /** Disabled only because a save is running or the version it wrote is still loading: nothing for the user to save first. */
  versionLoading?: boolean;
  /**
   * The section (to the tab) or the tab (to the page) holds an edit that is not
   * applied yet — what the unsaved-changes guard and the tab's marker read. `blocksSave`
   * (default: `dirty`) is false when nothing of it can be applied, only discarded.
   */
  onDirtyChange?: (dirty: boolean, blocksSave?: boolean) => void;
  /**
   * A section stored a new version, or learnt on a 409 which version is current:
   * the page moves to it and reseeds, so its next save cannot write old values back.
   */
  onChanged: (version: number) => void;
}

/**
 * One section of the Mail control tab — the extension point. Each section is
 * fed by its own REST endpoint and has an MCP equivalent for every control it
 * offers (`mcp`); `MAIL_CONTROL_SECTIONS` lists them in display order.
 */
export interface MailControlSection {
  /** Stable id: the section's DOM id and test id (`mail-control-section-<id>`). */
  id: string;
  /** i18n key and English default of the heading. */
  title: readonly [key: string, fallback: string];
  /** i18n key and English default of the one-line description. */
  description: readonly [key: string, fallback: string];
  icon: LucideIcon;
  /** The REST endpoints that feed it, as `METHOD /path` (documentation and tests only). */
  rest: { read: string; write?: string };
  /** The MCP tools that read it and change it — the parity the docs table lists. */
  mcp: { read: readonly string[]; write?: readonly string[] };
  /** Whether this user sees the section at all; absent: everyone who can view the integration. */
  visible?: (ctx: MailControlContext) => boolean;
  Component: ComponentType<{ ctx: MailControlContext }>;
}
