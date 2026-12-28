import { describe, expect, it } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { SecretsPage } from "@/pages/secrets";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { updateSecretGrant } from "@eddi/app-kit/lib/api/secrets";

/**
 * The grant editor — changing `allowedAgents` without re-supplying the value.
 *
 * `google-gemini-key` in the mock data is granted to `["agent5", "agent7"]` and
 * `openai-api-key` to `["*"]`, which is the pair of starting states worth
 * covering: a narrowed grant that needs widening, and an open one that needs
 * narrowing.
 */

function renderSecrets() {
  return renderWithProviders(<SecretsPage />, {
    initialRoute: "/manage/secrets",
  });
}

/** Opens the editor for one secret and waits for the dialog. */
async function openEditor(
  user: ReturnType<typeof userEvent.setup>,
  keyName: string,
) {
  await waitFor(() => {
    expect(
      screen.getByTestId(`edit-grant-action-${keyName}`),
    ).toBeInTheDocument();
  });
  await user.click(screen.getByTestId(`edit-grant-action-${keyName}`));
  await waitFor(() => {
    expect(screen.getByTestId("edit-grant-dialog")).toBeInTheDocument();
  });
}

describe("SecretsPage — agent grants", () => {
  it("opens the editor from the Access action", async () => {
    const user = userEvent.setup();
    renderSecrets();

    await openEditor(user, "google-gemini-key");

    expect(screen.getByTestId("grant-mode-all")).toBeInTheDocument();
    expect(screen.getByTestId("grant-mode-specific")).toBeInTheDocument();
  });

  it("opens the editor by clicking the grant shown in the table", async () => {
    // The affordance that matters: the thing displaying the grant is the thing
    // that edits it.
    const user = userEvent.setup();
    renderSecrets();

    await waitFor(() => {
      expect(
        screen.getByTestId("edit-grant-google-gemini-key"),
      ).toBeInTheDocument();
    });
    await user.click(screen.getByTestId("edit-grant-google-gemini-key"));

    expect(await screen.findByTestId("edit-grant-dialog")).toBeInTheDocument();
  });

  it("prefills the existing agent list", async () => {
    const user = userEvent.setup();
    renderSecrets();

    await openEditor(user, "google-gemini-key");

    expect(screen.getByTestId("grant-agent-agent5")).toBeInTheDocument();
    expect(screen.getByTestId("grant-agent-agent7")).toBeInTheDocument();
    expect(screen.getByTestId("grant-mode-specific")).toHaveAttribute(
      "aria-checked",
      "true",
    );
  });

  it("prefills 'all agents' for a wildcard grant, with no agent list", async () => {
    const user = userEvent.setup();
    renderSecrets();

    await openEditor(user, "openai-api-key");

    expect(screen.getByTestId("grant-mode-all")).toHaveAttribute(
      "aria-checked",
      "true",
    );
    expect(screen.queryByTestId("grant-agent-list")).not.toBeInTheDocument();
  });

  it("widens a grant, sending the full list and no value", async () => {
    const user = userEvent.setup();
    let sent: { url: string; body: unknown } | null = null;
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request, params }) => {
          const body = await request.json();
          // Only the real write is recorded; the dry-run preview uses the same
          // path and would otherwise overwrite it.
          if (!new URL(request.url).searchParams.get("dryRun")) {
            sent = { url: request.url, body };
          }
          return HttpResponse.json({
            reference: "${vault:google-gemini-key}",
            tenantId: params.tenantId,
            keyName: params.keyName,
            dryRun: false,
            allowedAgents: (body as { allowedAgents: string[] }).allowedAgents,
            previousAllowedAgents: ["agent5", "agent7"],
            grantsAllAgents: false,
            description: null,
            createdAt: new Date().toISOString(),
            lastRotatedAt: null,
            agentsLosingAccess: [],
          });
        },
      ),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(sent).not.toBeNull());
    const request = sent as unknown as {
      url: string;
      body: Record<string, unknown>;
    };
    expect(request.url).toContain("/google-gemini-key/grant");
    // The property that makes this endpoint safe to expose: no plaintext.
    expect(request.body).not.toHaveProperty("value");
    expect(request.body.allowedAgents).toEqual(["agent5", "agent7"]);
  });

  it("removes an agent from the list", async () => {
    const user = userEvent.setup();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    expect(screen.queryByTestId("grant-agent-agent7")).not.toBeInTheDocument();
    expect(screen.getByTestId("grant-agent-agent5")).toBeInTheDocument();
  });

  it("switching to 'all agents' sends the wildcard", async () => {
    const user = userEvent.setup();
    let body: Record<string, unknown> | null = null;
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request, params }) => {
          body = (await request.json()) as Record<string, unknown>;
          return HttpResponse.json({
            reference: "${vault:google-gemini-key}",
            tenantId: params.tenantId,
            keyName: params.keyName,
            dryRun: false,
            allowedAgents: ["*"],
            previousAllowedAgents: ["agent5", "agent7"],
            grantsAllAgents: true,
            description: null,
            createdAt: new Date().toISOString(),
            lastRotatedAt: null,
            agentsLosingAccess: [],
          });
        },
      ),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-mode-all"));
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(body).not.toBeNull());
    // Always sent explicitly — the backend rejects an omitted list rather than
    // defaulting it, so "all agents" has to be said out loud.
    expect(
      (body as unknown as { allowedAgents: string[] }).allowedAgents,
    ).toEqual(["*"]);
  });

  it("refuses to save an empty specific list, because empty means everyone", async () => {
    const user = userEvent.setup();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    await user.click(screen.getByTestId("grant-agent-remove-agent5"));
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    expect(screen.getByTestId("grant-empty-error")).toBeInTheDocument();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
  });

  it("warns about deployed agents that would lose access, and blocks save until acknowledged", async () => {
    const user = userEvent.setup();
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request, params }) => {
          const body = (await request.json()) as { allowedAgents: string[] };
          return HttpResponse.json({
            reference: "${vault:google-gemini-key}",
            tenantId: params.tenantId,
            keyName: params.keyName,
            dryRun: new URL(request.url).searchParams.get("dryRun") === "true",
            allowedAgents: body.allowedAgents,
            previousAllowedAgents: ["agent5", "agent7"],
            grantsAllAgents: false,
            description: null,
            createdAt: new Date().toISOString(),
            lastRotatedAt: null,
            agentsLosingAccess: [
              { agentId: "agent7", agentVersion: 3, environment: "production" },
            ],
            warning: "1 deployed agent(s) reference this secret…",
          });
        },
      ),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");

    const warning = await screen.findByTestId("grant-losing-access-warning");
    expect(
      within(warning).getByTestId("grant-losing-agent7"),
    ).toBeInTheDocument();
    // Not silently applied: an unacknowledged warning holds the save.
    expect(screen.getByTestId("grant-save")).toBeDisabled();

    await user.click(screen.getByTestId("grant-acknowledge"));
    expect(screen.getByTestId("grant-save")).not.toBeDisabled();
  });

  it("does not ask the backend about impact for a wildcard grant", async () => {
    const user = userEvent.setup();
    let calls = 0;
    server.use(
      http.put("*/secretstore/secrets/:tenantId/:keyName/grant", async () => {
        calls += 1;
        return HttpResponse.json(
          { error: "should not be called" },
          { status: 500 },
        );
      }),
    );

    renderSecrets();
    await openEditor(user, "openai-api-key");

    // Nothing can lose access to a secret every agent may use, so the round trip
    // would only cost latency.
    await waitFor(() =>
      expect(screen.getByTestId("grant-mode-all")).toHaveAttribute(
        "aria-checked",
        "true",
      ),
    );
    expect(calls).toBe(0);
  });

  /** A grant handler: dry runs answer via `dryRun`, real writes are counted. */
  function grantHandler(opts: {
    dryRun: () => Promise<Response> | Response;
    onWrite?: (body: Record<string, unknown>) => void;
  }) {
    return http.put(
      "*/secretstore/secrets/:tenantId/:keyName/grant",
      async ({ request, params }) => {
        if (new URL(request.url).searchParams.get("dryRun") === "true") {
          return opts.dryRun();
        }
        const body = (await request.json()) as Record<string, unknown>;
        opts.onWrite?.(body);
        return HttpResponse.json({
          reference: "${vault:google-gemini-key}",
          tenantId: params.tenantId,
          keyName: params.keyName,
          dryRun: false,
          allowedAgents: body.allowedAgents,
          previousAllowedAgents: ["agent5", "agent7"],
          grantsAllAgents: false,
          description: null,
          createdAt: new Date().toISOString(),
          lastRotatedAt: null,
          agentsLosingAccess: [],
        });
      },
    );
  }

  const noImpact = () =>
    HttpResponse.json({
      dryRun: true,
      allowedAgents: ["agent5"],
      agentsLosingAccess: [],
    });

  it("calls exactly the endpoints the backend exposes, with exactly these queries", async () => {
    // Pinned against a real EDDI built from this branch: a mock that answers any
    // URL would keep passing if the path or query drifted to one the backend
    // rejects. Every request the dialog makes is recorded and checked whole.
    const user = userEvent.setup();
    const grantCalls: {
      method: string;
      path: string;
      search: string;
      body: unknown;
    }[] = [];
    const descriptorQueries: string[] = [];
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request }) => {
          const url = new URL(request.url);
          grantCalls.push({
            method: request.method,
            path: url.pathname,
            search: url.search,
            body: await request.json(),
          });
          return url.search === "?dryRun=true"
            ? HttpResponse.json({ dryRun: true, agentsLosingAccess: [] })
            : HttpResponse.json({
                dryRun: false,
                allowedAgents: ["agent5"],
                agentsLosingAccess: [],
              });
        },
      ),
      http.get("*/agentstore/agents/descriptors", ({ request }) => {
        descriptorQueries.push(new URL(request.url).search);
        return HttpResponse.json([]);
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() =>
      expect(grantCalls.some((c) => c.search === "")).toBe(true),
    );

    const path = "/secretstore/secrets/default/google-gemini-key/grant";
    // Every preview: the grant path with exactly ?dryRun=true, and no description —
    // a preview has no business proposing one. The dialog previews the list it
    // opened with as well as the edited one; both must have this shape.
    const previews = grantCalls.filter((c) => c.search !== "");
    expect(previews.map((c) => c.search)).toEqual(
      previews.map(() => "?dryRun=true"),
    );
    expect(
      previews.find(
        (c) => JSON.stringify(c.body) === '{"allowedAgents":["agent5"]}',
      ),
    ).toEqual({
      method: "PUT",
      path,
      search: "?dryRun=true",
      body: { allowedAgents: ["agent5"] },
    });
    // The write: the same path with no query at all, and no value field. And it
    // is the last request: saving must not trigger a preview nobody will read.
    // It carries the grant the dialog opened with as its precondition, so a
    // concurrent change is refused (409) rather than overwritten.
    expect(grantCalls.filter((c) => c.search === "")).toHaveLength(1);
    expect(grantCalls[grantCalls.length - 1]).toEqual({
      method: "PUT",
      path,
      search: "",
      body: { allowedAgents: ["agent5"], expectedAllowedAgents: ["agent5", "agent7"] },
    });
    // The name lookup: limit and index spelled as the backend reads them.
    expect(descriptorQueries).toContain("?limit=200&index=0");
  });

  it("does not let a narrowing be saved while the impact check is still running", async () => {
    const user = userEvent.setup();
    let writes = 0;
    let release: () => void = () => {};
    const gate = new Promise<void>((resolve) => (release = resolve));
    server.use(
      grantHandler({
        dryRun: async () => {
          await gate;
          return noImpact();
        },
        onWrite: () => (writes += 1),
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    // Unknown is not "nothing breaks": Save waits for the answer.
    expect(
      await screen.findByTestId("grant-checking-impact"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
    await user.click(screen.getByTestId("grant-save"));
    expect(writes).toBe(0);

    release();
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
  });

  it("treats a failed impact check as a warning that must be acknowledged", async () => {
    const user = userEvent.setup();
    let writes = 0;
    server.use(
      grantHandler({
        dryRun: () => HttpResponse.json({ error: "boom" }, { status: 500 }),
        onWrite: () => (writes += 1),
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    expect(
      await screen.findByTestId("grant-losing-access-warning"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
    await user.click(screen.getByTestId("grant-save"));
    expect(writes).toBe(0);

    await user.click(screen.getByTestId("grant-acknowledge"));
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toBe(1));
  });

  it("treats an incomplete impact scan as a failed check, not as an empty one", async () => {
    // The backend answers 200 with agentsLosingAccessComplete=false when it could
    // not list every environment. An empty list from that is "could not tell".
    const user = userEvent.setup();
    let writes = 0;
    server.use(
      grantHandler({
        dryRun: () =>
          HttpResponse.json({
            dryRun: true,
            agentsLosingAccess: [],
            agentsLosingAccessComplete: false,
          }),
        onWrite: () => (writes += 1),
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    expect(
      await screen.findByTestId("grant-losing-access-warning"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
    await user.click(screen.getByTestId("grant-save"));
    expect(writes).toBe(0);

    await user.click(screen.getByTestId("grant-acknowledge"));
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toBe(1));
  });

  it("an acknowledgement of a failed check does not carry over to a different grant", async () => {
    // The successful branch keys the tick on the agents that would lose access,
    // so a different answer asks again. A failed check has no such list, and
    // every failure used to share the literal key "check-failed" — so a tick
    // given for one proposal still counted for the next one, and Save went
    // through on a grant whose impact nobody had ever seen.
    const user = userEvent.setup();
    let writes = 0;
    server.use(
      grantHandler({
        dryRun: () => HttpResponse.json({ error: "boom" }, { status: 500 }),
        onWrite: () => (writes += 1),
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));

    expect(
      await screen.findByTestId("grant-losing-access-warning"),
    ).toBeInTheDocument();
    await user.click(screen.getByTestId("grant-acknowledge"));
    expect(screen.getByTestId("grant-save")).not.toBeDisabled();

    // A different proposal, and the check fails again. The tick was given for
    // the previous one.
    await user.type(
      screen.getByPlaceholderText("Add an agent"),
      "agent9{Enter}",
    );

    await waitFor(() =>
      expect(screen.getByTestId("grant-acknowledge")).not.toBeChecked(),
    );
    expect(screen.getByTestId("grant-save")).toBeDisabled();
    await user.click(screen.getByTestId("grant-save"));
    expect(writes).toBe(0);
  });

  it("an acknowledgement does not carry over to a different impact", async () => {
    const user = userEvent.setup();
    // The answer depends on the list asked about, as the real dry run's does.
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request }) => {
          const { allowedAgents } = (await request.json()) as {
            allowedAgents: string[];
          };
          const losing = allowedAgents.includes("agent9")
            ? ["agent7", "agent8"]
            : ["agent7"];
          return HttpResponse.json({
            dryRun: true,
            agentsLosingAccess: losing.map((agentId) => ({
              agentId,
              agentVersion: 1,
              environment: "production",
            })),
          });
        },
      ),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.click(screen.getByTestId("grant-agent-remove-agent7"));
    await screen.findByTestId("grant-losing-agent7");
    await user.click(screen.getByTestId("grant-acknowledge"));
    expect(screen.getByTestId("grant-save")).not.toBeDisabled();

    // Adding an agent changes the list, and this time the answer is worse. The
    // tick was given for the first answer, not this one.
    await user.type(
      screen.getByPlaceholderText("Add an agent"),
      "agent9{Enter}",
    );
    await screen.findByTestId("grant-losing-agent8");
    expect(screen.getByTestId("grant-acknowledge")).not.toBeChecked();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
  });

  it("leaves an unchanged description out of the request", async () => {
    const user = userEvent.setup();
    let body: Record<string, unknown> | null = null;
    server.use(grantHandler({ dryRun: noImpact, onWrite: (b) => (body = b) }));

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(body).not.toBeNull());
    // Always sending it rewrote a missing description as "".
    expect(body).not.toHaveProperty("description");
  });

  it("sends an empty description when the operator cleared it", async () => {
    const user = userEvent.setup();
    let body: Record<string, unknown> | null = null;
    server.use(grantHandler({ dryRun: noImpact, onWrite: (b) => (body = b) }));

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.clear(screen.getByTestId("grant-description-input"));
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(body).not.toBeNull());
    // "" is how a description is cleared; dropping it as falsy would keep the old one.
    expect(body).toHaveProperty("description", "");
  });

  it("moves between the two grant modes with the arrow, Home and End keys", async () => {
    const user = userEvent.setup();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    // AccessibleDialog moves focus to its first control in a requestAnimationFrame
    // after opening. Wait for that, or it can land after the focus() below.
    const dialog = screen.getByTestId("edit-grant-dialog");
    await waitFor(() =>
      expect(dialog.contains(document.activeElement)).toBe(true),
    );
    screen.getByTestId("grant-mode-specific").focus();
    await user.keyboard("{Home}");
    expect(screen.getByTestId("grant-mode-all")).toHaveAttribute(
      "aria-checked",
      "true",
    );
    expect(screen.getByTestId("grant-mode-all")).toHaveFocus();
    await user.keyboard("{End}");
    expect(screen.getByTestId("grant-mode-specific")).toHaveAttribute(
      "aria-checked",
      "true",
    );
    await user.keyboard("{ArrowLeft}");
    expect(screen.getByTestId("grant-mode-all")).toHaveAttribute(
      "aria-checked",
      "true",
    );
  });

  it("sends the description when the operator changed it", async () => {
    const user = userEvent.setup();
    let body: Record<string, unknown> | null = null;
    server.use(grantHandler({ dryRun: noImpact, onWrite: (b) => (body = b) }));

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.clear(screen.getByTestId("grant-description-input"));
    await user.type(
      screen.getByTestId("grant-description-input"),
      "Rotated quarterly",
    );
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(body).not.toBeNull());
    expect((body as unknown as { description: string }).description).toBe(
      "Rotated quarterly",
    );
  });

  it("surfaces a failed save as an error rather than a success", async () => {
    const user = userEvent.setup();
    let writes = 0;
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        ({ request }) => {
          if (new URL(request.url).searchParams.get("dryRun") === "true") {
            return noImpact();
          }
          writes += 1;
          return HttpResponse.json(
            { error: "Secret not found" },
            { status: 404 },
          );
        },
      ),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    await user.click(screen.getByTestId("grant-save"));

    // The write went out and failed. Once the mutation has settled (Save is
    // usable again) the dialog is still open — a success would have closed it.
    await waitFor(() => expect(writes).toBe(1));
    await waitFor(() =>
      expect(screen.getByTestId("grant-save")).not.toBeDisabled(),
    );
    expect(screen.getByTestId("edit-grant-dialog")).toBeInTheDocument();
  });
});
describe("the grant mock mirrors the backend's contract", () => {
  it("rejects an empty allowedAgents, as the backend does", async () => {
    // The UI refuses an empty list before sending one, so this is a net rather
    // than a path: if that guard ever regresses, the mock must fail the test
    // instead of answering 200 to a request a real EDDI rejects with 400.
    await expect(
      updateSecretGrant({
        tenantId: "default",
        keyName: "google-gemini-key",
        allowedAgents: [],
      }),
    ).rejects.toThrow();
  });

  it("accepts a non-empty list", async () => {
    await expect(
      updateSecretGrant({
        tenantId: "default",
        keyName: "google-gemini-key",
        allowedAgents: ["agent5"],
      }),
    ).resolves.toMatchObject({ keyName: "google-gemini-key" });
  });
});


describe("SecretsPage — allowed destinations (allowedHosts)", () => {
  /** Records the body of the real (non-dry-run) grant write. */
  function captureGrantWrites() {
    const writes: Record<string, unknown>[] = [];
    server.use(
      http.put(
        "*/secretstore/secrets/:tenantId/:keyName/grant",
        async ({ request, params }) => {
          const body = (await request.json()) as Record<string, unknown>;
          if (!new URL(request.url).searchParams.get("dryRun")) {
            writes.push(body);
          }
          return HttpResponse.json({
            reference: `\${vault:${params.keyName as string}}`,
            tenantId: params.tenantId,
            keyName: params.keyName,
            dryRun: false,
            allowedAgents: body.allowedAgents,
            previousAllowedAgents: body.allowedAgents,
            grantsAllAgents: false,
            agentsLosingAccess: [],
          });
        },
      ),
    );
    return writes;
  }

  it("shows a restricted secret's hosts in its row, and nothing for an unrestricted one", async () => {
    renderSecrets();

    const hosts = await screen.findByTestId("allowed-hosts-google-gemini-key");
    expect(hosts).toHaveTextContent("generativelanguage.googleapis.com");
    expect(screen.queryByTestId("allowed-hosts-openai-api-key")).not.toBeInTheDocument();
  });

  it("prefills the stored hosts and leaves them out of the write when untouched", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    expect(
      screen.getByTestId("grant-hosts-input-item-generativelanguage.googleapis.com"),
    ).toBeInTheDocument();
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]).not.toHaveProperty("allowedHosts");
  });

  it("adds a host, lower-cased, and sends the whole list", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "openai-api-key");

    await user.type(screen.getByTestId("grant-hosts-input-input"), "API.openai.com:443{Enter}");
    // A first host restricts a secret that went anywhere: Save waits for the tick.
    expect(screen.getByTestId("grant-hosts-tightened")).toBeInTheDocument();
    expect(screen.getByTestId("grant-save")).toBeDisabled();
    await user.click(screen.getByTestId("grant-hosts-acknowledge"));
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.allowedHosts).toEqual(["api.openai.com:443"]);
  });

  it("folds a host still in the box into the write", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "openai-api-key");

    await user.type(screen.getByTestId("grant-hosts-input-input"), "api.openai.com");
    await user.click(screen.getByTestId("grant-hosts-acknowledge"));
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.allowedHosts).toEqual(["api.openai.com"]);
  });

  it("sends [] when the last host is removed, which lifts the restriction", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    await user.click(
      screen.getByTestId("grant-hosts-input-remove-generativelanguage.googleapis.com"),
    );
    expect(screen.getByTestId("grant-hosts-hint")).toBeInTheDocument();
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.allowedHosts).toEqual([]);
  });

  it("asks again when the list changes after the tick, and not at all for a widening", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "google-gemini-key");

    // Adding a host to an existing list only widens it.
    await user.type(screen.getByTestId("grant-hosts-input-input"), "eu.googleapis.com{Enter}");
    expect(screen.queryByTestId("grant-hosts-tightened")).not.toBeInTheDocument();

    // Dropping the stored host narrows it: warn, and a tick given for one list
    // does not carry over to another.
    await user.click(
      screen.getByTestId("grant-hosts-input-remove-generativelanguage.googleapis.com"),
    );
    expect(screen.getByTestId("grant-hosts-tightened")).toBeInTheDocument();
    await user.click(screen.getByTestId("grant-hosts-acknowledge"));
    expect(screen.getByTestId("grant-save")).toBeEnabled();
    await user.type(screen.getByTestId("grant-hosts-input-input"), "other.example{Enter}");
    expect(screen.getByTestId("grant-hosts-acknowledge")).not.toBeChecked();
    expect(screen.getByTestId("grant-save")).toBeDisabled();

    await user.click(screen.getByTestId("grant-hosts-acknowledge"));
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.allowedHosts).toEqual(["eu.googleapis.com", "other.example"]);
  });

  it("refuses a URL as it is typed and does not save it", async () => {
    const user = userEvent.setup();
    const writes = captureGrantWrites();
    renderSecrets();
    await openEditor(user, "openai-api-key");

    await user.type(
      screen.getByTestId("grant-hosts-input-input"),
      "https://api.openai.com/v1{Enter}",
    );
    expect(await screen.findByTestId("grant-hosts-error")).toBeInTheDocument();
    expect(
      within(screen.getByTestId("grant-hosts")).queryByTestId(/grant-hosts-input-item-/),
    ).not.toBeInTheDocument();

    await user.click(screen.getByTestId("grant-save"));
    expect(writes).toHaveLength(0);
  });

  it("passes allowedHosts through updateSecretGrant only when given", async () => {
    const writes = captureGrantWrites();
    await updateSecretGrant({
      tenantId: "default",
      keyName: "openai-api-key",
      allowedAgents: ["*"],
    });
    await updateSecretGrant({
      tenantId: "default",
      keyName: "openai-api-key",
      allowedAgents: ["*"],
      allowedHosts: [],
    });
    expect(writes[0]).not.toHaveProperty("allowedHosts");
    expect(writes[1]!.allowedHosts).toEqual([]);
  });
});

