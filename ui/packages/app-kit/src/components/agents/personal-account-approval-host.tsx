import { useEffect, useState, type ComponentType } from "react";

/**
 * Where the "this agent acts with people's own accounts" question is shown,
 * mounted once beside the toaster. A deploy that has the question announces it
 * with a DOM event (`requestPersonalAccountDecision`); this claims it and loads
 * the dialog, which reads the pending request itself. Nothing but this listener
 * is part of first load: most sessions never have such a question.
 */
export function PersonalAccountApprovalHost() {
  const [Prompt, setPrompt] = useState<ComponentType | null>(null);

  useEffect(() => {
    let mounted = true;
    const onAsk = (event: Event) => {
      (event as CustomEvent<{ claimed: boolean }>).detail.claimed = true;
      import("./personal-account-approval-dialog").then(
        (module) => mounted && setPrompt(() => module.PersonalAccountApprovalPrompt),
        // No dialog, no decision: the deploy ends cancelled instead of waiting for ever.
        () => import("../../hooks/use-personal-account-approval").then((m) => m.cancelPendingPersonalAccountRequest(true)),
      );
    };
    window.addEventListener("eddi:personal-account-ask", onAsk);
    return () => {
      mounted = false;
      window.removeEventListener("eddi:personal-account-ask", onAsk);
      // Unmounted with a question open: nobody can answer it any more.
      void import("../../hooks/use-personal-account-approval").then((m) => m.cancelPendingPersonalAccountRequest());
    };
  }, []);

  return Prompt && <Prompt />;
}
