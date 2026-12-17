import { describe, it, expect, vi, beforeEach } from "vitest";
import { useState } from "react";
import { screen, within, fireEvent, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import {
  ApiCallsEditor,
  PropertyInstructionsEditor,
  OutputBuildInstructionsEditor,
  QrBuildInstructionsEditor,
  RetryApiCallEditor,
  type HttpCallsConfig,
  type PropertyInstruction,
  type OutputBuildingInstruction,
  type QuickRepliesBuildingInstruction,
  type RetryApiCallInstruction,
} from "@eddi/app-kit/components/editors/apicalls-editor";

// Mock monaco
vi.mock("@monaco-editor/react", () => ({
  default: vi.fn(({ value }: { value: string }) => (
    <textarea data-testid="mock-monaco" defaultValue={value} />
  )),
}));

// Mock discoverEndpoints to avoid real network calls.
//
// `LiteralCredentialError` is re-exported rather than stubbed: the editor
// narrows on it with `instanceof`, so a mock that omitted it left the class
// undefined and every discovery failure threw inside the catch block. It is
// declared inside the factory because `vi.mock` is hoisted to the top of the
// file, so a top-level class referenced eagerly as a property value would be
// read before its own declaration runs — `mockDiscoverEndpoints` escapes that
// only because the arrow function defers the read.
const mockDiscoverEndpoints = vi.fn();
vi.mock("@eddi/app-kit/lib/api/openapi-discover", () => ({
  discoverEndpoints: (...args: unknown[]) => mockDiscoverEndpoints(...args),
  LiteralCredentialError: class LiteralCredentialError extends Error {
    constructor() {
      super("authHeaderRef must be a credential reference, not a literal");
      this.name = "LiteralCredentialError";
    }
  },
}));

const emptyConfig: HttpCallsConfig = {
  targetServerUrl: "",
  httpCalls: [],
};

const populatedConfig: HttpCallsConfig = {
  targetServerUrl: "https://api.example.com",
  httpCalls: [
    {
      name: "getWeather",
      description: "Fetches weather data",
      actions: ["get_weather"],
      saveResponse: false,
      fireAndForget: false,
      isBatchCalls: false,
      request: {
        path: "/weather",
        method: "GET",
        headers: { "Content-Type": "application/json" },
        queryParams: { city: "Vienna" },
        contentType: "application/json",
        body: "",
      },
      preRequest: {
        propertyInstructions: [
          { name: "apiKey", valueString: "secret", scope: "conversation", override: true },
        ],
        delayBeforeExecutingInMillis: 500,
      },
      postResponse: {
        propertyInstructions: [
          { name: "result", valueString: "{response.data}", scope: "step", override: true },
        ],
        outputBuildInstructions: [
          {
            pathToTargetArray: "aiOutput.outputs",
            iterationObjectName: "obj",
            outputType: "text",
            outputValue: "{obj.text}",
          },
        ],
        qrBuildInstructions: [
          {
            pathToTargetArray: "aiOutput.quickReplies",
            iterationObjectName: "obj",
            quickReplyValue: "{obj.value}",
            quickReplyExpressions: "{obj.expressions}",
          },
        ],
      },
    },
  ],
};

const multiCallConfig: HttpCallsConfig = {
  targetServerUrl: "https://api.example.com",
  httpCalls: [
    {
      name: "firstCall",
      actions: ["action1"],
      request: {
        path: "/first",
        method: "GET",
        headers: {},
        queryParams: {},
        contentType: "application/json",
        body: "",
      },
    },
    {
      name: "secondCall",
      actions: ["action2"],
      request: {
        path: "/second",
        method: "POST",
        headers: {},
        queryParams: {},
        contentType: "application/json",
        body: '{"key": "value"}',
      },
    },
  ],
};

describe("ApiCallsEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("renders with data-testid apicalls-editor", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("apicalls-editor")).toBeInTheDocument();
  });

  it("shows target server URL input", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("server-url-input")).toBeInTheDocument();
    expect(screen.getByText("Target Server URL")).toBeInTheDocument();
  });

  it("shows no HTTP calls message when empty", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(
      screen.getByText("No HTTP calls configured")
    ).toBeInTheDocument();
  });

  it("shows add call button", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("add-call-btn")).toBeInTheDocument();
    expect(screen.getByText("Add HTTP Call")).toBeInTheDocument();
  });

  it("hides add call button in readOnly mode", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} readOnly />
    );
    expect(screen.queryByTestId("add-call-btn")).not.toBeInTheDocument();
  });

  it("calls onChange when add call is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    await user.click(screen.getByTestId("add-call-btn"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        httpCalls: [
          expect.objectContaining({
            name: "",
            actions: [],
            request: expect.objectContaining({ method: "GET" }),
          }),
        ],
      })
    );
  });

  it("shows HTTP Calls heading", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByText("HTTP Calls")).toBeInTheDocument();
  });

  it("shows OpenAPI import section when not readOnly", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByText("Import from OpenAPI Spec")).toBeInTheDocument();
    expect(screen.getByTestId("spec-url-input")).toBeInTheDocument();
    expect(screen.getByTestId("discover-endpoints-btn")).toBeInTheDocument();
  });

  it("hides OpenAPI import section in readOnly mode", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} readOnly />
    );
    expect(
      screen.queryByText("Import from OpenAPI Spec")
    ).not.toBeInTheDocument();
  });

  it("renders populated config with server URL", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("server-url-input")).toHaveValue(
      "https://api.example.com"
    );
  });

  // ─── Server URL editing ─────────────────────────────────────────────

  it("updates server URL when typed", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    const input = screen.getByTestId("server-url-input");
    await user.type(input, "x");
    // onChange is called per-character, each with a fresh config since component is uncontrolled
    expect(onChange).toHaveBeenCalled();
    const firstCall = onChange.mock.calls[0]![0];
    expect(firstCall).toHaveProperty("targetServerUrl");
  });

  // ─── HttpCallEditor rendering ───────────────────────────────────────

  it("renders call name input with existing value", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("call-name-input")).toHaveValue("getWeather");
  });

  it("renders method select with GET selected", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    const select = screen.getByTestId("method-select") as HTMLSelectElement;
    expect(select.value).toBe("GET");
  });

  it("renders all HTTP method options", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    const select = screen.getByTestId("method-select");
    const options = within(select).getAllByRole("option");
    expect(options).toHaveLength(7);
    expect(options.map((o) => o.textContent)).toEqual(
      expect.arrayContaining(["GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"])
    );
  });

  it("calls onChange when method is changed", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    const select = screen.getByTestId("method-select");
    await user.selectOptions(select, "POST");
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        httpCalls: [
          expect.objectContaining({
            request: expect.objectContaining({ method: "POST" }),
          }),
        ],
      })
    );
  });

  it("calls onChange when call name is changed", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    const input = screen.getByTestId("call-name-input");
    await user.clear(input);
    await user.type(input, "newName");
    expect(onChange).toHaveBeenCalled();
  });

  it("shows description input", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("Fetches weather data")).toBeInTheDocument();
  });

  it("shows content type field", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Content Type")).toBeInTheDocument();
  });

  it("renders multiple call editors", () => {
    renderWithProviders(
      <ApiCallsEditor data={multiCallConfig} onChange={onChange} />
    );
    const editors = screen.getAllByTestId("httpcall-editor");
    expect(editors).toHaveLength(2);
  });

  it("shows remove call button for each call", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByLabelText("Remove Call")).toBeInTheDocument();
  });

  it("calls onChange to remove a call when remove is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    await user.click(screen.getByLabelText("Remove Call"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({ httpCalls: [] })
    );
  });

  it("does not show remove button in readOnly mode", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} readOnly />
    );
    expect(screen.queryByLabelText("Remove Call")).not.toBeInTheDocument();
  });

  // ─── Section headings ─────────────────────────────────────────────

  it("shows section headings in the call editor", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Trigger Actions")).toBeInTheDocument();
    expect(screen.getByText("Request")).toBeInTheDocument();
    expect(screen.getByText("Headers")).toBeInTheDocument();
    expect(screen.getByText("Query Parameters")).toBeInTheDocument();
    expect(screen.getByText("Request Body")).toBeInTheDocument();
  });

  // ─── Action Tags ──────────────────────────────────────────────────

  it("renders existing action tags", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("get_weather")).toBeInTheDocument();
  });

  it("shows No actions when actions array is empty", () => {
    const config: HttpCallsConfig = {
      httpCalls: [
        {
          name: "test",
          actions: [],
          request: { path: "/", method: "GET", headers: {}, queryParams: {}, contentType: "", body: "" },
        },
      ],
    };
    renderWithProviders(<ApiCallsEditor data={config} onChange={onChange} />);
    expect(screen.getByText("No actions")).toBeInTheDocument();
  });

  // ─── Options section ──────────────────────────────────────────────

  it("renders Options section header", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Options")).toBeInTheDocument();
  });

  it("shows Save Response and Fire and Forget after expanding Options", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    // Options section has defaultOpen={false}, click to open
    await user.click(screen.getByText("Options"));
    expect(screen.getByText("Save Response")).toBeInTheDocument();
    expect(screen.getByText("Fire and Forget")).toBeInTheDocument();
  });

  it("does not offer Batch Calls, which the engine never reads", async () => {
    // ApiCall.isBatchCalls / iterationObjectName are declared but read by
    // nothing; batching is preRequest.batchRequests.
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    await user.click(screen.getByText("Options"));
    expect(screen.queryByText("Batch Calls")).not.toBeInTheDocument();
  });

  it("shows saveResponse additional fields when saveResponse is enabled", async () => {
    const user = userEvent.setup();
    const config: HttpCallsConfig = {
      httpCalls: [
        {
          name: "test",
          actions: [],
          saveResponse: true,
          responseObjectName: "myResponse",
          responseHeaderObjectName: "myHeaders",
          request: { path: "/", method: "GET", headers: {}, queryParams: {}, contentType: "", body: "" },
        },
      ],
    };
    renderWithProviders(<ApiCallsEditor data={config} onChange={onChange} />);
    // Options section is collapsed by default - open it first
    await user.click(screen.getByText("Options"));
    expect(screen.getByDisplayValue("myResponse")).toBeInTheDocument();
    expect(screen.getByDisplayValue("myHeaders")).toBeInTheDocument();
  });

  it("keeps a stored batch setting without offering a control for it", async () => {
    const user = userEvent.setup();
    const config: HttpCallsConfig = {
      httpCalls: [
        {
          name: "test",
          actions: [],
          isBatchCalls: true,
          iterationObjectName: "batchItem",
          request: { path: "/", method: "GET", headers: {}, queryParams: {}, contentType: "", body: "" },
        },
      ],
    };
    renderWithProviders(<ApiCallsEditor data={config} onChange={onChange} />);
    // Options section is collapsed by default - open it first
    await user.click(screen.getByText("Options"));
    expect(screen.queryByDisplayValue("batchItem")).not.toBeInTheDocument();
    // …but a stored value is carried through an edit untouched.
    await user.type(screen.getByTestId("call-name-input"), "x");
    expect(onChange.mock.lastCall![0].httpCalls[0]).toMatchObject({
      isBatchCalls: true,
      iterationObjectName: "batchItem",
    });
  });

  // ─── Pre-Request section ──────────────────────────────────────────

  it("renders Pre-Request section", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Pre-Request")).toBeInTheDocument();
  });

  it("shows delay input in pre-request", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Delay (ms)")).toBeInTheDocument();
    expect(screen.getByDisplayValue("500")).toBeInTheDocument();
  });

  // ─── Post-Response section ────────────────────────────────────────

  it("renders Post-Response section with sub-sections", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Post-Response")).toBeInTheDocument();
    // Check sub-headings exist
    expect(screen.getByText("Output Build Instructions")).toBeInTheDocument();
    expect(screen.getByText("Quick Reply Build Instructions")).toBeInTheDocument();
  });

  // ─── OpenAPI Discovery flow ───────────────────────────────────────

  it("discover button is disabled when URL is empty", () => {
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    expect(screen.getByTestId("discover-endpoints-btn")).toBeDisabled();
  });

  it("discover button is disabled for invalid URLs", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    await user.type(screen.getByTestId("spec-url-input"), "not-a-url");
    expect(screen.getByTestId("discover-endpoints-btn")).toBeDisabled();
  });

  it("enables discover button with valid URL", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );
    await user.type(screen.getByTestId("spec-url-input"), "https://api.example.com/openapi.json");
    expect(screen.getByTestId("discover-endpoints-btn")).not.toBeDisabled();
  });

  // ─── Auth-reference field ─────────────────────────────────────────
  //
  // The field exists because discovery moved off `?apiAuth=`. Its job is to
  // make a literal key impossible to send, and to say why, since "pasting the
  // key works" is what everybody expects a field like this to do.

  it("leaves discovery available when no auth reference is given", async () => {
    // Most specs are public. Requiring a reference would break the common case
    // to protect the rare one.
    const user = userEvent.setup();
    renderWithProviders(<ApiCallsEditor data={emptyConfig} onChange={onChange} />);

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");

    expect(screen.getByTestId("discover-endpoints-btn")).not.toBeDisabled();
  });

  it("blocks discovery while the auth field holds a literal credential", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ApiCallsEditor data={emptyConfig} onChange={onChange} />);

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.type(screen.getByTestId("auth-header-ref-input"), "sk-live-abc123");

    expect(screen.getByTestId("discover-endpoints-btn")).toBeDisabled();
    expect(screen.getByTestId("auth-header-ref-hint")).toHaveTextContent(
      /Must start with/,
    );
  });

  it("accepts a vault reference and forwards it to discovery", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockResolvedValue({
      title: "Test API",
      baseUrl: "https://api.test.com",
      endpointCount: 0,
      groups: {},
    });
    renderWithProviders(<ApiCallsEditor data={emptyConfig} onChange={onChange} />);

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    // `fireEvent.change`, not `user.type`: user-event reads `{` as the start of
    // a key descriptor, so typing `${vault:…}` raises a parse error.
    fireEvent.change(screen.getByTestId("auth-header-ref-input"), {
      target: { value: "${vault:jira-token}" },
    });
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    expect(mockDiscoverEndpoints).toHaveBeenCalledWith(
      "https://api.test.com/openapi.json",
      "",
      "${vault:jira-token}",
    );
  });

  it("explains a literal rejected by the API layer rather than showing its message", async () => {
    // The module throws before the request goes out, so there is no backend
    // sentence to show. Without this branch the catch fell through to "Could
    // not parse OpenAPI spec", which blames the spec for the user's paste.
    const user = userEvent.setup();
    const { LiteralCredentialError } = await import("@eddi/app-kit/lib/api/openapi-discover");
    mockDiscoverEndpoints.mockRejectedValue(new LiteralCredentialError());
    renderWithProviders(<ApiCallsEditor data={emptyConfig} onChange={onChange} />);

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    await waitFor(() => {
      expect(screen.getByTestId("discovery-error")).toHaveTextContent(
        /never leaves the vault/,
      );
    });
  });

  it("shows discovered endpoints after successful discovery", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockResolvedValue({
      title: "Test API",
      baseUrl: "https://api.test.com",
      endpointCount: 2,
      groups: {
        pets: {
          targetServerUrl: "https://api.test.com",
          httpCalls: [
            {
              name: "listPets",
              description: "List all pets",
              actions: ["list_pets"],
              request: { path: "/pets", method: "GET", headers: {}, queryParams: {}, contentType: "application/json", body: "" },
            },
            {
              name: "createPet",
              description: "Create a pet",
              actions: ["create_pet"],
              request: { path: "/pets", method: "POST", headers: {}, queryParams: {}, contentType: "application/json", body: "" },
            },
          ],
        },
      },
    });

    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    expect(await screen.findByTestId("discovered-endpoints-panel")).toBeInTheDocument();
    expect(screen.getByText(/Test API/)).toBeInTheDocument();
    expect(screen.getByTestId("import-append-btn")).toBeInTheDocument();
    expect(screen.getByTestId("import-replace-btn")).toBeInTheDocument();
  });

  it("shows discovery error when discovery fails", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockRejectedValue(new Error("Network error"));

    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );

    await user.type(screen.getByTestId("spec-url-input"), "https://api.bad.com/spec.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    expect(await screen.findByTestId("discovery-error")).toBeInTheDocument();
    expect(screen.getByText("Network error")).toBeInTheDocument();
    expect(screen.getByText("Retry")).toBeInTheDocument();
  });

  it("appends discovered endpoints when import-append is clicked", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockResolvedValue({
      title: "Test API",
      baseUrl: "https://api.test.com",
      endpointCount: 1,
      groups: {
        pets: {
          targetServerUrl: "https://api.test.com",
          httpCalls: [
            {
              name: "listPets",
              actions: ["list_pets"],
              request: { path: "/pets", method: "GET", headers: {}, queryParams: {}, contentType: "application/json", body: "" },
            },
          ],
        },
      },
    });

    renderWithProviders(
      <ApiCallsEditor data={emptyConfig} onChange={onChange} />
    );

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    await screen.findByTestId("import-append-btn");
    await user.click(screen.getByTestId("import-append-btn"));

    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        httpCalls: [expect.objectContaining({ name: "listPets" })],
        targetServerUrl: "https://api.test.com",
      })
    );
  });

  it("shows replace confirmation when replacing existing calls", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockResolvedValue({
      title: "Test API",
      baseUrl: "https://api.test.com",
      endpointCount: 1,
      groups: {
        pets: {
          targetServerUrl: "https://api.test.com",
          httpCalls: [
            {
              name: "listPets",
              actions: [],
              request: { path: "/pets", method: "GET", headers: {}, queryParams: {}, contentType: "", body: "" },
            },
          ],
        },
      },
    });

    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    await screen.findByTestId("import-replace-btn");
    await user.click(screen.getByTestId("import-replace-btn"));

    // Shows confirmation dialog since there are existing calls
    expect(await screen.findByTestId("replace-confirm")).toBeInTheDocument();
  });

  it("replaces calls after confirming replacement", async () => {
    const user = userEvent.setup();
    mockDiscoverEndpoints.mockResolvedValue({
      title: "Test API",
      baseUrl: "https://api.test.com",
      endpointCount: 1,
      groups: {
        pets: {
          targetServerUrl: "https://api.test.com",
          httpCalls: [
            {
              name: "replacedCall",
              actions: [],
              request: { path: "/replaced", method: "PUT", headers: {}, queryParams: {}, contentType: "", body: "" },
            },
          ],
        },
      },
    });

    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );

    await user.type(screen.getByTestId("spec-url-input"), "https://api.test.com/openapi.json");
    await user.click(screen.getByTestId("discover-endpoints-btn"));

    await screen.findByTestId("import-replace-btn");
    await user.click(screen.getByTestId("import-replace-btn"));

    // Confirm replacement
    await screen.findByTestId("replace-confirm-yes");
    await user.click(screen.getByTestId("replace-confirm-yes"));

    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        httpCalls: [expect.objectContaining({ name: "replacedCall" })],
      })
    );
  });

  // ─── Headers / KvEditor ───────────────────────────────────────────

  it("renders existing headers in KvEditor", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("Content-Type")).toBeInTheDocument();
    // application/json appears in both the header value and content type fields
    const matches = screen.getAllByDisplayValue("application/json");
    expect(matches.length).toBeGreaterThanOrEqual(2);
  });

  it("shows Add Header button", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByText("Add Header")).toBeInTheDocument();
  });

  it("renders query params in KvEditor", () => {
    renderWithProviders(
      <ApiCallsEditor data={populatedConfig} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("city")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Vienna")).toBeInTheDocument();
  });

  // ─── ${connection:…} placement ────────────────────────────────────

  /** The populated call with one request field replaced. */
  const withRequest = (patch: Partial<HttpCallsConfig["httpCalls"][number]["request"]>) => ({
    ...populatedConfig,
    httpCalls: [
      {
        ...populatedConfig.httpCalls[0]!,
        request: { ...populatedConfig.httpCalls[0]!.request, ...patch },
      },
    ],
  });

  it("offers the connection insert on header values and nowhere else", () => {
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({ headers: { "X-Auth": "" }, queryParams: { q: "" } })}
        onChange={onChange}
      />
    );
    expect(screen.getByTestId("header-connection-0")).toBeInTheDocument();
    expect(screen.queryByTestId("query-connection-0")).not.toBeInTheDocument();
  });

  it("inserts the chosen connection as the whole header value", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({ headers: { Authorization: "" } })}
        onChange={onChange}
      />
    );

    await user.click(screen.getByTestId("header-connection-0"));
    await user.click(await screen.findByTestId("header-connection-0-option-amplitude"));

    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        httpCalls: [
          expect.objectContaining({
            request: expect.objectContaining({
              headers: { Authorization: "${connection:amplitude}" },
            }),
          }),
        ],
      })
    );
  });

  it("warns when a header value wraps the reference in text", () => {
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({ headers: { Authorization: "Bearer ${connection:amplitude}" } })}
        onChange={onChange}
      />
    );
    expect(screen.getByTestId("header-connection-warning-0")).toHaveTextContent(
      "whole header value"
    );
  });

  it("warns when the header is not named what the connection names", async () => {
    // amplitude sends `Authorization`; acme sends `x-api-key`. The first
    // header disagrees and the second agrees (case-insensitively), so one
    // warning and not two — and the second proves the lookup ran, since the
    // absence of a warning before the descriptors arrive would look the same.
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({
          headers: {
            "X-Auth": "${connection:amplitude}",
            "X-API-KEY": "${connection:acme}",
          },
        })}
        onChange={onChange}
      />
    );

    expect(await screen.findByTestId("header-connection-warning-0")).toHaveTextContent(
      "Authorization"
    );
    expect(screen.queryByTestId("header-connection-warning-1")).not.toBeInTheDocument();
  });

  it("warns wherever a connection reference is refused outright: path, query, body", () => {
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({
          path: "/items?key=${connection:amplitude}",
          queryParams: { token: "${connection:amplitude}" },
          body: '{"key":"${connection:amplitude}"}',
        })}
        onChange={onChange}
      />
    );
    expect(screen.getByTestId("httpcall-path-connection-warning")).toHaveTextContent(
      "header instead"
    );
    expect(screen.getByTestId("query-connection-warning-0")).toBeInTheDocument();
    expect(screen.getByTestId("request-body-connection-warning")).toBeInTheDocument();
  });

  it("is silent when a header carries a bare reference and nothing else", () => {
    renderWithProviders(
      <ApiCallsEditor
        data={withRequest({ headers: { Authorization: "${connection:amplitude}" } })}
        onChange={onChange}
      />
    );
    expect(screen.queryByTestId("header-connection-warning-0")).not.toBeInTheDocument();
  });
});

