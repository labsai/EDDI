import { beforeEach, describe, expect, it } from "vitest";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { resetDocumentLibraryMock } from "@eddi/app-kit/test/mocks/document-library-handlers";
import {
  addLibraryDocument,
  fileNameFromDisposition,
  getTeamLibrarySettings,
  libraryErrorCode,
  listLibraryDocuments,
  listRemovedDocuments,
  moveLibraryDocument,
  teamLabel,
  updateTeamLibrarySettings,
} from "@eddi/app-kit/lib/api/document-library";

describe("document library API", () => {
  beforeEach(() => resetDocumentLibraryMock());

  it("reads the download name from filename* first", () => {
    expect(fileNameFromDisposition(`attachment; filename="J_rgen.pdf"; filename*=UTF-8''J%C3%BCrgen.pdf`)).toBe("Jürgen.pdf");
    expect(fileNameFromDisposition(`attachment; filename="a.pdf"; filename*=UTF-8''%E0%A4%A`)).toBe("a.pdf");
    expect(fileNameFromDisposition(null)).toBeNull();
  });

  it("reads the refusal code of an {error, code} body", async () => {
    const failure = await addLibraryDocument({ conversationId: "", storageRef: "" }).catch((e: unknown) => e);
    expect(libraryErrorCode(failure)).toBe("MISSING_FIELD");
    expect(libraryErrorCode(new Error("x"))).toBeNull();
  });

  it("sends either a team or a scope, never both", async () => {
    const seen: string[] = [];
    server.use(
      http.get("*/documentlibrary/documents", ({ request }) => {
        seen.push(new URL(request.url).search);
        return HttpResponse.json({ items: [], offset: 0, limit: 50, total: 0, truncated: false });
      }),
    );
    await listLibraryDocuments({ team: "team:engineering", scope: "self", query: " plan " });
    await listLibraryDocuments({ team: null, scope: "global" });
    expect(seen).toEqual(["?offset=0&limit=50&team=team%3Aengineering&query=plan", "?offset=0&limit=50&scope=global"]);
  });

  it("collects the removed documents over every page", async () => {
    const all = Array.from({ length: 450 }, (_, i) => ({
      ref: `d${i}`,
      name: `mine/d${i}`,
      title: `D${i}`,
      scope: "global",
      sizeBytes: 1,
      ...(i % 200 === 199 || i === 449 ? { removedAt: "2026-12-01T00:00:00Z" } : {}),
    }));
    server.use(
      http.get("*/documentlibrary/documents", ({ request }) => {
        const p = new URL(request.url).searchParams;
        const offset = Number(p.get("offset"));
        const limit = Number(p.get("limit"));
        return HttpResponse.json({ items: all.slice(offset, offset + limit), offset, limit, total: 450, truncated: false });
      }),
    );
    const page = await listRemovedDocuments({ team: null });
    expect(page.items.map((d) => d.ref)).toEqual(["d199", "d399", "d449"]);
  });

  it("names the team it moves from in the query and the target in the body", async () => {
    const moved = await moveLibraryDocument("lib-handbook", "team:engineering", "team:sales");
    expect(moved).toMatchObject({ team: "team:sales", name: "team:sales/onboarding-handbook" });
  });

  it("answers the settings of a team whose id holds escapes, and takes them back", async () => {
    const view = await getTeamLibrarySettings("team:eng/back%7Cend");
    expect(view.settings.spaceId).toBe("team:eng/back%7Cend");
    await expect(updateTeamLibrarySettings("team:eng/back%7Cend", view.settings)).resolves.toBeDefined();
  });

  it("addresses a nested group's settings with its slashes and its escapes", async () => {
    let path = "";
    server.use(
      http.get("*/documentlibrary/teams/:spaceId+/settings", ({ request }) => {
        path = new URL(request.url).pathname;
        return HttpResponse.json({});
      }),
    );
    await getTeamLibrarySettings("team:eng/back%7Cend");
    expect(path).toBe("/documentlibrary/teams/team%3Aeng/back%257Cend/settings");
    expect(teamLabel("team:eng/back%7Cend")).toBe("eng/back|end");
  });
});
