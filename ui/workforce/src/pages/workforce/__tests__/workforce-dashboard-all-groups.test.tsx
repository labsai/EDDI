import { describe, it, expect } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { WorkforceDashboard } from "@/pages/workforce/workforce-dashboard";

class ResizeObserverMock {
  observe() {}
  unobserve() {}
  disconnect() {}
}
window.ResizeObserver = ResizeObserverMock;

/**
 * The author dashboard read one page of 20 groups and nothing more, so task
 * forces past it were missing from Active Task Forces, a pinned one beyond it
 * vanished from Pinned, and bulk delete could not reach them. The backend here
 * pages like DescriptorStore (index * limit, newest first) and holds 45.
 */
describe("WorkforceDashboard: more task forces than one page", () => {
  it("lists every task force, including the oldest", async () => {
    const requests: { limit: number; index: number }[] = [];
    const all = Array.from({ length: 45 }, (_, i) => ({
      resource: `eddi://ai.labs.group/groupstore/groups/g${String(i).padStart(23, "0")}?version=1`,
      name: `Task Force ${i}`,
      description: "",
      createdOn: 1,
      lastModifiedOn: 1000 - i,
    }));
    server.use(
      http.get("*/groupstore/groups/descriptors", ({ request }) => {
        const url = new URL(request.url);
        const limit = Number(url.searchParams.get("limit"));
        const index = Number(url.searchParams.get("index"));
        requests.push({ limit, index });
        return HttpResponse.json(all.slice(index * limit, index * limit + limit));
      }),
      // Each group's own config carries the descriptor's name.
      http.get("*/groupstore/groups/:id", ({ params }) => {
        const i = Number(String(params.id).slice(1));
        return HttpResponse.json({ name: `Task Force ${i}`, members: [], style: "ROUND_TABLE" });
      }),
    );
    renderWithProviders(<WorkforceDashboard />);

    await waitFor(() => expect(screen.getAllByText("Task Force 44").length).toBeGreaterThan(0));
    expect(screen.getAllByText("Task Force 20").length).toBeGreaterThan(0);
    // Read until a page came back empty.
    expect(requests[requests.length - 1]!.index * requests[requests.length - 1]!.limit).toBeGreaterThanOrEqual(45);
  });
});
