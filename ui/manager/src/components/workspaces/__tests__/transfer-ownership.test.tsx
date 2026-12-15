import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { ShareDialog } from "@/components/workspaces/share-dialog";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";
import { toast } from "sonner";

const RESOURCE_ID = "aaaaaaaaaaaaaaaaaaaaaaaa";
const SHARES = `*/descriptorstore/descriptors/${RESOURCE_ID}/shares`;

/** Flipped per test; read lazily by the mock below. */
const authState = { roles: ["eddi-editor"] as string[] };

vi.mock("@eddi/app-kit/hooks/use-auth", () => ({
  useAuth: () => ({
    authenticated: true,
    loading: false,
    user: null,
    roles: authState.roles,
    // "keycloak", not "none": `useHasRole` short-circuits to true when auth is
    // off, so a harness left on "none" would report every caller as an admin
    // and this whole file would pass without testing the gate.
    method: "keycloak",
    login: () => {},
    logout: () => {},
  }),
  useHasRole: (role: string) => authState.roles.includes(role),
}));

function shareInfo(overrides: Record<string, unknown> = {}) {
  return {
    resourceId: RESOURCE_ID,
    ownerId: "alice",
    spaceId: "user:alice",
    visibility: "space",
    grants: [],
    callerLevel: "OWN",
    ...overrides,
  };
}

/**
 * Reassigning a resource's owner.
 *
 * Not the same operation as granting someone `OWN`, and the difference is why
 * this control has to exist separately:
 *
 * - Granting OWN *adds* an owner, and requires being the owner yourself.
 * - Transferring *replaces* the owner, and is `@RolesAllowed("eddi-admin")`.
 *
 * So when a resource's owner leaves the organisation, nobody remaining can
 * grant themselves access through the sharing section — there is no owner left
 * to do it. EDDI documents that as the case the endpoint is for. The Manager
 * implemented the call in `sharing.ts` and never rendered a way to reach it, so
 * the function had zero call sites outside its own module.
 */
