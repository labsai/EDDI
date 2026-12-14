import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderPage } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { ResourceListPage } from "@/pages/resource-list";

/**
 * The per-type list asked for one descriptor page of 100 and showed it as the
 * whole list, with a count that read as complete. DescriptorStore pages by
 * `index * limit`, newest first, so everything older was out of reach except
 * by searching for its name. The backend here holds 130 dictionaries.
 */
const TOTAL = 130;
let observed: (() => void) | null = null;

beforeAll(() => {
  // The sentinel below the list loads the next page when it scrolls into view.
  vi.stubGlobal(
    "IntersectionObserver",
    class {
      private readonly callback: IntersectionObserverCallback;
      constructor(callback: IntersectionObserverCallback) {
        this.callback = callback;
      }
      observe() {
        observed = () => this.callback([{ isIntersecting: true } as IntersectionObserverEntry], this as never);
      }
      unobserve() {}
      disconnect() {}
    },
  );
});
afterAll(() => vi.unstubAllGlobals());

function dictionaries() {
  const requests: { limit: number; index: number }[] = [];
  server.use(
    http.get("*/dictionarystore/dictionaries/descriptors", ({ request }) => {
      const url = new URL(request.url);
      const limit = Number(url.searchParams.get("limit"));
      const index = Number(url.searchParams.get("index"));
      requests.push({ limit, index });
      const all = Array.from({ length: TOTAL }, (_, i) => ({
        resource: `eddi://ai.labs.dictionary/dictionarystore/dictionaries/d${String(i).padStart(22, "0")}?version=1`,
        name: `Dictionary ${i}`,
        description: "",
        createdOn: 1,
        lastModifiedOn: TOTAL - i,
      }));
      return HttpResponse.json(all.slice(index * limit, index * limit + limit));
    }),
  );
  return requests;
}

describe("ResourceListPage: more resources than one page", () => {
  it("says the count is not complete, and loads the next page", async () => {
    const requests = dictionaries();
    renderPage("/manage/resources/dictionary", <ResourceListPage />, "/manage/resources/:type");

    await waitFor(() => expect(screen.getByText(/^100 resources\+$/)).toBeInTheDocument());
    expect(screen.queryByText("Dictionary 129")).not.toBeInTheDocument();

    observed?.();
    await waitFor(() => expect(screen.getByText("Dictionary 129")).toBeInTheDocument());
    expect(screen.getByText(/^130 resources$/)).toBeInTheDocument();
    expect(requests).toEqual([
      { limit: 100, index: 0 },
      { limit: 100, index: 1 },
    ]);
  });
});
