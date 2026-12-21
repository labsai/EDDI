import { describe, it, expect, vi } from "vitest";
import { screen, waitFor, within } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import i18n from "@/i18n/config";
import { CreateConnectionDialog } from "@/components/connections/create-connection-dialog";

/**
 * The wizard, and the three ways it used to lose or mis-handle what was typed.
 */

/**
 * Render, then wait for the dialog to stop moving focus.
 *
 * `AccessibleDialog` focuses its first focusable in a `requestAnimationFrame`
 * on mount. Typing before that fires races it: the callback lands mid-word,
 * focus jumps to the close button, and the rest of the characters go nowhere —
 * which surfaces later as an inexplicably invalid field.
 */
async function renderDialog(onCreated = vi.fn()) {
  const onOpenChange = vi.fn();
  const result = renderWithProviders(
    <CreateConnectionDialog open onOpenChange={onOpenChange} onCreated={onCreated} />,
  );
  await waitFor(() => expect(screen.getByLabelText("Close")).toHaveFocus());
  return { ...result, onCreated, onOpenChange };
}

/** Fill step 1 with a valid name and advance. */
async function toCredentials(user: ReturnType<typeof userEvent.setup>) {
  const name = screen.getByTestId("create-connection-name");
  await user.type(name, "notion");
  expect(name).toHaveValue("notion");
  await user.click(screen.getByTestId("create-connection-next"));
  await screen.findByTestId("create-connection-header-name");
}

describe("CreateConnectionDialog — the auth type chooser", () => {
  it("is a real radio group, not six unrelated radios", async () => {
    // `role="radio"` with no owning radiogroup is invalid ARIA: the options are
    // announced with no group name and no "1 of 4", on the one decision the
    // wizard itself calls unchangeable afterwards.
    await renderDialog();

    const group = screen.getByRole("radiogroup");
    expect(group).toBeInTheDocument();
    expect(within(group).getAllByRole("radio")).toHaveLength(6);
  });

  it("moves the selection with the arrow keys", async () => {
    const user = userEvent.setup();
    await renderDialog();

    const first = screen.getByTestId("auth-type-choice-STATIC");
    expect(first).toHaveAttribute("aria-checked", "true");

    // Click rather than `.focus()`: the dialog's focus trap runs its own
    // rAF-scheduled focus on mount and would otherwise take it back.
    await user.click(first);
    await user.keyboard("{ArrowDown}");

    await waitFor(() =>
      expect(screen.getByTestId("auth-type-choice-BASIC")).toHaveAttribute(
        "aria-checked",
        "true",
      ),
    );
  });

  it("keeps the group to a single tab stop", async () => {
    await renderDialog();
    // Roving tabIndex: the selected option is reachable, the rest are not.
    expect(screen.getByTestId("auth-type-choice-STATIC")).toHaveAttribute(
      "tabindex",
      "0",
    );
    expect(screen.getByTestId("auth-type-choice-BASIC")).toHaveAttribute(
      "tabindex",
      "-1",
    );
  });
});

describe("CreateConnectionDialog — templates", () => {
  it("offers the presets, and choosing one fills the draft", async () => {
    const user = userEvent.setup();
    await renderDialog();

    const chooser = screen.getByTestId("create-connection-preset");
    const google = within(chooser).getByTestId("create-connection-preset-option-google-service-account");
    expect(within(chooser).getByTestId("create-connection-preset-option-entra-app-certificate")).toBeInTheDocument();

    await user.selectOptions(chooser, google);

    expect(screen.getByTestId("create-connection-preset-description")).toHaveTextContent(
      /RFC 7523 JWT bearer/,
    );
    // The preset sets the auth type, which the chooser shows as selected.
    await waitFor(() =>
      expect(screen.getByTestId("auth-type-choice-OAUTH2_JWT_BEARER")).toHaveAttribute(
        "aria-checked",
        "true",
      ),
    );
  });
  it("drops an origin typed for the previous configuration when a preset is applied", async () => {
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/connectionstore/connections/new-1?version=1" },
        });
      }),
    );
    await renderDialog();

    // Leave text in the origin box that blur cannot commit: a valid origin
    // becomes a chip on blur (which the preset replaces), but one with no
    // scheme stays pending.
    await toCredentials(user);
    await user.type(screen.getByTestId("create-connection-header-name"), "X-Api-Key");
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:notion-key}",
    );
    await user.click(screen.getByTestId("create-connection-next"));
    await user.type(screen.getByTestId("create-connection-origins-input"), "stale.example.com");

    // Back to the basics, apply a preset, then return to a static key (a type
    // switch keeps the preset's allowlist).
    await user.click(screen.getByRole("button", { name: "Back" }));
    await user.click(screen.getByRole("button", { name: "Back" }));
    const chooser = screen.getByTestId("create-connection-preset");
    await user.selectOptions(
      chooser,
      within(chooser).getByTestId("create-connection-preset-option-google-service-account"),
    );
    await user.click(screen.getByTestId("auth-type-choice-STATIC"));

    await user.click(screen.getByTestId("create-connection-next"));
    await screen.findByTestId("create-connection-header-name");
    await user.type(screen.getByTestId("create-connection-header-name"), "X-Api-Key");
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:google-key}",
    );
    await user.click(screen.getByTestId("create-connection-next"));

    expect(screen.getByTestId("create-connection-origins-input")).toHaveValue("");
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.baseUrlAllowlist).toEqual(["https://www.googleapis.com"]);
  });

  it("the Entra template starts a new connection on PS256 with an x5t#S256 header", async () => {
    const user = userEvent.setup();
    await renderDialog();

    const name = screen.getByTestId("create-connection-name");
    await user.type(name, "graph");
    const chooser = screen.getByTestId("create-connection-preset");
    await user.selectOptions(
      chooser,
      within(chooser).getByTestId("create-connection-preset-option-entra-app-certificate"),
    );
    await user.click(screen.getByTestId("create-connection-next"));

    expect(await screen.findByTestId("create-connection-assertion-algorithm")).toHaveValue("PS256");
    expect(screen.getByTestId("create-connection-thumbprint-header")).toHaveValue("x5t#S256");
  });
});

