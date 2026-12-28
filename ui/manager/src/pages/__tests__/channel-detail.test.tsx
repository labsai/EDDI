import { describe, it, expect, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { Toaster, toast } from "sonner";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { ThemeProvider } from "@eddi/ui";
import { server } from "@eddi/app-kit/test/mocks/server";
import { createTestQueryClient, renderPage, userEvent } from "@eddi/app-kit/test/test-utils";
import { NavigationGuardDialog } from "@eddi/app-kit/components/shared/navigation-guard-dialog";
import { Link, Route, RouterProvider, Routes, createMemoryRouter, useNavigate } from "react-router-dom";
import { ChannelDetailPage } from "@/pages/channel-detail";
import { withEmailFixedKeys } from "@/lib/email-channel";

const guard = vi.hoisted(() => ({ allowNextNavigation: vi.fn(), dirty: vi.fn() }));
vi.mock("@eddi/app-kit/hooks/use-unsaved-changes-guard", async (importOriginal) => {
  const actual = await importOriginal<typeof import("@eddi/app-kit/hooks/use-unsaved-changes-guard")>();
  return {
    ...actual,
    // What the page last asked the guard to protect.
    allowNextNavigation: () => {
      guard.allowNextNavigation();
      actual.allowNextNavigation();
    },
    useUnsavedChangesGuard: (dirty: boolean) => {
      guard.dirty(dirty);
      return actual.useUnsavedChangesGuard(dirty);
    },
  };
});

function renderChannelDetail(id = "ch1", version = 1, withToaster = false, tab?: string) {
  return renderPage(
    `/manage/channels/${id}?version=${version}${tab ? `&tab=${tab}` : ""}`,
    withToaster ? (
      <>
        <Toaster />
        <ChannelDetailPage />
      </>
    ) : (
      <ChannelDetailPage />
    ),
    "/manage/channels/:id",
  );
}

describe("ChannelDetailPage — a bare link whose version lookup fails", () => {
  it("shows the retry state instead of opening a version cached from an earlier visit", async () => {
    // An earlier visit left version 2 in the cache; the lookup on this visit fails.
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 30_000 } } });
    queryClient.setQueryData(["channels", "ch1", "currentVersion"], 2);
    let lookups = 0;
    const versionsRead: (string | null)[] = [];
    server.use(
      http.get("*/channelstore/channels/:id/currentversion", () => {
        lookups += 1;
        return lookups === 1 ? new HttpResponse(null, { status: 500 }) : HttpResponse.json(3);
      }),
      http.get("*/channelstore/channels/:id", ({ request }) => {
        versionsRead.push(new URL(request.url).searchParams.get("version"));
        return undefined;
      }),
    );
    const user = userEvent.setup();
    renderPage("/manage/channels/ch1", <ChannelDetailPage />, "/manage/channels/:id", queryClient);

    const error = await screen.findByTestId("channel-version-error");
    expect(versionsRead).toEqual([]);

    await user.click(within(error).getByTestId("error-state-retry"));
    await screen.findByTestId("save-channel-btn");
    expect(versionsRead).toContain("3");
    expect(versionsRead).not.toContain("2");
  });
});

