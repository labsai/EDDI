import { describe, expect, it } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { useGroup } from "@eddi/app-kit/hooks/use-groups";
import { useConnection } from "@eddi/app-kit/hooks/use-connections";
import { useChannel } from "@/hooks/use-channels";
import { useWorkflowVersions } from "@/hooks/use-workflows";
import { useResourceVersions } from "@/hooks/use-resources";
import { useRouteEntityName } from "@/hooks/use-route-entity-name";

/*
 * The name is read from what the detail page has cached, so each case runs the
 * page's own query hook: a query key that drifted would show as a blank name.
 */
function Probe({ useLoad }: { useLoad: () => void }) {
  useLoad();
  return <span data-testid="name">{useRouteEntityName() ?? ""}</span>;
}

const descriptor = (store: string) => ({
  name: "Named thing",
  description: "",
  resource: `eddi://ai.labs.x/${store}/x1?version=1`,
  createdOn: 1,
  lastModifiedOn: 1,
});

describe("useRouteEntityName from the page's cache", () => {
  it.each([
    ["a team", "/manage/groups/x1?version=1", "*/groupstore/groups/x1", () => void useGroup("x1", 1)],
    ["a team's backlog", "/manage/groups/x1/workspace", "*/groupstore/groups/x1", () => void useGroup("x1", 1)],
    ["a channel", "/manage/channels/x1?version=1", "*/channelstore/channels/x1", () => void useChannel("x1", 1)],
    ["a connection", "/manage/connections/x1?version=1", "*/connectionstore/connections/x1", () => void useConnection("x1", 1)],
  ])("names %s", async (_what, route, url, useLoad) => {
    server.use(http.get(url, () => HttpResponse.json({ name: "Named thing" })));

    renderWithProviders(<Probe useLoad={useLoad} />, { initialRoute: route });

    await waitFor(() => expect(screen.getByTestId("name")).toHaveTextContent("Named thing"));
  });

  it.each([
    ["a workflow", "/manage/workflowview/x1", "*/workflowstore/workflows/x1/currentversion", "workflowstore/workflows", () => void useWorkflowVersions("x1")],
    ["a resource", "/manage/resources/llm/x1", "*/llmstore/llms/x1/currentversion", "llmstore/llms", () => void useResourceVersions("llm", "x1")],
  ])("names %s from its version list", async (_what, route, url, store, useLoad) => {
    server.use(
      http.get(url, () => HttpResponse.json(1)),
      http.get("*/descriptorstore/descriptors/x1", () => HttpResponse.json(descriptor(store))),
    );

    renderWithProviders(<Probe useLoad={useLoad} />, { initialRoute: route });

    await waitFor(() => expect(screen.getByTestId("name")).toHaveTextContent("Named thing"));
  });
});
