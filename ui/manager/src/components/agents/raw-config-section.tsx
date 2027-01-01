import { useState } from "react";
import { useTranslation } from "react-i18next";
import { ChevronDown, ChevronRight, Settings } from "lucide-react";
import type { Agent } from "@eddi/app-kit/lib/api/agents";

/* ─── JSON syntax highlighting helper ─── */
function syntaxHighlightJson(json: string): React.ReactNode {
  // Tokenize JSON string into colored spans
  const regex = /("(?:[^"\\]|\\.)*")\s*:|"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|\btrue\b|\bfalse\b|\bnull\b/g;
  const parts: React.ReactNode[] = [];
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let matchIndex = 0;

  while ((match = regex.exec(json)) !== null) {
    // Push text before match
    if (match.index > lastIndex) {
      parts.push(json.slice(lastIndex, match.index));
    }

    const text = match[0];
    matchIndex++;

    if (text.endsWith(":")) {
      // JSON key
      const key = text.slice(0, -1);
      parts.push(
        <span key={`k${matchIndex}`} className="text-primary">{key}</span>,
        ":"
      );
    } else if (text.startsWith('"')) {
      // String value
      parts.push(
        <span key={`s${matchIndex}`} className="text-emerald-600 dark:text-emerald-400">{text}</span>
      );
    } else if (text === "true" || text === "false") {
      parts.push(
        <span key={`b${matchIndex}`} className="text-purple-600 dark:text-purple-400">{text}</span>
      );
    } else if (text === "null") {
      parts.push(
        <span key={`n${matchIndex}`} className="text-muted-foreground italic">{text}</span>
      );
    } else {
      // Number
      parts.push(
        <span key={`d${matchIndex}`} className="text-sky-600 dark:text-sky-400">{text}</span>
      );
    }

    lastIndex = match.index + text.length;
  }

  // Push remaining text
  if (lastIndex < json.length) {
    parts.push(json.slice(lastIndex));
  }

  return parts;
}

/* ─── Raw Config Section ─── */
export function RawConfigSection({ agent }: { agent: Agent }) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState(false);

  return (
    <section className="rounded-xl border bg-card shadow-sm">
      <button
        onClick={() => setExpanded(!expanded)}
        className="flex w-full items-center justify-between p-5 text-start"
        aria-expanded={expanded}
        aria-controls="raw-config-content"
      >
        <div className="flex items-center gap-2">
          <Settings className="h-5 w-5 text-muted-foreground" aria-hidden="true" />
          <h2 className="text-lg font-semibold text-foreground">
            {t("agentDetail.rawConfig", "Raw Configuration")}
          </h2>
        </div>
        {expanded ? (
          <ChevronDown className="h-4 w-4 text-muted-foreground" />
        ) : (
          <ChevronRight className="h-4 w-4 text-muted-foreground rtl:rotate-180" />
        )}
      </button>
      {expanded && (
        <div className="border-t border-border p-5" id="raw-config-content">
          <pre className="overflow-x-auto rounded-lg bg-secondary p-4 text-sm font-mono leading-relaxed">
            {syntaxHighlightJson(JSON.stringify(agent, null, 2))}
          </pre>
        </div>
      )}
    </section>
  );
}