// ─── PropertyInstructionsEditor (standalone) ─────────────────────────

describe("PropertyInstructionsEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => vi.clearAllMocks());

  it("shows empty message when no instructions", () => {
    renderWithProviders(
      <PropertyInstructionsEditor instructions={[]} onChange={onChange} />
    );
    expect(screen.getByText("No property instructions")).toBeInTheDocument();
  });

  it("shows add button", () => {
    renderWithProviders(
      <PropertyInstructionsEditor instructions={[]} onChange={onChange} />
    );
    expect(screen.getByText("Add Property Instruction")).toBeInTheDocument();
  });

  it("adds a property instruction when add is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <PropertyInstructionsEditor instructions={[]} onChange={onChange} />
    );
    await user.click(screen.getByText("Add Property Instruction"));
    expect(onChange).toHaveBeenCalledWith([
      expect.objectContaining({ name: "", valueString: "", scope: "conversation" }),
    ]);
  });

  it("renders existing instruction with name and value", () => {
    const instructions: PropertyInstruction[] = [
      { name: "testProp", valueString: "testValue", scope: "step", override: true },
    ];
    renderWithProviders(
      <PropertyInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("testProp")).toBeInTheDocument();
    expect(screen.getByDisplayValue("testValue")).toBeInTheDocument();
  });

  it("removes instruction when remove button is clicked", async () => {
    const user = userEvent.setup();
    const instructions: PropertyInstruction[] = [
      { name: "first", valueString: "a", scope: "step", override: true },
      { name: "second", valueString: "b", scope: "conversation", override: false },
    ];
    renderWithProviders(
      <PropertyInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    const rows = screen.getAllByTestId("property-instruction-row");
    // Click the remove button on the first row
    const removeBtn = within(rows[0]!).getAllByRole("button").find(
      (btn) => btn.querySelector("svg")
    );
    if (removeBtn) await user.click(removeBtn);
    expect(onChange).toHaveBeenCalled();
  });

  it("shows advanced mapping toggle", () => {
    const instructions: PropertyInstruction[] = [
      { name: "test", valueString: "val", scope: "step", override: true },
    ];
    renderWithProviders(
      <PropertyInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    expect(screen.getByText("Object Path Mapping")).toBeInTheDocument();
  });

  it("expands advanced fields when instruction has fromObjectPath", () => {
    const instructions: PropertyInstruction[] = [
      {
        name: "mapped",
        valueString: "",
        scope: "conversation",
        override: true,
        fromObjectPath: "response.data",
        toObjectPath: "context.result",
      },
    ];
    renderWithProviders(
      <PropertyInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("response.data")).toBeInTheDocument();
    expect(screen.getByDisplayValue("context.result")).toBeInTheDocument();
  });

  it("hides add button and remove buttons in readOnly mode", () => {
    const instructions: PropertyInstruction[] = [
      { name: "test", valueString: "val", scope: "step", override: true },
    ];
    renderWithProviders(
      <PropertyInstructionsEditor instructions={instructions} onChange={onChange} readOnly />
    );
    expect(screen.queryByText("Add Property Instruction")).not.toBeInTheDocument();
  });
});

