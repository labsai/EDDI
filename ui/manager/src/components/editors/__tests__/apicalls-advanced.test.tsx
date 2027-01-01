import { describe, it, expect, vi } from "vitest";
import { useState } from "react";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import {
  ApiCallsEditor,
  RetryApiCallEditor,
  type HttpCall,
  type HttpCallsConfig,
} from "@eddi/app-kit/components/editors/apicalls-editor";
import { followQueryParams, httpCallProblem } from "@eddi/app-kit/components/editors/apicalls-validation";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";

vi.mock("@monaco-editor/react", () => ({
  default: vi.fn(({ value }: { value: string }) => <textarea data-testid="mock-monaco" defaultValue={value} />),
}));

function call(patch: Partial<HttpCall> = {}): HttpCall {
  return {
    name: "fetchOrder",
    actions: ["check_orders"],
    saveResponse: true,
    responseObjectName: "order",
    request: { path: "/orders", method: "GET", headers: {}, queryParams: {}, contentType: "", body: "" },
    ...patch,
  };
}

/** Renders the editor over a live document; `latest()` is what would be saved. */
function renderEditor(httpCall: HttpCall, extra: Partial<HttpCallsConfig> & Record<string, unknown> = {}, readOnly = false) {
  let current: HttpCallsConfig = { targetServerUrl: "https://api.example.com", ...extra, httpCalls: [httpCall] };
  const problems = new Map<string, string>();
  const report = (id: string, reason: string | null) => {
    if (reason) problems.set(id, reason);
    else problems.delete(id);
  };
  const validity = { report };
  function Host() {
    const [data, setData] = useState(current);
    return (
      <EditorValidityContext.Provider value={validity}>
        <ApiCallsEditor
          data={data}
          onChange={(next) => {
            current = next;
            setData(next);
          }}
          readOnly={readOnly}
        />
      </EditorValidityContext.Provider>
    );
  }
  renderWithProviders(<Host />);
  return {
    latest: () => JSON.parse(JSON.stringify(current)) as HttpCallsConfig,
    latestCall: () => JSON.parse(JSON.stringify(current)).httpCalls[0] as HttpCall,
    problems: () => [...problems.values()],
  };
}

const type = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

describe("API calls: limits", () => {
  it("stores a timeout and a response size, and drops both when emptied", async () => {
    const { latestCall } = renderEditor(call());
    await userEvent.click(screen.getByTestId("call-options-toggle"));
    expect(screen.getByTestId("call-timeout")).toHaveAccessibleDescription(/deployment default/);

    type("call-timeout", "5000");
    type("call-max-response-size", "1000");
    expect(latestCall()).toMatchObject({ timeoutInMillis: 5000, maxResponseSizeInBytes: 1000 });

    type("call-timeout", "");
    type("call-max-response-size", "");
    expect(latestCall()).toEqual(call());
  });

  it("stores the longest wait of a retry policy", () => {
    const onChange = vi.fn();
    renderWithProviders(<RetryApiCallEditor retry={{ maxRetries: 2 }} onChange={onChange} method="GET" />);
    type("retry-max-backoff-delay", "8000");
    expect(onChange).toHaveBeenLastCalledWith({ maxRetries: 2, maxBackoffDelayInMillis: 8000 });
  });

  it("blocks the save while the response has no name, even with the call collapsed", async () => {
    const { problems } = renderEditor(call({ responseObjectName: "  " }));
    expect(screen.getByTestId("response-name-missing")).toBeInTheDocument();
    await waitFor(() => expect(problems()).toHaveLength(1));
    expect(problems()[0]).toContain("fetchOrder");
  });
});

