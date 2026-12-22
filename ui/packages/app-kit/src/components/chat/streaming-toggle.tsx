import { useTranslation } from "react-i18next";
import { useChatStore } from "../../hooks/use-chat";
import { Zap, ZapOff } from "lucide-react";
import { cn } from "../../lib/utils";

/**
 * The tester's streaming preference. An agent whose `conversationControls.streaming`
 * is false answers without streaming whatever this says (`agentStreaming`), so the
 * toggle then shows off and cannot be pressed: it used to stay pressed while every
 * turn went out unstreamed.
 */
export function StreamingToggle() {
  const { t } = useTranslation();
  const streamingEnabled = useChatStore((s) => s.streamingEnabled);
  const agentStreaming = useChatStore((s) => s.agentStreaming);
  const toggleStreaming = useChatStore((s) => s.toggleStreaming);
  const streaming = streamingEnabled && agentStreaming;
  const label = agentStreaming
    ? t("chat.streaming", "Streaming")
    : t("chat.streamingOffByAgent", "This agent answers without streaming");

  return (
    <button
      onClick={toggleStreaming}
      disabled={!agentStreaming}
      className={cn(
        "flex items-center gap-1 rounded-md px-2 py-1 text-[10px] font-medium transition-colors disabled:cursor-not-allowed",
        streaming
          ? "text-muted-foreground hover:text-foreground"
          : "text-muted-foreground/50 hover:text-muted-foreground"
      )}
      title={label}
      aria-label={label}
      aria-pressed={streaming}
      data-testid="streaming-toggle"
    >
      {streaming ? (
        <Zap className="h-3 w-3" />
      ) : (
        <ZapOff className="h-3 w-3" />
      )}
      {t("chat.streaming", "Streaming")}
    </button>
  );
}
