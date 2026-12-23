import { describe, it, expect } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { MediaStatusLine } from "@/components/editors/ingestion-media-status";
import { RunHistory } from "@/components/editors/ingestion-run-history";

const companion = { provider: "gemini", parameters: { modelName: "gemini-2.5-flash" } };
const enabled = { enabled: true, acknowledgeProviderProcessing: true };

describe("MediaStatusLine", () => {
  it("says media is off for a source without settings.media", () => {
    renderWithProviders(<MediaStatusLine media={undefined} knowledgeBase={{}} testId="m" />);
    expect(screen.getByTestId("m")).toHaveAttribute("data-state", "off");
    expect(screen.getByTestId("m")).toHaveTextContent("images are not indexed");
  });

  it("names both vectors under the default on gemini-embedding-2", () => {
    renderWithProviders(
      <MediaStatusLine
        media={enabled}
        knowledgeBase={{ embeddingProvider: "gemini", multimodal: { enabled: true, companionText: companion } }}
        testId="m"
      />,
    );
    expect(screen.getByTestId("m")).toHaveTextContent("a native image vector and a caption vector per image");
  });

  it("says when the model cannot embed images and captions stand in", () => {
    renderWithProviders(
      <MediaStatusLine
        media={enabled}
        knowledgeBase={{ embeddingProvider: "openai", multimodal: { enabled: true, companionText: companion } }}
        testId="m"
      />,
    );
    expect(screen.getByTestId("m")).toHaveTextContent("cannot embed images itself");
  });

  it("warns when the knowledge base has multimodal off", () => {
    renderWithProviders(<MediaStatusLine media={enabled} knowledgeBase={{ embeddingProvider: "gemini" }} testId="m" />);
    expect(screen.getByTestId("m")).toHaveAttribute("data-state", "blocked");
    expect(screen.getByTestId("m")).toHaveTextContent("multimodal is off on the knowledge base");
  });
});

describe("RunHistory media calls", () => {
  it("names the paid calls the cost estimate leaves out, and the captions owed", async () => {
    renderWithProviders(
      <RunHistory
        runs={[
          {
            runId: "r2",
            sourceId: "s1",
            status: "COMPLETED",
            documentsSeen: 1,
            documentsIngested: 1,
            documentsUnchanged: 0,
            documentsFailed: 0,
            documentsTombstoned: 0,
            segmentsStored: 1,
            costUsd: 0,
            media: { segments: 1, companionFailed: 0, skipped: 0, captionsPending: 1, nativeEmbeds: 1, captionCalls: 1 },
          },
        ]}
        isLoading={false}
        testId="h"
      />,
    );
    await userEvent.click(screen.getByTestId("h-run-r2-toggle"));
    expect(screen.getByTestId("h-run-r2-media-calls")).toHaveTextContent(
      "1 image embeddings and 1 caption calls, not in the cost estimate; 1 captions owed to the next run",
    );
  });
});

describe("RunHistory media counts", () => {
  const run = {
    runId: "r1",
    sourceId: "s1",
    status: "COMPLETED" as const,
    startedAt: "2026-11-23T10:00:00Z",
    finishedAt: "2026-11-23T10:01:00Z",
    documentsSeen: 3,
    documentsIngested: 3,
    documentsUnchanged: 0,
    documentsFailed: 0,
    documentsTombstoned: 0,
    segmentsStored: 5,
    costUsd: 0,
  };

  it("shows what a run did with images", async () => {
    renderWithProviders(
      <RunHistory
        runs={[{ ...run, media: { segments: 2, companionFailed: 1, skipped: 0 } }]}
        isLoading={false}
        testId="h"
      />,
    );
    await userEvent.click(screen.getByTestId("h-run-r1-toggle"));
    expect(screen.getByTestId("h-run-r1-media")).toHaveTextContent(
      "2 images indexed, 1 without a caption, 0 skipped",
    );
  });

  it("says nothing about media for a run that met none, or from an older server", async () => {
    renderWithProviders(<RunHistory runs={[run]} isLoading={false} testId="h" />);
    await userEvent.click(screen.getByTestId("h-run-r1-toggle"));
    expect(screen.getByTestId("h-run-r1-details")).toBeInTheDocument();
    expect(screen.queryByTestId("h-run-r1-media")).not.toBeInTheDocument();
  });
});
