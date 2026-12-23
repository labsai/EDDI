import { describe, it, expect, beforeEach } from "vitest";
import { screen, waitFor, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ResourceDetailPage } from "@/pages/resource-detail";

/** A knowledge base whose only source reads a site's sitemaps. */
const SITEMAP_SOURCE_CONFIG = {
  name: "product-docs",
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
      id: "src-sitemap",
      name: "product-docs",
      type: "sitemap",
      enabled: true,
      sitemap: {
        sitemapUrls: ["https://docs.example.com/sitemap.xml"],
        pathPrefix: "/docs/",
        excludePatterns: ["/docs/archive/**"],
        maxUrls: 1500,
      },
      settings: { maxCostPerMonthUsd: 12.5 },
    },
  ],
};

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

describe("RAG sitemap source", () => {
  describe("a saved sitemap source", () => {
    beforeEach(() => {
      server.use(
        http.get("*/ragstore/rags/:id", ({ request }) => {
          const url = new URL(request.url);
          if (url.searchParams.get("includePreviousVersions")) return;
          return HttpResponse.json(SITEMAP_SOURCE_CONFIG);
        }),
      );
    });

    it("shows the sitemap fields from its own block, and none of a crawl's", async () => {
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      await waitFor(() => expect(input("ingestion-source-0-max-urls").value).toBe("1500"));
      expect(input("ingestion-source-0-sitemap-path-prefix").value).toBe("/docs/");
      expect(input("ingestion-source-0-sitemap-urls").value).toBe("https://docs.example.com/sitemap.xml");
      expect(input("ingestion-source-0-exclude-patterns").value).toBe("/docs/archive/**");
      expect(input("ingestion-source-0-max-cost-per-month").value).toBe("12.5");
      expect(screen.getByTestId("ingestion-source-0-type-sitemap")).toHaveAttribute("aria-checked", "true");
      // A sitemap source has no start page and follows no link.
      expect(screen.queryByTestId("ingestion-source-0-start-url")).not.toBeInTheDocument();
      expect(screen.queryByTestId("ingestion-source-0-max-depth")).not.toBeInTheDocument();
    });

    it("edits the shared fields in the sitemap block, not in a web block", async () => {
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      const excludes = await screen.findByTestId("ingestion-source-0-exclude-patterns");
      await user.clear(excludes);
      await user.type(excludes, "/docs/old/**");
      fireEvent.blur(excludes);
      // Read back from the sitemap block: written anywhere else, the field would
      // snap back to the saved pattern.
      await waitFor(() => expect(input("ingestion-source-0-exclude-patterns").value).toBe("/docs/old/**"));

      await user.click(screen.getByTestId("ingestion-source-0-respect-robots"));
      expect(input("ingestion-source-0-respect-robots").checked).toBe(false);
    });

    it("keeps the monthly cost ceiling as a number, and empty as no ceiling", async () => {
      const user = userEvent.setup();
      renderRagPage();
      await openTheSource(user);

      const ceiling = await screen.findByTestId("ingestion-source-0-max-cost-per-month");
      await user.clear(ceiling);
      expect(input("ingestion-source-0-max-cost-per-month").value).toBe("");
      await user.type(ceiling, "40");
      expect(input("ingestion-source-0-max-cost-per-month").value).toBe("40");
    });
  });

  it("turns a website source into a sitemap source with the sitemap fields and their defaults", async () => {
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(screen.getByTestId("ingestion-source-0-start-url")).toBeInTheDocument());

    await user.click(screen.getByTestId("ingestion-source-0-type-sitemap"));

    await waitFor(() => expect(input("ingestion-source-0-max-urls").value).toBe("2000"));
    expect(screen.queryByTestId("ingestion-source-0-start-url")).not.toBeInTheDocument();
    expect(input("ingestion-source-0-sitemap-urls").value).toBe("https://example.com/docs/sitemap.xml");
    // The website source's scope carries over.
    expect(input("ingestion-source-0-sitemap-path-prefix").value).toBe("/docs/");
  });

  it("keeps a website source's exclusions when it becomes a sitemap source", async () => {
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(screen.getByTestId("ingestion-source-0-start-url")).toBeInTheDocument());
    const excludes = screen.getByTestId("ingestion-source-0-exclude-patterns");
    await user.clear(excludes);
    await user.type(excludes, "/docs/archive/**");
    fireEvent.blur(excludes);

    await user.click(screen.getByTestId("ingestion-source-0-type-sitemap"));

    await waitFor(() => expect(input("ingestion-source-0-max-urls").value).toBe("2000"));
    expect(input("ingestion-source-0-exclude-patterns").value).toBe("/docs/archive/**");
  });

  it("gives a sitemap source switched to Website a web block, with what the two share", async () => {
    server.use(
      http.get("*/ragstore/rags/:id", ({ request }) => {
        const url = new URL(request.url);
        if (url.searchParams.get("includePreviousVersions")) return;
        return HttpResponse.json(SITEMAP_SOURCE_CONFIG);
      }),
    );
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(input("ingestion-source-0-max-urls").value).toBe("1500"));

    await user.click(screen.getByTestId("ingestion-source-0-type-web"));

    await waitFor(() => expect(input("ingestion-source-0-start-url").value).toBe(""));
    expect(input("ingestion-source-0-exclude-patterns").value).toBe("/docs/archive/**");
    expect(input("ingestion-source-0-max-depth").value).toBe("3");
  });

  it("saves a switched source with a sitemap block, which the server requires", async () => {
    let saved: { sources?: Array<{ type?: string; sitemap?: { maxUrls?: number } }> } | undefined;
    server.use(
      http.put("*/ragstore/rags/:id", async ({ request }) => {
        saved = (await request.json()) as typeof saved;
        return new HttpResponse(null, { status: 200, headers: { Location: "/ragstore/rags/res1?version=2" } });
      }),
    );
    const user = userEvent.setup();
    renderRagPage();
    await openTheSource(user);
    await waitFor(() => expect(screen.getByTestId("ingestion-source-0-start-url")).toBeInTheDocument());

    await user.click(screen.getByTestId("ingestion-source-0-type-sitemap"));
    await user.click(screen.getByTestId("save-btn"));

    await waitFor(() => expect(saved).toBeDefined());
    expect(saved?.sources?.[0]?.type).toBe("sitemap");
    expect(saved?.sources?.[0]?.sitemap?.maxUrls).toBe(2000);
  });
});
