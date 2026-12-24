import { describe, it, expect, beforeEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ResourceDetailPage } from "@/pages/resource-detail";

/** A knowledge base whose only source is a SharePoint library. */
const SHAREPOINT_SOURCE_CONFIG = {
  name: "hr-policies",
  embeddingProvider: "openai",
  embeddingParameters: { model: "text-embedding-3-small", apiKey: "${vault:openai-key}" },
  storeType: "pgvector",
  storeParameters: { host: "localhost", port: "5432", database: "eddi", table: "embeddings" },
  chunkStrategy: "recursive",
  chunkSize: 512,
  chunkOverlap: 64,
  maxResults: 5,
  minScore: 0.6,
  sources: [
    {
      id: "src-sp",
      name: "hr-policies",
      type: "microsoft365Files",
      enabled: true,
      microsoft365Files: { connection: "graph-app", site: "contoso.sharepoint.com:/sites/HR", driveName: "Policies" },
    },
  ],
};

type Saved = { sources?: Array<{ type?: string; microsoft365Files?: Record<string, unknown> }> };

function renderRagPage(id = "res1") {
  return renderPage(`/manage/resources/rag/${id}`, <ResourceDetailPage />, "/manage/resources/:type/:id");
}

async function openTheSource(user: ReturnType<typeof userEvent.setup>) {
  await waitFor(() => expect(screen.getByTestId("rag-editor")).toBeInTheDocument());
  await user.click(screen.getByTestId("rag-sources-section-toggle"));
  await waitFor(() => expect(screen.getByTestId("ingestion-source-0")).toBeInTheDocument());
  await user.click(screen.getByTestId("ingestion-source-0-toggle"));
}

const input = (testId: string) => screen.getByTestId(testId) as HTMLInputElement;

function captureSave(): { saved?: Saved } {
  const capture: { saved?: Saved } = {};
  server.use(
    http.put("*/ragstore/rags/:id", async ({ request }) => {
      capture.saved = (await request.json()) as Saved;
      return new HttpResponse(null, { status: 200, headers: { Location: "/ragstore/rags/res1?version=2" } });
    }),
  );
  return capture;
}

