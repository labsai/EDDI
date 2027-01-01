import type { TFunction } from "i18next";
import { getResourceType } from "@eddi/app-kit/lib/api/resources";
import {
  LayoutDashboard,
  Bot,
  Boxes,
  Workflow,
  MessagesSquare,
  MessageCircle,
  FileCode,
  CalendarClock,
  Link2,
  Link2Off,
  ScrollText,
  KeyRound,
  ShieldCheck,
  SlidersHorizontal,
  Coins,
  Building2,
  LibraryBig,
  Zap,
  Users,
  Cable,
  Variable,
  Sparkles,
  ArrowUpCircle,
  Plug,
  Blocks,
  Radio,
  Network,
  Hand,
  HeartPulse,
  ScanEye,
  UserRoundSearch,
  ArrowRightLeft,
  ShieldUser,
  Briefcase,
  Palette,
  MessageSquareHeart,
  BellRing,
  type LucideIcon,
} from "lucide-react";

/**
 * The single source of truth for what a Manager route is CALLED.
 *
 * The breadcrumb, the document title, the command palette's page list and the
 * sidebar used to keep four separate copies of this table, and they drifted:
 * `/manage/groups/wizard` crumbed as "Agent Wizard", and nine sections showed
 * their raw lowercase path segment in the breadcrumb while the document title
 * (which had been fixed) said the right thing. Add a page here, once.
 */

// ── Navigation entries (sidebar + command palette) ───────────────────

export interface PageEntry {
  path: string;
  icon: LucideIcon;
  labelKey: string;
  /** English fallback, used when the key is missing from a locale bundle. */
  fallback: string;
  /** Old or colloquial names, so the command palette still finds the page. */
  keywords?: readonly string[];
  /** The former page name, translated, searched like a keyword. */
  formerName?: LabelRef;
  /** Label in the tab strip, when it differs from the page's name. */
  tabLabel?: LabelRef;
  /** Detail route segments under /manage (e.g. "agentview") that belong to this page. */
  detailRoutes?: readonly string[];
}

/** A sidebar entry: one page, or a set of sibling pages shown as tabs. */
export interface NavItem extends PageEntry {
  /** Stable id (badges and tests key on it: a link can differ per role). */
  id: string;
  /** Sibling routes drawn as a strip above the page. `path` is the first one. */
  tabs?: readonly PageEntry[];
}

export interface NavSection {
  /** Stable id — persisted collapse state is keyed by this, never by position. */
  id: string;
  labelKey: string;
  items: readonly NavItem[];
}

type LabelRef = readonly [key: string, fallback: string];

function single(id: string, page: PageEntry): NavItem {
  return { id, ...page };
}

function tabbed(
  id: string,
  icon: LucideIcon,
  labelKey: string,
  fallback: string,
  tabs: readonly [PageEntry, ...PageEntry[]],
): NavItem {
  return { id, path: tabs[0].path, icon, labelKey, fallback, tabs };
}

