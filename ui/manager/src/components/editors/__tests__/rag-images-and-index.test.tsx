import { useState } from "react";
import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { server } from "@eddi/app-kit/test/mocks/server";
import { EditorValidityContext } from "@eddi/app-kit/components/editors/editor-validity";
import { RagEditor, type RagConfig } from "@/components/editors/rag-editor";
import { documentIndexProblem, imageVectors, knowledgeBaseProblem } from "@/lib/rag-config-problems";

const companion = { provider: "gemini", parameters: { modelName: "gemini-2.5-flash" } };

/** A knowledge base as the server returns it: the media block's Java nulls and empty lists included. */
const base: RagConfig = {
  name: "docs",
  embeddingProvider: "openai",
  embeddingParameters: { model: "text-embedding-3-small" },
  storeType: "pgvector",
  storeParameters: { host: "db" },
  storeNamespace: "id",
};

/** The last configuration the editor produced, and the reasons Save is blocked. */
function mount(initial: RagConfig, props: { resourceId?: string; savedData?: RagConfig } = {}) {
  const state = { data: initial, problems: new Map<string, string>() };
  const validity = {
    report: (id: string, reason: string | null) => {
      if (reason) state.problems.set(id, reason);
      else state.problems.delete(id);
    },
  };
  function Harness() {
    const [data, setData] = useState(initial);
    return (
      <EditorValidityContext.Provider value={validity}>
        <RagEditor
          data={data}
          onChange={(next) => {
            state.data = next;
            setData(next);
          }}
          {...props}
        />
      </EditorValidityContext.Provider>
    );
  }
  renderWithProviders(<Harness />);
  return state;
}

const blocked = (state: ReturnType<typeof mount>) => [...state.problems.values()].join(" ");

/** What would be sent: `undefined` values drop out of the JSON. */
const sent = (state: ReturnType<typeof mount>) => JSON.parse(JSON.stringify(state.data)) as RagConfig;

async function openSource(user: ReturnType<typeof userEvent.setup>) {
  await user.click(screen.getByTestId("rag-sources-section-toggle"));
  await user.click(screen.getByTestId("ingestion-source-0-toggle"));
}

describe("RagEditor images", () => {
  it("writes nothing for a knowledge base whose image settings are only looked at", async () => {
    const user = userEvent.setup();
    const state = mount(base);
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    expect(screen.getByTestId("rag-media-enabled")).not.toBeChecked();
    expect(state.data).toBe(base);
  });

  it("asks for a caption model when the embedding model cannot embed images, and blocks Save until then", async () => {
    const user = userEvent.setup();
    const state = mount(base);
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.click(screen.getByTestId("rag-media-enabled"));
    expect(screen.getByTestId("rag-media-problem")).toHaveTextContent("cannot embed images");
    await waitFor(() => expect(blocked(state)).toContain("Choose a caption model"));

    await user.selectOptions(screen.getByTestId("rag-media-caption-provider"), "gemini");
    fireEvent.change(screen.getByTestId("caption-value-modelName"), { target: { value: "gemini-2.5-flash" } });
    await waitFor(() => expect(blocked(state)).toBe(""));
    expect(sent(state).multimodal).toEqual({ enabled: true, companionText: companion });
    expect(screen.getByTestId("rag-media-summary")).toHaveTextContent("cannot embed images itself");
  });

  it("keeps blocking Save while the section is closed", async () => {
    const state = mount({ ...base, multimodal: { enabled: true } });
    expect(screen.queryByTestId("rag-media-settings")).not.toBeInTheDocument();
    await waitFor(() => expect(blocked(state)).toContain("Choose a caption model"));
  });

  it("names the model parameter the caption provider reads", async () => {
    const user = userEvent.setup();
    const state = mount({ ...base, multimodal: { enabled: true } });
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.selectOptions(screen.getByTestId("rag-media-caption-provider"), "ollama");
    fireEvent.change(screen.getByTestId("caption-value-model"), { target: { value: "llava" } });
    expect(sent(state).multimodal?.companionText).toEqual({ provider: "ollama", parameters: { model: "llava" } });
  });

  it("changes only the image entry of a vectors map and keeps unknown keys", async () => {
    const user = userEvent.setup();
    const multimodal = {
      enabled: true,
      vectors: { default: "CAPTION", audio: "MEDIA" },
      companionText: companion,
      somethingNewer: 7,
    };
    const state = mount({ ...base, multimodal } as RagConfig);
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    expect(screen.getByTestId("rag-media-vectors")).toHaveValue("CAPTION");
    await user.selectOptions(screen.getByTestId("rag-media-vectors"), "BOTH");
    expect(sent(state).multimodal).toEqual({
      ...multimodal,
      vectors: { default: "CAPTION", audio: "MEDIA", image: "BOTH" },
    });
  });
});

