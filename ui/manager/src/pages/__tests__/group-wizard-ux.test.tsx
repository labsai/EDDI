import { describe, expect, it } from "vitest";
import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { http, HttpResponse } from "msw";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { GroupWizardPage } from "@/pages/group-wizard";
import { LLM_PROVIDERS } from "@eddi/app-kit/lib/api/agent-setup";

type User = ReturnType<typeof userEvent.setup>;

async function applyBulkKey(user: User) {
  await user.type(await screen.findByTestId("gw-bulk-apikey-input"), "sk-test-key");
  await user.click(screen.getByTestId("gw-bulk-apply"));
}

/** Advisory-board template (5 new members + a moderator) up to the Members step. */
async function reachMembersWithTemplate(user: User) {
  renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
  await user.click(screen.getByTestId("template-advisory-board"));
  await user.click(screen.getByTestId("group-wizard-next"));
  await waitFor(() => expect(screen.getByTestId("gw-add-member")).toBeInTheDocument());
}

describe("GroupWizardPage — retry after a failed create", () => {
  // Provisioning is not idempotent. The member loop already wrote its progress
  // back on failure; the moderator branch returned without doing so, so a retry
  // found every member slot still uncreated and deployed a second copy of each.
  it("does not provision members a second time when the moderator step failed", async () => {
    const setupNames: string[] = [];
    let moderatorFailures = 0;
    let groupPosted = false;
    server.use(
      http.post("*/administration/agents/setup", async ({ request }) => {
        const body = (await request.json()) as { name: string };
        setupNames.push(body.name);
        if (body.name.endsWith("Moderator") && moderatorFailures === 0) {
          moderatorFailures += 1;
          return HttpResponse.json({ message: "LLM provider unreachable" }, { status: 500 });
        }
        return HttpResponse.json({
          agentId: `agent-${setupNames.length}`,
          agentName: body.name,
          deployed: true,
          deploymentStatus: "deployed",
        });
      }),
      http.post("*/groupstore/groups", () => {
        groupPosted = true;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/groupstore/groups/retry-grp?version=1" },
        });
      }),
    );

    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await applyBulkKey(user);
    await user.click(screen.getByTestId("group-wizard-next"));

    // First attempt: five members succeed, the moderator fails.
    await user.click(await screen.findByTestId("group-wizard-create"));
    await waitFor(() => expect(moderatorFailures).toBe(1));
    await waitFor(() => expect(screen.getByTestId("group-wizard-create")).not.toBeDisabled());
    expect(setupNames).toHaveLength(6);
    expect(groupPosted).toBe(false);

    // Retry: only the moderator is provisioned again.
    await user.click(screen.getByTestId("group-wizard-create"));
    await waitFor(() => expect(groupPosted).toBe(true), { timeout: 15000 });
    expect(setupNames).toHaveLength(7);
    expect(setupNames.filter((n) => n.endsWith("Moderator"))).toHaveLength(2);
    // Every member name was set up exactly once.
    const memberNames = setupNames.filter((n) => !n.endsWith("Moderator"));
    expect(new Set(memberNames).size).toBe(memberNames.length);
  });
});

describe("GroupWizardPage — API keys and providers", () => {
  it("blocks Next with a per-member reason until a keyed provider has its key", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);

    expect(screen.getByTestId("group-wizard-next")).toBeDisabled();
    const blockers = screen.getByTestId("group-wizard-blockers");
    expect(blockers).toHaveTextContent(/Marketing Expert: add an API key for Anthropic/i);
    expect(blockers).toHaveTextContent(/Moderator: add an API key for Anthropic/i);
    expect(screen.getByTestId("gw-apikey-required-0")).toBeInTheDocument();

    await applyBulkKey(user);
    expect(screen.getByTestId("group-wizard-next")).not.toBeDisabled();
    expect(screen.queryByTestId("group-wizard-blockers")).not.toBeInTheDocument();
  });

  it("lets a keyless provider through without a key", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "ollama");
    await user.click(screen.getByTestId("gw-bulk-apply"));

    expect(screen.getByTestId("group-wizard-next")).not.toBeDisabled();
  });

  it("does not offer providers that setup cannot provision (Vertex AI)", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);

    const provider = screen.getByTestId("gw-provider-0");
    const values = within(provider)
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(values).toContain("anthropic");
    expect(values).not.toContain("gemini-vertex");
    const bulkValues = within(screen.getByTestId("gw-bulk-provider"))
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value);
    expect(bulkValues).not.toContain("gemini-vertex");
  });
});