export const NAV_SECTIONS: readonly NavSection[] = [
  {
    id: "home",
    labelKey: "nav.sectionCore",
    items: [
      single("dashboard", { path: "/manage", icon: LayoutDashboard, labelKey: "nav.dashboard", fallback: "Dashboard" }),
      single("operator", { path: "/manage/operator", icon: Sparkles, labelKey: "nav.operator", fallback: "Platform Operator" }),
    ],
  },
  {
    id: "build",
    labelKey: "nav.sectionBuild",
    items: [
      tabbed("agents", Bot, "nav.agents", "Agents", [
        { path: "/manage/agents", icon: Bot, labelKey: "nav.agents", fallback: "Agents", detailRoutes: ["agentview"] },
        { path: "/manage/capabilities", icon: Blocks, labelKey: "nav.capabilities", fallback: "Capabilities" },
      ]),
      single("teams", {
        path: "/manage/groups",
        icon: Users,
        labelKey: "nav.groups",
        fallback: "Agent teams",
        keywords: ["Groups", "Task Force", "Board", "multi-agent"],
        formerName: ["nav.former.groups", "Groups"],
      }),
      tabbed("building-blocks", Boxes, "nav.buildingBlocks", "Building blocks", [
        {
          path: "/manage/workflows",
          icon: Workflow,
          labelKey: "nav.packages",
          fallback: "Workflows",
          keywords: ["Building blocks", "packages"],
          detailRoutes: ["workflowview"],
        },
        {
          path: "/manage/resources",
          icon: FileCode,
          labelKey: "nav.resources",
          fallback: "Resources",
          keywords: ["Building blocks", "extensions"],
        },
      ]),
      single("chat", {
        path: "/manage/chat",
        icon: MessageCircle,
        labelKey: "nav.chat",
        fallback: "Test chat",
        keywords: ["Chat"],
        formerName: ["nav.former.chat", "Chat"],
      }),
    ],
  },
  {
    id: "connect",
    labelKey: "nav.sectionConnect",
    items: [
      single("channels", { path: "/manage/channels", icon: Cable, labelKey: "nav.channels", fallback: "Channels" }),
      // Shown to everybody who may read it: an editor sees the list read-only
      // and the page explains a 403, which beats an entry that silently is not there.
      single("connections", { path: "/manage/connections", icon: Plug, labelKey: "nav.connections", fallback: "Connections" }),
      single("triggers", {
        path: "/manage/triggers",
        icon: Zap,
        labelKey: "nav.triggers",
        fallback: "Intent routing",
        keywords: ["Triggers", "Agent triggers"],
        formerName: ["nav.former.triggers", "Triggers"],
      }),
      single("schedules", { path: "/manage/schedules", icon: CalendarClock, labelKey: "nav.schedules", fallback: "Schedules" }),
    ],
  },
  {
    id: "monitor",
    labelKey: "nav.sectionMonitor",
    items: [
      tabbed("conversations", MessagesSquare, "nav.conversations", "Conversations", [
        {
          path: "/manage/conversations",
          icon: MessagesSquare,
          labelKey: "nav.conversations",
          fallback: "Conversations",
          tabLabel: ["nav.allConversations", "All conversations"],
          detailRoutes: ["conversationview"],
        },
        {
          path: "/manage/conversations/monitoring",
          icon: Radio,
          labelKey: "nav.activeConversations",
          fallback: "Active conversations",
          keywords: ["Conversation Monitoring"],
        },
      ]),
      tabbed("approvals", Hand, "nav.approvals", "Approvals", [
        { path: "/manage/approvals", icon: Hand, labelKey: "nav.approvals", fallback: "Approvals" },
        { path: "/manage/oversight", icon: ScanEye, labelKey: "oversight.nav", fallback: "Oversight" },
      ]),
      single("health", { path: "/manage/health", icon: HeartPulse, labelKey: "nav.health", fallback: "Agent health" }),
      single("feedback", { path: "/manage/feedback", icon: MessageSquareHeart, labelKey: "nav.feedback", fallback: "Feedback" }),
      single("alerts", { path: "/manage/alerts", icon: BellRing, labelKey: "nav.alerts", fallback: "Alerts" }),
    ],
  },
  {
    id: "access",
    labelKey: "nav.sectionAccess",
    items: [
      single("workspaces", { path: "/manage/workspaces", icon: Building2, labelKey: "nav.workspaces", fallback: "Workspaces" }),
      single("secrets", { path: "/manage/secrets", icon: KeyRound, labelKey: "nav.secrets", fallback: "Secrets" }),
      single("variables", { path: "/manage/variables", icon: Variable, labelKey: "nav.variables", fallback: "Variables" }),
      single("documents", {
        path: "/manage/team-libraries",
        icon: LibraryBig,
        labelKey: "teamLibraries.nav",
        fallback: "Shared documents",
        keywords: ["Team libraries"],
        formerName: ["nav.former.teamLibraries", "Team libraries"],
      }),
      tabbed("user-data", ShieldUser, "nav.userDataPrivacy", "User data & privacy", [
        {
          path: "/manage/userdata",
          icon: UserRoundSearch,
          labelKey: "nav.userData",
          fallback: "User data",
          keywords: ["User data & privacy", "memories", "properties"],
        },
        {
          path: "/manage/gdpr",
          icon: ShieldUser,
          labelKey: "nav.gdpr",
          fallback: "Privacy",
          keywords: ["GDPR", "User data & privacy", "erasure", "data protection"],
        },
      ]),
    ],
  },
  {
    id: "system",
    labelKey: "nav.sectionAdmin",
    items: [
      single("cluster", {
        path: "/manage/coordinator",
        icon: Network,
        labelKey: "nav.coordinator",
        fallback: "Cluster",
        keywords: ["Coordinator", "dead letters", "NATS"],
      }),
      single("logs", { path: "/manage/logs", icon: ScrollText, labelKey: "nav.logs", fallback: "Logs" }),
      single("audit", { path: "/manage/audit", icon: ShieldCheck, labelKey: "nav.audit", fallback: "Audit trail" }),
      tabbed("usage", Coins, "nav.usageCosts", "Usage & costs", [
        {
          path: "/manage/quotas",
          icon: SlidersHorizontal,
          labelKey: "nav.quotas",
          fallback: "Quotas",
          keywords: ["Usage & costs", "Tenant Quotas", "budget"],
        },
        {
          path: "/manage/model-prices",
          icon: Coins,
          labelKey: "modelPrices.nav",
          fallback: "Model prices",
          keywords: ["Usage & costs", "pricing", "cost"],
        },
      ]),
      single("sync", {
        path: "/manage/sync",
        icon: ArrowRightLeft,
        labelKey: "nav.sync",
        fallback: "Sync agents",
        keywords: ["Sync", "Agent Sync"],
        formerName: ["nav.former.sync", "Sync"],
      }),
      single("orphans", {
        path: "/manage/orphans",
        icon: Link2Off,
        labelKey: "nav.orphans",
        fallback: "Unused resources",
        keywords: ["Orphans", "Orphan detection"],
        formerName: ["nav.former.orphans", "Orphans"],
      }),
      // eddi-admin only (lib/roles.ts), so it is hidden from everyone else.
      single("branding", { path: "/manage/branding", icon: Palette, labelKey: "nav.branding", fallback: "Branding" }),
      single("updates", { path: "/manage/updates", icon: ArrowUpCircle, labelKey: "nav.updates", fallback: "Updates" }),
    ],
  },
];