/**
 * Two admins, or one with two tabs: the dialog was opened on a grant someone
 * else has narrowed since. Without the loaded grant as a precondition the
 * stale save put the revoked agent back under a success toast.
 */
describe("SecretsPage — a grant changed while the editor was open", () => {
  // The backend checks the agent list only and writes allowedHosts whenever it
  // is sent: a whole list built from the dialog's copy put back a host another
  // admin removed meanwhile, under a success toast.
  it("stops a host edit made over hosts someone changed meanwhile, and saves from the current ones", async () => {
    const user = userEvent.setup();
    // Another admin replaced the dialog's generativelanguage.googleapis.com.
    const stored = { hosts: ["eu-generativelanguage.googleapis.com"] };
    const writes: Record<string, unknown>[] = [];
    server.use(
      http.get("*/secretstore/secrets/:tenantId/:keyName", ({ params }) =>
        HttpResponse.json({
          tenantId: params.tenantId,
          keyName: params.keyName,
          createdAt: new Date(Date.now() - 20 * 86400000).toISOString(),
          lastAccessedAt: null,
          lastRotatedAt: null,
          checksum: "e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6",
          description: "Google Gemini 2.5 Flash API key",
          allowedAgents: ["agent5", "agent7"],
          allowedHosts: stored.hosts,
        }),
      ),
      http.put("*/secretstore/secrets/:tenantId/:keyName/grant", async ({ request, params }) => {
        const body = (await request.json()) as Record<string, unknown>;
        const dryRun = new URL(request.url).searchParams.get("dryRun") === "true";
        if (!dryRun) {
          writes.push(body);
          // As RestSecretStore.updateGrant: written whenever the field is present.
          if (Array.isArray(body.allowedHosts)) stored.hosts = body.allowedHosts as string[];
        }
        return HttpResponse.json({
          reference: "${vault:google-gemini-key}",
          tenantId: params.tenantId,
          keyName: params.keyName,
          dryRun,
          allowedAgents: body.allowedAgents,
          previousAllowedAgents: body.allowedAgents,
          grantsAllAgents: false,
          agentsLosingAccess: [],
        });
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.type(screen.getByTestId("grant-hosts-input-input"), "other.example{Enter}");
    await user.click(screen.getByTestId("grant-save"));

    expect(await screen.findByTestId("grant-hosts-conflict")).toHaveTextContent("eu-generativelanguage.googleapis.com");
    expect(writes).toEqual([]);
    expect(stored.hosts).toEqual(["eu-generativelanguage.googleapis.com"]);
    expect(screen.getByTestId("grant-save")).toBeDisabled();

    await user.click(screen.getByTestId("grant-hosts-conflict-reload"));
    expect(screen.getByTestId("grant-hosts-input-item-eu-generativelanguage.googleapis.com")).toBeInTheDocument();
    await user.type(screen.getByTestId("grant-hosts-input-input"), "other.example{Enter}");
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.allowedHosts).toEqual(["eu-generativelanguage.googleapis.com", "other.example"]);
  });

  it("sends the grant it loaded, so a concurrent change is refused instead of overwritten", async () => {
    const user = userEvent.setup();
    // What the backend holds now: another admin removed agent7 after this
    // dialog was opened on ["agent5", "agent7"].
    let stored = ["agent5"];
    const writes: Record<string, unknown>[] = [];
    server.use(
      http.put("*/secretstore/secrets/:tenantId/:keyName/grant", async ({ request }) => {
        const body = (await request.json()) as { allowedAgents: string[]; expectedAllowedAgents?: string[] };
        const dryRun = new URL(request.url).searchParams.get("dryRun") === "true";
        const sameAsStored = (list?: string[]) =>
          !!list && list.length === stored.length && list.every((a) => stored.includes(a));
        if (!dryRun) writes.push(body);
        // As RestSecretStore.updateGrant: refused only when a precondition is sent and no longer holds.
        if (body.expectedAllowedAgents && !sameAsStored(body.expectedAllowedAgents)) {
          return HttpResponse.json(
            {
              error: "The grant was changed since it was loaded",
              reference: "${vault:google-gemini-key}",
              allowedAgents: stored,
              action: "Nothing was written. Review the current grant and apply the edit again.",
            },
            { status: 409 },
          );
        }
        if (!dryRun) stored = body.allowedAgents;
        return HttpResponse.json({
          reference: "${vault:google-gemini-key}",
          tenantId: "default",
          keyName: "google-gemini-key",
          dryRun,
          allowedAgents: body.allowedAgents,
          previousAllowedAgents: stored,
          grantsAllAgents: false,
          description: null,
          createdAt: new Date().toISOString(),
          lastRotatedAt: null,
          agentsLosingAccess: [],
        });
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    // A description-only edit still restates the whole grant.
    await user.type(screen.getByTestId("grant-description-input"), "x");
    await user.click(screen.getByTestId("grant-save"));

    await waitFor(() => expect(screen.getByTestId("grant-conflict")).toBeInTheDocument());
    expect(writes[0]).toMatchObject({ allowedAgents: ["agent5", "agent7"], expectedAllowedAgents: ["agent5", "agent7"] });
    // Nothing was put back.
    expect(stored).toEqual(["agent5"]);
    expect(screen.getByTestId("grant-save")).toBeDisabled();

    // Re-reviewing from what is stored now, the save goes through.
    await user.click(screen.getByTestId("grant-conflict-reload"));
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toHaveLength(2));
    expect(writes[1]).toMatchObject({ allowedAgents: ["agent5"], expectedAllowedAgents: ["agent5"] });
    await waitFor(() => expect(screen.queryByTestId("edit-grant-dialog")).not.toBeInTheDocument());
  });

  it("says the host list was saved when the grant write is refused after it", async () => {
    const user = userEvent.setup();
    server.use(
      http.put("*/secretstore/secrets/:tenantId/:keyName/grant", async ({ request, params }) => {
        const body = (await request.json()) as Record<string, unknown>;
        const dryRun = new URL(request.url).searchParams.get("dryRun") === "true";
        if (!dryRun) {
          // A concurrent grant edit landed after the backend wrote the hosts.
          return HttpResponse.json(
            {
              error: "The grant was changed since it was loaded",
              allowedAgents: ["agent5"],
              hostsWritten: true,
              warning: "The audit ledger did not take its entry.",
            },
            { status: 409 },
          );
        }
        return HttpResponse.json({
          reference: "${vault:google-gemini-key}",
          tenantId: params.tenantId,
          keyName: params.keyName,
          dryRun,
          allowedAgents: body.allowedAgents,
          previousAllowedAgents: body.allowedAgents,
          grantsAllAgents: false,
          agentsLosingAccess: [],
        });
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.type(screen.getByTestId("grant-hosts-input-input"), "other.example{Enter}");
    await user.click(screen.getByTestId("grant-save"));

    const conflict = await screen.findByTestId("grant-conflict");
    expect(conflict).toHaveTextContent(/host list was saved, but the grant was not/);
    expect(conflict).not.toHaveTextContent(/nothing was saved/);
    expect(screen.getByTestId("grant-conflict-warning")).toHaveTextContent("The audit ledger did not take its entry.");
  });

  it("keeps the host edit pending when the request was refused before anything was written", async () => {
    const user = userEvent.setup();
    const writes: Record<string, unknown>[] = [];
    server.use(
      http.put("*/secretstore/secrets/:tenantId/:keyName/grant", async ({ request, params }) => {
        const body = (await request.json()) as Record<string, unknown>;
        const dryRun = new URL(request.url).searchParams.get("dryRun") === "true";
        if (!dryRun) writes.push(body);
        if (!dryRun && writes.length === 1) {
          return HttpResponse.json(
            { error: "The grant was changed since it was loaded", allowedAgents: ["agent5"], hostsWritten: false },
            { status: 409 },
          );
        }
        return HttpResponse.json({
          reference: "${vault:google-gemini-key}",
          tenantId: params.tenantId,
          keyName: params.keyName,
          dryRun,
          allowedAgents: body.allowedAgents,
          previousAllowedAgents: body.allowedAgents,
          grantsAllAgents: false,
          agentsLosingAccess: [],
        });
      }),
    );

    renderSecrets();
    await openEditor(user, "google-gemini-key");
    await user.type(screen.getByTestId("grant-hosts-input-input"), "other.example{Enter}");
    await user.click(screen.getByTestId("grant-save"));

    const conflict = await screen.findByTestId("grant-conflict");
    expect(conflict).toHaveTextContent(/nothing was saved/);

    // The second save carries the host list: it has not been stored yet.
    await user.click(screen.getByTestId("grant-conflict-reload"));
    await user.click(screen.getByTestId("grant-save"));
    await waitFor(() => expect(writes).toHaveLength(2));
    expect(writes[1]!.allowedHosts).toEqual(writes[0]!.allowedHosts);
    expect(writes[1]!.allowedHosts).toContain("other.example");
  });
});