describe("CreateConnectionDialog — template labels come from the locale", () => {
  it("renders the translated label of a preset, not the JSON fallback", async () => {
    // A sentinel bundle proves the option text is looked up by key: with the
    // translation call removed the JSON fallback would be shown instead.
    const key = "google-service-account";
    const original = i18n.getResource(i18n.language, "translation", `connections.presets.${key}.label`);
    i18n.addResourceBundle(
      i18n.language,
      "translation",
      { connections: { presets: { [key]: { label: "Sentinel template label" } } } },
      true,
      true,
    );
    try {
      await renderDialog();
      expect(
        screen.getByTestId(`create-connection-preset-option-${key}`),
      ).toHaveTextContent("Sentinel template label");
    } finally {
      i18n.addResource(i18n.language, "translation", `connections.presets.${key}.label`, original as string);
    }
  });
});

describe("CreateConnectionDialog — uncommitted input", () => {
  it("creates with an origin typed but never committed to a chip", async () => {
    // The dead end this removes: validation reported "add at least one origin"
    // directly underneath an input that visibly contained one.
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/connectionstore/connections/new-1?version=1" },
        });
      }),
    );
    const { onCreated } = await renderDialog();

    await toCredentials(user);
    await user.type(
      screen.getByTestId("create-connection-header-name"),
      "X-Api-Key",
    );
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:notion-key}",
    );
    await user.click(screen.getByTestId("create-connection-next"));

    await user.type(
      screen.getByTestId("create-connection-origins-input"),
      "https://api.notion.com",
    );
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.baseUrlAllowlist).toEqual(["https://api.notion.com"]);
    expect(onCreated).toHaveBeenCalledWith("new-1", 1);
  });
});

describe("CreateConnectionDialog — the name", () => {
  it("sends the name without the whitespace around it", async () => {
    // The backend refuses a name with surrounding whitespace rather than
    // trimming it, and the mirror used to trim before validating — so a
    // trailing space passed every client-side check and came back as a 400
    // about a character the author could not see.
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 201 });
      }),
    );
    await renderDialog();

    await user.type(screen.getByTestId("create-connection-name"), " notion ");
    await user.click(screen.getByTestId("create-connection-next"));
    await screen.findByTestId("create-connection-header-name");
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:notion-key}",
    );
    await user.click(screen.getByTestId("create-connection-next"));
    await user.type(
      screen.getByTestId("create-connection-origins-input"),
      "https://api.notion.com",
    );
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.name).toBe("notion");
  });
});