/** The pages behind a sidebar entry. */
export function pagesOf(item: NavItem): readonly PageEntry[] {
  return item.tabs ?? [item];
}

/**
 * Pages worth jumping to that the sidebar does not list: the per-user
 * linked-accounts page (reached from the user menu), the wizards and the
 * Workforce app.
 */
const EXTRA_PAGES: readonly PageEntry[] = [
  { path: "/manage/linked-accounts", icon: Link2, labelKey: "pages.linkedAccounts.title", fallback: "Linked accounts" },
  { path: "/manage/agents/wizard", icon: Bot, labelKey: "wizard.title", fallback: "New agent", keywords: ["Agent Wizard"] },
  { path: "/manage/groups/wizard", icon: Users, labelKey: "groupWizard.title", fallback: "New agent team", keywords: ["Group Setup Wizard"] },
  { path: "/manage/groups/templates", icon: Users, labelKey: "groupTemplates.title", fallback: "Team templates", keywords: ["Group Templates"] },
  { path: "/workforce", icon: Briefcase, labelKey: "nav.workforce", fallback: "Workforce" },
];

/** Every navigable page, nav order first. The command palette lists these. */
export const ALL_PAGES: readonly PageEntry[] = [
  ...NAV_SECTIONS.flatMap((s) => s.items.flatMap(pagesOf)),
  ...EXTRA_PAGES,
];