describe("ChannelDetailPage", () => {
  it("renders loading skeleton initially", () => {
    renderChannelDetail();
    expect(screen.getByTestId("channel-detail-loading")).toBeInTheDocument();
  });

  it("displays channel name after loading", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByText("Engineering Slack")).toBeInTheDocument();
    });
  });

  it("shows save and delete buttons", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByTestId("save-channel-btn")).toBeInTheDocument();
      expect(screen.getByTestId("delete-channel-btn")).toBeInTheDocument();
    });
  });

  it("renders General section with name and type inputs", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByTestId("channel-name-input")).toBeInTheDocument();
      expect(screen.getByTestId("channel-type-select")).toBeInTheDocument();
    });
  });

  it("renders Platform Configuration section with channel ID", async () => {
    renderChannelDetail();

    await waitFor(() => {
      const channelIdInput = screen.getByTestId("channel-id-input");
      expect(channelIdInput).toBeInTheDocument();
      expect(channelIdInput).toHaveValue("C0123ABCDEF");
    });
  });

  it("renders target cards for each target", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByTestId("target-card-0")).toBeInTheDocument();
      expect(screen.getByTestId("target-card-1")).toBeInTheDocument();
    });
  });

  it("shows default badge on the default target", async () => {
    renderChannelDetail();

    await waitFor(() => {
      const defaultBadges = screen.getAllByText("default");
      expect(defaultBadges.length).toBeGreaterThanOrEqual(1);
    });
  });

  it("renders trigger keyword chips on the second target", async () => {
    renderChannelDetail();

    await waitFor(() => {
      // Trigger keywords render inside Badge as "{keyword}:" — use aria-label on remove buttons
      const targetCard = screen.getByTestId("target-card-1");
      expect(within(targetCard).getByLabelText("Remove faq")).toBeInTheDocument();
      expect(within(targetCard).getByLabelText("Remove help-me")).toBeInTheDocument();
    });
  });

  it("shows add target button", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByTestId("add-target-btn")).toBeInTheDocument();
    });
  });

  it("adds a new target card when add target is clicked", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("add-target-btn")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("add-target-btn"));

    expect(screen.getByTestId("target-card-2")).toBeInTheDocument();
  });

  it("allows editing the channel name", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("channel-name-input")).toBeInTheDocument();
    });

    const nameInput = screen.getByTestId("channel-name-input");
    await user.clear(nameInput);
    await user.type(nameInput, "Updated Channel");
    expect(nameInput).toHaveValue("Updated Channel");
  });

  it("renders the raw JSON toggle", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByText("Raw Configuration")).toBeInTheDocument();
    });
  });

  it("shows webhook URL section", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(
        screen.getByText(/\/integrations\/slack\/events/),
      ).toBeInTheDocument();
    });
  });

  it("shows required Bot Token Scopes", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByText("chat:write")).toBeInTheDocument();
      expect(screen.getByText("app_mentions:read")).toBeInTheDocument();
      expect(screen.getByText("im:history")).toBeInTheDocument();
    });
  });

  it("shows required Event Subscriptions", async () => {
    renderChannelDetail();

    await waitFor(() => {
      expect(screen.getByText("app_mention")).toBeInTheDocument();
      expect(screen.getByText("message.im")).toBeInTheDocument();
    });
  });

  it("renders all three target cards for ch2", async () => {
    renderChannelDetail("ch2", 2);

    await waitFor(() => {
      // ch2 has 3 targets (support, review-panel, observer)
      expect(screen.getByTestId("target-card-0")).toBeInTheDocument();
      expect(screen.getByTestId("target-card-1")).toBeInTheDocument();
      expect(screen.getByTestId("target-card-2")).toBeInTheDocument();
    });
  });

  it("shows target name inputs for ch2", async () => {
    renderChannelDetail("ch2", 2);

    await waitFor(() => {
      // ch2 target names should be populated in the name inputs
      const nameInput1 = screen.getByTestId("target-name-1") as HTMLInputElement;
      expect(nameInput1.value).toBe("review-panel");
    });
  });

  // ─── Interaction tests ──────────────────────────────────────────────────

  it("keeps a card's unsaved input with that card when a card above it is removed", async () => {
    // Cards were keyed by index: removing the first handed its local state (a
    // half-typed trigger) to whichever card slid into its slot.
    renderChannelDetail("ch2", 2);
    const user = userEvent.setup();
    await screen.findByTestId("target-card-2");

    await user.type(screen.getByTestId("target-trigger-input-1"), "half-typed");
    await user.click(screen.getByTestId("remove-target-0"));

    await waitFor(() => expect(screen.queryByTestId("target-card-2")).not.toBeInTheDocument());
    expect((screen.getByTestId("target-name-0") as HTMLInputElement).value).toBe("review-panel");
    expect((screen.getByTestId("target-trigger-input-0") as HTMLInputElement).value).toBe("half-typed");
    expect((screen.getByTestId("target-trigger-input-1") as HTMLInputElement).value).toBe("");
  });

  it("removes a target card when remove button is clicked", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("target-card-1")).toBeInTheDocument();
    });

    // Click the Remove button on the second target
    const targetCard = screen.getByTestId("target-card-1");
    const removeBtn = within(targetCard).getByText("Remove");
    await user.click(removeBtn);

    await waitFor(() => {
      expect(screen.queryByTestId("target-card-1")).not.toBeInTheDocument();
    });
  });

  it("sets a non-default target as default", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("target-card-1")).toBeInTheDocument();
    });

    // The second target is not default, it should have a "Set as Default" button
    const targetCard = screen.getByTestId("target-card-1");
    const setDefaultBtn = within(targetCard).getByText("Set as Default");
    await user.click(setDefaultBtn);

    // After clicking, the second target should now show the default badge
    await waitFor(() => {
      const defaultBadges = within(screen.getByTestId("target-card-1")).queryAllByText("default");
      expect(defaultBadges.length).toBeGreaterThanOrEqual(1);
    });
  });

  it("adds a trigger keyword via Enter key", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("target-card-0")).toBeInTheDocument();
    });

    const targetCard = screen.getByTestId("target-card-0");
    const triggerInput = within(targetCard).getByPlaceholderText("Add trigger...");
    await user.type(triggerInput, "billing{enter}");

    // The new trigger should appear as a chip
    await waitFor(() => {
      expect(within(targetCard).getByLabelText("Remove billing")).toBeInTheDocument();
    });
  });

  it("copies webhook URL to clipboard", async () => {
    const writeTextMock = vi.fn().mockResolvedValue(undefined);
    let clipboardSpy: ReturnType<typeof vi.spyOn> | undefined;
    if (!navigator.clipboard) {
      Object.defineProperty(navigator, 'clipboard', {
        value: { writeText: writeTextMock },
        configurable: true
      });
    } else {
      clipboardSpy = vi.spyOn(navigator.clipboard, 'writeText').mockImplementation(writeTextMock as never) as unknown as ReturnType<typeof vi.spyOn>;
    }

    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText(/\/integrations\/slack\/events/)).toBeInTheDocument();
    });

    // Click the Copy button next to the webhook URL
    const copyBtn = screen.getByText("Copy");
    await user.click(copyBtn);

    expect(writeTextMock).toHaveBeenCalledWith(
      expect.stringContaining("/integrations/slack/events")
    );

    // Restore clipboard spy to avoid leaking into other tests
    clipboardSpy?.mockRestore();
  });

  it("collapses a target card when header is clicked", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByTestId("target-card-0")).toBeInTheDocument();
    });

    // The target card should be expanded by default (showing name input)
    const targetCard = screen.getByTestId("target-card-0");
    expect(within(targetCard).getByTestId("target-name-0")).toBeInTheDocument();

    // Click the header to collapse
    // A real button now, so it is reachable from the keyboard and announces its state.
    const header = within(targetCard).getByTestId("target-header-0");
    expect(header.tagName).toBe("BUTTON");
    expect(header).toHaveAttribute("aria-expanded", "true");

    await user.click(header);
    expect(header).toHaveAttribute("aria-expanded", "false");
    // After collapsing, the name input should not be visible
    await waitFor(() => {
      expect(within(targetCard).queryByTestId("target-name-0")).not.toBeInTheDocument();
    });
  });

  it("expands raw JSON section", async () => {
    renderChannelDetail();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText("Raw Configuration")).toBeInTheDocument();
    });

    await user.click(screen.getByText("Raw Configuration"));

    await waitFor(() => {
      // The JSON should now be visible
      expect(screen.getByText(/"channelType"/)).toBeInTheDocument();
    });
  });

  // ── Regression: save/delete errors must be surfaced, not swallowed ─────────
  it("shows an error toast when saving fails (no silent failure)", async () => {
    server.use(
      http.put("*/channelstore/channels/:id", () =>
        HttpResponse.json(
          { message: "Duplicate trigger 'help' across targets" },
          { status: 400 },
        ),
      ),
    );
    renderChannelDetail("ch1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => {
      expect(screen.getByTestId("save-channel-btn")).toBeInTheDocument();
    });
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => {
      expect(screen.getByText(/Duplicate trigger/)).toBeInTheDocument();
    });
  });

  // ── Regression: renaming the default target keeps defaultTargetName valid ──
  it("keeps defaultTargetName in sync when the default target is renamed", async () => {
    let saved: { defaultTargetName?: string } | undefined;
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saved = (await request.json()) as { defaultTargetName?: string };
        return HttpResponse.json(
          { location: "/channelstore/channels/ch1?version=2" },
          { status: 200 },
        );
      }),
    );
    renderChannelDetail("ch1", 1);
    const user = userEvent.setup();
    // ch1 target[0] is named "default" and IS the default target.
    const nameInput = await screen.findByTestId("target-name-0");
    expect(nameInput).toHaveValue("default");
    await user.clear(nameInput);
    await user.type(nameInput, "renamed");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => {
      expect(saved?.defaultTargetName).toBe("renamed");
    });
  });

  it("keeps the form on screen after a save while the new version loads, and when that load fails", async () => {
    let releaseV2: () => void = () => {};
    const v2Gate = new Promise<void>((resolve) => {
      releaseV2 = resolve;
    });
    server.use(
      http.put("*/channelstore/channels/:id", () =>
        HttpResponse.json({ location: "/channelstore/channels/ch1?version=2" }, { status: 200 }),
      ),
      // Version 1 falls through to the default handler; version 2 is slow, then fails.
      http.get("*/channelstore/channels/ch1", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return undefined;
        await v2Gate;
        return HttpResponse.json({ message: "unavailable" }, { status: 503 });
      }),
    );
    renderChannelDetail("ch1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("save-channel-btn"));
    // The URL has moved to version 2 and its GET is still pending: the form stays.
    await waitFor(() => {
      expect(screen.queryByTestId("channel-detail-loading")).not.toBeInTheDocument();
      expect(screen.getByTestId("save-channel-btn")).toBeInTheDocument();
    });
    releaseV2();
    // The failed load of the saved version is a notice over the form, not an error page.
    await waitFor(() => {
      expect(screen.getByTestId("channel-detail-refetch-error")).toBeInTheDocument();
    }, { timeout: 5000 });
    expect(screen.queryByTestId("channel-detail-error")).not.toBeInTheDocument();
    expect(screen.getByTestId("save-channel-btn")).toBeInTheDocument();
  });

  it("keeps what was typed while the saved version loads, and leaves it unsaved for the guard", async () => {
    let releaseV2: () => void = () => {};
    let v2Served = false;
    let putServed = false;
    const v2Gate = new Promise<void>((resolve) => {
      releaseV2 = resolve;
    });
    server.use(
      http.put("*/channelstore/channels/:id", () => {
        putServed = true;
        return HttpResponse.json({ location: "/channelstore/channels/ch1?version=2" }, { status: 200 });
      }),
      // Version 2 is slow, then answers with the stored document (the default handler).
      http.get("*/channelstore/channels/ch1", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return undefined;
        await v2Gate;
        v2Served = true;
        return undefined;
      }),
    );
    renderChannelDetail("ch1", 1);
    const user = userEvent.setup();
    const nameInput = await screen.findByTestId("channel-name-input");
    const savedName = (nameInput as HTMLInputElement).value;
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => {
      expect(putServed).toBe(true);
      expect(screen.getByTestId("channel-name-input")).toBeInTheDocument();
      expect(guard.dirty).toHaveBeenLastCalledWith(false);
    });
    // The save answered; its version is still loading. The user goes on typing.
    await user.type(screen.getByTestId("channel-name-input"), " renamed");
    await user.type(screen.getByTestId("target-trigger-input-0"), "half-typed");
    expect(guard.dirty).toHaveBeenLastCalledWith(true);

    releaseV2();
    // Once the saved version has loaded the typed text is still there, and still unsaved.
    await waitFor(() => expect(v2Served).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(screen.getByTestId("channel-name-input")).toHaveValue(`${savedName} renamed`);
    expect(screen.getByTestId("target-trigger-input-0")).toHaveValue("half-typed");
    expect(guard.dirty).toHaveBeenLastCalledWith(true);
  });

  it("keeps a half-typed trigger when the saved version loads over an unchanged draft", async () => {
    let releaseV2: () => void = () => {};
    let v2Requested = false;
    let v2Served = false;
    const v2Gate = new Promise<void>((resolve) => {
      releaseV2 = resolve;
    });
    server.use(
      http.put("*/channelstore/channels/:id", () =>
        HttpResponse.json({ location: "/channelstore/channels/ch1?version=2" }, { status: 200 }),
      ),
      http.get("*/channelstore/channels/ch1", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return undefined;
        v2Requested = true;
        await v2Gate;
        v2Served = true;
        return undefined;
      }),
    );
    renderChannelDetail("ch1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("save-channel-btn"));
    // The URL has moved to version 2 and its GET is pending: the form is up.
    await waitFor(() => expect(v2Requested).toBe(true));
    await user.type(await screen.findByTestId("target-trigger-input-0"), "half-typed");

    releaseV2();
    await waitFor(() => expect(v2Served).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(screen.getByTestId("target-trigger-input-0")).toHaveValue("half-typed");
  });

  it("lets the navigation after a delete through the unsaved-changes guard", async () => {
    // The draft is still dirty when navigate() runs (setBaseline has not
    // re-rendered), so without the bypass the blocker would hold the user on a
    // page whose channel no longer exists.
    guard.allowNextNavigation.mockClear();
    server.use(
      http.delete("*/channelstore/channels/:id", () => new HttpResponse(null, { status: 204 })),
    );
    // A data router, so the blocker is really there (a MemoryRouter has none).
    const router = createMemoryRouter(
      [
        {
          path: "*",
          element: (
            <>
              <NavigationGuardDialog />
              <Routes>
                <Route path="/manage/channels/:id" element={<ChannelDetailPage />} />
                <Route path="/manage/channels" element={<div data-testid="channel-list" />} />
              </Routes>
            </>
          ),
        },
      ],
      { initialEntries: ["/manage/channels/ch1?version=1"] },
    );
    render(
      <QueryClientProvider client={createTestQueryClient()}>
        <ThemeProvider defaultTheme="light" storageKey="eddi-theme-test">
          <RouterProvider router={router} />
        </ThemeProvider>
      </QueryClientProvider>,
    );
    const user = userEvent.setup();
    // A dirty draft: without the bypass, leaving would ask to discard it.
    const nameInput = await screen.findByTestId("channel-name-input");
    await user.type(nameInput, " edited");
    await user.click(screen.getByTestId("delete-channel-btn"));
    await user.click(await screen.findByTestId("alert-dialog-confirm"));
    expect(await screen.findByTestId("channel-list")).toBeInTheDocument();
    expect(screen.queryByTestId("unsaved-confirm")).not.toBeInTheDocument();
    expect(guard.allowNextNavigation).toHaveBeenCalledTimes(1);
  });
});