// ─── OutputBuildInstructionsEditor (standalone) ──────────────────────

describe("OutputBuildInstructionsEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => vi.clearAllMocks());

  it("shows empty message when no instructions", () => {
    renderWithProviders(
      <OutputBuildInstructionsEditor instructions={[]} onChange={onChange} />
    );
    expect(screen.getByText("No output build instructions")).toBeInTheDocument();
  });

  it("adds an output instruction when add is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <OutputBuildInstructionsEditor instructions={[]} onChange={onChange} />
    );
    await user.click(screen.getByText("Add Output Instruction"));
    expect(onChange).toHaveBeenCalledWith([
      expect.objectContaining({ iterationObjectName: "obj", outputType: "text" }),
    ]);
  });

  it("renders existing instruction fields", () => {
    const instructions: OutputBuildingInstruction[] = [
      {
        pathToTargetArray: "outputs.data",
        iterationObjectName: "item",
        outputType: "text",
        outputValue: "{item.text}",
        templateFilterExpression: "item.visible",
      },
    ];
    renderWithProviders(
      <OutputBuildInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("outputs.data")).toBeInTheDocument();
    expect(screen.getByDisplayValue("item")).toBeInTheDocument();
    expect(screen.getByDisplayValue("{item.text}")).toBeInTheDocument();
    expect(screen.getByDisplayValue("item.visible")).toBeInTheDocument();
  });

  it("shows output type select with text/image/other options", () => {
    const instructions: OutputBuildingInstruction[] = [
      { outputType: "text", outputValue: "" },
    ];
    renderWithProviders(
      <OutputBuildInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    const row = screen.getByTestId("output-build-instruction-row");
    const select = within(row).getByRole("combobox") as HTMLSelectElement;
    expect(select.value).toBe("text");
    const options = within(select).getAllByRole("option");
    expect(options).toHaveLength(3);
  });

  it("hides add button in readOnly mode", () => {
    renderWithProviders(
      <OutputBuildInstructionsEditor instructions={[]} onChange={onChange} readOnly />
    );
    expect(screen.queryByText("Add Output Instruction")).not.toBeInTheDocument();
  });
});