export function pageLabel(t: TFunction, entry: Pick<PageEntry, "labelKey" | "fallback">): string {
  return t(entry.labelKey, { defaultValue: entry.fallback });
}

/** The label of a page inside its tab strip. */
export function tabLabel(t: TFunction, page: PageEntry): string {
  return page.tabLabel ? t(page.tabLabel[0], { defaultValue: page.tabLabel[1] }) : pageLabel(t, page);
}

/** Lower-cased, without a trailing or doubled slash, as the router matches. */
export function normalizePath(pathname: string): string {
  const bare = pathname.toLowerCase().replace(/\/{2,}/g, "/");
  return bare.length > 1 ? bare.replace(/\/+$/, "") : bare;
}

/** How specifically `page` claims `pathname` (matched prefix length), 0 if not at all. */
function claim(page: PageEntry, pathname: string): number {
  const details = (page.detailRoutes ?? []).map((segment) => ["/manage", segment].join("/"));
  return [page.path, ...details].reduce((best, route) => {
    // The dashboard is `/manage` itself, never the prefix of everything else.
    const hit = pathname === route || (route !== "/manage" && pathname.startsWith(`${route}/`));
    return hit ? Math.max(best, route.length) : best;
  }, 0);
}

/** The sidebar entry and page a path belongs to, detail routes included. */
export function navMatch(pathname: string): { item: NavItem; page: PageEntry } | null {
  const path = normalizePath(pathname);
  let best: { item: NavItem; page: PageEntry } | null = null;
  let length = 0;
  for (const section of NAV_SECTIONS) {
    for (const item of section.items) {
      for (const page of pagesOf(item)) {
        const n = claim(page, path);
        if (n > length) {
          length = n;
          best = { item, page };
        }
      }
    }
  }
  return best;
}

// ── Segment labels (breadcrumb + document title) ─────────────────────

/** Label for a path segment on its own — `/manage/<segment>`. */
const SEGMENT_LABELS: Record<string, LabelRef> = {
  agents: ["nav.agents", "Agents"],
  workflows: ["nav.packages", "Workflows"],
  conversations: ["nav.conversations", "Conversations"],
  chat: ["nav.chat", "Test chat"],
  resources: ["nav.resources", "Resources"],
  groups: ["nav.groups", "Agent teams"],
  coordinator: ["nav.coordinator", "Cluster"],
  schedules: ["nav.schedules", "Schedules"],
  logs: ["nav.logs", "Logs"],
  orphans: ["nav.orphans", "Unused resources"],
  secrets: ["nav.secrets", "Secrets"],
  audit: ["nav.audit", "Audit trail"],
  quotas: ["nav.quotas", "Quotas"],
  "model-prices": ["modelPrices.nav", "Model prices"],
  "team-libraries": ["teamLibraries.nav", "Shared documents"],
  userdata: ["nav.userData", "User data"],
  triggers: ["nav.triggers", "Intent routing"],
  capabilities: ["nav.capabilities", "Capabilities"],
  sync: ["nav.sync", "Sync agents"],
  gdpr: ["nav.gdpr", "Privacy"],
  branding: ["nav.branding", "Branding"],
  connections: ["nav.connections", "Connections"],
  "linked-accounts": ["pages.linkedAccounts.title", "Linked accounts"],
  updates: ["nav.updates", "Updates"],
  operator: ["nav.operator", "Platform Operator"],
  channels: ["nav.channels", "Channels"],
  approvals: ["nav.approvals", "Approvals"],
  oversight: ["oversight.nav", "Oversight"],
  feedback: ["nav.feedback", "Feedback"],
  alerts: ["nav.alerts", "Alerts"],
  health: ["nav.health", "Agent health"],
  variables: ["nav.variables", "Variables"],
  workspaces: ["nav.workspaces", "Workspaces"],
  memories: ["nav.memories", "User Memory"],
  properties: ["nav.properties", "Properties"],
  "user-conversations": ["nav.userConversations", "User Conversations"],
  studio: ["nav.studio", "Studio"],
  // Not under /manage, so it arrives as the first segment verbatim.
  workforce: ["nav.workforce", "Workforce"],
};