describe("GroupWizardPage — endpoints", () => {
  /** Captures the setup request bodies and lets the group be saved. */
  function captureSetups() {
    const bodies: Record<string, unknown>[] = [];
    server.use(
      http.post("*/administration/agents/setup", async ({ request }) => {
        const body = (await request.json()) as Record<string, unknown>;
        bodies.push(body);
        return HttpResponse.json({ agentId: `agent-${bodies.length}`, agentName: body.name, deployed: true });
      }),
      http.post("*/groupstore/groups", () =>
        new HttpResponse(null, { status: 201, headers: { Location: "/groupstore/groups/g?version=1" } }),
      ),
    );
    return bodies;
  }

  async function createTeam(user: User, bodies: unknown[]) {
    await user.click(screen.getByTestId("group-wizard-next"));
    await user.click(await screen.findByTestId("group-wizard-create"));
    await waitFor(() => expect(bodies).toHaveLength(6), { timeout: 15000 });
  }

  const optionValues = (select: HTMLElement) =>
    within(select)
      .getAllByRole("option")
      .map((o) => (o as HTMLOptionElement).value)
      .filter(Boolean);

  it("offers every provider except Vertex AI", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    const expected = LLM_PROVIDERS.map((p) => p.id).filter((id) => id !== "gemini-vertex").sort();
    const card = screen.getByTestId("gw-provider-0");
    expect(optionValues(card).sort()).toEqual(expected);
    expect(optionValues(screen.getByTestId("gw-bulk-provider")).sort()).toEqual(expected);
  });

  it("blocks Azure until it has a URL, then sends it", async () => {
    const bodies = captureSetups();
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "azure-openai");
    await user.type(screen.getByTestId("gw-bulk-apikey-input"), "azure-key");
    expect(screen.getByTestId("gw-bulk-apply")).toBeDisabled();

    await user.type(screen.getByTestId("gw-bulk-baseurl"), " https://r.openai.azure.com ");
    await user.click(screen.getByTestId("gw-bulk-apply"));
    await createTeam(user, bodies);
    for (const body of bodies) {
      expect(body).toMatchObject({ provider: "azure-openai", baseUrl: "https://r.openai.azure.com", apiKey: "azure-key" });
    }
  });

  it("blocks a self-hosted member without model or URL, and sends the optional key", async () => {
    const bodies = captureSetups();
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "openai-compatible");
    expect(screen.getByTestId("gw-bulk-apply")).toBeDisabled();

    const card = screen.getByTestId("member-card-0");
    await user.selectOptions(screen.getByTestId("gw-provider-0"), "openai-compatible");
    const blockers = screen.getByTestId("group-wizard-blockers");
    expect(blockers).toHaveTextContent(/Marketing Expert: .*has no default model/);
    expect(within(card).getByTestId("gw-create-agent-0")).toBeDisabled();
    expect(screen.getByTestId("gw-model-0")).toHaveAttribute("aria-required", "true");
    await user.type(screen.getByTestId("gw-model-0"), "granite");
    expect(blockers).toHaveTextContent(/Marketing Expert: .*enter your server's base URL/);

    await user.type(screen.getByTestId("gw-bulk-model"), "granite");
    await user.type(screen.getByTestId("gw-bulk-baseurl"), "http://vllm:8000/v1");
    await user.type(screen.getByTestId("gw-bulk-apikey-input"), "vllm-key");
    await user.click(screen.getByTestId("gw-bulk-apply"));
    await createTeam(user, bodies);
    for (const body of bodies) {
      expect(body).toMatchObject({ baseUrl: "http://vllm:8000/v1", model: "granite", apiKey: "vllm-key" });
    }
  });

  it.each([
    ["anthropic", { input: false, button: true, region: false, key: true }],
    ["openai", { input: false, button: true, region: false, key: true }],
    ["deepseek", { input: false, button: true, region: false, key: true }],
    ["qwen", { input: false, button: true, region: true, key: true }],
    ["xai", { input: false, button: true, region: true, key: true }],
    ["azure-openai", { input: true, button: false, region: false, key: true }],
    ["openai-compatible", { input: true, button: false, region: false, key: true }],
    ["ollama", { input: true, button: false, region: false, key: false }],
    ["jlama", { input: false, button: false, region: false, key: false }],
    ["bedrock", { input: false, button: false, region: false, key: false }],
    ["oracle-genai", { input: false, button: false, region: false, key: false }],
    ["huggingface", { input: false, button: false, region: false, key: true }],
  ])("shows only what makes sense for %s", async (provider, shows) => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), provider);
    expect(screen.queryByTestId("gw-bulk-baseurl") !== null).toBe(shows.input);
    expect(screen.queryByTestId("gw-bulk-custom") !== null).toBe(shows.button);
    expect(screen.queryByTestId("gw-bulk-region") !== null).toBe(shows.region);
    expect(screen.queryByTestId("gw-bulk-apikey-input") !== null).toBe(shows.key);
    // Nothing is flagged as wrong before anything was typed.
    expect(within(screen.getByTestId("gw-bulk-defaults")).queryByRole("alert")).toBeNull();
  });

  it("reveals a custom endpoint with focus, and removing it clears the value", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    const button = screen.getByTestId("gw-bulk-custom");
    expect(button).toHaveAttribute("aria-expanded", "false");

    button.focus();
    await user.keyboard("{Enter}");
    const input = screen.getByTestId("gw-bulk-baseurl");
    expect(input).toHaveFocus();
    expect(button).toHaveAttribute("aria-expanded", "true");
    expect(button.getAttribute("aria-controls")).toBe("gw-bulk-baseurl-panel");

    await user.type(input, "https://proxy.example/v1");
    await user.clear(input);
    expect(screen.getByTestId("gw-bulk-baseurl")).toBeInTheDocument();

    await user.type(input, "https://proxy.example/v1");
    await user.click(button);
    expect(screen.queryByTestId("gw-bulk-baseurl")).toBeNull();
    await user.click(button);
    expect(screen.getByTestId("gw-bulk-baseurl")).toHaveValue("");
  });

  it("keeps the chosen region when the custom endpoint is opened and closed again", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "qwen");
    await user.selectOptions(screen.getByTestId("gw-bulk-region"), "cn");
    await user.click(screen.getByTestId("gw-bulk-custom"));
    await user.click(screen.getByTestId("gw-bulk-custom"));
    expect(screen.getByTestId("gw-bulk-region")).toHaveValue("cn");
  });

  it("drops the key when another known endpoint is picked, not while a URL is typed", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    const key = () => screen.getByTestId("gw-bulk-apikey-input");
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "qwen");
    await user.type(key(), "sk-intl");
    await user.selectOptions(screen.getByTestId("gw-bulk-region"), "cn");
    expect(key()).toHaveValue("");

    await user.type(key(), "sk-proxy");
    await user.click(screen.getByTestId("gw-bulk-custom"));
    await user.clear(screen.getByTestId("gw-bulk-baseurl"));
    await user.type(screen.getByTestId("gw-bulk-baseurl"), "https://proxy.example/v1");
    expect(key()).toHaveValue("sk-proxy");
    await user.click(screen.getByTestId("gw-bulk-custom"));
    expect(key()).toHaveValue("");

    await user.selectOptions(screen.getByTestId("gw-provider-0"), "qwen");
    await user.type(screen.getByTestId("gw-apikey-0-input"), "sk-intl");
    await user.selectOptions(screen.getByTestId("gw-member-0-region"), "cn");
    expect(screen.getByTestId("gw-apikey-0-input")).toHaveValue("");

    await user.selectOptions(screen.getByTestId("gw-moderator-provider"), "qwen");
    await user.type(screen.getByTestId("gw-moderator-apikey-input"), "sk-intl");
    await user.selectOptions(screen.getByTestId("gw-moderator-region"), "cn");
    expect(screen.getByTestId("gw-moderator-apikey-input")).toHaveValue("");
  });

  it("puts a required URL directly after the provider, before model and key", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "azure-openai");
    const box = screen.getByTestId("gw-bulk-defaults");
    const order = [...box.querySelectorAll("select, input")].map((el) => el.getAttribute("data-testid"));
    expect(order).toEqual(["gw-bulk-provider", "gw-bulk-baseurl", "gw-bulk-model", "gw-bulk-apikey-input"]);
    expect(within(box).getByLabelText(/azure endpoint/i)).toBe(screen.getByTestId("gw-bulk-baseurl"));
  });

  it("sends the chosen region's URL", async () => {
    const bodies = captureSetups();
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "qwen");
    await user.selectOptions(screen.getByTestId("gw-bulk-region"), "cn");
    await applyBulkKey(user);
    await createTeam(user, bodies);
    expect(bodies[0]).toMatchObject({ baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1" });
  });

  it("clears key and URL on a provider switch, in the bulk box, a card and the moderator", async () => {
    const user = userEvent.setup();
    await reachMembersWithTemplate(user);
    await user.type(screen.getByTestId("gw-bulk-apikey-input"), "sk-one");
    await user.click(screen.getByTestId("gw-bulk-custom"));
    await user.type(screen.getByTestId("gw-bulk-baseurl"), "https://proxy.example/v1");
    await user.click(screen.getByTestId("gw-bulk-apply"));

    await user.selectOptions(screen.getByTestId("gw-bulk-provider"), "openai");
    expect(screen.queryByTestId("gw-bulk-baseurl")).toBeNull();
    expect(screen.getByTestId("gw-bulk-apikey-input")).toHaveValue("");

    expect(screen.getByTestId("gw-member-0-baseurl")).toHaveValue("https://proxy.example/v1");
    await user.selectOptions(screen.getByTestId("gw-provider-0"), "openai");
    expect(screen.queryByTestId("gw-member-0-baseurl")).toBeNull();
    expect(screen.getByTestId("gw-apikey-0-input")).toHaveValue("");

    const moderator = screen.getByTestId("gw-moderator-baseurl");
    expect(moderator).toHaveValue("https://proxy.example/v1");
    await user.selectOptions(screen.getByTestId("gw-moderator-provider"), "openai");
    expect(screen.queryByTestId("gw-moderator-baseurl")).toBeNull();
    expect(screen.getByTestId("gw-moderator-apikey-input")).toHaveValue("");
  });
});