// ─── QrBuildInstructionsEditor (standalone) ──────────────────────────

describe("QrBuildInstructionsEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => vi.clearAllMocks());

  it("shows empty message when no instructions", () => {
    renderWithProviders(
      <QrBuildInstructionsEditor instructions={[]} onChange={onChange} />
    );
    expect(screen.getByText("No quick reply build instructions")).toBeInTheDocument();
  });

  it("adds a QR instruction when add is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <QrBuildInstructionsEditor instructions={[]} onChange={onChange} />
    );
    await user.click(screen.getByText("Add Quick Reply Instruction"));
    expect(onChange).toHaveBeenCalledWith([
      expect.objectContaining({
        pathToTargetArray: "",
        iterationObjectName: "obj",
        quickReplyValue: "",
        quickReplyExpressions: "",
      }),
    ]);
  });

  it("renders existing QR instruction fields", () => {
    const instructions: QuickRepliesBuildingInstruction[] = [
      {
        pathToTargetArray: "qr.data",
        iterationObjectName: "qr",
        quickReplyValue: "{qr.label}",
        quickReplyExpressions: "{qr.expr}",
      },
    ];
    renderWithProviders(
      <QrBuildInstructionsEditor instructions={instructions} onChange={onChange} />
    );
    expect(screen.getByDisplayValue("qr.data")).toBeInTheDocument();
    expect(screen.getByDisplayValue("{qr.label}")).toBeInTheDocument();
    expect(screen.getByDisplayValue("{qr.expr}")).toBeInTheDocument();
  });

  it("hides add button in readOnly mode", () => {
    renderWithProviders(
      <QrBuildInstructionsEditor instructions={[]} onChange={onChange} readOnly />
    );
    expect(screen.queryByText("Add Quick Reply Instruction")).not.toBeInTheDocument();
  });
});

