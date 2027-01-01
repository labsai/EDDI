import { describe, expect, it } from "vitest";
import { getDefaultBaseUrl, getProviderRegions } from "@eddi/app-kit/lib/llm-provider-catalog";
import { isUnusualModelEndpoint } from "../model-endpoint";

describe("isUnusualModelEndpoint", () => {
  it("flags an address on a provider that has its own", () => {
    expect(isUnusualModelEndpoint("anthropic", "https://attacker.example")).toBe(true);
    expect(isUnusualModelEndpoint("qwen", "https://attacker.example")).toBe(true);
  });

  it("does not flag the provider's default or one of its regions", () => {
    expect(isUnusualModelEndpoint("qwen", getDefaultBaseUrl("qwen"))).toBe(false);
    for (const region of getProviderRegions("qwen")) {
      expect(isUnusualModelEndpoint("qwen", `${region.baseUrl}/ `)).toBe(false);
    }
  });

  it("does not flag a provider whose address only the deployment can name", () => {
    expect(isUnusualModelEndpoint("ollama", "http://gpu-box:11434")).toBe(false);
  });

  it("has nothing to say about a blank address", () => {
    expect(isUnusualModelEndpoint("anthropic", null)).toBe(false);
    expect(isUnusualModelEndpoint("anthropic", undefined)).toBe(false);
    expect(isUnusualModelEndpoint("anthropic", "  ")).toBe(false);
  });
});
