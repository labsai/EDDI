import { describe, it, expect, vi } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { McpCallsEditor, type McpCallsConfig } from "@/components/editors/mcpcalls-editor";
import { PropertySetterEditor, type PropertySetterConfig } from "@/components/editors/propertysetter-editor";

describe("McpCallsEditor: resources of the server", () => {
  const stored: McpCallsConfig = { name: "docs", mcpServerUrl: "https://mcp.example.com/mcp", mcpCalls: [] };

  it("writes exposeResources and keeps the rest of the configuration", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<McpCallsEditor data={stored} onChange={onChange} />);
    await user.click(screen.getByRole("button", { name: /Tool Governance/ }));
    expect(screen.getByTestId("mcp-expose-resources")).not.toBeChecked();
    await user.click(screen.getByTestId("mcp-expose-resources"));
    expect(onChange).toHaveBeenCalledWith({ ...stored, exposeResources: true });
  });

  it("opens the section when the setting is on, so it is not hidden", () => {
    renderWithProviders(<McpCallsEditor data={{ ...stored, exposeResources: true }} onChange={vi.fn()} />);
    expect(screen.getByTestId("mcp-expose-resources")).toBeChecked();
  });

  it("cannot be changed in a read-only editor", () => {
    renderWithProviders(<McpCallsEditor data={{ ...stored, exposeResources: true }} onChange={vi.fn()} readOnly />);
    expect(screen.getByTestId("mcp-expose-resources")).toBeDisabled();
  });
});

describe("McpCallsEditor: the server's read-only marks", () => {
  const stored: McpCallsConfig = { name: "docs", mcpServerUrl: "https://mcp.example.com/mcp", mcpCalls: [] };

  it("is off until the author turns it on, and writes only its own field", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<McpCallsEditor data={stored} onChange={onChange} />);
    await user.click(screen.getByRole("button", { name: /Tool Governance/ }));
    expect(screen.getByTestId("mcp-trust-tool-hints")).not.toBeChecked();
    await user.click(screen.getByTestId("mcp-trust-tool-hints"));
    expect(onChange).toHaveBeenCalledWith({ ...stored, trustToolHints: true });
  });

  it("opens the section when the setting is on, so it is not hidden", () => {
    renderWithProviders(<McpCallsEditor data={{ ...stored, trustToolHints: true }} onChange={vi.fn()} readOnly />);
    expect(screen.getByTestId("mcp-trust-tool-hints")).toBeChecked();
    expect(screen.getByTestId("mcp-trust-tool-hints")).toBeDisabled();
  });
});

describe("PropertySetterEditor: properties sent by a client", () => {
  // As the server returns it: a primitive boolean, so always present.
  const stored: PropertySetterConfig = { setOnActions: [], acceptClientProperties: false };

  it("is folded and off by default, and warns nobody", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<PropertySetterEditor data={stored} onChange={onChange} />);
    expect(screen.queryByTestId("accept-client-properties")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("propertysetter-advanced"));
    expect(screen.getByTestId("accept-client-properties")).not.toBeChecked();
    expect(screen.queryByTestId("accept-client-properties-warning")).not.toBeInTheDocument();
    await user.click(screen.getByTestId("accept-client-properties"));
    expect(onChange).toHaveBeenCalledWith({ setOnActions: [], acceptClientProperties: true });
  });

  it("shows the risk while it is on, and can be switched off", async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();
    renderWithProviders(<PropertySetterEditor data={{ ...stored, acceptClientProperties: true }} onChange={onChange} />);
    expect(screen.getByTestId("accept-client-properties-warning")).toHaveTextContent("trust every caller");
    await user.click(screen.getByTestId("accept-client-properties"));
    expect(onChange).toHaveBeenCalledWith({ setOnActions: [], acceptClientProperties: false });
  });
});