// ─── RetryApiCallEditor (standalone) — RetryApiCallInstruction backend model ──

describe("RetryApiCallEditor", () => {
  const onChange = vi.fn();

  beforeEach(() => vi.clearAllMocks());

  it("shows the Add Retry Policy button when no retry is set", () => {
    renderWithProviders(<RetryApiCallEditor onChange={onChange} />);
    expect(screen.getByTestId("add-retry-instruction")).toBeInTheDocument();
  });

  it("seeds RetryApiCallInstruction defaults on add", async () => {
    const user = userEvent.setup();
    renderWithProviders(<RetryApiCallEditor onChange={onChange} />);
    await user.click(screen.getByTestId("add-retry-instruction"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        maxRetries: 3,
        exponentialBackoffDelayInMillis: 1000,
        retryOnHttpCodes: [502, 503],
      })
    );
  });

  it("renders retry fields when a policy is present", () => {
    const retry: RetryApiCallInstruction = {
      maxRetries: 5,
      exponentialBackoffDelayInMillis: 2000,
      retryOnHttpCodes: [429, 503],
    };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    expect(screen.getByTestId("retry-max-retries")).toHaveValue(5);
    expect(screen.getByTestId("retry-backoff-delay")).toHaveValue(2000);
    expect(screen.getByTestId("retry-on-codes")).toHaveValue("429, 503");
  });

  it("writes 'maxRetries' on edit", () => {
    const retry: RetryApiCallInstruction = { maxRetries: 3, retryOnHttpCodes: [502] };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    fireEvent.change(screen.getByTestId("retry-max-retries"), {
      target: { value: "7" },
    });
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({ maxRetries: 7 })
    );
  });

  it("parses 'retryOnHttpCodes' from a comma list", () => {
    const retry: RetryApiCallInstruction = { retryOnHttpCodes: [502, 503] };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    fireEvent.change(screen.getByTestId("retry-on-codes"), {
      target: { value: "429, 500, 503" },
    });
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({ retryOnHttpCodes: [429, 500, 503] })
    );
  });

  it("adds a value-path matcher with the backend field names", async () => {
    const user = userEvent.setup();
    const retry: RetryApiCallInstruction = { responseValuePathMatchers: [] };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    await user.click(screen.getByTestId("add-retry-matcher"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        responseValuePathMatchers: [
          expect.objectContaining({
            valuePath: "",
            contains: "",
            equals: "",
            trueIfNoMatch: false,
          }),
        ],
      })
    );
  });

  it("edits matcher fields (valuePath / trueIfNoMatch) round-tripping backend names", () => {
    const retry: RetryApiCallInstruction = {
      responseValuePathMatchers: [
        { valuePath: "", contains: "", equals: "", trueIfNoMatch: false },
      ],
    };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    fireEvent.change(screen.getByTestId("retry-matcher-valuepath"), {
      target: { value: "$.status" },
    });
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        responseValuePathMatchers: [
          expect.objectContaining({ valuePath: "$.status" }),
        ],
      })
    );
    onChange.mockClear();
    fireEvent.click(screen.getByTestId("retry-matcher-trueifnomatch"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        responseValuePathMatchers: [
          expect.objectContaining({ trueIfNoMatch: true }),
        ],
      })
    );
  });

  it("removes the retry policy (emits undefined)", async () => {
    const user = userEvent.setup();
    const retry: RetryApiCallInstruction = { maxRetries: 3 };
    renderWithProviders(
      <RetryApiCallEditor retry={retry} onChange={onChange} />
    );
    await user.click(screen.getByTestId("remove-retry-instruction"));
    expect(onChange).toHaveBeenCalledWith(undefined);
  });

  it("hides add/remove controls in readOnly mode", () => {
    renderWithProviders(<RetryApiCallEditor onChange={onChange} readOnly />);
    expect(screen.queryByTestId("add-retry-instruction")).not.toBeInTheDocument();
    expect(screen.getByText("No retry policy")).toBeInTheDocument();
  });
});

