import { describe, expect, it } from "vitest";
import {
  MODEL_SUGGESTIONS,
  acceptsOptionalApiKey,
  groupModelSuggestions,
  acceptsOptionalToken,
  isBaseUrlRequired,
  isHttpUrl,
  isProvisionableBySetup,
  isTeamBaseUrlRequired,
  llmSetupProblem,
  requestBaseUrl,
  teamEndpointKind,
  offeredWithoutBaseUrl,
  supportsBaseUrl,
} from "@eddi/app-kit/lib/model-suggestions";
import { SELF_HOSTED_PROVIDER_ID } from "@eddi/app-kit/lib/llm-provider-catalog";
import { LLM_PROVIDERS, getProviderConfig } from "@eddi/app-kit/lib/api/agent-setup";

/**
 * The wizard's model catalog is the one place a user's provider choice turns
 * into a value the backend will actually try to load. A suggestion that cannot
 * load is worse than no suggestion: the wizard reports success and the agent
 * fails on its first message, by which time nobody is looking at this screen.
 */
describe("model suggestions", () => {
  describe("Jlama", () => {
    /**
     * Jlama resolves a model through `JlamaModelRegistry`, which downloads it
     * from Hugging Face. A bare name (`tinyllama`, `llama-3.2-1b`) has no owner
     * to look up, so the download fails at the first turn.
     */
    it("only suggests Hugging Face repository ids in owner/name form", () => {
      const suggestions = MODEL_SUGGESTIONS.jlama ?? [];
      expect(suggestions.length).toBeGreaterThan(0);

      for (const model of suggestions) {
        expect(
          model.split("/"),
          `"${model}" is not an owner/name repository id — Jlama cannot resolve it`,
        ).toHaveLength(2);
      }
    });

    it("defaults to a model the backend can actually load", () => {
      const jlama = getProviderConfig("jlama");
      expect(jlama).toBeDefined();
      expect(jlama!.defaultModel.split("/")).toHaveLength(2);
      // The placeholder the user sees before typing must itself be usable.
      expect(MODEL_SUGGESTIONS.jlama).toContain(jlama!.defaultModel);
    });

    /**
     * Jlama runs in the EDDI JVM. `JlamaLanguageModelBuilder.recognisedParameters()`
     * has no `baseUrl`, and `AgentSetupService` drops it before the builder is
     * reached — so a URL entered here is silently discarded. It used to be
     * *required*, which blocked operator activation on a field with no effect.
     */
    it("offers no base URL field — there is no endpoint", () => {
      expect(supportsBaseUrl("jlama")).toBe(false);
      expect(isBaseUrlRequired("jlama")).toBe(false);
    });
  });

  it("requires a base URL only for providers that talk to a server the deployment names", () => {
    expect(isBaseUrlRequired("ollama")).toBe(true);
    // The Azure client cannot be built without the resource endpoint.
    expect(isBaseUrlRequired("azure-openai")).toBe(true);
    // A self-hosted OpenAI-compatible server has no default URL at all.
    expect(isBaseUrlRequired("openai-compatible")).toBe(true);
    expect(isBaseUrlRequired("anthropic")).toBe(false);
    expect(isBaseUrlRequired("openai")).toBe(false);
  });

  it("offers an optional base URL for every provider with an endpoint", () => {
    for (const provider of LLM_PROVIDERS) {
      if (provider.id === "jlama") continue;
      expect(supportsBaseUrl(provider.id)).toBe(true);
    }
  });

  /**
   * A provider whose default model is not in its own suggestion list is not
   * wrong on its own — the default is a placeholder, and a catalog can be
   * trimmed. But a default that is *shaped* unlike every suggestion for that
   * provider is how `llama-3.2-1b` survived: it looked like a model name
   * because nobody compared it to what the provider actually accepts.
   */
  it("gives every provider at least one suggestion or a default", () => {
    for (const provider of LLM_PROVIDERS) {
      const suggestions = MODEL_SUGGESTIONS[provider.id] ?? [];
      // A self-hosted server serves whatever its operator loaded: any default
      // would be a guess. The wizard shows an example and requires the field.
      if (provider.id === SELF_HOSTED_PROVIDER_ID) {
        expect(provider.defaultModel).toBe("");
        continue;
      }
      expect(
        suggestions.length > 0 || provider.defaultModel.length > 0,
        `provider "${provider.id}" offers the user nothing to start from`,
      ).toBe(true);
    }
  });
});

