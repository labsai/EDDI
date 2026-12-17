import { describe, it, expect, vi } from "vitest";
import { fireEvent, screen } from "@testing-library/react";
import { renderWithProviders } from "@eddi/app-kit/test/test-utils";
import { ConfigEditorLayout } from "@/components/editors/config-editor-layout";
import { EDITOR_MAP } from "@/components/editors/editor-registry";
import type { RagConfig } from "@/components/editors/rag-editor";

vi.mock("@monaco-editor/react", () => ({
  default: ({ value, onChange }: { value: string; onChange?: (v: string) => void }) => (
    <textarea data-testid="mock-monaco" value={value} onChange={(e) => onChange?.(e.target.value)} />
  ),
}));

const saved: RagConfig = {
  name: "docs",
  embeddingProvider: "openai",
  embeddingParameters: { model: "text-embedding-3-small" },
  chunkSize: 512,
  chunkOverlap: 64,
};

/**
 * The warning that saving does not re-embed compares against the saved
 * document, not against whatever the form held when it mounted: a trip through
 * the JSON tab remounts the form with the edited buffer, which used to become
 * the baseline and silence the warning.
 */
describe("RagEditor — the re-embed warning across a tab round-trip", () => {
  it("still warns after the embedding model was changed on the JSON tab", () => {
    renderWithProviders(
      <ConfigEditorLayout
        typeName="RAG"
        resourceId="kb1"
        data={JSON.stringify(saved, null, 2)}
        versions={[{ version: 1 }]}
        currentVersion={1}
        onVersionChange={vi.fn()}
        onSave={vi.fn()}
        renderFormEditor={EDITOR_MAP.rag}
      />,
    );
    expect(screen.queryByTestId("rag-reembed-warning-unknown")).not.toBeInTheDocument();

    fireEvent.click(screen.getByTestId("tab-json"));
    const edited: RagConfig = { ...saved, embeddingParameters: { model: "text-embedding-3-large" } };
    fireEvent.change(screen.getByTestId("mock-monaco"), { target: { value: JSON.stringify(edited, null, 2) } });
    fireEvent.click(screen.getByTestId("tab-form"));

    expect(screen.getByTestId("rag-reembed-warning-unknown")).toBeInTheDocument();
  });
});
