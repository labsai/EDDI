import { useState } from "react";
import { describe, it, expect, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { TeamBuilder, type MemberSlot } from "@eddi/app-kit/components/workforce/wizard/team-builder";
import {
  INITIAL_LLM_DEFAULTS,
  type LlmDefaults,
} from "@eddi/app-kit/components/workforce/wizard/member-validation";
import { LLM_PROVIDERS } from "@eddi/app-kit/lib/api/agent-setup";
import { AuthContext, GUEST_CONTEXT } from "@eddi/app-kit/components/auth/auth-context";

/**
 * A board is normally one provider and one credential across every member, and
 * the workforce-wide `LlmDefaults` is what delivers that: a member's LLM fields
 * are blank by default and `effectiveLlm` falls back to the defaults, so the
 * vault key is picked once for the team.
 *
 * A new advisor must therefore start blank. Seeding it from the previous
 * advisor looks like the same convenience but is not: concrete per-member
 * copies stop tracking the defaults, so editing the workforce key afterwards
 * leaves the seeded advisors pointing at the old one.
 */
describe("TeamBuilder — advisor slots", () => {
  function member(overrides: Partial<MemberSlot> = {}): MemberSlot {
    return {
      id: crypto.randomUUID(),
      displayName: "",
      role: "",
      mode: "new",
      agentId: "",
      createdAgentId: "",
      systemPrompt: "",
      provider: "",
      model: "",
      apiKey: "",
      baseUrl: "",
      ...overrides,
    };
  }

  function render(members: MemberSlot[], onMembersChange: (m: MemberSlot[]) => void) {
    renderWithProviders(
      <TeamBuilder
        boardName="Board"
        onBoardNameChange={vi.fn()}
        boardDescription=""
        onBoardDescriptionChange={vi.fn()}
        members={members}
        onMembersChange={onMembersChange}
        llmDefaults={INITIAL_LLM_DEFAULTS}
        onLlmDefaultsChange={vi.fn()}
      />
    );
  }

  it("adds an advisor whose LLM fields are blank, so it inherits the workforce defaults", async () => {
    const onMembersChange = vi.fn();
    const existing = member({
      displayName: "First",
      provider: "anthropic",
      model: "claude-sonnet-5",
      apiKey: "${vault:openai-prod}",
    });
    render([existing], onMembersChange);

    await userEvent.setup().click(screen.getByTestId("add-advisor-btn"));

    const added = onMembersChange.mock.calls[0]![0]!.at(-1)!;
    expect(added).toMatchObject({
      // Blank, NOT copied from the advisor above — see the suite comment.
      provider: "",
      model: "",
      apiKey: "",
      baseUrl: "",
      displayName: "",
      role: "",
      systemPrompt: "",
      mode: "new",
    });
  });

  /**
   * `createdAgentId` tracks the id a partially failed creation minted, so a
   * retry reuses it. A fresh slot has never been created, so it must start
   * empty or the wizard would adopt a stale agent.
   */
  it("gives a new advisor an empty createdAgentId", async () => {
    const onMembersChange = vi.fn();
    render([member({ createdAgentId: "already-made-agent-1" })], onMembersChange);

    await userEvent.setup().click(screen.getByTestId("add-advisor-btn"));

    expect(onMembersChange.mock.calls[0]![0]!.at(-1)!.createdAgentId).toBe("");
  });

  it("appends rather than replacing, and gives each advisor its own id", async () => {
    const onMembersChange = vi.fn();
    const first = member({ displayName: "First" });
    render([first], onMembersChange);

    await userEvent.setup().click(screen.getByTestId("add-advisor-btn"));

    const next = onMembersChange.mock.calls[0]![0]!;
    expect(next).toHaveLength(2);
    expect(next[0]).toBe(first);
    expect(next[1]!.id).not.toBe(first.id);
  });
});

describe("TeamBuilder — the shared key and the setup permission", () => {
  const advisor: MemberSlot = {
    id: "a1",
    displayName: "Finance",
    role: "",
    mode: "new",
    agentId: "",
    createdAgentId: "",
    systemPrompt: "You advise on finance.",
    provider: "",
    model: "",
    apiKey: "",
    baseUrl: "",
  };

  function renderWithRoles(roles: string[]) {
    renderWithProviders(
      <AuthContext.Provider value={{ ...GUEST_CONTEXT, method: "keycloak", roles }}>
        <TeamBuilder
          boardName="Board"
          onBoardNameChange={vi.fn()}
          boardDescription=""
          onBoardDescriptionChange={vi.fn()}
          members={[advisor]}
          onMembersChange={vi.fn()}
          llmDefaults={INITIAL_LLM_DEFAULTS}
          onLlmDefaultsChange={vi.fn()}
          showErrors
        />
      </AuthContext.Provider>,
    );
  }

  it("flags the missing shared key for an administrator", () => {
    renderWithRoles(["eddi-admin"]);
    expect(screen.getByTestId("apikey-defaults")).toHaveAttribute("data-invalid", "true");
  });

  it("does not flag the shared key for an editor, whom a key would not help", () => {
    // For an editor a new advisor's problem is "needs an administrator"; marking
    // the shared key as missing (and moving focus there) pointed at a fix that is none.
    renderWithRoles(["eddi-editor"]);
    expect(screen.getByTestId("apikey-defaults")).not.toHaveAttribute("data-invalid");
  });
});

describe("TeamBuilder — endpoints and keys", () => {
  const CN = "https://dashscope.aliyuncs.com/compatible-mode/v1";

  const slot = (patch: Partial<MemberSlot>): MemberSlot => ({
    id: "m1",
    displayName: "Finance",
    role: "",
    mode: "new",
    agentId: "",
    createdAgentId: "",
    systemPrompt: "You advise on finance.",
    provider: "",
    model: "",
    apiKey: "",
    baseUrl: "",
    ...patch,
  });

  /** A builder that keeps its own state, as the wizard does. */
  function Harness(props: { members: MemberSlot[]; defaults: LlmDefaults; onMembers: (m: MemberSlot[]) => void }) {
    const [members, setMembers] = useState(props.members);
    const [defaults, setDefaults] = useState(props.defaults);
    return (
      <TeamBuilder
        boardName="Board"
        onBoardNameChange={vi.fn()}
        boardDescription=""
        onBoardDescriptionChange={vi.fn()}
        members={members}
        onMembersChange={(m) => {
          setMembers(m);
          props.onMembers(m);
        }}
        llmDefaults={defaults}
        onLlmDefaultsChange={setDefaults}
        showErrors
      />
    );
  }

  function setup(members: MemberSlot[], defaults: Partial<LlmDefaults> = {}) {
    const onMembers = vi.fn();
    renderWithProviders(
      <Harness members={members} defaults={{ ...INITIAL_LLM_DEFAULTS, ...defaults }} onMembers={onMembers} />,
    );
    return { onMembers, user: userEvent.setup() };
  }

  const provider = (id: string) => document.getElementById(`provider-${id}`) as HTMLSelectElement;

  it("offers every provider except Vertex AI", () => {
    setup([slot({})]);
    const values = [...provider("defaults").options].map((o) => o.value).sort();
    expect(values).toEqual(LLM_PROVIDERS.map((p) => p.id).filter((id) => id !== "gemini-vertex").sort());
  });

  it("flags the shared block for a missing self-hosted model and URL", async () => {
    const { user } = setup([slot({})]);
    await user.selectOptions(provider("defaults"), "openai-compatible");
    expect(screen.getByTestId("model-defaults")).toHaveAttribute("aria-invalid", "true");
    expect(screen.getByTestId("model-defaults")).toHaveAttribute("aria-required", "true");
    expect(screen.getByTestId("defaults-baseurl")).toHaveAttribute("aria-invalid", "true");
    // The key is optional: offered, never flagged.
    expect(screen.getByTestId("apikey-defaults")).not.toHaveAttribute("data-invalid");
  });

  it("clears the shared key and URL when the default provider changes", async () => {
    const { user } = setup([slot({})], { apiKey: "sk-team", baseUrl: "https://proxy.example/v1" });
    // A URL that is set is never hidden.
    expect(screen.getByTestId("defaults-baseurl")).toHaveValue("https://proxy.example/v1");
    await user.selectOptions(provider("defaults"), "openai");
    expect(screen.queryByTestId("defaults-baseurl")).toBeNull();
    expect(screen.getByTestId("apikey-defaults-picker-input")).toHaveValue("");
  });

  it("drops a following member's own key, URL and model when the default provider changes", async () => {
    const { user, onMembers } = setup([
      slot({ apiKey: "sk-anthropic", model: "claude-x", baseUrl: "https://proxy.example" }),
    ]);
    await user.selectOptions(provider("defaults"), "openai");
    expect(onMembers).toHaveBeenLastCalledWith([expect.objectContaining({ apiKey: "", model: "", baseUrl: "" })]);
  });

  it("drops a member's key when a change of the shared URL moves its endpoint", async () => {
    const { user, onMembers } = setup([
      slot({ apiKey: "sk-own" }),
      slot({ id: "m2", apiKey: "sk-other", provider: "openai" }),
    ]);
    await user.click(screen.getByTestId("defaults-custom"));
    await user.type(screen.getByTestId("defaults-baseurl"), "h");
    expect(onMembers).toHaveBeenLastCalledWith([
      expect.objectContaining({ apiKey: "" }),
      expect.objectContaining({ apiKey: "sk-other" }),
    ]);
  });

  it("clears a member's key and URL when its own provider changes", async () => {
    const { user, onMembers } = setup([slot({ apiKey: "sk-own", baseUrl: "https://proxy.example" })]);
    await user.click(screen.getByTestId("member-toggle-m1"));
    await user.selectOptions(provider("m1"), "openai");
    expect(onMembers).toHaveBeenLastCalledWith([expect.objectContaining({ apiKey: "", baseUrl: "" })]);
  });

  const open = (user: ReturnType<typeof userEvent.setup>) =>
    user.click(screen.getByTestId("member-toggle-m1"));

  it("drops a block's own key when another region is picked", async () => {
    const { user } = setup([slot({ provider: "qwen", apiKey: "sk-own" })], { provider: "qwen", apiKey: "sk-team" });
    await open(user);
    await user.selectOptions(screen.getByTestId("m1-region"), "cn");
    expect(screen.getByTestId("apikey-m1-picker-input")).toHaveValue("");
    await user.selectOptions(screen.getByTestId("defaults-region"), "cn");
    expect(screen.getByTestId("apikey-defaults-picker-input")).toHaveValue("");
  });

  it("shows no endpoint fields to a member following the team, only that it uses it", async () => {
    const { user } = setup([slot({})], { provider: "qwen", apiKey: "sk-team", baseUrl: CN });
    await open(user);
    const card = screen.getByTestId("member-card-m1");
    expect(within(card).getByTestId("m1-uses-team")).toHaveTextContent("Uses the team default endpoint.");
    expect(within(card).queryByTestId("m1-region")).toBeNull();
    expect(within(card).queryByTestId("m1-custom")).toBeNull();
    expect(within(card).queryByTestId("m1-baseurl")).toBeNull();
  });

  it("shows a following member the URL it already has", async () => {
    const { user } = setup([slot({ baseUrl: "https://own.example/v1", apiKey: "k" })]);
    await open(user);
    expect(screen.getByTestId("m1-baseurl")).toHaveValue("https://own.example/v1");
  });

  it("applies the provider's own rules once a member picks a provider", async () => {
    const { user } = setup([slot({})]);
    await open(user);
    await user.selectOptions(provider("m1"), "bedrock");
    expect(screen.queryByTestId("m1-endpoint")).toBeNull();
    await user.selectOptions(provider("m1"), "azure-openai");
    expect(screen.getByTestId("m1-baseurl")).toBeInTheDocument();
    await user.selectOptions(provider("m1"), "openai");
    expect(screen.getByTestId("m1-custom")).toHaveAttribute("aria-expanded", "false");
    expect(screen.queryByTestId("m1-baseurl")).toBeNull();
  });

  it("promises no team default to a member on another endpoint", async () => {
    const { user } = setup([slot({ provider: "openai" })], { provider: "qwen", apiKey: "sk-team", baseUrl: CN });
    const card = screen.getByTestId("member-card-m1");
    expect(screen.getByTestId("member-error-m1")).toHaveTextContent(/needs an API key of its own/);
    expect(screen.getByTestId("apikey-m1-picker-input")).toHaveAttribute("aria-describedby", "member-error-m1");
    expect(screen.getByTestId("apikey-defaults")).not.toHaveAttribute("data-invalid");
    expect(within(card).queryByPlaceholderText(/team default/i)).toBeNull();

    // Picking the team's provider explicitly offers its regions.
    await user.selectOptions(provider("m1"), "qwen");
    expect(within(card).getByTestId("m1-region")).toHaveValue("inherit");
    // The team's model is still inherited, not replaced by the catalog default.
    expect(screen.getByTestId("model-m1")).toHaveValue("");
    await user.click(within(card).getByTestId("m1-custom"));
    expect(screen.getByTestId("m1-baseurl")).toHaveAttribute("aria-describedby", "m1-baseurl-hint");
    await user.click(within(card).getByTestId("m1-custom"));
    expect(within(card).getByPlaceholderText("Team default key")).toBeInTheDocument();
    // Another region is another host: the team key is no longer promised.
    await user.selectOptions(within(card).getByTestId("m1-region"), "intl");
    expect(within(card).queryByPlaceholderText("Team default key")).toBeNull();
    expect(screen.getByTestId("member-error-m1")).toHaveTextContent(/needs an API key of its own/);
  });
});
