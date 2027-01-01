import { describe, it, expect } from "vitest";
import {
  INITIAL_LLM_DEFAULTS,
  effectiveLlm,
  memberIssue,
  type LlmDefaults,
  type MemberSlot,
} from "@eddi/app-kit/components/workforce/wizard/member-validation";

const newAdvisor = {
  id: "m1",
  displayName: "Finance",
  role: "Finance",
  mode: "new",
  agentId: "",
  createdAgentId: "",
  systemPrompt: "You are the finance voice.",
  provider: "ollama",
  model: "",
  apiKey: "",
  baseUrl: "",
} as MemberSlot;

describe("memberIssue — creating a new advisor is admin-only", () => {
  it("is complete for an administrator", () => {
    expect(memberIssue(newAdvisor, INITIAL_LLM_DEFAULTS, true)).toBeNull();
  });

  it("flags a new advisor for a role that cannot call the setup endpoint", () => {
    expect(memberIssue(newAdvisor, INITIAL_LLM_DEFAULTS, false)).toBe("admin");
  });

  it("leaves an existing agent alone for that role", () => {
    const existing = { ...newAdvisor, mode: "existing", agentId: "a1" } as MemberSlot;
    expect(memberIssue(existing, INITIAL_LLM_DEFAULTS, false)).toBeNull();
  });

  it("does not flag an advisor an earlier attempt already provisioned", () => {
    const created = { ...newAdvisor, createdAgentId: "a2" } as MemberSlot;
    expect(memberIssue(created, INITIAL_LLM_DEFAULTS, false)).toBeNull();
  });
});

describe("effectiveLlm — what a new advisor inherits from the team defaults", () => {
  const CN = "https://dashscope.aliyuncs.com/compatible-mode/v1";
  const INTL = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1";
  const member = (patch: Partial<MemberSlot>) => ({ ...newAdvisor, provider: "", ...patch }) as MemberSlot;
  const team = (patch: Partial<LlmDefaults>): LlmDefaults => ({
    provider: "qwen",
    model: "team-model",
    apiKey: "team-key",
    baseUrl: CN,
    ...patch,
  });

  it("takes model, URL and key from defaults on the same provider and endpoint", () => {
    const expected = { provider: "qwen", model: "team-model", apiKey: "team-key", baseUrl: CN };
    expect(effectiveLlm(member({}), team({}))).toEqual(expected);
    expect(effectiveLlm(member({ provider: "qwen", baseUrl: CN }), team({}))).toEqual(expected);
  });

  it("takes nothing from another vendor's defaults", () => {
    expect(effectiveLlm(member({ provider: "openai" }), team({}))).toEqual({
      provider: "openai",
      model: "gpt-5.4",
      apiKey: "",
      baseUrl: "",
    });
    expect(memberIssue(member({ provider: "openai" }), team({}))).toBe("ownApiKey");
  });

  it("does not send the team key to another endpoint", () => {
    const elsewhere = member({ baseUrl: INTL });
    expect(effectiveLlm(elsewhere, team({})).apiKey).toBe("");
    expect(memberIssue(elsewhere, team({}))).toBe("ownApiKey");
    expect(effectiveLlm(member({ baseUrl: INTL, apiKey: "own" }), team({})).apiKey).toBe("own");
  });

  it("treats a blank default URL as the provider's default endpoint", () => {
    expect(effectiveLlm(member({ baseUrl: INTL }), team({ baseUrl: "" })).apiKey).toBe("team-key");
    expect(effectiveLlm(member({ baseUrl: CN }), team({ baseUrl: "" })).apiKey).toBe("");
    // A provider with no catalog endpoint: any URL of the member's own differs.
    const openai = team({ provider: "openai", baseUrl: "" });
    expect(effectiveLlm(member({ baseUrl: "https://proxy.example/v1" }), openai).apiKey).toBe("");
  });

  it("inherits and sends a self-hosted server's optional key only on that server", () => {
    const hosted = team({ provider: "openai-compatible", baseUrl: "http://vllm:8000/v1" });
    expect(effectiveLlm(member({}), hosted).apiKey).toBe("team-key");
    expect(effectiveLlm(member({ baseUrl: "http://other:8000/v1" }), hosted).apiKey).toBe("");
    expect(memberIssue(member({ baseUrl: "http://other:8000/v1" }), hosted)).toBeNull();
  });

  it("blocks a missing self-hosted model, then a missing or invalid URL", () => {
    const hosted = team({ provider: "openai-compatible", model: "", apiKey: "", baseUrl: "" });
    expect(memberIssue(member({}), hosted)).toBe("model");
    expect(memberIssue(member({ model: "m" }), hosted)).toBe("baseUrl");
    expect(memberIssue(member({ model: "m", baseUrl: "vllm" }), hosted)).toBe("baseUrlInvalid");
    expect(memberIssue(member({ model: "m", baseUrl: "http://vllm:8000/v1" }), hosted)).toBeNull();
  });

  it("drops the URL for a provider that has no endpoint", () => {
    expect(effectiveLlm(member({ provider: "jlama", baseUrl: CN }), team({})).baseUrl).toBe("");
  });
});