describe("GroupWizardPage — why Next is disabled", () => {
  it("says what is missing on the setup step and clears it once fixed", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
    await user.click(screen.getByTestId("template-blank"));

    expect(screen.getByTestId("group-wizard-next")).toBeDisabled();
    expect(screen.getByTestId("group-wizard-blockers")).toHaveTextContent("Enter a team name.");

    await user.type(screen.getByTestId("gw-name"), "Named");
    expect(screen.queryByTestId("group-wizard-blockers")).not.toBeInTheDocument();
  });

  it("lists every incomplete member on the members step", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("gw-name"), "G");
    await user.click(screen.getByTestId("group-wizard-next"));

    await user.click(screen.getByTestId("gw-add-member"));
    const blockers = screen.getByTestId("group-wizard-blockers");
    expect(blockers).toHaveTextContent("Add at least 2 members to proceed");
    expect(blockers).toHaveTextContent("Member 1: add a display name.");
  });
});

describe("GroupWizardPage — stepper and style picker semantics", () => {
  it("labels each step and marks the current one", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });

    const steps = screen.getByTestId("group-wizard-steps");
    expect(within(steps).getByText("Preset")).toBeInTheDocument();
    expect(within(steps).getByText("Members")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Step 1: Preset" })).toHaveAttribute("aria-current", "step");
    expect(screen.getByRole("button", { name: "Step 2: Setup" })).not.toHaveAttribute("aria-current");

    await user.click(screen.getByTestId("template-blank"));
    expect(screen.getByRole("button", { name: "Step 2: Setup" })).toHaveAttribute("aria-current", "step");
  });

  it("exposes the discussion styles as a radiogroup with best-for text and a rounds estimate", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
    await user.click(screen.getByTestId("template-advisory-board"));

    const group = screen.getByRole("radiogroup", { name: /Discussion Style/i });
    const roundTable = within(group).getByTestId("gw-style-ROUND_TABLE");
    expect(roundTable).toHaveAttribute("role", "radio");
    expect(roundTable).toHaveAttribute("aria-checked", "true");
    expect(within(group).getByTestId("gw-style-DEBATE")).toHaveAttribute("aria-checked", "false");
    expect(roundTable).toHaveTextContent(/Open brainstorming/);

    await user.click(within(group).getByTestId("gw-style-DEBATE"));
    expect(within(group).getByTestId("gw-style-DEBATE")).toHaveAttribute("aria-checked", "true");
    expect(within(group).getByTestId("gw-style-ROUND_TABLE")).toHaveAttribute("aria-checked", "false");
    expect(screen.getByTestId("gw-style-details")).toHaveTextContent(/How it runs/);

    // Advisory board: 5 members × 2 rounds + 1 moderator = 11.
    const hint = screen.getByTestId("gw-rounds-hint");
    expect(hint).toHaveTextContent(/One round is every member speaking once/);
    expect(hint).toHaveTextContent(/about 11 LLM calls/);
    fireEvent.change(screen.getByLabelText(/Max Rounds/i), { target: { value: "4" } });
    expect(screen.getByTestId("gw-rounds-hint")).toHaveTextContent(/about 21 LLM calls/);
  });
});

