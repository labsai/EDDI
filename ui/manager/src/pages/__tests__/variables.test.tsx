import { afterEach, describe, expect, it, vi } from "vitest";
import { screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { VariablesPage } from "@/pages/variables";
import { server } from "@eddi/app-kit/test/mocks/server";
import { http, HttpResponse } from "msw";

// Save original clipboard so we can restore it
const originalClipboard = navigator.clipboard;

describe("VariablesPage", () => {
  afterEach(() => {
    // Restore clipboard after global mutation
    Object.defineProperty(navigator, "clipboard", {
      value: originalClipboard,
      writable: true,
      configurable: true,
    });
  });

  function renderVariables() {
    return renderWithProviders(<VariablesPage />, {
      initialRoute: "/manage/variables",
    });
  }

  it("renders the page title and description", () => {
    renderVariables();
    expect(screen.getByTestId("variables-title")).toHaveTextContent(/^Variables$/);
    expect(
      screen.getByText(
        /Deployment-wide configuration values/,
      ),
    ).toBeInTheDocument();
  });

  it("documents the Qute reference syntax with single braces", () => {
    // Qute resolves {vars.key}; the {{vars.key}} the page used to show renders
    // as literal text in a prompt.
    renderVariables();
    expect(screen.getByText(/Use {vars.<key>} in system prompts/)).toBeInTheDocument();
    expect(screen.queryByText(/{{vars/)).not.toBeInTheDocument();
  });

  it("renders the variables-page container", () => {
    renderVariables();
    expect(screen.getByTestId("variables-page")).toBeInTheDocument();
  });

  it("renders the Add Variable button", () => {
    renderVariables();
    expect(screen.getByTestId("create-variable-button")).toBeInTheDocument();
  });

  it("loads and displays mock variables in the table", async () => {
    renderVariables();
    await waitFor(() => {
      expect(screen.getByText("default-model")).toBeInTheDocument();
      expect(screen.getByText("fallback-model")).toBeInTheDocument();
      expect(screen.getByText("api.base-url")).toBeInTheDocument();
      expect(screen.getByText("llm.temperature")).toBeInTheDocument();
      expect(screen.getByText("branding.bot-name")).toBeInTheDocument();
      expect(screen.getByText("environment")).toBeInTheDocument();
    });
  });

  it("shows description column values", async () => {
    renderVariables();
    await waitFor(() => {
      expect(
        screen.getByText(/cascades to gpt-4\.1-mini on budget overflow/),
      ).toBeInTheDocument();
      // "environment" has description: null — should show em-dash
      expect(screen.getByText("Display name shown in chat UI and system prompts")).toBeInTheDocument();
    });
  });

  it("shows export status icons", async () => {
    renderVariables();
    await waitFor(() => {
      // default-model has exportable: true
      expect(screen.getByTestId("export-yes-default-model")).toBeInTheDocument();
      // api.base-url has exportable: false
      expect(screen.getByTestId("export-no-api.base-url")).toBeInTheDocument();
    });
  });

  it("shows copy reference buttons", async () => {
    renderVariables();
    await waitFor(() => {
      expect(screen.getByTestId("copy-vars-default-model")).toBeInTheDocument();
    });
  });

  it("opens create dialog when Add Variable is clicked", async () => {
    renderVariables();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("create-variable-button"));

    expect(screen.getByTestId("var-key-input")).toBeInTheDocument();
    expect(screen.getByTestId("var-value-input")).toBeInTheDocument();
    expect(screen.getByTestId("var-description-input")).toBeInTheDocument();
    expect(screen.getByTestId("var-exportable-checkbox")).toBeInTheDocument();
    expect(screen.getByText("Add Global Variable")).toBeInTheDocument();
  });

  it("key field is editable in create mode", async () => {
    renderVariables();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("create-variable-button"));

    const keyInput = screen.getByTestId("var-key-input");
    expect(keyInput).not.toBeDisabled();
  });

  it("shows key validation error for invalid characters", async () => {
    renderVariables();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("create-variable-button"));

    await user.type(screen.getByTestId("var-key-input"), "has space");
    expect(screen.getByTestId("key-error")).toBeInTheDocument();
  });

  it("confirm save button is disabled until key and value are entered", async () => {
    renderVariables();
    const user = userEvent.setup();
    await user.click(screen.getByTestId("create-variable-button"));

    const confirmBtn = screen.getByTestId("confirm-save-button");
    expect(confirmBtn).toBeDisabled();

    await user.type(screen.getByTestId("var-key-input"), "my-var");
    await user.type(screen.getByTestId("var-value-input"), "my-value");
    expect(confirmBtn).not.toBeDisabled();
  });

  it("refuses to add a variable whose key already exists, without writing", async () => {
    const puts: string[] = [];
    server.use(
      http.put("*/variablestore/variables/:tenantId/:key", ({ params }) => {
        puts.push(params.key as string);
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderVariables();
    const user = userEvent.setup();
    await screen.findByText("default-model");
    await user.click(screen.getByTestId("create-variable-button"));
    await user.type(screen.getByTestId("var-key-input"), "default-model");
    await user.type(screen.getByTestId("var-value-input"), "something-else");
    await user.click(screen.getByTestId("confirm-save-button"));

    expect(await screen.findByTestId("var-exists-error")).toHaveTextContent(
      /default-model.*already exists/,
    );
    expect(puts).toEqual([]);
  });

  it("still saves an edit of an existing variable", async () => {
    const puts: string[] = [];
    server.use(
      http.put("*/variablestore/variables/:tenantId/:key", ({ params }) => {
        puts.push(params.key as string);
        return new HttpResponse(null, { status: 200 });
      }),
    );
    renderVariables();
    const user = userEvent.setup();
    await screen.findByText("default-model");
    await user.click(screen.getByTestId("edit-default-model"));
    await user.clear(screen.getByTestId("var-value-input"));
    await user.type(screen.getByTestId("var-value-input"), "gpt-5");
    await user.click(screen.getByTestId("confirm-save-button"));

    await waitFor(() => expect(puts).toEqual(["default-model"]));
  });

  it("opens edit dialog with pre-filled values when edit is clicked", async () => {
    renderVariables();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText("default-model")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("edit-default-model"));
    expect(screen.getByText("Edit Variable")).toBeInTheDocument();

    const keyInput = screen.getByTestId("var-key-input") as HTMLInputElement;
    expect(keyInput.value).toBe("default-model");
    expect(keyInput).toBeDisabled(); // key is read-only in edit mode

    const valueInput = screen.getByTestId("var-value-input") as HTMLInputElement;
    expect(valueInput.value).toBe("gpt-4.1");
  });

  it("shows delete confirmation when delete is clicked", async () => {
    renderVariables();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText("default-model")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("delete-default-model"));
    expect(screen.getByText("Delete Variable")).toBeInTheDocument();
    expect(screen.getByTestId("alert-dialog-confirm")).toBeInTheDocument();
  });

  it("filters variables when searching", async () => {
    renderVariables();
    const user = userEvent.setup();

    await waitFor(() => {
      expect(screen.getByText("default-model")).toBeInTheDocument();
    });

    await user.type(screen.getByTestId("variables-search"), "branding");

    // Should see branding.bot-name
    expect(screen.getByText("branding.bot-name")).toBeInTheDocument();
    // Should NOT see default-model
    expect(screen.queryByText("default-model")).not.toBeInTheDocument();
  });

  it("shows empty state when no variables exist", async () => {
    // Override the handler to return empty array for this test
    const { server } = await import("@eddi/app-kit/test/mocks/server");
    const { http, HttpResponse } = await import("msw");
    server.use(
      http.get("*/variablestore/variables/:tenantId", () => HttpResponse.json([])),
    );

    renderVariables();
    await waitFor(() => {
      expect(screen.getByTestId("variables-empty")).toBeInTheDocument();
      expect(screen.getByText("No global variables defined")).toBeInTheDocument();
    });
  });

  it("copies vars reference to clipboard when copy button is clicked", async () => {
    renderVariables();
    const user = userEvent.setup();

    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      writable: true,
      configurable: true,
    });

    await waitFor(() => {
      expect(screen.getByTestId("copy-vars-default-model")).toBeInTheDocument();
    });

    await user.click(screen.getByTestId("copy-vars-default-model"));
    expect(writeText).toHaveBeenCalledWith("${vars:default-model}");
  });

  it("info box displays usage syntax examples", () => {
    renderVariables();
    expect(
      screen.getByText(/\$\{vars:<key>\}/, { exact: false }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/Changes take effect within 2 minutes/),
    ).toBeInTheDocument();
  });
});