// ─── Post-Response retry integration ─────────────────────────────────────────

describe("ApiCallsEditor — Post-Response retry section", () => {
  const onChange = vi.fn();

  beforeEach(() => vi.clearAllMocks());

  const retryConfig: HttpCallsConfig = {
    targetServerUrl: "https://api.example.com",
    httpCalls: [
      {
        name: "call",
        actions: [],
        request: {
          path: "/x",
          method: "GET",
          headers: {},
          queryParams: {},
          contentType: "application/json",
          body: "",
        },
        postResponse: {
          retryApiCallInstruction: {
            maxRetries: 4,
            exponentialBackoffDelayInMillis: 1500,
            retryOnHttpCodes: [502, 503],
          },
        },
      },
    ],
  };

  it("opens the Post-Response section and shows Retry & Backoff when retry is set", () => {
    renderWithProviders(<ApiCallsEditor data={retryConfig} onChange={onChange} />);
    expect(screen.getByText("Retry & Backoff")).toBeInTheDocument();
    expect(screen.getByTestId("retry-apicall-editor")).toBeInTheDocument();
    expect(screen.getByTestId("retry-max-retries")).toHaveValue(4);
  });

  it("writes retryApiCallInstruction under postResponse on edit", () => {
    renderWithProviders(<ApiCallsEditor data={retryConfig} onChange={onChange} />);
    fireEvent.change(screen.getByTestId("retry-max-retries"), {
      target: { value: "9" },
    });
    const arg = onChange.mock.lastCall![0] as HttpCallsConfig;
    expect(arg.httpCalls[0]!.postResponse!.retryApiCallInstruction!.maxRetries).toBe(
      9
    );
  });
});

// ─── Editors review fixes ────────────────────────────────────────────────────