/**
 * Ids a vendor retired, renamed or never had. Each one was in this catalog until
 * it was checked against vendor documentation on 2026-09-30, and each looks
 * plausible enough to be typed back in. A retired id fails on the agent's first
 * message, long after the wizard reported success.
 */
describe("retired and invalid model ids", () => {
  const RETIRED: Record<string, string> = {
    "gemini-3.1-pro": "no bare id; Gemini 3.1 Pro exists only as gemini-3.1-pro-preview",
    "phi4:mini": "Ollama's phi4 library has only 14b tags; the model is phi4-mini",
    "THUDM/GLM-5.1": "the weights live at zai-org/GLM-5.1",
    "devstral-latest": "Devstral was retired by 2026-07-31",
    "devstral-small-latest": "Devstral was retired by 2026-07-31",
    "magistral-medium-latest": "Magistral's targets were retired on 2026-07-31",
    "magistral-small-latest": "Magistral's targets were retired on 2026-07-31",
    "grok-build-0.1": "retired by xAI on 2026-11-19",
    "codestral-2508": "retires on 2026-12-31",
    "codestral-latest": "retires on 2026-12-31",
    "kimi-k2.6": "all Kimi K2 models retire by the end of December 2026",
    "kimi-k2.7-code": "all Kimi K2 models retire by the end of December 2026",
    "kimi-k2.7-code-highspeed": "all Kimi K2 models retire by the end of December 2026",
    "cohere.command-latest": "never an OCI model name",
    "cohere.command-plus-latest": "never an OCI model name",
    "cohere.command-r-plus": "retired on OCI",
    "cohere.command-r-plus-v2": "retired on OCI",
    "meta.llama4-maverick-17b-instruct-v1:0": "Bedrock serves Llama 4 only through a cross-region profile (us.meta...)",
    "meta-llama/Llama-4-Maverick-17B-128E-Instruct-FP8": "a Hugging Face repo name, not OCI's model name",
  };

  it("suggests none of them for any provider", () => {
    for (const [provider, models] of Object.entries(MODEL_SUGGESTIONS)) {
      for (const model of models) {
        expect(RETIRED[model], `${provider} suggests "${model}": ${RETIRED[model]}`).toBeUndefined();
      }
    }
  });

  it("uses none of them as a provider default", () => {
    for (const provider of LLM_PROVIDERS) {
      expect(RETIRED[provider.defaultModel], `${provider.id} defaults to "${provider.defaultModel}"`).toBeUndefined();
    }
  });
});

describe("models a provider's builder cannot serve with tools", () => {
  // Azure answers function tools for gpt-6.3-astra on the Responses API only,
  // and the Azure builder has no Responses route.
  it("does not suggest gpt-6.3-astra for Azure OpenAI", () => {
    expect(MODEL_SUGGESTIONS["azure-openai"]).not.toContain("gpt-6.3-astra");
  });
});