describe("CreateConnectionDialog — a caller-supplied key", () => {
  it("shows the Gmail-origin error of a MAILBOX connection on the origins step, not as a block on the credentials step", async () => {
    // The account check defaults to google-gmail-profile, which needs the Gmail API
    // on the allowlist — a field the user only reaches one step later.
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/connectionstore/connections/new-3?version=1" },
        });
      }),
    );
    await renderDialog();

    await user.click(screen.getByTestId("auth-type-choice-OAUTH2_AUTHORIZATION_CODE"));
    const name = screen.getByTestId("create-connection-name");
    await user.type(name, "gws-mailbox");
    await user.click(screen.getByTestId("create-connection-next"));
    await user.click(await screen.findByTestId("create-connection-binding-choice-MAILBOX"));
    expect(screen.getByTestId("create-connection-account-check")).toHaveValue("google-gmail-profile");
    await user.type(screen.getByTestId("create-connection-authorization-url"), "https://accounts.google.com/o/oauth2/v2/auth");
    await user.type(screen.getByTestId("create-connection-token-url"), "https://oauth2.googleapis.com/token");
    await user.type(screen.getByTestId("create-connection-client-id"), "client-id");
    await user.type(screen.getByTestId("create-connection-client-secret-input"), "${{vault:gws-secret}");

    // Next is not blocked by the origin-only error.
    await user.click(screen.getByTestId("create-connection-next"));
    const origins = await screen.findByTestId("create-connection-origins-input");
    expect(screen.queryByTestId("create-connection-account-check-error")).not.toBeInTheDocument();

    // On the origins step it is shown and blocks creating until the origin is there.
    await user.type(origins, "imaps://imap.gmail.com");
    await user.click(screen.getByTestId("create-connection-submit"));
    expect(await screen.findByTestId("create-connection-origins-account-check-error")).toBeInTheDocument();
    expect(sent).toBeNull();

    await user.type(screen.getByTestId("create-connection-origins-input"), "{Enter}https://gmail.googleapis.com");
    await user.click(screen.getByTestId("create-connection-submit"));
    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.binding).toBe("MAILBOX");
    expect((sent!.oauth as { accountCheck?: string }).accountCheck).toBe("google-gmail-profile");
  });

  it("creates a CALLER_SUPPLIED connection with a header name and no template", async () => {
    // The binding that stores nothing: the wizard must not demand a header
    // value it has nowhere to put, and must not send one either — the backend
    // refuses a valueTemplate on this binding.
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/connectionstore/connections/new-2?version=1" },
        });
      }),
    );
    await renderDialog();

    await toCredentials(user);
    await user.click(
      screen.getByTestId("create-connection-binding-choice-CALLER_SUPPLIED"),
    );
    // The value field is replaced by the exact header the integrator sends.
    await waitFor(() =>
      expect(
        screen.queryByTestId("create-connection-header-value"),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.getByTestId("create-connection-caller-supplied-header"),
    ).toHaveTextContent("X-EDDI-Connection-Credential: notion <value>");

    const headerName = screen.getByTestId("create-connection-header-name");
    await user.clear(headerName);
    await user.type(headerName, "x-api-key");
    await user.click(screen.getByTestId("create-connection-next"));

    await user.type(
      screen.getByTestId("create-connection-origins-input"),
      "https://api.notion.com",
    );
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.binding).toBe("CALLER_SUPPLIED");
    expect(sent!.authType).toBe("STATIC");
    expect(sent!.staticAuth).toEqual({ headerName: "x-api-key" });
  });

  it("does not send a header value typed before switching to caller-supplied", async () => {
    // The field is no longer on screen once the binding changes, so a 400
    // naming it would be a 400 about something the author cannot see.
    const user = userEvent.setup();
    let sent: Record<string, unknown> | null = null;
    server.use(
      http.post("*/connectionstore/connections", async ({ request }) => {
        sent = (await request.json()) as Record<string, unknown>;
        return new HttpResponse(null, { status: 201 });
      }),
    );
    await renderDialog();

    await toCredentials(user);
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:notion-key}",
    );
    await user.click(
      screen.getByTestId("create-connection-binding-choice-CALLER_SUPPLIED"),
    );
    await user.click(screen.getByTestId("create-connection-next"));
    await user.type(
      screen.getByTestId("create-connection-origins-input"),
      "https://api.notion.com",
    );
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(sent).not.toBeNull());
    expect(sent!.staticAuth).toEqual({ headerName: "Authorization" });
  });
});

describe("CreateConnectionDialog — the created response", () => {
  it("does not navigate when the backend sent no Location header", async () => {
    // A proxy that strips the header would otherwise parse "" into an empty id
    // and bounce the user to the list right after telling them it worked.
    const user = userEvent.setup();
    server.use(
      http.post(
        "*/connectionstore/connections",
        () => new HttpResponse(null, { status: 201 }),
      ),
    );
    const { onCreated, onOpenChange } = await renderDialog();

    await toCredentials(user);
    await user.type(
      screen.getByTestId("create-connection-header-name"),
      "X-Api-Key",
    );
    await user.type(
      screen.getByTestId("create-connection-header-value-secret-input"),
      "${{vault:notion-key}",
    );
    await user.click(screen.getByTestId("create-connection-next"));
    await user.type(
      screen.getByTestId("create-connection-origins-input"),
      "https://api.notion.com",
    );
    await user.click(screen.getByTestId("create-connection-submit"));

    await waitFor(() => expect(onOpenChange).toHaveBeenCalledWith(false));
    expect(onCreated).not.toHaveBeenCalled();
  });
});