describe("API calls: one request per item", () => {
  it("asks for the list first, then saves a valid instruction", async () => {
    const { latestCall, problems } = renderEditor(call());
    await userEvent.click(screen.getByTestId("for-each-toggle"));
    await userEvent.click(screen.getByTestId("add-for-each"));
    await waitFor(() => expect(problems()[0]).toContain("path of the list"));
    expect(screen.getByTestId("for-each-path")).toHaveAttribute("aria-invalid", "true");

    type("for-each-path", "properties.orderIds");
    type("for-each-max-items", "20");
    type("for-each-max-concurrency", "4");
    type("for-each-max-total-size", "5000");
    fireEvent.change(screen.getByTestId("for-each-on-item-failure"), { target: { value: "fail" } });

    expect(latestCall().forEach).toEqual({
      pathToTargetArray: "properties.orderIds",
      iterationObjectName: "item",
      maxItems: 20,
      maxConcurrency: 4,
      maxTotalResponseSizeInBytes: 5000,
      onItemFailure: "fail",
    });
    await waitFor(() => expect(problems()).toEqual([]));

    type("for-each-max-concurrency", "17");
    await waitFor(() => expect(problems()[0]).toContain("between 1 and 16"));

    await userEvent.click(screen.getByTestId("remove-for-each"));
    expect(latestCall()).toEqual(call());
  });

  it("refuses the combinations the server refuses", async () => {
    const forEach = { pathToTargetArray: "properties.x" };
    const { problems } = renderEditor(call({ forEach, fireAndForget: true }));
    expect(screen.getByTestId("for-each-conflict")).toHaveTextContent("Fire and Forget");
    await waitFor(() => expect(problems()).toHaveLength(1));

    expect(httpCallProblem(call({ forEach, preRequest: { batchRequests: {} } }))).toBe("forEachBatch");
    expect(httpCallProblem(call({ forEach: { ...forEach, onItemFailure: "Continue " } }))).toBeNull();
    expect(httpCallProblem(call({ forEach: { ...forEach, onItemFailure: "stop" } }))).toBe("forEachOnItemFailure");
    expect(httpCallProblem(call({ unknownFields: "DROP" }))).toBeNull();
    expect(httpCallProblem(call({ unknownFields: "ignore" }))).toBe("unknownFieldsValue");
  });

  it("offers the background batch only on a fire-and-forget call, and says when it is ignored", async () => {
    const { latestCall } = renderEditor(call({ fireAndForget: true, preRequest: { propertyInstructions: [{ name: "a" }] } }));
    await userEvent.click(screen.getByTestId("add-batch"));
    expect(screen.queryByTestId("batch-ignored")).not.toBeInTheDocument();
    type("batch-path", "properties.users");
    type("batch-max-size", "50");
    await userEvent.click(screen.getByTestId("batch-sequential"));
    expect(latestCall().preRequest).toEqual({
      propertyInstructions: [{ name: "a" }],
      batchRequests: {
        pathToTargetArray: "properties.users",
        iterationObjectName: "item",
        maxBatchSize: 50,
        executeCallsSequentially: true,
      },
    });

    await userEvent.click(screen.getByTestId("call-options-toggle"));
    await userEvent.click(screen.getByLabelText("Fire and Forget"));
    expect(screen.getByTestId("batch-ignored")).toBeInTheDocument();
  });

  it("does not offer the batch on a call that waits for its answer", () => {
    renderEditor(call({ preRequest: { delayBeforeExecutingInMillis: 5 } }));
    expect(screen.queryByTestId("add-batch")).not.toBeInTheDocument();
  });
});

describe("API calls: what a model may pass", () => {
  it("stores a schema, blocks the save on text that is not an object, and keeps the last good one", async () => {
    const { latestCall, problems } = renderEditor(call());
    await userEvent.click(screen.getByTestId("tool-arguments-toggle"));
    expect(screen.queryByTestId("unknown-fields")).not.toBeInTheDocument();

    type("argument-schema", '{"type":"object"}');
    expect(latestCall().argumentSchema).toEqual({ type: "object" });
    // The text stays as typed: formatting it under the cursor would lose it.
    expect(screen.getByTestId("argument-schema")).toHaveValue('{"type":"object"}');

    type("argument-schema", "[1]");
    await waitFor(() => expect(problems()).toHaveLength(1));
    expect(latestCall().argumentSchema).toEqual({ type: "object" });

    type("argument-schema", '{"type":"object"}');
    fireEvent.change(screen.getByTestId("unknown-fields"), { target: { value: "drop" } });
    expect(latestCall().unknownFields).toBe("drop");
    await waitFor(() => expect(problems()).toEqual([]));

    type("argument-schema", "");
    expect(latestCall().argumentSchema).toBeUndefined();
  });

  it("writes escapeToolArguments only when it is switched off", async () => {
    const { latestCall } = renderEditor(call());
    await userEvent.click(screen.getByTestId("tool-arguments-toggle"));
    const box = screen.getByTestId("escape-tool-arguments");
    expect(box).toBeChecked();
    await userEvent.click(box);
    expect(latestCall().escapeToolArguments).toBe(false);
    expect(screen.getByTestId("escape-tool-arguments-hint")).toHaveTextContent(/^Off:/);
    await userEvent.click(box);
    expect(latestCall()).toEqual(call());
  });
});

