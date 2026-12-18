import { describe, it, expect, vi, beforeEach } from "vitest";
import { useState, type ReactElement } from "react";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";
import { OwningAgentContext } from "@/hooks/use-owning-agent";
import { LlmEditor, type LlmConfig } from "@/components/editors/llm-editor";
import { TaskGuardrailsSection } from "../task-guardrails-section";

vi.mock("@monaco-editor/react", () => ({
  default: vi.fn(({ value }: { value: string }) => <textarea data-testid="mock-monaco" defaultValue={value} />),
}));

/**
 * A key created from a credential field of an agent's LLM configuration is
 * granted to that agent alone, as from every other picker in the editor. Two
 * pickers left the agent out, and the create dialog then granted the key to
 * every agent ("*").
 */
const AGENT = "6a1f0c2e9b7d4e5f8a3c1d2b";

let stored: Record<string, unknown>[];

beforeEach(() => {
  stored = [];
  server.use(
    http.put("*/secretstore/secrets/:tenantId/:keyName", async ({ request, params }) => {
      stored.push((await request.json()) as Record<string, unknown>);
      return HttpResponse.json({
        reference: `\${vault:${String(params.keyName)}}`,
        tenantId: String(params.tenantId),
        keyName: String(params.keyName),
      });
    }),
  );
});

function asAgent(ui: ReactElement) {
  return renderWithProviders(<OwningAgentContext.Provider value={AGENT}>{ui}</OwningAgentContext.Provider>);
}

/** Opens the vault popup of the picker with this test id and stores a new key through it. */
async function createKeyThrough(user: ReturnType<typeof userEvent.setup>, pickerTestId: string, keyName: string) {
  await user.click(await screen.findByTestId(`${pickerTestId}-vault-btn`));
  await user.click(screen.getByTestId("vault-popup-create"));
  await user.type(screen.getByTestId("create-secret-modal-key"), keyName);
  await user.type(screen.getByTestId("create-secret-modal-value"), "fixturefixture");
  await user.click(screen.getByTestId("create-secret-modal-hosts-mode-any"));
  await user.click(screen.getByTestId("create-secret-modal-submit"));
  await waitFor(() => expect(stored).toHaveLength(1));
  return stored[0]!;
}

describe("credential pickers grant a new key to the owning agent", () => {
  it("the main model API-key field", async () => {
    const user = userEvent.setup();
    const config: LlmConfig = {
      tasks: [{ type: "openai", actions: ["chat"], id: "t1", parameters: { systemMessage: "Hi", modelName: "gpt-4o" } }],
    };
    asAgent(<LlmEditor data={config} onChange={vi.fn()} />);

    const body = await createKeyThrough(user, "llm-param-apiKey", "main-model-key");

    expect(body.allowedAgents).toEqual([AGENT]);
  });

  it("the API-key field of a classifier guardrail's model", async () => {
    const user = userEvent.setup();
    function Harness() {
      const [task, setTask] = useState<LlmTask>({
        type: "openai",
        parameters: {},
        inputGuardrails: [{ type: "classifier", parameters: { provider: "openai", baseUrl: "https://guard.example.com/v1" } }],
      });
      return <TaskGuardrailsSection task={task} onChange={setTask} />;
    }
    asAgent(<Harness />);
    if (!screen.queryByTestId("task-guardrails-section")) {
      fireEvent.click(screen.getByRole("button", { name: /Guardrails/ }));
    }
    fireEvent.click(screen.getByTestId("guardrail-edit-input-0"));

    const body = await createKeyThrough(user, "guardrail-clf-api-key", "guard-model-key");

    expect(body.allowedAgents).toEqual([AGENT]);
  });
});