describe("ShareDialog — transfer ownership", () => {
  const props = { open: true, onClose: vi.fn(), resourceId: RESOURCE_ID, resourceName: "Test Agent" };

  beforeEach(() => {
    vi.clearAllMocks();
    authState.roles = ["eddi-admin"];
    vi.spyOn(toast, "error").mockImplementation(() => "id");
    vi.spyOn(toast, "success").mockImplementation(() => "id");
    server.use(http.get(SHARES, () => HttpResponse.json(shareInfo())));
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("is offered to an administrator", async () => {
    renderWithProviders(<ShareDialog {...props} />);

    await waitFor(() => {
      expect(screen.getByTestId("transfer-ownership")).toBeInTheDocument();
    });
  });

  it("is withheld from an editor who owns the resource", async () => {
    // Owning it is not enough — the endpoint is admin-only, so offering the
    // control to an owner would teach them the product is broken.
    authState.roles = ["eddi-editor"];

    renderWithProviders(<ShareDialog {...props} />);

    await waitFor(() => {
      expect(screen.getByTestId("share-owner-line")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("transfer-ownership")).not.toBeInTheDocument();
  });

  it("is offered to an administrator who does NOT own the resource", async () => {
    // The case the endpoint exists for: the owner has left, so nobody holds
    // OWN and the sharing section above is hidden. Without this, the resource
    // is unreachable.
    server.use(http.get(SHARES, () => HttpResponse.json(shareInfo({ callerLevel: "VIEW" }))));

    renderWithProviders(<ShareDialog {...props} />);

    await waitFor(() => {
      expect(screen.getByTestId("transfer-ownership")).toBeInTheDocument();
    });
    expect(screen.queryByTestId("share-submit")).not.toBeInTheDocument();
  });

  it("asks before it transfers, and names who loses control", async () => {
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();

    await waitFor(() => expect(screen.getByTestId("transfer-subject-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("transfer-subject-input"), "user:bob");

    const writes: string[] = [];
    server.use(
      http.put(`${SHARES}/owner`, ({ request }) => {
        const params = new URL(request.url).searchParams;
        if (params.get("dryRun") !== "true") writes.push(request.url);
        return HttpResponse.json({ updated: [], skipped: [], dryRun: params.get("dryRun") === "true" });
      }),
    );

    await user.click(screen.getByTestId("transfer-submit"));

    // First click arms rather than acts: it only asks what the transfer would reach.
    expect(await screen.findByTestId("transfer-warning")).toHaveTextContent("alice");
    expect(writes).toEqual([]);
  });

  it("lists every other resource that changes owner before the transfer is confirmed", async () => {
    // The transfer cascades over what the resource references, whoever owns it:
    // Bob's LLM config, which Alice's agent merely uses, becomes Carol's too.
    const requests: { dryRun: boolean; cascade: string | null }[] = [];
    const reach = [
      { id: RESOURCE_ID, name: "Test Agent" },
      { id: "bbbbbbbbbbbbbbbbbbbbbbbb", name: "Bob's LLM config" },
      { id: "cccccccccccccccccccccccc", name: "Shared rule set" },
    ];
    server.use(
      http.put(`${SHARES}/owner`, ({ request }) => {
        const params = new URL(request.url).searchParams;
        const dryRun = params.get("dryRun") === "true";
        requests.push({ dryRun, cascade: params.get("cascade") });
        return HttpResponse.json({ updated: reach, skipped: [], dryRun });
      }),
    );
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("transfer-subject-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("transfer-subject-input"), "user:carol");

    await user.click(screen.getByTestId("transfer-submit"));

    const list = await screen.findByTestId("transfer-reach");
    expect(list).toHaveTextContent("Bob's LLM config");
    expect(list).toHaveTextContent("Shared rule set");
    // The resource itself is what the dialog is about, not something "also" changed.
    expect(list).not.toHaveTextContent("Test Agent");
    // Nothing was written to get that list.
    expect(requests).toEqual([{ dryRun: true, cascade: "true" }]);

    await user.click(screen.getByTestId("transfer-submit"));
    await waitFor(() => expect(requests).toHaveLength(2));
    expect(requests[1]).toEqual({ dryRun: false, cascade: "true" });
  });

  it("does not arm a transfer whose reach could not be read", async () => {
    let writes = 0;
    server.use(
      http.put(`${SHARES}/owner`, ({ request }) => {
        if (new URL(request.url).searchParams.get("dryRun") === "true") {
          return new HttpResponse("boom", { status: 500 });
        }
        writes += 1;
        return HttpResponse.json({ updated: [], skipped: [] });
      }),
    );
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("transfer-subject-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("transfer-subject-input"), "user:bob");

    await user.click(screen.getByTestId("transfer-submit"));

    await waitFor(() => expect(toast.error).toHaveBeenCalled());
    expect(screen.queryByTestId("transfer-warning")).not.toBeInTheDocument();
    expect(writes).toBe(0);
  });

  it("transfers on the second click", async () => {
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();

    await waitFor(() => expect(screen.getByTestId("transfer-subject-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("transfer-subject-input"), "user:bob");

    let ownerId: string | null = null;
    server.use(
      http.put(`${SHARES}/owner`, ({ request }) => {
        ownerId = new URL(request.url).searchParams.get("ownerId");
        return HttpResponse.json({ updated: [{ id: RESOURCE_ID, name: "Test Agent" }], skipped: [] });
      }),
    );

    await user.click(screen.getByTestId("transfer-submit"));
    await screen.findByTestId("transfer-warning");
    await user.click(screen.getByTestId("transfer-submit"));

    // The principal, not the subject: "user:bob" stored as an owner matches
    // nobody. The server resolves the name to the account.
    await waitFor(() => expect(ownerId).toBe("bob"));
  });

  it("withdraws the confirmation when the name is changed", async () => {
    // Bound to the subject it was shown for. With a plain flag, arming for
    // "bob" and then typing "carol" would hand carol the resource under a
    // warning that named bob.
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();

    await waitFor(() => expect(screen.getByTestId("transfer-subject-input")).toBeInTheDocument());
    const input = screen.getByTestId("transfer-subject-input");
    await user.type(input, "user:bob");
    server.use(http.put(`${SHARES}/owner`, () => HttpResponse.json({ updated: [], skipped: [], dryRun: true })));
    await user.click(screen.getByTestId("transfer-submit"));
    expect(await screen.findByTestId("transfer-warning")).toBeInTheDocument();

    await user.type(input, "x");

    expect(screen.queryByTestId("transfer-warning")).not.toBeInTheDocument();
  });

  it("refuses an empty subject without contacting the server", async () => {
    renderWithProviders(<ShareDialog {...props} />);
    const user = userEvent.setup();

    await waitFor(() => expect(screen.getByTestId("transfer-submit")).toBeInTheDocument());

    expect(screen.getByTestId("transfer-submit")).toBeDisabled();
    await user.click(screen.getByTestId("transfer-submit"));
    expect(screen.queryByTestId("transfer-warning")).not.toBeInTheDocument();
  });
});

/**
 * The dialog is reachable from the workflow and extension listings now, not
 * just the agents page. Sharing is by descriptor id and works on any resource,
 * so refreshing only the agent queries left the ownership badge and
 * `callerLevel` on those pages showing the state from before the share.
 */
describe("ShareDialog — cache invalidation follows where the dialog is used", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    authState.roles = ["eddi-admin"];
    vi.spyOn(toast, "success").mockImplementation(() => "id");
    server.use(http.get(SHARES, () => HttpResponse.json(shareInfo())));
  });

  afterEach(() => vi.restoreAllMocks());

  it("refreshes the workflow and resource listings, not only the agent ones", async () => {
    const { queryClient } = renderWithProviders(
      <ShareDialog open onClose={vi.fn()} resourceId={RESOURCE_ID} />,
    );
    const invalidate = vi.spyOn(queryClient, "invalidateQueries");
    const user = userEvent.setup();

    await waitFor(() => expect(screen.getByTestId("share-subject-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("share-subject-input"), "user:bob");
    server.use(http.post(SHARES, () => HttpResponse.json({ updated: [], skipped: [] })));
    await user.click(screen.getByTestId("share-submit"));

    await waitFor(() => {
      const keys = invalidate.mock.calls
        .map((c) => JSON.stringify((c[0] as { queryKey?: unknown })?.queryKey))
        .join(" ");
      expect(keys).toContain('["agents"');
      expect(keys).toContain('["workflows"]');
      expect(keys).toContain('["resources"]');
    });
  });
});