describe("GroupWizardPage — unsaved work", () => {
  it("only intercepts reload once something has been configured", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });

    const pristine = new Event("beforeunload", { cancelable: true });
    window.dispatchEvent(pristine);
    expect(pristine.defaultPrevented).toBe(false);

    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("gw-name"), "Half-built");

    const dirty = new Event("beforeunload", { cancelable: true });
    window.dispatchEvent(dirty);
    expect(dirty.defaultPrevented).toBe(true);
  });

  it("asks before 'Back to agent teams' discards a configured team", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("gw-name"), "Half-built");

    await user.click(screen.getByTestId("back-to-list"));
    expect(await screen.findByRole("alertdialog")).toHaveTextContent("Leave without creating?");

    // Cancel keeps the wizard and its state.
    await user.click(screen.getByTestId("unsaved-cancel"));
    expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
    expect(screen.getByTestId("gw-name")).toHaveValue("Half-built");
  });

  it("does not ask when nothing has been configured", async () => {
    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });

    await user.click(screen.getByTestId("back-to-list"));
    expect(screen.queryByRole("alertdialog")).not.toBeInTheDocument();
  });
});

describe("GroupWizardPage — presets and role chips", () => {
  it("labels the wizard presets, links to the packaged templates, and humanises role chips", async () => {
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });

    const note = screen.getByTestId("presets-note");
    expect(note).toHaveTextContent(/starter presets/i);
    expect(within(note).getByRole("link", { name: "Team templates" })).toHaveAttribute(
      "href",
      "/manage/groups/templates",
    );

    // Four analysts all carrying "Forecasting" are one chip, not four.
    const forecasting = screen.getByTestId("template-forecasting");
    expect(within(forecasting).getAllByText(/Forecasting/)).toHaveLength(1);
    expect(forecasting).toHaveTextContent("Forecasting ×4");
    // The enum spelling is gone.
    const riskAssessment = screen.getByTestId("template-risk-assessment");
    expect(riskAssessment).toHaveTextContent("Devil advocate");
    expect(riskAssessment).not.toHaveTextContent("DEVIL_ADVOCATE");
  });
});