describe("RAG SharePoint source", () => {
  describe("a saved SharePoint source", () => {
    beforeEach(() => {
      server.use(
        http.get("*/ragstore/rags/:id", ({ request }) => {
          const url = new URL(request.url);
          if (url.searchParams.get("includePreviousVersions")) return;
          return HttpResponse.json(SHAREPOINT_SOURCE_CONFIG);
        }),
      );
    });

    it("shows the library's fields and none of a crawl's", async () => {
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      await waitFor(() => expect(input("ingestion-source-0-sharepoint-connection").value).toBe("graph-app"));
      expect(input("ingestion-source-0-sharepoint-site").value).toBe("contoso.sharepoint.com:/sites/HR");
      expect(input("ingestion-source-0-sharepoint-library").value).toBe("Policies");
      expect(input("ingestion-source-0-start-from-latest").checked).toBe(false);
      expect(screen.getByTestId("ingestion-source-0-type-sharepoint")).toHaveAttribute("aria-checked", "true");
      expect(screen.queryByTestId("ingestion-source-0-respect-robots")).not.toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-exclude-patterns")).not.toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-sitemap-urls")).not.toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-start-url")).not.toBeInTheDocument();
    });

    it("saves a drive id instead of the site and library, which the server would refuse together", async () => {
      const capture = captureSave();
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      await user.type(await screen.findByTestId("ingestion-source-0-sharepoint-drive-id"), "b!abc");
      expect(input("ingestion-source-0-sharepoint-site").value).toBe("");
      expect(input("ingestion-source-0-sharepoint-library")).toBeDisabled();
      await user.click(screen.getByTestId("save-btn"));

      await waitFor(() => expect(capture.saved).toBeDefined());
      const block = capture.saved?.sources?.[0]?.microsoft365Files ?? {};
      expect(block.driveId).toBe("b!abc");
      expect(block.site).toBeUndefined();
      expect(block.driveName).toBeUndefined();
      expect(block.connection).toBe("graph-app");
    });

    it("resets the change cursor after asking, and says what the next run does", async () => {
      let resets = 0;
      server.use(
        http.post("*/ragstore/rags/:id/sources/:sourceId/reset-cursor", () => {
          resets++;
          return HttpResponse.json({ status: "reset", sourceId: "src-sp" });
        }),
      );
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      await user.click(await screen.findByTestId("ingestion-source-0-reset-cursor"));
      expect(resets).toBe(0);
      await user.click(await screen.findByTestId("alert-dialog-confirm"));

      await waitFor(() => expect(resets).toBe(1));
      expect(await screen.findByTestId("ingestion-source-0-reset-cursor-done")).toBeInTheDocument();
    });

    it("offers no reset while the editor has unsaved changes, which the saved source would not reflect", async () => {
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      expect(await screen.findByTestId("ingestion-source-0-reset-cursor")).toBeEnabled();
      await user.type(screen.getByTestId("ingestion-source-0-sharepoint-connection"), "-2");

      await waitFor(() => expect(screen.getByTestId("ingestion-source-0-reset-cursor")).toBeDisabled());
    });

    it("says a reset was refused while a run is in flight, and keeps the dialog open", async () => {
      server.use(
        http.post("*/ragstore/rags/:id/sources/:sourceId/reset-cursor", () =>
          HttpResponse.json({ error: "A run is in flight for this source" }, { status: 409 }),
        ),
      );
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      await user.click(await screen.findByTestId("ingestion-source-0-reset-cursor"));
      await user.click(await screen.findByTestId("alert-dialog-confirm"));

      expect(await screen.findByTestId("ingestion-source-0-reset-cursor-dialog-error")).toBeInTheDocument();
      expect(screen.getByTestId("alert-dialog-confirm")).toBeInTheDocument();
      // Only once the dialog is closed does the refusal move to the source's status lines.
      expect(screen.queryByTestId("ingestion-source-0-reset-cursor-error")).not.toBeInTheDocument();
      await user.click(screen.getByTestId("alert-dialog-cancel"));
      expect(await screen.findByTestId("ingestion-source-0-reset-cursor-error")).toBeInTheDocument();

      // Opening the dialog again is a new attempt: the old refusal is not shown in it.
      await user.click(screen.getByTestId("ingestion-source-0-reset-cursor"));
      expect(await screen.findByTestId("alert-dialog-confirm")).toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-reset-cursor-dialog-error")).not.toBeInTheDocument();
    });
  });

  it("turns a website source into a SharePoint source with its block, and offers no cursor reset for a crawl", async () => {
    const capture = captureSave();
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(screen.getByTestId("ingestion-source-0-start-url")).toBeInTheDocument());
    expect(screen.queryByTestId("ingestion-source-0-reset-cursor")).not.toBeInTheDocument();

    await user.click(screen.getByTestId("ingestion-source-0-type-sharepoint"));
    expect(screen.queryByTestId("ingestion-source-0-sharepoint-connection")).not.toBeInTheDocument();
    await user.click(await screen.findByTestId("alert-dialog-confirm"));
    await user.type(await screen.findByTestId("ingestion-source-0-sharepoint-connection"), "graph-app");
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(capture.saved).toBeDefined());
    const source = capture.saved?.sources?.[0];
    expect(source?.type).toBe("microsoft365Files");
    expect(source?.microsoft365Files?.driveName).toBe("Documents");
    expect(source?.microsoft365Files?.connection).toBe("graph-app");
  });

  it("switches a website source to a sitemap without asking, because the pages it holds are kept", async () => {
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(screen.getByTestId("ingestion-source-0-start-url")).toBeInTheDocument());

    await user.click(screen.getByTestId("ingestion-source-0-type-sitemap"));

    expect(await screen.findByTestId("ingestion-source-0-sitemap-urls")).toBeInTheDocument();
    expect(screen.queryByTestId("alert-dialog-confirm")).not.toBeInTheDocument();
  });

  describe("folder scope and the owner's own OneDrive", () => {
    const serve = (config: unknown) =>
      server.use(
        http.get("*/ragstore/rags/:id", ({ request }) => {
          if (new URL(request.url).searchParams.get("includePreviousVersions")) return;
          return HttpResponse.json(config as Record<string, unknown>);
        }),
      );
    const save = async (user: ReturnType<typeof userEvent.setup>) => user.click(screen.getByTestId("save-btn"));

    it("saves folders to read and to leave out, and drops 'start from now', which the server refuses with them", async () => {
      const user = userEvent.setup();
      serve({
        ...SHAREPOINT_SOURCE_CONFIG,
        sources: [
          {
            ...SHAREPOINT_SOURCE_CONFIG.sources[0],
            microsoft365Files: { ...SHAREPOINT_SOURCE_CONFIG.sources[0]!.microsoft365Files, startFromLatest: true },
          },
        ],
      });
      const capture = captureSave();
      renderRagPage();
      await openTheSource(user);

      expect(screen.queryByTestId("ingestion-source-0-drive-scope-browse")).not.toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-own-drive")).not.toBeInTheDocument();
      await user.type(input("ingestion-source-0-drive-scope-path"), "Policies/HR");
      await user.click(screen.getByTestId("ingestion-source-0-drive-scope-add-include"));
      await user.type(input("ingestion-source-0-drive-scope-path"), "Policies/HR/Old");
      await user.click(screen.getByTestId("ingestion-source-0-drive-scope-add-exclude"));
      expect(input("ingestion-source-0-start-from-latest").disabled).toBe(true);
      await save(user);

      await waitFor(() => expect(capture.saved).toBeDefined());
      const saved = capture.saved!.sources![0]!.microsoft365Files!;
      expect(saved.folders).toEqual([{ path: "Policies/HR" }]);
      expect(saved.excludeFolders).toEqual([{ path: "Policies/HR/Old" }]);
      expect(saved.startFromLatest).toBeUndefined();
    });

    it("a personal knowledge base can read the owner's own OneDrive, without a library's fields", async () => {
      const user = userEvent.setup();
      serve({ ...SHAREPOINT_SOURCE_CONFIG, audience: "OWNER", owner: "alice" });
      const capture = captureSave();
      renderRagPage();
      await openTheSource(user);

      expect(screen.getByTestId("rag-owner-only")).toBeInTheDocument();
      await user.click(screen.getByTestId("ingestion-source-0-own-drive"));
      expect(screen.queryByTestId("ingestion-source-0-sharepoint-site")).not.toBeInTheDocument();
      await save(user);

      await waitFor(() => expect(capture.saved).toBeDefined());
      expect(capture.saved!.sources![0]!.microsoft365Files).toEqual({ connection: "graph-app", drive: "me" });
    });
  });
});