describe("RagEditor images across the section", () => {
  it.each([
    [{ default: "CAPTION", audio: "MEDIA", image: "MEDIA" }, { default: "CAPTION", audio: "MEDIA", image: "BOTH" }],
    [{ default: "BOTH", audio: "MEDIA", image: "MEDIA" }, { default: "BOTH", audio: "MEDIA" }],
    [{ image: "MEDIA" }, undefined],
  ])("Default changes only the image setting of %j", async (vectors, expected) => {
    const user = userEvent.setup();
    const state = mount({ ...base, multimodal: { enabled: true, vectors, companionText: companion } } as RagConfig);
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.selectOptions(screen.getByTestId("rag-media-vectors"), "");
    expect(sent(state).multimodal?.vectors).toEqual(expected);
  });

  it("keeps a provider's parameters after the section was closed and opened again", async () => {
    const user = userEvent.setup();
    const state = mount({ ...base, multimodal: { enabled: true, companionText: companion } });
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.selectOptions(screen.getByTestId("rag-media-caption-provider"), "ollama");
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.click(screen.getByTestId("rag-media-section-toggle"));
    await user.selectOptions(screen.getByTestId("rag-media-caption-provider"), "gemini");
    expect(sent(state).multimodal?.companionText).toEqual(companion);
  });
});

describe("RagEditor source settings", () => {
  const upload = { name: "files", type: "upload", settings: { tombstoneAfterMissedRuns: 2 } };
  const withImages: RagConfig = { ...base, multimodal: { enabled: true, companionText: companion } };

  it("offers a source's image switch only once the knowledge base indexes images", async () => {
    const user = userEvent.setup();
    mount({ ...base, sources: [upload] });
    await openSource(user);
    expect(screen.getByTestId("ingestion-source-0-media-enabled")).toBeDisabled();
    expect(screen.getByTestId("ingestion-source-0-media-settings")).toHaveTextContent("under Images");
  });

  it("needs the provider confirmation before the knowledge base can be saved", async () => {
    const user = userEvent.setup();
    const state = mount({ ...withImages, sources: [upload] });
    await openSource(user);
    await user.click(screen.getByTestId("ingestion-source-0-media-enabled"));
    await waitFor(() => expect(blocked(state)).toContain("confirm that its images may be sent"));
    await user.click(screen.getByTestId("ingestion-source-0-media-ack"));
    fireEvent.change(screen.getByTestId("ingestion-source-0-media-max-mb"), { target: { value: "5" } });
    await waitFor(() => expect(blocked(state)).toBe(""));
    expect(sent(state).sources?.[0]?.settings).toEqual({
      tombstoneAfterMissedRuns: 2,
      media: { enabled: true, acknowledgeProviderProcessing: true, maxMediaBytes: 5 * 1024 * 1024 },
    });
  });

  it("does not offer images on a website, but lets a stored switch be turned off there", async () => {
    const user = userEvent.setup();
    const web = { name: "site", type: "web", web: { startUrl: "https://example.com/" } };
    const state = mount({
      ...withImages,
      sources: [{ ...web, settings: { media: { enabled: true, acknowledgeProviderProcessing: true } } }],
    });
    await waitFor(() => expect(blocked(state)).toContain("only Files and Google Drive"));
    await openSource(user);
    await user.click(screen.getByTestId("ingestion-source-0-media-enabled"));
    await waitFor(() => expect(blocked(state)).toBe(""));
    expect(screen.queryByTestId("ingestion-source-0-media-settings")).not.toBeInTheDocument();
  });

  it("sets the run and day ceilings, the image cost and hidden text, and clears them again", async () => {
    const user = userEvent.setup();
    const state = mount({ ...withImages, sources: [upload] });
    await openSource(user);
    await user.click(screen.getByTestId("ingestion-source-0-advanced"));
    // The image cost belongs to a source that reads images.
    expect(screen.queryByTestId("ingestion-source-0-mediaCostPerItemUsd")).not.toBeInTheDocument();
    fireEvent.change(screen.getByTestId("ingestion-source-0-maxCostPerRunUsd"), { target: { value: "2.5" } });
    fireEvent.change(screen.getByTestId("ingestion-source-0-maxCostPerDayUsd"), { target: { value: "0" } });
    await user.selectOptions(screen.getByTestId("ingestion-source-0-visible-text-only"), "false");
    expect(sent(state).sources?.[0]?.settings).toEqual({
      tombstoneAfterMissedRuns: 2,
      maxCostPerRunUsd: 2.5,
      maxCostPerDayUsd: 0,
      visibleTextOnly: false,
    });
    await waitFor(() => expect(blocked(state)).toContain("more than 0"));
    fireEvent.change(screen.getByTestId("ingestion-source-0-maxCostPerDayUsd"), { target: { value: "" } });
    await user.selectOptions(screen.getByTestId("ingestion-source-0-visible-text-only"), "");
    await waitFor(() => expect(blocked(state)).toBe(""));
    expect(sent(state).sources?.[0]?.settings).toEqual({ tombstoneAfterMissedRuns: 2, maxCostPerRunUsd: 2.5 });
  });

  it("shows who confirmed the provider processing", async () => {
    const user = userEvent.setup();
    const media = {
      enabled: true,
      modalities: [],
      acknowledgeProviderProcessing: true,
      acknowledgePaidTier: false,
      acknowledgedBy: "ada",
      acknowledgedAt: "2026-12-01T10:00:00Z",
    };
    mount({ ...withImages, sources: [{ ...upload, settings: { media } }] });
    await openSource(user);
    expect(screen.getByTestId("ingestion-source-0-media-acknowledged")).toHaveTextContent("Confirmed by ada");
  });
});