describe("GroupWizardPage — human turn timeout", () => {
  it("is picked as number + unit and submitted as an ISO-8601 duration", async () => {
    let submitted: { humanMemberConfig?: { turnTimeout?: string | null } } | null = null;
    server.use(
      http.post("*/administration/agents/setup", () =>
        HttpResponse.json({ agentId: "auto-agent-1", deployed: true, deploymentStatus: "deployed" }),
      ),
      http.post("*/groupstore/groups", async ({ request }) => {
        submitted = (await request.json()) as typeof submitted;
        return new HttpResponse(null, {
          status: 201,
          headers: { Location: "/groupstore/groups/new-grp?version=1" },
        });
      }),
    );

    const user = userEvent.setup();
    renderWithProviders(<GroupWizardPage />, { initialRoute: "/manage/groups/wizard" });
    await user.click(screen.getByTestId("template-blank"));
    await user.type(screen.getByTestId("gw-name"), "Humans");
    await user.click(screen.getByTestId("group-wizard-next"));
    await user.click(screen.getByTestId("gw-add-member"));
    await user.click(screen.getByTestId("gw-add-member"));
    await user.type(screen.getByTestId("member-name-0"), "Director");
    await user.click(screen.getByTestId("member-type-human-0"));
    await user.type(screen.getByTestId("human-principal-id-0"), "director@acme.com");
    await user.type(screen.getByTestId("member-name-1"), "Agent Two");
    await applyBulkKey(user);

    await user.type(screen.getByTestId("human-turn-timeout-input"), "36");
    await user.selectOptions(screen.getByTestId("human-turn-timeout-input-unit"), "hours");
    await user.click(screen.getByTestId("group-wizard-next"));
    await user.click(await screen.findByTestId("group-wizard-create"));

    await waitFor(() => expect(submitted).not.toBeNull());
    expect(submitted!.humanMemberConfig?.turnTimeout).toBe("PT36H");
  });
});