describe("setup-provisionable providers", () => {
  // gemini-vertex needs projectId and location; neither setup request can carry
  // them, so an agent created on it failed on its first message.
  it("excludes gemini-vertex and keeps every other listed provider", () => {
    expect(isProvisionableBySetup("gemini-vertex")).toBe(false);
    for (const provider of LLM_PROVIDERS.filter((p) => p.id !== "gemini-vertex")) {
      expect(isProvisionableBySetup(provider.id), provider.id).toBe(true);
    }
  });

  it("offers an optional API key for the self-hosted type only", () => {
    expect(acceptsOptionalApiKey("openai-compatible")).toBe(true);
    expect(acceptsOptionalApiKey("openai")).toBe(false);
    expect(acceptsOptionalApiKey("jlama")).toBe(false);
  });

  it("keeps Ollama's URL optional in the team wizards only", () => {
    expect(isTeamBaseUrlRequired("ollama")).toBe(false);
    expect(isTeamBaseUrlRequired("azure-openai")).toBe(true);
    expect(isTeamBaseUrlRequired("openai-compatible")).toBe(true);
    expect(isTeamBaseUrlRequired("openai")).toBe(false);
  });

  it("names what a team wizard must refuse about a model or base URL", () => {
    expect(llmSetupProblem("openai-compatible", " ", "http://vllm:8000/v1")).toBe("model");
    expect(llmSetupProblem("openai-compatible", "m", " ")).toBe("baseUrl");
    expect(llmSetupProblem("azure-openai", "gpt", "")).toBe("baseUrl");
    expect(llmSetupProblem("azure-openai", "gpt", "my-resource.openai.azure.com")).toBe("baseUrlInvalid");
    expect(llmSetupProblem("openai", "", "file:///etc/passwd")).toBe("baseUrlInvalid");
    expect(llmSetupProblem("ollama", "", "")).toBeNull();
    expect(llmSetupProblem("openai-compatible", "m", " http://vllm:8000/v1 ")).toBeNull();
    // No endpoint, so whatever is left in the field is not sent and not judged.
    expect(llmSetupProblem("jlama", "m", "nonsense")).toBeNull();
  });

  it("asks a team wizard for an endpoint only where setup writes one", () => {
    const kinds = {
      "azure-openai": "required",
      "openai-compatible": "required",
      ollama: "optional",
      qwen: "region",
      openai: "custom",
      jlama: "none",
      bedrock: "none",
      "oracle-genai": "none",
      huggingface: "none",
    };
    for (const [provider, kind] of Object.entries(kinds)) {
      expect(teamEndpointKind(provider), provider).toBe(kind);
    }
    for (const provider of ["jlama", "bedrock", "oracle-genai", "huggingface"]) {
      expect(requestBaseUrl(provider, "https://proxy.example"), provider).toBeUndefined();
    }
  });

  it("sends a trimmed base URL, and none when blank or unsupported", () => {
    expect(requestBaseUrl("openai", " https://proxy.example/v1 ")).toBe("https://proxy.example/v1");
    expect(requestBaseUrl("openai", "  ")).toBeUndefined();
    expect(requestBaseUrl("jlama", "https://proxy.example")).toBeUndefined();
  });

  it("hides the self-hosted type where there is no base URL, unless kept", () => {
    expect(offeredWithoutBaseUrl("openai-compatible")).toBe(false);
    expect(offeredWithoutBaseUrl("openai-compatible", "openai", undefined)).toBe(false);
    expect(offeredWithoutBaseUrl("openai-compatible", undefined, "openai-compatible")).toBe(true);
    expect(offeredWithoutBaseUrl("ollama")).toBe(true);
  });

  it("offers an optional token for Jlama only", () => {
    expect(acceptsOptionalToken("jlama")).toBe(true);
    expect(acceptsOptionalToken("ollama")).toBe(false);
    expect(acceptsOptionalToken("anthropic")).toBe(false);
  });
});

describe("groupModelSuggestions", () => {
  const models = ["gpt-6.1-sol", "gpt-6-luna", "gpt-5.5", "o3-mini"];

  it("returns one section with everything for a blank query", () => {
    expect(groupModelSuggestions(models, "  ")).toEqual([{ kind: "all", models }]);
  });

  it("splits matches from the rest without dropping anything", () => {
    expect(groupModelSuggestions(models, "gpt 6")).toEqual([
      { kind: "matching", models: ["gpt-6.1-sol", "gpt-6-luna"] },
      { kind: "others", models: ["gpt-5.5", "o3-mini"] },
    ]);
  });

  it("ignores separators and case", () => {
    expect(groupModelSuggestions(models, "GPT-61")[0]).toEqual({ kind: "matching", models: ["gpt-6.1-sol"] });
  });

  it("returns only `others` when nothing matches, and only `matching` when all do", () => {
    expect(groupModelSuggestions(models, "claude")).toEqual([{ kind: "others", models }]);
    expect(groupModelSuggestions(["a-1", "a-2"], "a")).toEqual([{ kind: "matching", models: ["a-1", "a-2"] }]);
  });

  it("drops duplicate ids", () => {
    expect(groupModelSuggestions(["x", "x", "y"], "")).toEqual([{ kind: "all", models: ["x", "y"] }]);
  });
});

describe("catalog hygiene", () => {
  it("lists no provider's model twice", () => {
    for (const [provider, list] of Object.entries(MODEL_SUGGESTIONS)) {
      expect(new Set(list).size, `${provider} has a duplicate suggestion`).toBe(list.length);
    }
  });
});

describe("isHttpUrl", () => {
  it.each(["http://vllm:8000/v1", " https://r.openai.azure.com ", "http://[::1]:8000/v1", "http://host/a%20b"])(
    "accepts %s",
    (url) => expect(isHttpUrl(url)).toBe(true),
  );

  // Each of these is refused by the backend's java.net.URI check.
  it.each(["", "vllm:8000/v1", "ftp://host", "http://", "http://vllm:8000/my model/v1", "http://vllm_service:8000/v1", "http://host/{x}"])(
    "refuses %j",
    (url) => expect(isHttpUrl(url)).toBe(false),
  );
});