describe("ChannelDetailPage — email integration", () => {
  const emailChannel = {
    name: "Invoices Mailbox",
    channelType: "email",
    platformConfig: {
      connection: "exchange-mailbox",
      host: "outlook.office365.com",
      address: "invoices@example.com",
    },
    targets: [
      { name: "default", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null },
      { name: "urgent", type: "AGENT", targetId: "agent2", triggers: ["urgent"], observeMode: false, observeConfig: null },
    ],
    defaultTargetName: "default",
  };

  // Listed first: msw tries handlers in the order given, and a per-test `:id` handler
  // would otherwise answer the descriptors request with the channel itself.
  function installHandlers(...handlers: Parameters<typeof server.use>) {
    server.use(http.get("*/channelstore/channels/descriptors", () => HttpResponse.json([])), ...handlers);
  }

  function useEmailChannel() {
    installHandlers(http.get("*/channelstore/channels/:id", () => HttpResponse.json(emailChannel)));
  }

  // The integration's own descriptor, without a level: unrestricted, so the Mail
  // control tab offers its controls (a missing descriptor offers nothing). Added
  // after a test's own `channels/:id` handler, which would otherwise answer the
  // descriptors request too (MSW tries the newest handler first).
  function withOwnDescriptor() {
    server.use(
      http.get("*/channelstore/channels/descriptors", () =>
        HttpResponse.json([{ resource: "eddi://ai.labs.channel/channelstore/channels/mail1?version=1", name: "Invoices Mailbox", lastModifiedOn: 0 }]),
      ),
    );
  }

  it("puts the sender lists, roles and send-out in the Mail control tab, with a pointer from the Settings view", async () => {
    useEmailChannel();
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    expect(await screen.findByTestId("email-mail-control-pointer")).toBeInTheDocument();
    expect(screen.queryByTestId("email-sender-lists")).toBeNull();
    expect(screen.getByTestId("channel-tab-settings")).toHaveAttribute("aria-selected", "true");
    await user.click(screen.getByTestId("channel-tab-mail-control"));
    expect(await screen.findByTestId("mail-control-tab")).toBeInTheDocument();
    expect(screen.getByTestId("mail-control-section-senders")).toBeInTheDocument();
    expect(screen.getByTestId("mail-control-section-approval")).toBeInTheDocument();
    expect(screen.getByTestId("email-platform-fields")).not.toBeVisible();
  });

  it("a stored channel type spelled EMAIL still gets the Mail control tab and its pointer", async () => {
    installHandlers(http.get("*/channelstore/channels/:id", () => HttpResponse.json({ ...emailChannel, channelType: "EMAIL" })));
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    expect(await screen.findByTestId("email-mail-control-pointer")).toBeInTheDocument();
    expect(screen.getByTestId("channel-tab-mail-control")).toBeInTheDocument();
  });

  it("opens on the Mail control tab from a ?tab=mail-control link", async () => {
    useEmailChannel();
    renderPage("/manage/channels/mail1?version=1&tab=mail-control", <ChannelDetailPage />, "/manage/channels/:id");
    expect(await screen.findByTestId("mail-control-section-senders")).toBeVisible();
    expect(screen.getByTestId("channel-tab-mail-control")).toHaveAttribute("aria-selected", "true");
  });

  it("offers an administrator the sections even when the integration's descriptor is missing", async () => {
    // Auth is off here, which makes the user an administrator; no descriptor names mail1.
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    expect(await screen.findByTestId("email-senders-allow-input")).toBeEnabled();
    expect(screen.queryByTestId("mail-control-access-unknown")).toBeNull();
  });

  it("applies no section while the Settings view holds unsaved changes", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.type(await screen.findByTestId("channel-name-input"), " 2");
    await user.click(screen.getByTestId("channel-tab-mail-control"));
    expect(await screen.findByTestId("mail-control-save-first")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeDisabled());
    expect(screen.getByTestId("mail-control-gate-max-turns")).toBeDisabled();
  });

  it("keeps a section's unapplied edit across a switch to Settings, and guards leaving with it", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("mail-control-gate-budget"), "3");
    await waitFor(() => expect(guard.dirty).toHaveBeenLastCalledWith(true));
    expect(screen.getByTestId("channel-tab-mail-control-dirty")).toBeInTheDocument();
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.click(screen.getByTestId("channel-tab-mail-control"));
    expect(screen.getByTestId("mail-control-gate-budget")).toHaveValue("3");
    expect(guard.dirty).toHaveBeenLastCalledWith(true);
  });

  it("keeps one section's unapplied edit when another section's save moves the page to a new version", async () => {
    useEmailChannel();
    server.use(
      http.put("*/channelstore/channels/:id", () =>
        new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=2" } }),
      ),
    );
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("mail-control-gate-budget"), "3");
    // The Settings view (hidden) has its own target cards: use the tab's.
    const tab = screen.getByTestId("mail-control-tab");
    await user.selectOptions(within(tab).getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    expect(screen.getByTestId("mail-control-gate-budget")).toHaveValue("3");
  });

  it("moves focus to the Mail control tab from the Settings view's pointer, and supports Home and End", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    const pointer = await screen.findByTestId("email-mail-control-pointer");
    await user.click(within(pointer).getByRole("button"));
    expect(screen.getByTestId("channel-tab-mail-control")).toHaveFocus();
    await user.keyboard("{Home}");
    expect(screen.getByTestId("channel-tab-settings")).toHaveFocus();
    expect(screen.getByTestId("channel-tab-settings")).toHaveAttribute("aria-selected", "true");
    await user.keyboard("{End}");
    expect(screen.getByTestId("channel-tab-mail-control")).toHaveAttribute("aria-selected", "true");
  });

  it("points a tab at its panel only once that panel is rendered", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const tab = await screen.findByTestId("channel-tab-mail-control");
    expect(tab).not.toHaveAttribute("aria-controls");
    expect(screen.getByTestId("channel-tab-settings")).toHaveAttribute("aria-controls", "channel-panel-settings");
    await userEvent.setup().click(tab);
    expect(tab).toHaveAttribute("aria-controls", "channel-panel-mail-control");
    expect(document.getElementById("channel-panel-mail-control")).not.toBeNull();
  });

  it("edits the sender lists on their own, then reloads the version that change wrote", async () => {
    // A targeted change is a new version: staying on the old one would let the
    // next whole-document save write the old lists back.
    const versions: string[] = [];
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        const version = new URL(request.url).searchParams.get("version") ?? "";
        versions.push(version);
        // Version 2 is the one the sender change wrote: it carries the new list.
        return HttpResponse.json(
          version === "2"
            ? { ...emailChannel, platformConfig: { ...emailChannel.platformConfig, senderAllowlist: "alice@partner.com" } }
            : emailChannel,
        );
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    // The sender lists are applied on their own, in the Mail control tab.
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    expect(screen.queryByTestId("email-sender-allowlist")).toBeNull();

    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));

    await waitFor(() => expect(versions).toContain("2"));
  });

  it("blocks Save while the version a sender change wrote has not loaded, so the old lists are not written back", async () => {
    let failedVersionReads = 0;
    let updates = 0;
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") {
          failedVersionReads += 1;
          return HttpResponse.json({ error: "down" }, { status: 500 });
        }
        return HttpResponse.json(emailChannel);
      }),
      http.put("*/channelstore/channels/:id", () => {
        updates += 1;
        return new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=3" } });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    // The sender lists are applied on their own, in the Mail control tab.
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    expect(screen.getByTestId("save-channel-btn")).toBeEnabled();

    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));

    await waitFor(() => expect(failedVersionReads).toBeGreaterThan(0));
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeDisabled());
    await user.click(screen.getByTestId("save-channel-btn"));
    expect(updates).toBe(0);
  });

  it("adopts the stored version after a sender change, so the next save carries the stored host and the new lists", async () => {
    let saved: { platformConfig?: Record<string, string> } | undefined;
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) =>
        HttpResponse.json(
          new URL(request.url).searchParams.get("version") === "2"
            ? { ...emailChannel, platformConfig: { ...emailChannel.platformConfig, host: "stored-host.example.com", senderAllowlist: "alice@partner.com" } }
            : emailChannel,
        ),
      ),
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saved = (await request.json()) as typeof saved;
        return new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=3" } });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    // The sender lists are applied on their own, in the Mail control tab.
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());

    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeEnabled());
    // The tab stayed selected across the version move; the host is on the Settings view.
    expect(screen.getByTestId("channel-tab-mail-control")).toHaveAttribute("aria-selected", "true");
    await user.click(screen.getByTestId("channel-tab-settings"));
    await waitFor(() => expect(screen.getByTestId("email-host")).toHaveValue("stored-host.example.com"));
    await user.click(screen.getByTestId("save-channel-btn"));

    await waitFor(() => expect(saved).toBeDefined());
    expect(saved?.platformConfig?.host).toBe("stored-host.example.com");
    expect(saved?.platformConfig?.senderAllowlist).toBe("alice@partner.com");
  });

  it("keeps an applied approval policy after a save that removed a target while the form was edited", async () => {
    // Version 1 is seeded; each PUT stores the next version, once the test lets it finish.
    const versions: Record<string, unknown>[] = [
      // As the page itself stores one: with the fixed keys, so undoing an edit makes the form clean.
      { ...emailChannel, platformConfig: withEmailFixedKeys(emailChannel.platformConfig) },
    ];
    let finish: () => void = () => {};
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        const version = Number(new URL(request.url).searchParams.get("version") ?? "1");
        return HttpResponse.json(versions[version - 1]);
      }),
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        const body = (await request.json()) as Record<string, unknown>;
        await new Promise<void>((resolve) => { finish = () => { finish = () => {}; resolve(); }; });
        versions.push(body);
        return new HttpResponse(null, { status: 200, headers: { Location: `/channelstore/channels/mail1?version=${versions.length}` } });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    const settle = async (count: number) => {
      await waitFor(() => { finish(); expect(versions).toHaveLength(count); });
    };

    // Save without the first target, and edit the name while the PUT runs.
    await user.click(await screen.findByTestId("remove-target-0"));
    await user.click(screen.getByTestId("save-channel-btn"));
    await user.type(screen.getByTestId("channel-name-input"), "X");
    await settle(2);
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    // Undone: the form is what was stored.
    await user.type(screen.getByTestId("channel-name-input"), "{Backspace}");

    // Apply a policy, and rename the target in Settings while that runs.
    await user.click(screen.getByTestId("channel-tab-mail-control"));
    const tab = await screen.findByTestId("mail-control-tab");
    await waitFor(() => expect(within(tab).getByTestId("target-approval-policy-0")).toBeEnabled());
    await user.selectOptions(within(tab).getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.type(screen.getByTestId("target-name-0"), "2");
    await settle(3);
    expect((versions[2]!.targets as Record<string, unknown>[])[0]).toMatchObject({ name: "urgent", approvalPolicy: "everyTurn" });
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v3 ·"));

    // The next save must not write the policy from before the Apply back.
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeEnabled());
    await user.click(screen.getByTestId("save-channel-btn"));
    await settle(4);
    expect((versions[3]!.targets as Record<string, unknown>[])[0]).toMatchObject({ name: "urgent2", approvalPolicy: "everyTurn" });
  });

  it("warns when the adopted version removed a target that an unsaved routing edit still holds", async () => {
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    installHandlers(
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return HttpResponse.json(emailChannel);
        await held;
        // Someone else removed the "urgent" target meanwhile.
        return HttpResponse.json({ ...emailChannel, targets: emailChannel.targets.slice(0, 1) });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    // The new version is still loading; the editor changes the routing in Settings.
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.type(screen.getByTestId("target-name-0"), "-desk");
    release();

    expect(await screen.findByTestId("channel-adoption-removed")).toHaveTextContent("urgent");
    expect(screen.getByTestId("target-name-1")).toHaveValue("urgent");
  });

  it("names the target and the approval field when a stored value replaced the one set in Settings", async () => {
    const withPolicy = (approvalPolicy: string) => ({
      ...emailChannel,
      targets: [{ ...emailChannel.targets[0], approvalPolicy }, ...emailChannel.targets.slice(1)],
    });
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    installHandlers(
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return HttpResponse.json(withPolicy("none"));
        await held;
        return HttpResponse.json(withPolicy("everyTurn"));
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    await user.click(screen.getByTestId("channel-tab-settings"));
    const card = within(screen.getByTestId("target-card-0"));
    await user.selectOptions(card.getByTestId("target-approval-policy-0"), "actions");
    release();

    expect(await screen.findByTestId("channel-adoption-replaced")).toHaveTextContent(`${emailChannel.targets[0]!.name} – Approval before acting`);
    expect(card.getByTestId("target-approval-policy-0")).toHaveValue("everyTurn");
  });

  it("keeps the policy of a renamed card when the store gave the new name to another target, and says so", async () => {
    const shared = { ...emailChannel.targets[0]!, targetId: "shared" };
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    installHandlers(
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        const strict = { ...shared, name: "strict", approvalPolicy: "everyTurn" };
        const loose = { ...shared, name: "loose", approvalPolicy: "none" };
        const doc = { ...emailChannel, targets: [strict, loose], defaultTargetName: "strict" };
        if (new URL(request.url).searchParams.get("version") !== "2") return HttpResponse.json(doc);
        await held;
        return HttpResponse.json({ ...doc, targets: [{ ...loose, name: "strict2" }], defaultTargetName: "strict2" });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.type(screen.getByTestId("target-name-0"), "2");
    release();

    expect(await screen.findByTestId("channel-adoption-kept")).toHaveTextContent("strict2 – Approval before acting");
    expect(within(screen.getByTestId("target-card-0")).getByTestId("target-approval-policy-0")).toHaveValue("everyTurn");
  });

  it("saves a change of the channel type although an approval edit fits no target any more", async () => {
    const puts: { version: string | null; type: string }[] = [];
    installHandlers(
      http.get("*/channelstore/channels/:id/currentversion", () => HttpResponse.json(2)),
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        const version = new URL(request.url).searchParams.get("version");
        puts.push({ version, type: ((await request.json()) as { channelType: string }).channelType });
        if (version === "1") return HttpResponse.json({ message: "conflict" }, { status: 409 });
        return HttpResponse.json({ location: "/channelstore/channels/mail1?version=3" }, { status: 200 });
      }),
      http.get("*/channelstore/channels/:id", ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "1") return HttpResponse.json(emailChannel);
        return HttpResponse.json({ ...emailChannel, targets: [{ ...emailChannel.targets[0], targetId: "agent9" }, emailChannel.targets[1]] });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    const tab = await screen.findByTestId("mail-control-tab");
    await waitFor(() => expect(within(tab).getByTestId("target-approval-policy-0")).toBeEnabled());
    await user.selectOptions(within(tab).getByTestId("target-approval-policy-0"), "everyTurn");
    await user.click(screen.getByTestId("mail-control-approval-apply"));
    expect(await screen.findByTestId("mail-control-approval-unmatched")).toBeInTheDocument();
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(puts).toEqual([{ version: "1", type: "email" }, { version: "2", type: "webhook" }]));
  });

  it("does not hold back a change of the channel type for sender edits in the tab it hides", async () => {
    const types: string[] = [];
    installHandlers(
      http.get("*/channelstore/channels/:id", () => HttpResponse.json(emailChannel)),
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        types.push(((await request.json()) as { channelType: string }).channelType);
        return HttpResponse.json({ location: "/channelstore/channels/mail1?version=2" }, { status: 200 });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.click(screen.getByTestId("save-channel-btn"));
    expect(types).toEqual([]);
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(types).toEqual(["webhook"]));
  });

  it("shows a revoked sender as gone on the target card, so editing the list does not bring it back", async () => {
    const withSenders = (allowedSenders: string[]) => ({
      ...emailChannel,
      targets: [{ ...emailChannel.targets[0], allowedSenders }, ...emailChannel.targets.slice(1)],
    });
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => (release = resolve));
    installHandlers(
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") !== "2") return HttpResponse.json(withSenders(["eve@x.com", "bob@x.com"]));
        await held;
        // Another administrator revoked eve and removed the second target.
        const v2 = withSenders(["bob@x.com"]);
        return HttpResponse.json({ ...v2, targets: v2.targets.slice(0, 1) });
      }),
    );
    withOwnDescriptor();
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    await user.click(screen.getByTestId("channel-tab-settings"));
    expect(screen.getByTestId("email-target-allowed-senders-0")).toHaveValue("eve@x.com, bob@x.com");
    await user.type(screen.getByTestId("target-name-0"), "-desk");
    release();
    await waitFor(() => expect(screen.getByTestId("email-target-allowed-senders-0")).toHaveValue("bob@x.com"));
    expect(await screen.findByTestId("channel-adoption-replaced")).toHaveTextContent("Allowed senders for this target");
    expect(screen.getByTestId("target-name-0")).toHaveValue(`${emailChannel.targets[0]!.name}-desk`);
    // Typing goes on from what is shown, the separator included.
    await user.type(screen.getByTestId("email-target-allowed-senders-0"), ", amy@x.com");
    expect(screen.getByTestId("email-target-allowed-senders-0")).toHaveValue("bob@x.com, amy@x.com");
  });

  it("merges nothing into an older version of its own once a later save superseded it", async () => {
    let releaseV2: () => void = () => {};
    const v2Gate = new Promise<void>((resolve) => (releaseV2 = resolve));
    let releasePut: () => void = () => {};
    const putGate = new Promise<void>((resolve) => (releasePut = resolve));
    const puts: string[] = [];
    installHandlers(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        const version = new URL(request.url).searchParams.get("version") ?? "";
        puts.push(version);
        if (version === "2") await putGate;
        return HttpResponse.json({ location: `/channelstore/channels/mail1?version=${Number(version) + 1}` }, { status: 200 });
      }),
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") await v2Gate;
        return HttpResponse.json(emailChannel);
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1",
      <>
        <Link to="/manage/channels/mail1?version=2" data-testid="second-version">second version</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await screen.findByTestId("channel-name-input");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    // Version 2 never loads before the next save writes version 3, edited meanwhile.
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeEnabled());
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(puts).toEqual(["1", "2"]));
    await user.type(screen.getByTestId("channel-name-input"), "X");
    releasePut();
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v3 ·"));

    await user.click(screen.getByTestId("second-version"));
    releaseV2();
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    await waitFor(() => expect(screen.getByTestId("channel-name-input")).toHaveValue(emailChannel.name));
  });

  it("guards leaving the page while sender entries are added but not applied", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1, false, "mail-control");
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    const leaveIsHeld = () => !window.dispatchEvent(new Event("beforeunload", { cancelable: true }));
    expect(leaveIsHeld()).toBe(false);

    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    expect(leaveIsHeld()).toBe(true);
    // The editor holding the edits stays usable: they are not a dirty page draft.
    expect(screen.getByTestId("email-senders-apply")).toBeEnabled();

    await user.click(screen.getByTestId("email-senders-discard"));
    expect(leaveIsHeld()).toBe(false);
  });

  it("refuses a page Save while sender entries are unapplied, and keeps them", async () => {
    useEmailChannel();
    let saved = 0;
    installHandlers(
      http.put("*/channelstore/channels/:id", () => {
        saved += 1;
        return new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=2" } });
      }),
    );
    renderChannelDetail("mail1", 1, false, "mail-control");
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.type(screen.getByTestId("email-host"), ".example");
    await user.click(screen.getByTestId("save-channel-btn"));

    // Nothing was sent, and the entries are still queued in the tab.
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(saved).toBe(0);
    expect(screen.getByTestId("email-senders-apply")).toBeInTheDocument();
    expect(screen.getByText("alice@partner.com")).toBeInTheDocument();
  });

  it("lets a switch to another channel type be saved while a hidden section still holds an edit", async () => {
    let saved: Record<string, unknown> | undefined;
    useEmailChannel();
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saved = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=2" } });
      }),
    );
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await user.type(await screen.findByTestId("mail-control-gate-budget"), "3");
    await waitFor(() => expect(guard.dirty).toHaveBeenLastCalledWith(true));
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(saved).toBeDefined());
    expect(saved).toMatchObject({ channelType: "webhook" });
    expect(saved).not.toHaveProperty("emailControl");
  });

  it("unblocks Save when a version newer than the sender change loads", async () => {
    let failedVersionReads = 0;
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") {
          failedVersionReads += 1;
          return HttpResponse.json({ error: "down" }, { status: 500 });
        }
        return HttpResponse.json(emailChannel);
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail1?version=3&tab=mail-control">newer version</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(failedVersionReads).toBeGreaterThan(0));

    await user.click(screen.getByRole("link", { name: "newer version" }));
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeEnabled());
  });

  it("leaves another channel's pending entries alone when an earlier Apply finishes", async () => {
    let release!: () => void;
    const held = new Promise<void>((resolve) => (release = resolve));
    let answered = false;
    installHandlers(
      http.get("*/channelstore/channels/:id", () => HttpResponse.json(emailChannel)),
      http.post("*/channelstore/channels/:id/email-senders", async () => {
        await held;
        answered = true;
        return HttpResponse.json({
          previousVersion: 1, version: 2, changed: true, allow: ["alice@partner.com"], block: [],
          added: ["allow:alice@partner.com"], removed: [], unchanged: [], warnings: [],
        });
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail2?version=1&tab=mail-control">other channel</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await user.click(screen.getByRole("link", { name: "other channel" }));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "dave@partner.com{Enter}");
    release();

    await waitFor(() => expect(answered).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 200));
    expect(screen.getByText("dave@partner.com")).toBeInTheDocument();
  });

  it("drops the applied entries even when the page had moved to another channel", async () => {
    let release!: () => void;
    const held = new Promise<void>((resolve) => (release = resolve));
    let answered = false;
    installHandlers(
      http.get("*/channelstore/channels/:id", () => HttpResponse.json(emailChannel)),
      http.post("*/channelstore/channels/:id/email-senders", async () => {
        await held;
        answered = true;
        return HttpResponse.json({
          previousVersion: 1, version: 2, changed: true, allow: ["alice@partner.com"], block: [],
          added: ["allow:alice@partner.com"], removed: [], unchanged: [], warnings: [],
        });
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail2?version=1&tab=mail-control">other channel</Link>
        <Link to="/manage/channels/mail1?version=1&tab=mail-control">first channel</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await user.click(screen.getByRole("link", { name: "other channel" }));
    release();
    await waitFor(() => expect(answered).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 200));

    await user.click(screen.getByRole("link", { name: "first channel" }));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    expect(screen.queryByTestId("email-senders-apply")).toBeNull();
  });

  it("drops a channel's unapplied sender entries when the page moves to another channel", async () => {
    // Leaving past the guard discards them: coming back must not offer them again.
    useEmailChannel();
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail2?version=1&tab=mail-control">other channel</Link>
        <Link to="/manage/channels/mail1?version=1&tab=mail-control">first channel</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    expect(screen.getByTestId("email-senders-apply")).toBeEnabled();

    await user.click(screen.getByRole("link", { name: "other channel" }));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.click(screen.getByRole("link", { name: "first channel" }));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());

    expect(screen.queryByText("alice@partner.com")).toBeNull();
    expect(screen.queryByTestId("email-senders-apply")).toBeNull();
  });

  it("ignores a late Apply after a trip to another version and back", async () => {
    let release!: () => void;
    const held = new Promise<void>((resolve) => (release = resolve));
    let answered = false;
    const versions: string[] = [];
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        versions.push(new URL(request.url).searchParams.get("version") ?? "");
        return HttpResponse.json(emailChannel);
      }),
      http.post("*/channelstore/channels/:id/email-senders", async () => {
        await held;
        answered = true;
        return HttpResponse.json({
          previousVersion: 2, version: 3, changed: true, allow: ["alice@partner.com"], block: [],
          added: ["allow:alice@partner.com"], removed: [], unchanged: [], warnings: [],
        });
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail1?version=2&tab=mail-control">second version</Link>
        <Link to="/manage/channels/mail1?version=1&tab=mail-control">first version</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await user.click(screen.getByRole("link", { name: "second version" }));
    await waitFor(() => expect(versions).toContain("2"));
    await user.click(screen.getByRole("link", { name: "first version" }));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeDisabled());
    release();

    await waitFor(() => expect(answered).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 200));
    expect(versions).not.toContain("3");
  });

  it("does not keep Save blocked on another channel when a sender change's version failed to load", async () => {
    let failedVersionReads = 0;
    installHandlers(
      http.get("*/channelstore/channels/:id", ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") {
          failedVersionReads += 1;
          return HttpResponse.json({ error: "down" }, { status: 500 });
        }
        return HttpResponse.json(emailChannel);
      }),
    );
    renderPage(
      "/manage/channels/mail1?version=1&tab=mail-control",
      <>
        <Link to="/manage/channels/mail2?version=1&tab=mail-control">other channel</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-senders-allow-input"), "alice@partner.com{Enter}");
    await user.click(screen.getByTestId("email-senders-apply"));
    await waitFor(() => expect(failedVersionReads).toBeGreaterThan(0));

    await user.click(screen.getByRole("link", { name: "other channel" }));
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeEnabled());
  });

  it("shows the email form and setup notes instead of a webhook URL", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    await waitFor(() => expect(screen.getByTestId("email-platform-fields")).toBeInTheDocument());
    expect(screen.getByTestId("email-host")).toHaveValue("outlook.office365.com");
    expect(screen.getByTestId("email-setup-section")).toBeInTheDocument();
    expect(screen.queryByText("Webhook URL")).toBeNull();
    expect(screen.getByTestId("target-trigger-hint-1").textContent).toContain("invoices+urgent@");
  });

  it("saves the fixed mode and transport keys and toasts the save-time warning", async () => {
    let saved: { platformConfig?: Record<string, string> } | undefined;
    useEmailChannel();
    installHandlers(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saved = (await request.json()) as typeof saved;
        return new HttpResponse(null, {
          status: 200,
          headers: {
            Location: "/channelstore/channels/mail1?version=2",
            "X-Eddi-Warnings": "email.tools-without-approvals",
          },
        });
      }),
    );
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("save-channel-btn")).toBeInTheDocument());
    await user.click(screen.getByTestId("save-channel-btn"));

    await waitFor(() => expect(saved?.platformConfig?.mode).toBe("trigger"));
    expect(saved?.platformConfig).toEqual({ ...emailChannel.platformConfig, mode: "trigger", transport: "imap" });
    await waitFor(() => expect(screen.getByText(/has tools and no tool approvals/)).toBeInTheDocument());
  });

  it("edits a target's mentions, addresses and allowed senders, saves them, and keeps an existing integration on actWhen always", async () => {
    let saved: { platformConfig?: Record<string, string>; targets?: Record<string, unknown>[] } | undefined;
    useEmailChannel();
    installHandlers(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        saved = (await request.json()) as typeof saved;
        return new HttpResponse(null, { status: 200, headers: { Location: "/channelstore/channels/mail1?version=2" } });
      }),
    );
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-target-rules-1")).toBeInTheDocument());
    expect(screen.getByTestId("email-act-when")).toHaveValue("always");

    await user.type(screen.getByTestId("email-target-mentions-1"), "@urgent");
    await user.type(screen.getByTestId("email-target-addresses-1"), "invoices+urgent@example.com");
    await user.type(screen.getByTestId("email-target-allowed-senders-1"), "*@supplier.com");
    await user.click(screen.getByTestId("save-channel-btn"));

    await waitFor(() => expect(saved?.targets).toBeDefined());
    expect(saved?.platformConfig?.actWhen).toBeUndefined();
    expect(saved?.targets?.[1]).toMatchObject({
      name: "urgent",
      mentions: ["urgent"],
      addresses: ["invoices+urgent@example.com"],
      allowedSenders: ["*@supplier.com"],
    });
    expect(saved?.targets?.[0]).not.toHaveProperty("mentions");
  });

  it("refuses a target address the mailbox does not receive, without a request", async () => {
    let requests = 0;
    useEmailChannel();
    installHandlers(
      http.put("*/channelstore/channels/:id", () => {
        requests += 1;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-target-addresses-1")).toBeInTheDocument());
    await user.type(screen.getByTestId("email-target-addresses-1"), "finance@example.com");
    await user.click(screen.getByTestId("save-channel-btn"));

    await waitFor(() => expect(screen.getAllByText(/so the mailbox receives it/).length).toBeGreaterThan(0));
    expect(requests).toBe(0);
  });

  it("keeps an S/MIME reset made while the saved version loads, and leaves it unsaved", async () => {
    const signed = {
      ...emailChannel,
      platformConfig: { ...emailChannel.platformConfig, smtpHost: "smtp.example.com" },
      emailControl: { smime: { sign: "required", connection: "mailbox-smime" } },
    };
    let releaseV2: () => void = () => {};
    let putServed = false;
    let v2Served = false;
    const v2Gate = new Promise<void>((resolve) => {
      releaseV2 = resolve;
    });
    installHandlers(
      http.put("*/channelstore/channels/:id", () => {
        putServed = true;
        return HttpResponse.json({ location: "/channelstore/channels/mail1?version=2" }, { status: 200 });
      }),
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") {
          await v2Gate;
          v2Served = true;
        }
        return HttpResponse.json(signed);
      }),
    );
    renderChannelDetail("mail1", 1);
    // The page guard (sender and role editors on this page ask the guard too, so the
    // beforeunload answer is what tells the page apart).
    const unloadGuardActive = () => {
      const ev = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(ev);
      return ev.defaultPrevented;
    };
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-smime-sign")).toHaveValue("required"));
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => {
      expect(putServed).toBe(true);
      expect(screen.getByTestId("email-smime-sign")).toBeInTheDocument();
      expect(unloadGuardActive()).toBe(false);
    });
    // While version 2 loads, S/MIME goes back to its defaults: the page drops emailControl.
    await user.selectOptions(screen.getByTestId("email-smime-sign"), "true");
    fireEvent.change(screen.getByTestId("email-smime-connection"), { target: { value: "" } });
    await waitFor(() => expect(unloadGuardActive()).toBe(true));

    releaseV2();
    await waitFor(() => expect(v2Served).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 300));
    expect(screen.getByTestId("email-smime-sign")).toHaveValue("true");
    expect(screen.getByTestId("email-smime-connection")).toHaveValue("");
    expect(unloadGuardActive()).toBe(true);
  });

  it("while the version a save wrote loads, keeps the Mail control pointer and holds the sections", async () => {
    let releaseV2: () => void = () => {};
    const v2Gate = new Promise<void>((resolve) => {
      releaseV2 = resolve;
    });
    const stored = { ...emailChannel, platformConfig: withEmailFixedKeys(emailChannel.platformConfig) };
    let v2Asked = false;
    installHandlers(
      http.put("*/channelstore/channels/:id", () => HttpResponse.json({ location: "/channelstore/channels/mail1?version=2" }, { status: 200 })),
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") {
          v2Asked = true;
          await v2Gate;
        }
        return HttpResponse.json(stored);
      }),
    );
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await user.click(await screen.findByTestId("channel-tab-mail-control"));
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeEnabled());
    await user.click(screen.getByTestId("channel-tab-settings"));
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(v2Asked).toBe(true));

    expect(screen.getByTestId("email-mail-control-pointer")).toBeInTheDocument();
    expect(screen.getByTestId("email-senders-allow-input")).toBeDisabled();
    for (const notice of ["mail-control-save-first", "email-senders-disabled", "email-roles-disabled", "email-send-out-disabled"]) {
      expect(screen.queryByTestId(notice)).toBeNull();
    }

    releaseV2();
    await waitFor(() => expect(screen.getByTestId("email-senders-allow-input")).toBeEnabled());
    expect(screen.getByTestId("email-mail-control-pointer")).toBeInTheDocument();
  });

  it("is not 'changed' after the S/MIME controls go back to their defaults on an integration without emailControl", async () => {
    useEmailChannel();
    renderChannelDetail("mail1", 1);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-smime-sign")).toBeInTheDocument());
    const unloadGuardActive = () => {
      const ev = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(ev);
      return ev.defaultPrevented;
    };
    expect(unloadGuardActive()).toBe(false);

    await user.selectOptions(screen.getByTestId("email-smime-sign"), "required");
    await waitFor(() => expect(unloadGuardActive()).toBe(true));
    await user.selectOptions(screen.getByTestId("email-smime-sign"), "true");
    await waitFor(() => expect(unloadGuardActive()).toBe(false));
  });

  it("accepts a signing connection written as ${connection:name}, and asks for an SMTP host to sign with", async () => {
    let requests = 0;
    useEmailChannel();
    installHandlers(
      http.put("*/channelstore/channels/:id", () => {
        requests += 1;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-smime-connection")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("email-smime-connection"), { target: { value: "$" + "{connection:mailbox-smime}" } });
    expect(screen.queryByTestId("email-problem-smimeConnectionInvalid")).toBeNull();
    // the integration has no SMTP host: a signing connection cannot apply
    expect(screen.getByTestId("email-problem-smimeNeedsSmtpHost")).toBeInTheDocument();
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(screen.getAllByText(/set an SMTP host, or switch signing off/).length).toBeGreaterThan(0));
    expect(requests).toBe(0);
  });

  it("refuses to save an email integration the backend would reject, without a request", async () => {
    let requests = 0;
    useEmailChannel();
    installHandlers(
      http.put("*/channelstore/channels/:id", () => {
        requests += 1;
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderChannelDetail("mail1", 1, true);
    const user = userEvent.setup();
    await waitFor(() => expect(screen.getByTestId("email-host")).toBeInTheDocument());
    await user.clear(screen.getByTestId("email-host"));
    await user.type(screen.getByTestId("email-host"), "10.0.0.5");
    await user.click(screen.getByTestId("save-channel-btn"));

    await waitFor(() => expect(screen.getAllByText(/Use a DNS name, not an IP address/).length).toBeGreaterThan(1));
    expect(requests).toBe(0);
  });
});

describe("ChannelDetailPage — switching the channel type", () => {
  it("drops the webhook keys when a webhook channel becomes an email one, and none come back", async () => {
    const user = userEvent.setup();
    renderChannelDetail("ch4", 1);
    await waitFor(() => expect(screen.getByTestId("webhook-platform-fields")).toBeInTheDocument());

    await user.selectOptions(screen.getByTestId("channel-type-select"), "email");
    expect(screen.getByTestId("email-platform-fields")).toBeInTheDocument();
    await user.click(screen.getByText("Raw Configuration"));
    const raw = () => JSON.parse(screen.getByText(/"channelType"/).textContent ?? "{}") as { platformConfig: Record<string, string> };
    expect(raw().platformConfig).toEqual({ mode: "trigger", transport: "imap" });

    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    expect(raw().platformConfig).toEqual({});
    expect(screen.getByTestId("webhook-signing-secret")).toBeInTheDocument();
  });

  it("asks before the allowlist just saved is emptied, also while that version still loads", async () => {
    const puts: string[] = [];
    const webhook = {
      name: "Inbox", channelType: "webhook", platformConfig: {},
      targets: [{ name: "default", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null }],
      defaultTargetName: "default",
    };
    server.use(
      http.get("*/channelstore/channels/descriptors", () => HttpResponse.json([])),
      http.put("*/channelstore/channels/:id", ({ request }) => {
        puts.push(request.url);
        return HttpResponse.json({ location: "/channelstore/channels/w1?version=2" }, { status: 200 });
      }),
      http.get("*/channelstore/channels/:id", async ({ request }) => {
        if (new URL(request.url).searchParams.get("version") === "2") await new Promise<void>(() => {});
        return HttpResponse.json(webhook);
      }),
    );
    renderChannelDetail("w1", 1);
    const user = userEvent.setup();
    await user.selectOptions(await screen.findByTestId("channel-type-select"), "email");
    const fill = (fields: Record<string, string>) => {
      for (const [id, value] of Object.entries(fields)) fireEvent.change(screen.getByTestId(id), { target: { value } });
    };
    const mailbox = { "email-address": "in@example.com", "email-host": "imap.example.com", "email-connection": "mailbox" };
    fill({ ...mailbox, "email-sender-allowlist": "bob@partner.com" });
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(screen.getByTestId("channel-version")).toHaveTextContent("v2 ·"));
    // The lists are stored now: no plain input whose text the loading version would drop.
    expect(screen.getByTestId("email-mail-control-pointer")).toBeInTheDocument();
    expect(screen.queryByTestId("email-sender-allowlist")).toBeNull();
    // Away from email and back starts from an empty platform config.
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    await user.selectOptions(screen.getByTestId("channel-type-select"), "email");
    fill(mailbox);
    await user.click(screen.getByTestId("save-channel-btn"));
    expect(await screen.findByTestId("alert-dialog-confirm")).toBeInTheDocument();
    expect(puts).toHaveLength(1);
  });
});

describe("ChannelDetailPage — a link without ?version (the owner digest's)", () => {
  function BackButton() {
    const navigate = useNavigate();
    return <button type="button" data-testid="go-back" onClick={() => void navigate(-1)}>back</button>;
  }

  function renderWithLinks(path: string) {
    return renderPage(
      path,
      <>
        <Link to="/manage/channels/ch-email#mail-log" data-testid="go-email">email</Link>
        <Link to="/manage/channels/ch1" data-testid="go-ch1">ch1</Link>
        <Link to="/manage/channels/ch4?version=1" data-testid="go-ch4">ch4</Link>
        <BackButton />
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
  }

  it("opens the current version, not version 1", async () => {
    const requested: string[] = [];
    server.use(
      http.get("*/channelstore/channels/ch1/currentversion", () => HttpResponse.json(3)),
      http.get("*/channelstore/channels/ch1", ({ request }) => {
        requested.push(new URL(request.url).searchParams.get("version") ?? "");
        return HttpResponse.json({ name: "Engineering Slack v3", channelType: "slack", platformConfig: {}, targets: [] });
      }),
    );
    renderWithLinks("/manage/channels/ch1");

    expect(await screen.findByTestId("channel-name-input")).toHaveValue("Engineering Slack v3");
    expect(requested).toContain("3");
    expect(requested).not.toContain("1"); // never version 1
  });

  it("shows a retryable error when the version cannot be resolved, and never loads version 1", async () => {
    let fail = true;
    const requested: string[] = [];
    server.use(
      http.get("*/channelstore/channels/ch1/currentversion", () =>
        fail ? HttpResponse.json({ error: "unavailable" }, { status: 503 }) : HttpResponse.json(2),
      ),
      http.get("*/channelstore/channels/ch1", ({ request }) => {
        requested.push(new URL(request.url).searchParams.get("version") ?? "");
        return HttpResponse.json({ name: "Engineering Slack v2", channelType: "slack", platformConfig: {}, targets: [] });
      }),
    );
    renderWithLinks("/manage/channels/ch1");

    expect(await screen.findByTestId("channel-version-error")).toBeInTheDocument();
    expect(requested).toEqual([]);

    fail = false;
    await userEvent.click(within(screen.getByTestId("channel-version-error")).getByTestId("error-state-retry"));
    expect(await screen.findByTestId("channel-name-input")).toHaveValue("Engineering Slack v2");
    expect(requested).toEqual(["2"]);
  });

  it("never shows the previous channel's draft under the next channel while its version resolves", async () => {
    let release: () => void = () => {};
    const pending = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.get("*/channelstore/channels/ch-email/currentversion", async () => {
        await pending;
        return HttpResponse.json(1);
      }),
    );
    renderWithLinks("/manage/channels/ch1?version=1");
    expect(await screen.findByText("Engineering Slack")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("go-email"));

    expect(await screen.findByTestId("channel-detail-loading")).toBeInTheDocument();
    expect(screen.queryByTestId("channel-name-input")).not.toBeInTheDocument(); // no editor for A under B
    expect(screen.queryByTestId("save-channel-btn")).not.toBeInTheDocument();
    expect(screen.queryByTestId("delete-channel-btn")).not.toBeInTheDocument();

    release();
    expect(await screen.findByTestId("channel-name-input")).toHaveValue("Invoice intake");
  });

  it("keeps an unsaved edit of the current version when a versionless link to the same channel resolves", async () => {
    let release: () => void = () => {};
    const pending = new Promise<void>((resolve) => {
      release = resolve;
    });
    server.use(
      http.get("*/channelstore/channels/ch1/currentversion", async () => {
        await pending;
        return HttpResponse.json(2);
      }),
      http.get("*/channelstore/channels/ch1", ({ request }) => {
        const v = new URL(request.url).searchParams.get("version") ?? "";
        return HttpResponse.json({ name: `Engineering Slack v${v}`, channelType: "slack", platformConfig: {}, targets: [] });
      }),
    );
    renderPage(
      "/manage/channels/ch1?version=1", // puts version 1 in the cache
      <>
        <Link to="/manage/channels/ch1?version=2" data-testid="go-v2">v2</Link>
        <Link to="/manage/channels/ch1" data-testid="go-ch1">ch1</Link>
        <ChannelDetailPage />
      </>,
      "/manage/channels/:id",
    );
    expect(await screen.findByTestId("channel-name-input")).toHaveValue("Engineering Slack v1");
    await userEvent.click(screen.getByTestId("go-v2"));
    await waitFor(() => expect(screen.getByTestId("channel-name-input")).toHaveValue("Engineering Slack v2"));
    const input = screen.getByTestId("channel-name-input");
    await userEvent.clear(input);
    await userEvent.type(input, "Unsaved edit");

    // A bare link during the same visit returns to the version already pinned
    // (useResolvedVersion): nothing reloads, and the cached version 1 never
    // reseeds the draft over the edit.
    await userEvent.click(screen.getByTestId("go-ch1"));
    release();

    await waitFor(() => expect(screen.getByTestId("channel-name-input")).toHaveValue("Unsaved edit"));
    expect(screen.queryByTestId("channel-detail-loading")).not.toBeInTheDocument();
  });

  it("shows no mail log on an older email version when the integration is no longer email", async () => {
    server.use(
      http.get("*/channelstore/channels/ch-email/currentversion", () => HttpResponse.json(2)),
      http.get("*/channelstore/channels/ch-email", ({ request }) =>
        new URL(request.url).searchParams.get("version") === "2"
          ? HttpResponse.json({ name: "Now Slack", channelType: "slack", platformConfig: {}, targets: [] })
          : HttpResponse.json({ name: "Invoice intake", channelType: "EMAIL", platformConfig: { mode: "trigger", transport: "imap" }, targets: [] }),
      ),
    );
    const { queryClient } = renderWithLinks("/manage/channels/ch-email?version=1");
    expect(await screen.findByTestId("channel-name-input")).toHaveValue("Invoice intake");
    // Settled: the current version's type is known, so the absence is a decision.
    await waitFor(() => expect(queryClient.getQueryState(["channels", "ch-email", 2])?.status).toBe("success"));
    expect(screen.queryByTestId("email-mail-log-section")).not.toBeInTheDocument();
  });

  it("shows the mail log for a saved type of EMAIL (case-insensitive, as the server)", async () => {
    server.use(
      http.get("*/channelstore/channels/ch-email", () =>
        HttpResponse.json({ name: "Invoice intake", channelType: "EMAIL", platformConfig: { mode: "trigger", transport: "imap" }, targets: [] }),
      ),
    );
    renderWithLinks("/manage/channels/ch-email?version=1");
    expect(await screen.findByTestId("email-mail-log-section")).toBeInTheDocument();
  });
});

describe("ChannelDetailPage — Slack workspace ID", () => {
  function stored(platformConfig: Record<string, string>) {
    server.use(
      http.get("*/channelstore/channels/:id", ({ params }) =>
        params.id === "descriptors"
          ? undefined
          : HttpResponse.json({
              name: "Sales",
              channelType: "slack",
              platformConfig,
              targets: [{ name: "default", type: "AGENT", targetId: "agent1", triggers: [], observeMode: false, observeConfig: null }],
              defaultTargetName: "default",
            }),
      ),
    );
  }

  it("shows the stored one, and a save that does not touch it keeps it", async () => {
    stored({ channelId: "C1", teamId: "T0123XYZ", botToken: "${vault:bot}" });
    const sent: { platformConfig: Record<string, string> }[] = [];
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        sent.push((await request.json()) as { platformConfig: Record<string, string> });
        return new HttpResponse(null, { status: 200 });
      }),
    );
    const user = userEvent.setup();
    renderChannelDetail();
    expect(await screen.findByTestId("channel-workspace-id")).toHaveValue("T0123XYZ");
    fireEvent.change(screen.getByTestId("channel-id-input"), { target: { value: "C2" } });
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]!.platformConfig).toEqual({ channelId: "C2", teamId: "T0123XYZ", botToken: "${vault:bot}" });
  });

  it("asks for it at the field when the server needs it, and keeps the other edits", async () => {
    stored({ channelId: "C1", botToken: "${vault:bot}" });
    const sent: { platformConfig: Record<string, string> }[] = [];
    server.use(
      http.put("*/channelstore/channels/:id", async ({ request }) => {
        const config = (await request.json()) as { platformConfig: Record<string, string> };
        sent.push(config);
        return config.platformConfig.teamId
          ? new HttpResponse(null, { status: 200 })
          : HttpResponse.json({ error: "SLACK_TEAM_ID_NEEDED", message: "Please enter it as platformConfig.teamId." }, { status: 400 });
      }),
    );
    const user = userEvent.setup();
    renderChannelDetail("ch1", 1, true);
    fireEvent.change(await screen.findByTestId("channel-id-input"), { target: { value: "C2" } });
    await user.click(screen.getByTestId("save-channel-btn"));

    expect(await screen.findByTestId("channel-workspace-id-needed")).toBeInTheDocument();
    const field = screen.getByTestId("channel-workspace-id");
    expect(field).toHaveFocus();
    expect(screen.getByTestId("channel-id-input")).toHaveValue("C2");
    expect(document.body.textContent).not.toContain("platformConfig.teamId");
    expect(sent[0]!.platformConfig).not.toHaveProperty("teamId");

    await user.type(field, "T0123XYZ");
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1]!.platformConfig).toEqual({ channelId: "C2", teamId: "T0123XYZ", botToken: "${vault:bot}" });
    expect(screen.queryByTestId("channel-workspace-id-needed")).toBeNull();
  });

  it("asks for it too when the stored one is only spaces", async () => {
    stored({ channelId: "C1", teamId: "   ", botToken: "${vault:bot}" });
    server.use(
      http.put("*/channelstore/channels/:id", () => HttpResponse.json({ error: "SLACK_TEAM_ID_NEEDED", message: "needed" }, { status: 400 })),
    );
    const user = userEvent.setup();
    renderChannelDetail();
    fireEvent.change(await screen.findByTestId("channel-id-input"), { target: { value: "C2" } });
    await user.click(screen.getByTestId("save-channel-btn"));

    expect(await screen.findByTestId("channel-workspace-id-needed")).toBeInTheDocument();
  });

  it("says it in a toast when the type was changed while saving and the field is gone", async () => {
    stored({ channelId: "C1", botToken: "${vault:bot}" });
    let answer!: () => void;
    const answered = new Promise<void>((resolve) => { answer = resolve; });
    let asked = false;
    server.use(
      http.put("*/channelstore/channels/:id", async () => {
        asked = true;
        await answered;
        return HttpResponse.json({ error: "SLACK_TEAM_ID_NEEDED", message: "Please enter it as platformConfig.teamId." }, { status: 400 });
      }),
    );
    const error = vi.spyOn(toast, "error");
    const user = userEvent.setup();
    renderChannelDetail();
    fireEvent.change(await screen.findByTestId("channel-id-input"), { target: { value: "C2" } });
    await user.click(screen.getByTestId("save-channel-btn"));
    await waitFor(() => expect(asked).toBe(true));
    await user.selectOptions(screen.getByTestId("channel-type-select"), "webhook");
    answer();

    await waitFor(() => expect(error).toHaveBeenCalledTimes(1));
    expect(error.mock.calls[0]![0]).toContain("workspace ID");
    expect(error.mock.calls[0]![0]).not.toContain("platformConfig");
    error.mockRestore();
  });
});