describe("HTTP code filter on a property instruction", () => {
  const onChange = vi.fn();
  beforeEach(() => vi.clearAllMocks());

  const mapped = (httpCodeValidator?: PropertyInstruction["httpCodeValidator"]): PropertyInstruction[] => [
    { name: "p", valueString: "", scope: "step", fromObjectPath: "a.b", httpCodeValidator },
  ];

  it("adds a filter with the run list absent and nothing skipped", async () => {
    // It used to write runOnHttpCode: []. PrePostUtils substitutes the
    // defaults only for null, and [] contains no status code — the
    // instruction never ran again. The skip list, by contrast, is written as
    // [] ("skip nothing"): absent would mean the default skip list.
    const user = userEvent.setup();
    renderWithProviders(<PropertyInstructionsEditor instructions={mapped()} onChange={onChange} />);
    await user.click(screen.getByTestId("add-http-code-filter"));
    const written = onChange.mock.lastCall![0][0].httpCodeValidator;
    expect(written).toEqual({ skipOnHttpCode: [] });
    expect(written.runOnHttpCode).toBeUndefined();
  });

  it("writes an emptied code list as absent, not as []", () => {
    renderWithProviders(
      <PropertyInstructionsEditor instructions={mapped({ runOnHttpCode: [200] })} onChange={onChange} />,
    );
    fireEvent.change(screen.getByTestId("http-code-filter-run"), { target: { value: "" } });
    expect(onChange.mock.lastCall![0][0].httpCodeValidator.runOnHttpCode).toBeUndefined();
  });

  it("parses typed codes", () => {
    renderWithProviders(<PropertyInstructionsEditor instructions={mapped({})} onChange={onChange} />);
    fireEvent.change(screen.getByTestId("http-code-filter-skip"), { target: { value: "404, 500" } });
    expect(onChange.mock.lastCall![0][0].httpCodeValidator.skipOnHttpCode).toEqual([404, 500]);
  });

  it("flags a stored empty run list and repairs it to the defaults", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <PropertyInstructionsEditor instructions={mapped({ runOnHttpCode: [] })} onChange={onChange} />,
    );
    expect(screen.getByTestId("http-code-filter-runs-on-nothing")).toBeInTheDocument();
    await user.click(screen.getByTestId("http-code-filter-use-defaults"));
    expect(onChange.mock.lastCall![0][0].httpCodeValidator.runOnHttpCode).toBeUndefined();
  });
});

describe("property instruction scope", () => {
  const onChange = vi.fn();
  beforeEach(() => vi.clearAllMocks());

  // PrePostUtils runs every pre/post instruction through
  // PropertyInstructionExecutor, which vaults `scope: secret` and fails the turn
  // rather than store it in clear (PrePostUtilsSecretScopeTest). The editor used
  // to withhold the scope and tell authors to move credentials to a scope that
  // really is plaintext.
  it("offers the vaulted secret scope beside the plain ones", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <PropertyInstructionsEditor
        instructions={[{ name: "token", fromObjectPath: "tokenResponse.access_token", scope: "conversation" }]}
        onChange={onChange}
      />,
    );
    const select = within(screen.getByTestId("property-instruction-row")).getByTestId("instruction-scope") as HTMLSelectElement;
    expect([...select.options].map((o) => o.value)).toEqual(["step", "conversation", "longTerm", "secret"]);
    expect([...select.options].every((o) => !o.disabled)).toBe(true);

    await user.selectOptions(select, "secret");
    expect(onChange).toHaveBeenLastCalledWith([expect.objectContaining({ name: "token", scope: "secret" })]);
  });

  it("says a stored secret scope is vaulted, without telling the author to change it", () => {
    renderWithProviders(
      <PropertyInstructionsEditor
        instructions={[{ name: "token", valueString: "{response.token}", scope: "secret" }]}
        onChange={onChange}
      />,
    );
    const select = within(screen.getByTestId("property-instruction-row")).getByTestId("instruction-scope") as HTMLSelectElement;
    expect(select.value).toBe("secret");
    expect(screen.getByTestId("property-instruction-secret-hint")).toHaveTextContent(/vault/i);
    expect(screen.queryByText(/plain text/i)).not.toBeInTheDocument();
    expect(screen.queryByTestId("property-instruction-secret-to-path")).not.toBeInTheDocument();
    // Opening it does not rewrite it.
    expect(onChange).not.toHaveBeenCalled();
  });

  it("warns when a vaulted value would also be written to a path, which the backend refuses", () => {
    renderWithProviders(
      <PropertyInstructionsEditor
        instructions={[{ name: "token", fromObjectPath: "r.token", toObjectPath: "x.token", scope: "secret" }]}
        onChange={onChange}
      />,
    );
    expect(screen.getByTestId("property-instruction-secret-to-path")).toBeInTheDocument();
  });
});

describe("ApiCallsEditor with an unexpected config shape", () => {
  it("renders a call whose request is null instead of crashing the page", () => {
    const config = {
      targetServerUrl: "https://api.example.com",
      httpCalls: [{ name: "broken", actions: [], request: null }],
    } as unknown as HttpCallsConfig;
    const onChange = vi.fn();
    renderWithProviders(<ApiCallsEditor data={config} onChange={onChange} />);
    expect(screen.getByDisplayValue("broken")).toBeInTheDocument();

    // Editing the path creates the request rather than throwing.
    fireEvent.change(screen.getByTestId("httpcall-path-input"), { target: { value: "/x" } });
    expect(onChange.mock.lastCall![0].httpCalls[0].request).toEqual({ path: "/x" });
  });
});

describe("retry number fields", () => {
  it("do not append a keystroke to the default after the field is cleared", async () => {
    // `value={x ?? 3}` + `parseInt(v) || 0`: clearing stored 0, which was
    // rendered back, and typing 5 gave "05" at best, "-15" for a -1 default.
    const onChange = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(
      <RetryApiCallEditor retry={{ maxRetries: 3 }} onChange={onChange} />,
    );
    const input = screen.getByTestId("retry-max-retries");
    await user.clear(input);
    expect(onChange.mock.lastCall![0].maxRetries).toBeUndefined();
    await user.type(input, "5");
    expect(input).toHaveValue(5);
    expect(onChange.mock.lastCall![0].maxRetries).toBe(5);
  });
});