/**
 * Labels that depend on the section they sit in: "wizard" is the new-agent page
 * under /agents and the new-team page under /groups. Keyed `section/segment`.
 */
const CONTEXT_LABELS: Record<string, LabelRef> = {
  "agents/wizard": ["wizard.title", "New agent"],
  "groups/wizard": ["groupWizard.title", "New agent team"],
  "groups/templates": ["groupTemplates.title", "Team templates"],
  "conversations/monitoring": ["nav.activeConversations", "Active conversations"],
  "workforce/new": ["workforceWizard.title", "New Team"],
  "workforce/analytics": ["nav.analytics", "Analytics"],
  "workforce/chat": ["nav.chat", "Test chat"],
  "workforce/settings": ["common.settings", "Settings"],
  "workforce/history": ["common.history", "History"],
};

const WORKSPACE_LABEL: LabelRef = ["groupWorkspace.title", "Backlog & schedule"];

/**
 * `agentview`/`workflowview`/`conversationview` are detail routes whose segment is
 * the singular of their section, and `<section>` is where their list lives.
 */
const DETAIL_VIEW_SECTIONS: Record<string, string> = {
  agentview: "agents",
  workflowview: "workflows",
  conversationview: "conversations",
  agentstore: "agents",
};

/** Section → the list route a detail crumb links back to. */
export const LIST_ROUTE_FOR_SEGMENT: Record<string, string> = {
  agentview: "/manage/agents",
  workflowview: "/manage/workflows",
  conversationview: "/manage/conversations",
};

/** What a detail route points at, for looking its name up. */
export type EntityKind = "agent" | "team" | "workflow" | "resource" | "channel" | "connection" | "conversation";

export interface RouteEntity {
  kind: EntityKind;
  id: string;
  /** Resource type slug, for `kind: "resource"`. */
  type?: string;
}

const ID_LIKE = /^[a-f0-9]{24}$/;
/** Sibling pages of `/groups/:id` that look like an id. */
const GROUP_SUBPAGES = new Set(["wizard", "templates"]);

function resolve(t: TFunction, ref: LabelRef): string {
  return t(ref[0], { defaultValue: ref[1] });
}

/** Map a raw first segment onto the section whose label it takes, or itself. */
function resolveSection(raw: string): string {
  const mapped = DETAIL_VIEW_SECTIONS[raw];
  if (mapped) return mapped;
  if (SEGMENT_LABELS[raw]) return raw;
  const stripped = raw.replace(/view$/, "");
  return SEGMENT_LABELS[stripped] ? stripped : raw;
}

/** Whether the first path segment names a section this registry knows. */
export function isKnownSection(rawFirstSegment: string): boolean {
  return SEGMENT_LABELS[resolveSection(rawFirstSegment)] !== undefined;
}

/** The path split into segments with a leading `/manage` removed. */
export function routeSegments(pathname: string): string[] {
  return pathname
    .replace(/^\/manage\/?/, "")
    .split("/")
    .filter(Boolean);
}

function decode(segment: string): string {
  try {
    return decodeURIComponent(segment);
  } catch {
    return segment;
  }
}

/** The entity a detail path points at, and which segment holds its id. */
function entityAt(segments: string[]): (RouteEntity & { index: number }) | null {
  const [first, second, third] = segments;
  if (!first || !second) return null;
  const at = (kind: EntityKind, index = 1, type?: string) => ({
    kind,
    id: decode(segments[index]!),
    index,
    ...(type ? { type } : {}),
  });
  if (first === "agentview") return at("agent");
  if (first === "workflowview") return at("workflow");
  if (first === "conversationview") return at("conversation");
  if (first === "groups") return GROUP_SUBPAGES.has(second) ? null : at("team");
  if (first === "channels") return at("channel");
  if (first === "connections") return at("connection");
  if (first === "resources" && third) return at("resource", 2, second);
  return null;
}

