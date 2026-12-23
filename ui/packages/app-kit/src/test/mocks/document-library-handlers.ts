import { http, HttpResponse } from "msw";
import type {
  AddLibraryDocumentRequest,
  LibraryDocument,
  TeamLibraryLimits,
  TeamLibrarySettings,
} from "../../lib/api/document-library";

/**
 * The document library, shaped like the backend's `RestDocumentLibrary`: null
 * fields left out, refusals as `{error, code}`, one 404 for everything not
 * visible. Stateful; `resetDocumentLibraryMock()` restores the seed. The mock
 * person is a member of the two teams below and added every document whose
 * `contributedBy` is {@link MOCK_LIBRARY_ME}.
 */

export const MOCK_LIBRARY_ME = "Alice Example";

const DAY = 86_400_000;
const at = (days: number) => new Date(Date.now() + days * DAY).toISOString();

function seed(): LibraryDocument[] {
  return [
    {
      ref: "lib-annual",
      name: "mine/annual-report-2025",
      title: "Annual Report 2025",
      scope: "self",
      agentId: "agent1",
      mimeType: "application/pdf",
      sizeBytes: 2_516_582,
      pageCount: 84,
      processingState: "ready",
      savedAt: at(-20),
      lastAccessedAt: at(-2),
      expiresAt: at(363),
    },
    {
      ref: "lib-travel",
      name: "mine/travel-policy",
      title: "Travel policy",
      scope: "global",
      mimeType: "application/pdf",
      sizeBytes: 348_160,
      pageCount: 12,
      processingState: "running",
      savedAt: at(-1),
      lastAccessedAt: at(-1),
      expiresAt: at(364),
    },
    {
      ref: "lib-old-draft",
      name: "mine/old-draft",
      title: "Old draft",
      scope: "global",
      mimeType: "text/plain",
      sizeBytes: 4_096,
      processingState: "none",
      savedAt: at(-60),
      removedAt: at(-3),
      expiresAt: at(27),
    },
    {
      ref: "lib-handbook",
      name: "team:engineering/onboarding-handbook",
      title: "Onboarding handbook",
      scope: "team",
      team: "team:engineering",
      mimeType: "application/pdf",
      sizeBytes: 1_048_576,
      pageCount: 40,
      processingState: "partial",
      savedAt: at(-9),
      contributedBy: MOCK_LIBRARY_ME,
    },
    {
      ref: "lib-diagram",
      name: "team:engineering/network-diagram",
      title: "Network diagram",
      scope: "team",
      team: "team:engineering",
      mimeType: "image/png",
      sizeBytes: 734_003,
      processingState: "none",
      savedAt: at(-4),
      contributedBy: "Bob Builder",
    },
  ];
}

const OPERATOR: TeamLibraryLimits = {
  maxDocuments: 200,
  maxTotalBytes: 5_368_709_120,
  retentionDays: 0,
  allowExternalShare: false,
  maxConcurrentJobs: 2,
};

const TEAMS = new Set(["team:engineering", "team:sales"]);
let documents = seed();
/** Files saved from a chat: the chat no longer lists them. */
const savedFiles = new Set<string>();
const fileKey = (conversationId: unknown, storageRef: string) => `${String(conversationId)}\n${storageRef}`;
export const isSavedToLibrary = (conversationId: unknown, storageRef: string) => savedFiles.has(fileKey(conversationId, storageRef));
let settings = new Map<string, TeamLibrarySettings>();

export function resetDocumentLibraryMock() {
  documents = seed();
  savedFiles.clear();
  settings = new Map();
}

const refuse = (status: number, code: string, error: string) => HttpResponse.json({ error, code }, { status });
const notFound = () => refuse(404, "NOT_FOUND", "Not found.");

const teamOf = (request: Request) => new URL(request.url).searchParams.get("team") || null;

function find(ref: unknown, team: string | null): LibraryDocument | undefined {
  return documents.find((d) => d.ref === ref && (team ? d.team === team : d.scope !== "team"));
}

function replace(doc: LibraryDocument): LibraryDocument {
  documents = documents.map((d) => (d.ref === doc.ref ? doc : d));
  return doc;
}

/** `TeamLibraryLimits.tightenedBy`. */
function effective(own: TeamLibrarySettings): TeamLibraryLimits {
  return {
    maxDocuments: own.maxDocuments ?? OPERATOR.maxDocuments,
    maxTotalBytes: own.maxTotalBytes ?? OPERATOR.maxTotalBytes,
    retentionDays: own.retentionDays ?? OPERATOR.retentionDays,
    allowExternalShare: OPERATOR.allowExternalShare && own.allowExternalShare,
    maxConcurrentJobs: own.maxConcurrentJobs ?? OPERATOR.maxConcurrentJobs,
  };
}

function settingsView(spaceId: string) {
  const own = settings.get(spaceId) ?? { spaceId, allowExternalShare: false };
  return { settings: own, effective: effective(own), operatorMaximum: OPERATOR };
}

/** `:spaceId+` arrives as a list of path segments (a nested group has several). */
function spaceOf(param: string | readonly string[] | undefined): string {
  // MSW has already decoded each segment.
  return (Array.isArray(param) ? param : [param ?? ""]).join("/");
}