describe("HTTP code filter skip list", () => {
  /** PrePostUtils.verifyHttpCode, including its null-only default substitution. */
  const DEFAULT_RUN = [200, 201];
  const DEFAULT_SKIP = [0, 400, 401, 402, 403, 404, 409, 410, 500, 501, 502];
  const runsOn = (v: { runOnHttpCode?: number[]; skipOnHttpCode?: number[] }, code: number) =>
    (v.runOnHttpCode ?? DEFAULT_RUN).includes(code) && !(v.skipOnHttpCode ?? DEFAULT_SKIP).includes(code);

  /** A parent that keeps what the editor writes, as the real editors do. */
  function Harness({ initial }: { initial: PropertyInstruction[] }) {
    const [instructions, setInstructions] = useState(initial);
    latest = instructions;
    return <PropertyInstructionsEditor instructions={instructions} onChange={setInstructions} />;
  }
  let latest: PropertyInstruction[] = [];
  const row = (httpCodeValidator?: PropertyInstruction["httpCodeValidator"]): PropertyInstruction[] => [
    { name: "found", valueString: "false", scope: "step", fromObjectPath: "a", httpCodeValidator },
  ];

  it("runs on 404 after 'Add filter', typing 404 in Run and leaving Skip empty", async () => {
    // With the skip list left absent the default skip list — which contains
    // 404 — would cancel the run code and the instruction would never run.
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={row()} />);
    await user.click(screen.getByTestId("add-http-code-filter"));
    await user.type(screen.getByTestId("http-code-filter-run"), "404");

    const written = latest[0]!.httpCodeValidator!;
    expect(written).toEqual({ runOnHttpCode: [404], skipOnHttpCode: [] });
    expect(runsOn(written, 404)).toBe(true);
    expect(screen.queryByTestId("http-code-filter-conflict")).not.toBeInTheDocument();
  });

  it("writes an emptied skip field as [] (skip nothing), not as absent", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={row({ runOnHttpCode: [404], skipOnHttpCode: [500] })} />);
    await user.clear(screen.getByTestId("http-code-filter-skip"));
    expect(latest[0]!.httpCodeValidator!.skipOnHttpCode).toEqual([]);
  });

  it("warns when a run code is in the effective skip list", () => {
    // Stored by the previous version of this editor: run 404, skip absent.
    renderWithProviders(<Harness initial={row({ runOnHttpCode: [404] })} />);
    expect(screen.getByTestId("http-code-filter-conflict")).toHaveTextContent("404");
  });

  it("shows a stored empty skip list as 'skip nothing', and can restore the default list", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={row({ skipOnHttpCode: [] })} />);
    const skip = screen.getByTestId("http-code-filter-skip");
    expect(skip).toHaveValue("");
    expect(skip.getAttribute("placeholder")).toMatch(/none/i);
    expect(screen.getByTestId("http-code-filter-skip-hint")).toHaveTextContent(/skips nothing/);

    await user.click(screen.getByTestId("http-code-filter-default-skip"));
    expect(latest[0]!.httpCodeValidator!.skipOnHttpCode).toBeUndefined();
    expect(screen.getByTestId("http-code-filter-skip").getAttribute("placeholder")).toContain("404");
  });
});

describe("status code lists, typed key by key", () => {
  // The fields are fed the parsed list straight back by their parent. A field
  // controlled by `codes.join(", ")` dropped the comma on every keystroke
  // ("200," parses to the same list as "200"), so `200, 404` became 200404.
  function FilterHarness({ seen }: { seen: PropertyInstruction[][] }) {
    const [instructions, setInstructions] = useState<PropertyInstruction[]>([
      { name: "found", valueString: "false", scope: "step", fromObjectPath: "a", httpCodeValidator: { skipOnHttpCode: [] } },
    ]);
    return (
      <PropertyInstructionsEditor
        instructions={instructions}
        onChange={(next) => {
          seen.push(next);
          setInstructions(next);
        }}
      />
    );
  }

  function RetryHarness({ seen }: { seen: RetryApiCallInstruction[] }) {
    const [retry, setRetry] = useState<RetryApiCallInstruction>({ maxRetries: 3 });
    return (
      <RetryApiCallEditor
        retry={retry}
        onChange={(next) => {
          if (next) seen.push(next);
          setRetry(next ?? {});
        }}
      />
    );
  }

  it("stores two run codes, not one joined number", async () => {
    const user = userEvent.setup();
    const seen: PropertyInstruction[][] = [];
    renderWithProviders(<FilterHarness seen={seen} />);
    const run = screen.getByTestId("http-code-filter-run");
    await user.type(run, "200, 404");
    expect(run).toHaveValue("200, 404");
    expect(seen[seen.length - 1]![0]!.httpCodeValidator!.runOnHttpCode).toEqual([200, 404]);
  });

  it("stores two skip codes, not one joined number", async () => {
    const user = userEvent.setup();
    const seen: PropertyInstruction[][] = [];
    renderWithProviders(<FilterHarness seen={seen} />);
    const skip = screen.getByTestId("http-code-filter-skip");
    await user.type(skip, "500,502");
    expect(seen[seen.length - 1]![0]!.httpCodeValidator!.skipOnHttpCode).toEqual([500, 502]);
  });

  it("stores two retry codes, not one joined number", async () => {
    const user = userEvent.setup();
    const seen: RetryApiCallInstruction[] = [];
    renderWithProviders(<RetryHarness seen={seen} />);
    const codes = screen.getByTestId("retry-on-codes");
    await user.type(codes, "502, 503");
    expect(codes).toHaveValue("502, 503");
    expect(seen[seen.length - 1]!.retryOnHttpCodes).toEqual([502, 503]);
  });

  it("tidies the text to the stored list when the field is left", async () => {
    const user = userEvent.setup();
    const seen: RetryApiCallInstruction[] = [];
    renderWithProviders(<RetryHarness seen={seen} />);
    const codes = screen.getByTestId("retry-on-codes");
    await user.type(codes, "502,,503 ,");
    await user.tab();
    expect(codes).toHaveValue("502, 503");
  });
});