export function entityFromPath(pathname: string): RouteEntity | null {
  const found = entityAt(routeSegments(pathname));
  if (!found) return null;
  const { kind, id, type } = found;
  return { kind, id, type };
}

/** An id as a crumb: enough to tell two apart, never the whole thing. */
function shortId(id: string): string {
  return id.length > 8 ? `${id.substring(0, 8)}…` : id;
}

/** The translated name of the resource type in `/resources/:type`. */
function resourceTypeName(t: TFunction, slug: string): string | undefined {
  const type = getResourceType(slug);
  return type ? t(`${type.labelKey}.name`) : undefined;
}

function labelAt(t: TFunction, segments: string[], idx: number): string {
  const segment = segments[idx]!;
  if (segments[0] === "resources" && idx === 1) {
    const typeName = resourceTypeName(t, segment);
    if (typeName) return typeName;
  }
  if (segments[0] === "groups" && idx === 2 && segment === "workspace") return resolve(t, WORKSPACE_LABEL);
  const parent = idx > 0 ? resolveSection(segments[idx - 1]!) : undefined;
  const contextual = parent ? CONTEXT_LABELS[`${parent}/${segment}`] : undefined;
  if (contextual) return resolve(t, contextual);
  const own = SEGMENT_LABELS[resolveSection(segment)];
  if (own) return resolve(t, own);
  return ID_LIKE.test(segment) ? shortId(segment) : segment;
}

export interface Crumb {
  label: string;
  to: string;
}

/**
 * Breadcrumb trail for a `/manage/...` path. `entityName` replaces the id crumb
 * of a detail route when known; until then the crumb is a short form of the id.
 */
export function buildCrumbs(t: TFunction, pathname: string, entityName?: string): Crumb[] {
  const segments = routeSegments(pathname);
  const entity = entityAt(segments);
  const crumbs: Crumb[] = [{ label: t("nav.dashboard", { defaultValue: "Dashboard" }), to: "/manage" }];
  let currentPath = "/manage";
  segments.forEach((segment, idx) => {
    currentPath += `/${segment}`;
    const label =
      entity && idx === entity.index ? (entityName ?? shortId(entity.id)) : labelAt(t, segments, idx);
    crumbs.push({ label, to: LIST_ROUTE_FOR_SEGMENT[segment] ?? currentPath });
  });
  return crumbs;
}

/**
 * Label for the page at `pathname`, for the document title. A detail route is
 * titled by its entity's name once known, else by its section; a literal
 * sub-page (wizard, templates, …) gets its own.
 */
export function pageTitleLabel(t: TFunction, pathname: string, entityName?: string): string {
  const segments = routeSegments(pathname);
  if (segments.length === 0) return t("nav.dashboard", { defaultValue: "Dashboard" });
  const raw = segments[0]!;
  const section = resolveSection(raw);
  // A path that matches no route renders the NotFound page; say so.
  if (!isKnownSection(raw)) return t("notFound.title", { defaultValue: "Page not found" });
  const last = segments[segments.length - 1]!;
  if (raw === "groups" && segments.length === 3 && last === "workspace") return resolve(t, WORKSPACE_LABEL);
  const entity = entityAt(segments);
  if (entity && entityName && segments.length === entity.index + 1) return entityName;
  if (raw === "resources" && segments.length > 1) {
    const typeName = resourceTypeName(t, segments[1]!);
    if (typeName) return typeName;
  }
  const contextual = last === raw ? undefined : CONTEXT_LABELS[`${section}/${last}`];
  if (contextual) return resolve(t, contextual);
  return resolve(t, SEGMENT_LABELS[section]!);
}
