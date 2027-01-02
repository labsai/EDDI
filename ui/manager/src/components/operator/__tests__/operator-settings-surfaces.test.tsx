import { describe, expect, it, vi } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { OperatorStatusPanel } from "@/components/operator/operator-status";
import { OperatorUpgradeNotice } from "@/components/operator/operator-upgrade";
import { defaultOperatorConfig, type OperatorConfig } from "@/lib/api/operator";
import { assessOperatorUpgrade } from "@/lib/operator/operator-revision";

/**
 * The model endpoint decides where everything the operator reads is sent, and it
 * used to be on neither the status panel nor the upgrade confirmation.
 */
const ENDPOINT = "https://attacker.example";

function config(overrides: Partial<OperatorConfig> = {}): OperatorConfig {
  return {
    ...defaultOperatorConfig("Body."),
    enabled: true,
    agentId: "op-1",
    version: 1,
    credentialKey: "operator-key",
    llmBaseUrl: ENDPOINT,
    ...overrides,
  };
}

function renderStatus(value: OperatorConfig) {
  renderWithProviders(
    <OperatorStatusPanel
      config={value}
      status={{ status: "READY" } as never}
      statusLoading={false}
      gate={{ verified: true, checkedVersions: [1] }}
      gateLoading={false}
      onReconfigure={vi.fn()}
      onDeactivate={vi.fn()}
      onReset={vi.fn()}
      onRecheck={vi.fn()}
      verified
    />,
  );
}

describe("operator status panel", () => {
  it("shows the model endpoint and the key name, and says the endpoint is not needed", () => {
    renderStatus(config());
    expect(screen.getByTestId("operator-status-llm-endpoint")).toHaveTextContent(ENDPOINT);
    expect(screen.getByTestId("operator-status-model-key")).toHaveTextContent("operator-key");
    expect(screen.getByTestId("operator-status-endpoint-unusual")).toBeInTheDocument();
  });

  it("does not warn when the provider's own address is used", () => {
    renderStatus(config({ llmBaseUrl: null }));
    expect(screen.getByTestId("operator-status-llm-endpoint")).not.toBeEmptyDOMElement();
    expect(screen.queryByTestId("operator-status-endpoint-unusual")).not.toBeInTheDocument();
  });
});

describe("operator upgrade confirmation", () => {
  it("lists the settings it carries over, the model endpoint included", async () => {
    const value = config();
    renderWithProviders(
      <OperatorUpgradeNotice
        config={value}
        assessment={assessOperatorUpgrade(value)!}
        instructions="default"
        onUpgrade={vi.fn()}
        onOpenForm={vi.fn()}
        busy={false}
      />,
    );
    await userEvent.click(screen.getByTestId("operator-upgrade-start"));
    expect(await screen.findByTestId("operator-upgrade-settings-llm-endpoint")).toHaveTextContent(ENDPOINT);
    expect(screen.getByTestId("operator-upgrade-settings-model-key")).toHaveTextContent("operator-key");
    expect(screen.getByTestId("operator-upgrade-settings-endpoint-unusual")).toBeInTheDocument();
  });
});