export const documentLibraryHandlers = [
  http.get("*/documentlibrary/documents", ({ request }) => {
    const params = new URL(request.url).searchParams;
    const team = params.get("team") || null;
    if (team && !TEAMS.has(team)) return notFound();
    const q = (params.get("query") ?? "").trim().toLowerCase();
    const scope = params.get("scope");
    const offset = Math.max(0, Number(params.get("offset") ?? 0));
    const limit = Number(params.get("limit") ?? 50) || 50;
    const matched = documents.filter(
      (d) =>
        (team ? d.team === team : d.scope !== "team") &&
        (!scope || d.scope === scope) &&
        (params.get("includeRemoved") === "true" || !d.removedAt) &&
        (!q || d.title.toLowerCase().includes(q) || d.name.toLowerCase().includes(q)),
    );
    return HttpResponse.json({
      items: matched.slice(offset, offset + limit),
      offset,
      limit,
      total: matched.length,
      truncated: false,
    });
  }),

  http.post("*/documentlibrary/documents", async ({ request }) => {
    const body = (await request.json()) as Partial<AddLibraryDocumentRequest>;
    if (!body.conversationId || !body.storageRef) {
      return refuse(400, "MISSING_FIELD", "conversationId and storageRef are required.");
    }
    if (body.team && !TEAMS.has(body.team)) return notFound();
    if (documents.some((d) => d.ref === body.storageRef)) return notFound();
    const title = body.title?.trim() || "document.pdf";
    const slug = title.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-|-$/g, "");
    const doc: LibraryDocument = {
      ref: body.storageRef,
      name: body.team ? `${body.team}/${slug}` : `mine/${slug}`,
      title,
      scope: body.team ? "team" : (body.scope ?? "self"),
      ...(body.team ? { team: body.team, contributedBy: MOCK_LIBRARY_ME } : {}),
      ...(!body.team && body.scope !== "global" ? { agentId: "agent1" } : {}),
      mimeType: "application/pdf",
      sizeBytes: 102_400,
      processingState: "queued",
      savedAt: at(0),
    };
    documents = [doc, ...documents];
    savedFiles.add(fileKey(body.conversationId, body.storageRef));
    return HttpResponse.json(doc, { status: 201, headers: { Location: `/documentlibrary/documents/${doc.ref}` } });
  }),

  http.get("*/documentlibrary/documents/:ref", ({ params, request }) => {
    const doc = find(params.ref, teamOf(request));
    return doc ? HttpResponse.json(doc) : notFound();
  }),

  http.delete("*/documentlibrary/documents/:ref", ({ params, request }) => {
    const doc = find(params.ref, teamOf(request));
    if (!doc || (doc.team && doc.contributedBy !== MOCK_LIBRARY_ME)) return notFound();
    return HttpResponse.json(replace({ ...doc, removedAt: doc.removedAt ?? at(0), expiresAt: at(30) }));
  }),

  http.post("*/documentlibrary/documents/:ref/restore", ({ params, request }) => {
    const doc = find(params.ref, teamOf(request));
    if (!doc) return notFound();
    const rest = { ...doc };
    delete rest.removedAt;
    delete rest.expiresAt;
    return HttpResponse.json(replace(rest));
  }),

  http.put("*/documentlibrary/documents/:ref/space", async ({ params, request }) => {
    const from = teamOf(request);
    if (!from) return refuse(400, "TEAM_REQUIRED", "Only a team document moves between teams: name its team, team=<space>.");
    const { team: to } = (await request.json()) as { team?: string };
    if (!to) return refuse(400, "MISSING_FIELD", "team is required: the team the document moves to.");
    const doc = find(params.ref, from);
    if (!doc || doc.contributedBy !== MOCK_LIBRARY_ME || !TEAMS.has(to)) return notFound();
    if (to === from) return refuse(400, "SAME_TEAM", "The document is in that team already.");
    if (doc.removedAt) return refuse(409, "REMOVED", "Restore the document before moving it.");
    return HttpResponse.json(replace({ ...doc, team: to, name: `${to}/${doc.name.slice(doc.name.lastIndexOf("/") + 1)}` }));
  }),

  http.get("*/documentlibrary/documents/:ref/content", ({ params, request }) => {
    const doc = find(params.ref, teamOf(request));
    if (!doc || doc.removedAt) return notFound();
    return new HttpResponse("mock document", {
      headers: {
        "Content-Type": doc.mimeType ?? "application/octet-stream",
        "Content-Disposition": `attachment; filename="document"; filename*=UTF-8''${encodeURIComponent(doc.title)}`,
      },
    });
  }),

  http.get("*/documentlibrary/teams/:spaceId+/settings", ({ params }) =>
    HttpResponse.json(settingsView(spaceOf(params.spaceId))),
  ),

  http.put("*/documentlibrary/teams/:spaceId+/settings", async ({ params, request }) => {
    const spaceId = spaceOf(params.spaceId);
    const body = (await request.json()) as TeamLibrarySettings;
    if (body.spaceId && body.spaceId !== spaceId) return refuse(400, "OTHER_TEAM", "The body names another team than the path.");
    for (const field of ["maxDocuments", "maxTotalBytes", "retentionDays", "maxConcurrentJobs"] as const) {
      const value = body[field];
      if (value == null) continue;
      const max = OPERATOR[field];
      if (value < 1 || (max > 0 && value > max)) {
        return refuse(400, "INVALID_SETTINGS", `${field} must be between 1 and ${max > 0 ? max : "any number"}.`);
      }
    }
    settings.set(spaceId, { ...body, spaceId });
    return HttpResponse.json(settingsView(spaceId));
  }),
];