describe("API calls: optional query parameters", () => {
  const withParams = call({
    request: { path: "/", method: "GET", headers: {}, queryParams: { limit: "{limit}", page: "1" }, contentType: "", body: "" },
  });

  it("marks a parameter and keeps the mark when it is renamed", async () => {
    const { latestCall } = renderEditor(withParams);
    await userEvent.click(screen.getByRole("checkbox", { name: "limit" }));
    expect(latestCall().request.optionalQueryParams).toEqual(["limit"]);

    const name = screen.getByDisplayValue("limit");
    await userEvent.clear(name);
    await userEvent.type(name, "max{Enter}");
    expect(latestCall().request).toMatchObject({
      queryParams: { max: "{limit}", page: "1" },
      optionalQueryParams: ["max"],
    });

    await userEvent.click(screen.getByRole("checkbox", { name: "max" }));
    expect(latestCall().request).not.toHaveProperty("optionalQueryParams");
  });

  it("follows removals and leaves names it does not know", () => {
    expect(followQueryParams(["a", "b"], { a: "", b: "" }, { b: "" })).toEqual(["b"]);
    expect(followQueryParams(["a"], { a: "" }, {})).toBeUndefined();
    expect(followQueryParams(["ghost"], { a: "" }, { b: "" })).toEqual(["ghost"]);
    expect(followQueryParams(undefined, { a: "" }, { b: "" })).toBeUndefined();
  });
});

describe("API calls: the group", () => {
  it("stores the description and carries the importer's mark through", () => {
    const openApiOrigin = { group: "Orders", authHeader: "Authorization" };
    const { latest } = renderEditor(call(), { openApiOrigin });
    type("group-description-input", "Orders: find and cancel");
    expect(latest()).toMatchObject({ description: "Orders: find and cancel", openApiOrigin });
  });

  it("offers no change when read-only", async () => {
    renderEditor(call({ argumentSchema: { type: "object" } }), {}, true);
    await userEvent.click(screen.getByTestId("for-each-toggle"));
    expect(screen.queryByTestId("add-for-each")).not.toBeInTheDocument();
    expect(screen.getByTestId("argument-schema")).toHaveAttribute("readonly");
    expect(screen.getByTestId("escape-tool-arguments")).toBeDisabled();
  });
});

describe("API calls: what a call's editor holds", () => {
  const schema = { type: "object" };

  it("keeps an unfinished argument schema, and its report, while the section is closed", async () => {
    const { problems } = renderEditor(call({ argumentSchema: schema }));
    type("argument-schema", "[1]");
    await waitFor(() => expect(problems()).toHaveLength(1));

    await userEvent.click(screen.getByTestId("tool-arguments-toggle"));
    expect(screen.queryByTestId("argument-schema")).not.toBeInTheDocument();
    expect(problems()).toHaveLength(1);

    await userEvent.click(screen.getByTestId("tool-arguments-toggle"));
    expect(screen.getByTestId("argument-schema")).toHaveValue("[1]");
  });

  it("removes the removed call's unfinished schema, not another call's", async () => {
    const problems = new Map<string, string>();
    const report = (id: string, reason: string | null) => {
      if (reason) problems.set(id, reason);
      else problems.delete(id);
    };
    function Host() {
      const [data, setData] = useState<HttpCallsConfig>({
        targetServerUrl: "https://api.example.com",
        httpCalls: [call({ name: "a", argumentSchema: schema }), call({ name: "b", argumentSchema: schema })],
      });
      return (
        <EditorValidityContext.Provider value={{ report }}>
          <ApiCallsEditor data={data} onChange={setData} />
        </EditorValidityContext.Provider>
      );
    }
    renderWithProviders(<Host />);
    const [first] = screen.getAllByTestId("argument-schema");
    fireEvent.change(first!, { target: { value: "[1]" } });
    await waitFor(() => expect(problems.size).toBe(1));

    await userEvent.click(screen.getAllByTestId("remove-call-btn")[0]!);
    expect(screen.getByTestId("argument-schema")).toHaveValue(JSON.stringify(schema, null, 2));
    await waitFor(() => expect(problems.size).toBe(0));
  });

  it("ties the missing response name to its field", () => {
    renderEditor(call({ responseObjectName: "" }));
    const error = screen.getByTestId("response-name-missing");
    const field = document.querySelector(`[aria-describedby="${error.id}"]`);
    expect(error.id).toBeTruthy();
    expect(field).toHaveAttribute("aria-invalid", "true");
  });

  it("keeps the optional mark when a parameter is renamed to a number", () => {
    expect(followQueryParams(["page"], { limit: "2", page: "1" }, { limit: "2", "0": "1" })).toEqual(["0"]);
  });
});
