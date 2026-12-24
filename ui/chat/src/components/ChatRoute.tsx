/* ──────────────────────────────────────────────
   ChatRoute — the `/chat/:environment/:agentId[/:userId]` routes.
   The demo route `/chat/demo/showcase` plays EDDI's own showcase script
   (demo-api.ts), which is EDDI marketing. Under a deployment brand it would
   advertise EDDI from the brand's domain, so it shows a neutral "not
   available" state instead; unbranded it is unchanged.
   ────────────────────────────────────────────── */

import { lazy, Suspense } from "react";
import { MessagesSquare } from "lucide-react";

import { getBrand } from "@/api/brand";
import { isDemoMode } from "@/api/demo-mode";
import { ChatHeader } from "@/components/ChatHeader";
import { ChatWidget } from "@/components/ChatWidget";
import { t } from "@/i18n";
import { useChatRoute } from "@/location";

// The script is only for the demo route: not in the widget's first load.
const DemoWidget = lazy(async () => {
  const demo = await import("@/api/demo-api");
  return { default: () => <ChatWidget demo={demo} /> };
});

export function ChatRoute() {
  const { environment, agentId } = useChatRoute().params;
  if (!isDemoMode(environment, agentId)) return <ChatWidget />;
  if (getBrand().branded) return <DemoUnavailable />;
  return (
    <Suspense fallback={<div className="chat-root" />}>
      <DemoWidget />
    </Suspense>
  );
}

function DemoUnavailable() {
  return (
    <div className="chat-root">
      <ChatHeader />
      <div className="chat-messages">
        <div className="chat-empty" role="status" data-testid="demo-unavailable">
          <MessagesSquare className="chat-empty__icon" size="1em" />
          <p className="chat-empty__text">{t("demo.unavailable")}</p>
        </div>
      </div>
    </div>
  );
}
