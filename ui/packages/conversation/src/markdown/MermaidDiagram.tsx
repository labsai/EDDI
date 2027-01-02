/* A ```mermaid block as a diagram — itself a lazy chunk of the renderer
   (Markdown.tsx), so nothing of it, let alone Mermaid, is in a first load. */

import { useEffect, useState, type ReactNode } from "react";
import { CopyButton } from "./CopyButton";
import { DiagramRefusedError, DiagramTooLongError } from "./mermaid-guard";
import { useConversationText } from "../react/hooks";

type MermaidRenderer = (source: string, dark: boolean) => Promise<string>;
let mermaidPromise: Promise<MermaidRenderer> | null = null;
function loadMermaid(): Promise<MermaidRenderer> {
  mermaidPromise ??= import("./rich-mermaid").then((m) => m.renderMermaid);
  return mermaidPromise;
}

/** Whether the page is in its dark theme (the apps' class, the widget's attribute). */
function isDark(): boolean {
  const root = document.documentElement;
  return root.classList.contains("dark") || root.getAttribute("data-theme") === "dark";
}

/** How long a diagram's source must stay unchanged before it is drawn (a streaming reply grows). */
const DIAGRAM_SETTLE_MS = 400;

/** The note under a diagram that is not drawn on purpose. */
type Refusal = "conversation.diagram.refused" | "conversation.diagram.tooLong";

function refusalOf(error: unknown): Refusal | null {
  if (error instanceof DiagramRefusedError) return "conversation.diagram.refused";
  return error instanceof DiagramTooLongError ? "conversation.diagram.tooLong" : null;
}

/**
 * The code block shows until Mermaid has loaded and drawn the diagram, and
 * stays when the source does not parse — a reply still streaming its diagram,
 * or a model's broken one. It also stays, with a line saying why, when the
 * diagram would load content from elsewhere or is too long (mermaid-guard.ts).
 */
export function MermaidDiagram({ source, fallback }: { source: string; fallback: ReactNode }) {
  const t = useConversationText();
  const [svg, setSvg] = useState<string | null>(null);
  const [refused, setRefused] = useState<Refusal | null>(null);
  useEffect(() => {
    let live = true;
    const timer = setTimeout(() => {
      loadMermaid()
        .then((render) => render(source, isDark()))
        .then((markup) => {
          if (!live) return;
          setSvg(markup);
          setRefused(null);
        })
        .catch((error: unknown) => {
          const refusal = refusalOf(error);
          if (live) {
            setSvg(null);
            setRefused(refusal);
          }
          if (refusal) return;
          // A failed chunk load may succeed next time.
          mermaidPromise = null;
        });
    }, DIAGRAM_SETTLE_MS);
    return () => {
      live = false;
      clearTimeout(timer);
    };
  }, [source]);
  if (!svg) {
    return (
      <>
        {fallback}
        {refused && (
          <p className="mermaid-diagram__note" role="note" data-testid="mermaid-diagram-refused">
            {t(refused)}
          </p>
        )}
      </>
    );
  }
  return (
    <div className="code-block code-block--diagram" data-testid="mermaid-diagram">
      <div
        className="mermaid-diagram"
        role="img"
        aria-label={t("conversation.diagram.label")}
        // Mermaid's own output under securityLevel "strict": labels sanitised
        // (DOMPurify), no scripts or click handlers, and checked to load
        // nothing (mermaid-guard.ts).
        dangerouslySetInnerHTML={{ __html: svg }}
      />
      <CopyButton getText={() => source} label={t("conversation.copy.code")} className="code-block__copy" />
      {/* An image is one name to a screen reader: its text and description are
          not read. The source stays one disclosure away, so a diagram-only
          answer can still be read. */}
      <details className="mermaid-diagram__source" data-testid="mermaid-diagram-source">
        <summary>{t("conversation.diagram.source")}</summary>
        <pre>
          <code>{source}</code>
        </pre>
      </details>
    </div>
  );
}
