import { describe, it, expect } from "vitest";
import { act, render, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { server } from "@eddi/app-kit/test/mocks/server";
import { AuditCheckpointCard } from "../audit-checkpoint-card";

const STATUS_URL = "*/auditstore/checkpoints/status";

/** `AuditCheckpoint` field for field. */
const LATEST = {
  id: "cp-41",
  number: 41,
  previousHash: "a".repeat(64),
  fromInclusive: 1766480400000,
  toExclusive: 1766484000000,
  leafCount: 1234,
  merkleRoot: "b".repeat(64),
  createdAt: 1766484300000,
  keyVersion: 1,
  keyId: "c".repeat(64),
  algorithm: "ML-DSA-87",
  signature: "c2ln",
  format: "eddi-audit-checkpoint-v1",
};

const LOG_OFF = { sink: "log", enabled: false };

function renderCard(status: object) {
  server.use(http.get(STATUS_URL, () => HttpResponse.json(status)));
  return mount();
}

function mount() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, retryDelay: 1 } } });
  return render(
    <QueryClientProvider client={client}>
      <AuditCheckpointCard />
    </QueryClientProvider>,
  );
}

const on = (publications: object[], latest: object | undefined = LATEST) => ({
  enabled: true,
  intervalSeconds: 3600,
  checkpoints: latest ? 42 : 0,
  ...(latest ? { latest } : {}),
  keys: [],
  publications,
});

describe("AuditCheckpointCard", () => {
  it("says checkpoints are off and how they are switched on", async () => {
    mount(); // the default handler: a deployment with default settings
    expect(await screen.findByTestId("audit-checkpoints-state")).toHaveTextContent("Off");
    expect(screen.getByTestId("audit-checkpoints-enable")).toHaveTextContent("eddi.audit.checkpoints.enabled=true");
    expect(screen.queryByTestId("audit-checkpoints-unpublished")).not.toBeInTheDocument();
  });

  it("shows the newest checkpoint and a sink that works", async () => {
    renderCard(on([LOG_OFF, { sink: "webhook", enabled: true, lastDeliveredNumber: 41, lastDeliveredAt: 1766484301000 }]));
    expect(await screen.findByTestId("audit-checkpoints-latest")).toHaveTextContent(/#41.*1,234/);
    expect(screen.getByTestId("audit-checkpoints-interval")).toHaveTextContent("1 hour");
    expect(screen.getByTestId("audit-checkpoints-sink-webhook")).toHaveTextContent("Working. #41 delivered");
    expect(screen.queryByTestId("audit-checkpoints-sink-log")).not.toBeInTheDocument();
  });

  it("shows why publishing fails, even when an earlier checkpoint was delivered", async () => {
    renderCard(
      on([{ sink: "webhook", enabled: true, lastDeliveredNumber: 41, lastDeliveredAt: 1, lastProblem: "HTTP 503", lastProblemAt: 1766484302000 }]),
    );
    const sink = await screen.findByTestId("audit-checkpoints-sink-webhook");
    expect(sink).toHaveTextContent("Publishing failed");
    expect(sink).toHaveTextContent("HTTP 503");
    expect(sink).not.toHaveTextContent("Working");
  });

  it("tells a sink that is behind from one that delivered nothing", async () => {
    renderCard(on([{ sink: "log", enabled: true, lastDeliveredNumber: 40, lastDeliveredAt: 1 }, { sink: "webhook", enabled: true }]));
    expect(await screen.findByTestId("audit-checkpoints-sink-log")).toHaveTextContent("Delivered up to #40; the newest is #41");
    expect(screen.getByTestId("audit-checkpoints-sink-webhook")).toHaveTextContent("Nothing delivered yet");
  });

  it("warns when nothing leaves the deployment, and copes with no checkpoint yet", async () => {
    renderCard({ ...on([LOG_OFF]), latest: undefined });
    expect(await screen.findByTestId("audit-checkpoints-none")).toBeInTheDocument();
    expect(screen.getByTestId("audit-checkpoints-unpublished")).toBeInTheDocument();
  });

  it.each([403, 404])("shows nothing when the server answers %i", async (status) => {
    server.use(http.get(STATUS_URL, () => new HttpResponse(null, { status })));
    const { container } = mount();
    await waitFor(() => expect(container).toBeEmptyDOMElement());
  });

  it("says the status shown is old when reading it again fails", async () => {
    let calls = 0;
    server.use(
      http.get(STATUS_URL, () => {
        calls += 1;
        return calls === 1 ? HttpResponse.json(on([LOG_OFF])) : new HttpResponse(null, { status: 503 });
      }),
    );
    const client = new QueryClient({ defaultOptions: { queries: { retry: false, retryDelay: 1 } } });
    render(
      <QueryClientProvider client={client}>
        <AuditCheckpointCard />
      </QueryClientProvider>,
    );
    expect(await screen.findByTestId("audit-checkpoints-latest")).toBeInTheDocument();
    expect(screen.queryByTestId("refetch-error-notice")).not.toBeInTheDocument();
    await act(() => client.refetchQueries());
    expect(await screen.findByTestId("refetch-error-notice")).toBeInTheDocument();
    expect(screen.getByTestId("audit-checkpoints-latest")).toBeInTheDocument();
  });

  it("says so when the status cannot be loaded", async () => {
    server.use(http.get(STATUS_URL, () => new HttpResponse(null, { status: 500 })));
    mount();
    expect(await screen.findByTestId("error-state-retry")).toBeInTheDocument();
  });
});