describe("RagEditor document index", () => {
  it("turns a new knowledge base into a document index, and refuses manual documents there", async () => {
    const user = userEvent.setup();
    const state = mount({ ...base, storeNamespace: undefined });
    await user.click(screen.getByTestId("rag-document-index-toggle"));
    expect(sent(state).documentIndex).toBe(true);
    await waitFor(() => expect(blocked(state)).toBe(""));
    await user.click(screen.getByTestId("rag-ingestion-section"));
    expect(screen.getByTestId("rag-index-no-ingestion")).toBeInTheDocument();
  });

  it("cannot be switched off once saved", () => {
    server.use(http.get("*/ragstore/rags/:id/*", () => HttpResponse.json([])));
    const saved = { ...base, documentIndex: true };
    mount(saved, { resourceId: "65f0aa11bb22cc33dd44ee55", savedData: saved });
    const toggle = screen.getByTestId("rag-document-index-toggle");
    expect(toggle).toBeChecked();
    expect(toggle).toBeDisabled();
    expect(screen.getByTestId("rag-document-index")).toHaveTextContent("stays one");
  });

  it("mirrors the server's eligibility rules", () => {
    const index = { ...base, documentIndex: true };
    expect(documentIndexProblem(base, false)).toBeNull();
    expect(documentIndexProblem(index, false)).toBeNull();
    expect(documentIndexProblem({ ...index, storeType: "other" }, false)?.code).toBe("indexStore");
    expect(documentIndexProblem({ ...index, storeNamespace: undefined }, false)?.code).toBe("indexNamespace");
    expect(documentIndexProblem({ ...index, storeNamespace: undefined }, true)).toBeNull();
    expect(documentIndexProblem({ ...index, sources: [{ type: "web" }] }, false)?.code).toBe("indexSources");
    const atlas = { ...index, storeType: "mongodb-atlas", storeParameters: { connectionString: "${vault:atlas}" } };
    expect(documentIndexProblem(atlas, false)?.code).toBe("indexAtlas");
    const named = { ...atlas.storeParameters, collectionName: "chunks" };
    expect(documentIndexProblem({ ...atlas, storeParameters: named }, false)).toBeNull();
    expect(documentIndexProblem({ ...index, storeParameters: { host: "${vars:pg-host}" } }, false)).toEqual({
      code: "indexVariable",
      parameter: "host",
    });
  });
});

describe("knowledgeBaseProblem", () => {
  const gemini = { embeddingProvider: "gemini", embeddingParameters: { model: "gemini-embedding-2" } };

  it("mirrors MultimodalSettings.validate", () => {
    const check = (kb: object, multimodal: object) =>
      knowledgeBaseProblem({ ...kb, multimodal: { enabled: true, ...multimodal } }, true)?.code;
    expect(check(gemini, {})).toBe("captionForVectors");
    expect(check(gemini, { vectors: "MEDIA" })).toBeUndefined();
    expect(check(gemini, { companionText: companion })).toBeUndefined();
    expect(check({}, { vectors: "MEDIA", companionText: companion })).toBe("nativeUnsupported");
    expect(check(gemini, { vectors: "MEDIA", mediaMinScore: 1.2 })).toBe("mediaMinScore");
    expect(check(gemini, { companionText: { ...companion, maxOutputTokens: 5000 } })).toBe("captionTokens");
    // A switched-off block is not judged, as on the server.
    expect(check({}, { enabled: false, mediaMinScore: 9 })).toBeUndefined();
  });

  it("reads the vectors in every shape the server accepts", () => {
    expect(imageVectors(undefined)).toBeUndefined();
    expect(imageVectors("CAPTION")).toBe("CAPTION");
    expect(imageVectors({ default: "caption" })).toBe("CAPTION");
    expect(imageVectors({ default: "BOTH", image: "MEDIA" })).toBe("MEDIA");
  });

  it("accepts the Java nulls of a stored configuration", () => {
    const stored = { ...base, multimodal: null, sources: null, documentIndex: null };
    expect(knowledgeBaseProblem(stored as unknown as RagConfig, false)).toBeNull();
    const settings = { media: null, mediaCostPerItemUsd: null, maxCostPerRunUsd: null };
    const source = { type: "upload", settings } as never;
    expect(knowledgeBaseProblem({ ...base, sources: [source] }, false)).toBeNull();
  });
});

vi.setConfig({ testTimeout: 30_000 });
