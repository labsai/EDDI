import { describe, it, expect, vi, beforeEach } from "vitest";
import { screen } from "@testing-library/react";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { TaskRagSection } from "@/components/editors/llm/task-rag-section";
import type { LlmTask } from "@eddi/app-kit/components/editors/llm/types";

const emptyTask: LlmTask = {
  type: "openai",
  actions: [],
  parameters: {},
};

const taskWithKB: LlmTask = {
  type: "openai",
  actions: [],
  parameters: {},
  knowledgeBases: [
    { name: "product-docs", maxResults: 5, minScore: 0.6 },
  ],
};

const taskWithLegacyRag: LlmTask = {
  type: "openai",
  actions: [],
  parameters: {},
  retrievalAugmentor: {
    httpCall: "search",
    embeddingModel: "text-embed-3",
    embeddingStore: "qdrant",
  },
};

describe("TaskRagSection", () => {
  const onChange = vi.fn();

  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("renders RAG section label", () => {
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    expect(screen.getByTestId("llm-section-rag-toggle")).toHaveTextContent(
      "Knowledge lookup (RAG)"
    );
  });

  it("shows RAG section content when expanded", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByTestId("rag-section")).toBeInTheDocument();
    expect(screen.getByText("Knowledge Bases")).toBeInTheDocument();
    expect(
      screen.getByText("Auto-Discover Workflow RAG")
    ).toBeInTheDocument();
    expect(
      screen.getByText("httpCall RAG (Zero Infrastructure)")
    ).toBeInTheDocument();
  });

  it("shows no knowledge bases message when empty", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(
      screen.getByText("No knowledge bases referenced")
    ).toBeInTheDocument();
  });

  it("shows add KB button", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByTestId("add-kb-ref")).toBeInTheDocument();
  });

  it("hides add KB button in readOnly mode", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} readOnly />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.queryByTestId("add-kb-ref")).not.toBeInTheDocument();
  });

  it("calls onChange when add KB is clicked", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    await user.click(screen.getByTestId("add-kb-ref"));
    expect(onChange).toHaveBeenCalledWith(
      expect.objectContaining({
        knowledgeBases: [
          expect.objectContaining({
            name: "",
            maxResults: 5,
            minScore: 0.6,
          }),
        ],
      })
    );
  });

  it("shows KB name input for populated task", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={taskWithKB} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByTestId("kb-name-0")).toHaveValue("product-docs");
  });

  it("shows enable workflow RAG checkbox", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByTestId("enable-workflow-rag")).toBeInTheDocument();
  });

  it("shows httpcall rag input", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={emptyTask} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByTestId("httpcall-rag")).toBeInTheDocument();
  });

  it("shows legacy RAG warning when retrievalAugmentor is present", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={taskWithLegacyRag} onChange={onChange} />
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByText("Legacy RAG (deprecated)")).toBeInTheDocument();
    expect(
      screen.getByText("Remove Legacy Config")
    ).toBeInTheDocument();
  });
});

describe("TaskRagSection removed fields", () => {
  it("does not offer the Injection strategy the backend no longer declares", async () => {
    // KnowledgeBaseReference / ragDefaults `injectionStrategy` was removed from
    // LlmConfiguration; the select saved a value that was dropped on write.
    const user = userEvent.setup();
    renderWithProviders(
      <TaskRagSection task={{ ...taskWithKB, enableWorkflowRag: true }} onChange={vi.fn()} />,
    );
    await user.click(screen.getByTestId("llm-section-rag-toggle"));
    expect(screen.getByDisplayValue("product-docs")).toBeInTheDocument();
    expect(screen.queryByText("Injection")).not.toBeInTheDocument();
    expect(screen.queryByRole("option", { name: "User Message" })).not.toBeInTheDocument();
  });
});