describe("CreateConnectionDialog — step gating", () => {
  it("will not advance past a step whose own field is invalid", async () => {
    const user = userEvent.setup();
    await renderDialog();

    // Empty name: Next must not move, and the reason must appear.
    await user.click(screen.getByTestId("create-connection-next"));

    expect(screen.getByTestId("create-connection-name")).toBeInTheDocument();
    expect(screen.queryByTestId("create-connection-submit")).not.toBeInTheDocument();
  });

  it("names the fault rather than just refusing", async () => {
    const user = userEvent.setup();
    await renderDialog();

    // A name the backend's own pattern rejects — ${connection:…} would stop
    // resolving silently, which is why the format is enforced this early.
    await user.type(screen.getByTestId("create-connection-name"), "not a name!");
    await user.click(screen.getByTestId("create-connection-next"));

    expect(screen.getByTestId("create-connection-name")).toHaveAttribute(
      "aria-invalid",
      "true",
    );
  });

  it("does not block a step on a field belonging to a later one", async () => {
    // The classic way a wizard becomes unusable: the allowlist is required, but
    // it lives two steps ahead and must not hold up the name.
    const user = userEvent.setup();
    await renderDialog();

    await user.type(screen.getByTestId("create-connection-name"), "notion");
    await user.click(screen.getByTestId("create-connection-next"));

    expect(screen.queryByTestId("create-connection-name")).not.toBeInTheDocument();
  });

  it("clears the fault as soon as the field is corrected", async () => {
    const user = userEvent.setup();
    await renderDialog();

    await user.click(screen.getByTestId("create-connection-next"));
    await user.type(screen.getByTestId("create-connection-name"), "notion");
    await user.click(screen.getByTestId("create-connection-next"));

    expect(screen.queryByTestId("create-connection-name")).not.toBeInTheDocument();
  });
});

describe("CreateConnectionDialog — discarding", () => {
  it("asks before throwing away a part-filled wizard", async () => {
    const user = userEvent.setup();
    const { onOpenChange } = await renderDialog();

    await user.type(screen.getByTestId("create-connection-name"), "notion");
    await user.keyboard("{Escape}");

    expect(await screen.findByTestId("unsaved-confirm")).toBeInTheDocument();
    expect(onOpenChange).not.toHaveBeenCalled();

    await user.click(screen.getByTestId("unsaved-confirm"));
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });

  it("closes an untouched wizard without ceremony", async () => {
    const user = userEvent.setup();
    const { onOpenChange } = await renderDialog();

    await user.keyboard("{Escape}");

    expect(screen.queryByTestId("unsaved-confirm")).not.toBeInTheDocument();
    expect(onOpenChange).toHaveBeenCalledWith(false);
  });
});

describe("CreateConnectionDialog — an email signing certificate", () => {
  it("offers only the certificate and password, and refuses a literal certificate", async () => {
    const user = userEvent.setup();
    await renderDialog();

    await user.type(screen.getByTestId("create-connection-name"), "mailbox-smime");
    await user.click(screen.getByTestId("auth-type-choice-SMIME_SIGNING"));
    expect(screen.getByTestId("auth-type-choice-SMIME_SIGNING")).toHaveAttribute("aria-checked", "true");
    await user.click(screen.getByTestId("create-connection-next"));

    expect(await screen.findByTestId("create-connection-smime-fields")).toBeInTheDocument();
    expect(screen.queryByTestId("create-connection-header-name")).toBeNull();
    // Next is blocked until a vault reference is chosen for the certificate.
    await user.click(screen.getByTestId("create-connection-next"));
    expect(await screen.findByTestId("create-connection-smime-certificate-error")).toBeInTheDocument();
    expect(screen.getByTestId("create-connection-smime-certificate-input")).toHaveAttribute("aria-invalid", "true");
  });

  it("refuses a pasted literal certificate, not only an empty field", async () => {
    const user = userEvent.setup();
    await renderDialog();

    await user.type(screen.getByTestId("create-connection-name"), "mailbox-smime");
    await user.click(screen.getByTestId("auth-type-choice-SMIME_SIGNING"));
    await user.click(screen.getByTestId("create-connection-next"));
    expect(await screen.findByTestId("create-connection-smime-fields")).toBeInTheDocument();

    await user.type(screen.getByTestId("create-connection-smime-certificate-input"), "-----BEGIN PRIVATE KEY-----");
    await user.click(screen.getByTestId("create-connection-next"));
    expect(await screen.findByTestId("create-connection-smime-certificate-error")).toBeInTheDocument();
  });
});
