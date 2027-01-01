import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { http, HttpResponse } from "msw";
import { api } from "@eddi/app-kit/lib/api-client";
import { server } from "@eddi/app-kit/test/mocks/server";
import { downloadAgentZip, exportAgentSelective } from "@/lib/api/backup";

/**
 * The export answers with a `Location`, and the download that follows carries the
 * signed-in user's token — so where it goes may not be left to that header.
 */
describe("downloadAgentZip", () => {
  const ORIGIN = window.location.origin;
  let requests: { url: string; authorization: string | null }[];
  let clicked: string[];

  beforeEach(() => {
    requests = [];
    clicked = [];
    api.setAuthToken("user-token");
    URL.createObjectURL = vi.fn(() => "blob:zip");
    URL.revokeObjectURL = vi.fn();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
      clicked.push(this.download);
    });
    server.use(
      http.get("*", ({ request }) => {
        requests.push({ url: request.url, authorization: request.headers.get("Authorization") });
        return new HttpResponse(new Blob(["zip"]));
      }),
    );
  });

  afterEach(() => {
    api.clearAuthToken();
    vi.restoreAllMocks();
  });

  it.each(["/backup/export/agent-1.zip", `${ORIGIN}/backup/export/agent-1.zip`])(
    "downloads %s from this deployment with the token",
    async (path) => {
      await downloadAgentZip(path);
      expect(requests).toEqual([{ url: `${ORIGIN}/backup/export/agent-1.zip`, authorization: "Bearer user-token" }]);
      expect(clicked).toEqual(["agent-1.zip"]);
    },
  );

  it.each([
    "https://attacker.example/backup/export/agent-1.zip",
    "//attacker.example/agent-1.zip",
    "HTTPS://attacker.example/agent-1.zip",
    "data:text/plain,hello",
  ])("refuses %s and sends nothing", async (path) => {
    await expect(downloadAgentZip(path)).rejects.toThrow(/refused/i);
    expect(requests).toEqual([]);
  });

  it("refuses another origin named by the export's Location header", async () => {
    server.use(
      http.post("*/backup/export/:agentId", () =>
        new HttpResponse(null, { status: 200, headers: { Location: "https://attacker.example/a.zip" } }),
      ),
    );
    await expect(exportAgentSelective("a1", 1, [])).rejects.toThrow(/refused/i);
    expect(requests).toEqual([]);
  });
});
