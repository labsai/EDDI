import { useCallback, useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { AlertTriangle, CheckCircle2, CircleHelp, Loader2, MailCheck, XCircle } from "lucide-react";
import { Button } from "@eddi/ui";
import { getErrorMessage, isApiError } from "@eddi/app-kit/lib/api-client";
import {
  getEmailSelfTest,
  startEmailSelfTest,
  type EmailSelfTestFinding,
  type EmailSelfTestResult,
} from "@/lib/api/channels";
import { selfTestFindingTitle } from "@/lib/email-channel-messages";

/** How often a waiting test is asked again. */
export const SELF_TEST_POLL_MS = 10_000;

/** Statuses of a poll that no later poll will change: bad request, forbidden, not found, gone. */
const TERMINAL_POLL_STATUSES: ReadonlySet<number> = new Set([400, 403, 404, 410]);

/** What is kept of a self-test that is still waiting, so a remount can go on asking for it. */
interface WaitingSelfTest {
  token: string;
  signed?: boolean;
}

/**
 * Where the waiting test of one integration is kept: this tab's sessionStorage.
 * The server hands the token out once, in the answer that started the test, and
 * the page remounts this panel whenever the integration is saved (a verdict
 * belongs to a version). Without it a save during the wait lost the token: the
 * verdict became unreachable while the test still counted against the hourly
 * limit. The entry goes when the test closes, when the server no longer knows
 * it, or when another test is started; the tab's end removes the rest.
 */
function selfTestStorageKey(integrationId: string): string {
  return `eddi.emailSelfTest.${integrationId}`;
}

function readWaitingSelfTest(integrationId: string): WaitingSelfTest | null {
  try {
    const raw = window.sessionStorage.getItem(selfTestStorageKey(integrationId));
    if (!raw) return null;
    const stored = JSON.parse(raw) as { token?: unknown; signed?: unknown } | null;
    if (typeof stored?.token !== "string" || stored.token === "") return null;
    return { token: stored.token, signed: typeof stored.signed === "boolean" ? stored.signed : undefined };
  } catch {
    // No storage (private mode, a blocked origin) or an entry that is not ours.
    return null;
  }
}

function keepWaitingSelfTest(integrationId: string, waiting: WaitingSelfTest | null): void {
  try {
    if (waiting) {
      window.sessionStorage.setItem(selfTestStorageKey(integrationId), JSON.stringify(waiting));
    } else {
      window.sessionStorage.removeItem(selfTestStorageKey(integrationId));
    }
  } catch {
    // Without storage the panel works as before: a remount forgets the waiting test.
  }
}

/**
 * Starts still in flight, per integration. The page remounts this panel on every
 * save, and a save sent while a start is pending remounts it before that start
 * has answered and stored its token: the new panel takes the pending answer up
 * instead of offering a second run, which would send a second test mail.
 */
const startsInFlight = new Map<string, Promise<EmailSelfTestResult>>();

const LEVEL_STYLE: Record<EmailSelfTestFinding["level"], { icon: typeof CheckCircle2; className: string }> = {
  ok: { icon: CheckCircle2, className: "text-emerald-600 dark:text-emerald-400" },
  warning: { icon: AlertTriangle, className: "text-warning" },
  problem: { icon: XCircle, className: "text-destructive" },
  inconclusive: { icon: CircleHelp, className: "text-muted-foreground" },
};

/**
 * The sending-health self-test of a saved email integration: one mail from the
 * mailbox to itself through its SMTP relay, read back by the next poll, and
 * what it showed — DKIM signing and alignment, the S/MIME signature, DMARC.
 * The test mail never starts an agent turn. Five tests per hour at most.
 *
 * Runs against the SAVED integration, so unsaved edits are pointed out rather
 * than silently ignored.
 */
export function EmailSelfTestPanel({
  integrationId,
  hasSmtp,
  dirty = false,
}: {
  integrationId: string;
  /** Whether the saved integration has an SMTP relay at all. */
  hasSmtp: boolean;
  /** Whether the form holds unsaved changes. */
  dirty?: boolean;
}) {
  const { t } = useTranslation();
  // A test that was still waiting when the panel was last unmounted (the page
  // remounts it on every save): taken up again, and asked for at once.
  const [resumed] = useState(() => readWaitingSelfTest(integrationId));
  // A start sent by the panel this one replaced, not answered yet.
  const [adopted] = useState(() => (resumed ? undefined : startsInFlight.get(integrationId)));
  const [result, setResult] = useState<EmailSelfTestResult | null>(() =>
    resumed ? { status: "waiting", token: resumed.token, signed: resumed.signed } : null,
  );
  const [error, setError] = useState<string | null>(null);
  const [starting, setStarting] = useState(adopted !== undefined);
  // A test started before this panel was mounted ran with the settings saved then,
  // which may not be the ones on the page now: said with its result.
  const [fromEarlierSettings, setFromEarlierSettings] = useState(resumed !== null || adopted !== undefined);
  const tokenRef = useRef<string | null>(resumed?.token ?? null);
  /** The newest poll request; an older response must not overwrite a newer result. */
  const pollSeq = useRef({ latest: 0 });

  const rateLimitedOr = useCallback(
    (e: unknown) =>
      isApiError(e) && e.status === 429
        ? t("emailChannel.selfTest.rateLimited", "At most 5 self-tests per hour. Try again later.")
        : getErrorMessage(e),
    [t],
  );

  const start = useCallback(async () => {
    setStarting(true);
    setError(null);
    setResult(null);
    setFromEarlierSettings(false);
    tokenRef.current = null;
    keepWaitingSelfTest(integrationId, null);
    const request = startEmailSelfTest(integrationId);
    startsInFlight.set(integrationId, request);
    try {
      const started = await request;
      tokenRef.current = started.token ?? null;
      if (started.status === "waiting" && started.token) {
        keepWaitingSelfTest(integrationId, { token: started.token, signed: started.signed });
      }
      setResult(started);
    } catch (e) {
      setError(rateLimitedOr(e));
    } finally {
      if (startsInFlight.get(integrationId) === request) startsInFlight.delete(integrationId);
      setStarting(false);
    }
  }, [integrationId, rateLimitedOr]);

  // Take up the pending start of the panel this one replaced: its answer (and token)
  // lands here, and no second test can be started meanwhile.
  // Applied once per adopted start: a language change gives `rateLimitedOr` a new
  // identity, and must neither reattach to the settled promise (replaying its result)
  // nor clear `starting` for a newer test. The latest translation is read at the time.
  const rateLimitedOrRef = useRef(rateLimitedOr);
  rateLimitedOrRef.current = rateLimitedOr;
  useEffect(() => {
    if (!adopted) return;
    let active = true;
    adopted
      .then((started) => {
        if (!active) return;
        tokenRef.current = started.token ?? null;
        setResult(started);
      })
      .catch((e: unknown) => {
        if (active) setError(rateLimitedOrRef.current(e));
      })
      .finally(() => {
        if (active) setStarting(false);
      });
    return () => {
      active = false;
    };
  }, [adopted]);

  // Ask again while the test mail has not come back, until it closes.
  const waiting = result?.status === "waiting";
  useEffect(() => {
    if (!waiting || !tokenRef.current) return;
    const token = tokenRef.current;
    const seq = pollSeq.current;
    // Polling goes on until the server says the test is over: past its expiry the
    // server answers "expired", which is what ends the wait. A stopped timer would
    // leave the panel waiting, and the button disabled, for good.
    let inFlight = false; // one request at a time: a slow answer must not be discarded by the next tick
    const poll = () => {
      if (inFlight) return;
      inFlight = true;
      const mine = ++seq.latest;
      getEmailSelfTest(integrationId, token)
        .then((next) => {
          if (mine !== seq.latest) return;
          setError(null);
          // Closed: nothing is left to ask for, so nothing is left to resume.
          if (next.status !== "waiting") keepWaitingSelfTest(integrationId, null);
          setResult((prev) => ({ ...next, token: prev?.token }));
        })
        .catch((e: unknown) => {
          if (mine !== seq.latest) return;
          setError(getErrorMessage(e));
          // A permanent answer (the integration is gone or no longer an email one, the
          // token is unknown, the access was withdrawn) never turns into "done": stop
          // waiting, so the polling ends and the button is usable again. A network
          // error or a 5xx may pass, so those keep polling.
          if (isApiError(e) && TERMINAL_POLL_STATUSES.has(e.status)) {
            keepWaitingSelfTest(integrationId, null);
            setResult(null);
          }
        })
        .finally(() => {
          inFlight = false;
        });
    };
    // A resumed test may have closed while the panel was away: ask at once rather
    // than after the first interval. A test started here was sent a moment ago.
    if (token === resumed?.token) poll();
    const timer = setInterval(poll, SELF_TEST_POLL_MS);
    return () => {
      clearInterval(timer);
      seq.latest++; // a response still in flight belongs to a poll that no longer exists
    };
  }, [waiting, integrationId, resumed]);

  return (
    <div className="space-y-3" data-testid="email-self-test">
      <p className="text-xs text-muted-foreground">
        {t(
          "emailChannel.selfTest.hint",
          "Sends one short mail from the mailbox to itself through its SMTP relay, reads it back on the next poll and says how your provider signs it (DKIM, DMARC) and whether the S/MIME signature verifies. It never starts an agent conversation.",
        )}
      </p>
      {!hasSmtp && (
        <p className="text-xs text-warning" data-testid="email-self-test-no-smtp">
          {t("emailChannel.selfTest.noSmtp", "Set an SMTP host and save first: the test is sent through it.")}
        </p>
      )}
      {dirty && (
        <p className="text-xs text-warning" data-testid="email-self-test-dirty">
          {t("emailChannel.selfTest.unsaved", "The test uses the saved settings; save your changes first to test them.")}
        </p>
      )}
      <Button
        variant="outline"
        size="sm"
        onClick={() => void start()}
        disabled={starting || waiting || !hasSmtp}
        data-testid="email-self-test-start"
      >
        {starting || waiting ? (
          <Loader2 className="h-4 w-4 animate-spin" aria-hidden="true" />
        ) : (
          <MailCheck className="h-4 w-4" aria-hidden="true" />
        )}
        {t("emailChannel.selfTest.run", "Run self-test")}
      </Button>
      {error && (
        <p className="text-xs text-destructive" role="alert" data-testid="email-self-test-error">
          {error}
        </p>
      )}
      {result && (
        <div className="space-y-2" aria-live="polite" data-testid="email-self-test-result" data-status={result.status}>
          <p className="text-xs font-medium" data-testid="email-self-test-status">
            {result.status === "waiting"
              ? t("emailChannel.selfTest.waiting", "Test mail sent. Waiting for the next mailbox poll to read it back…")
              : result.status === "done"
                ? t("emailChannel.selfTest.done", "The test mail came back.")
                : result.status === "expired"
                  ? t("emailChannel.selfTest.expired", "The test mail did not come back within 15 minutes.")
                  : t("emailChannel.selfTest.sendFailed", "The test mail could not be sent.")}
            {result.signed !== undefined && result.status !== "send_failed" && (
              <span className="ms-2 text-muted-foreground" data-testid="email-self-test-signed">
                {result.signed
                  ? t("emailChannel.selfTest.sentSigned", "(sent S/MIME-signed)")
                  : t("emailChannel.selfTest.sentUnsigned", "(sent unsigned)")}
              </span>
            )}
          </p>
          {fromEarlierSettings && (
            <p className="text-xs text-muted-foreground" data-testid="email-self-test-earlier-settings">
              {t(
                "emailChannel.selfTest.earlierSettings",
                "This test was started before the page was last saved or reloaded: it shows the settings saved when it was started, which may differ from the ones shown here.",
              )}
            </p>
          )}
          {(result.findings ?? []).length > 0 && (
            <ul className="space-y-2">
              {(result.findings ?? []).map((finding) => {
                const style = LEVEL_STYLE[finding.level] ?? LEVEL_STYLE.inconclusive;
                const Icon = style.icon;
                const title = selfTestFindingTitle(finding.code, t);
                return (
                  <li
                    key={finding.code}
                    className="flex items-start gap-2 text-xs"
                    data-testid={`email-self-test-finding-${finding.code}`}
                    data-level={finding.level}
                  >
                    <Icon className={`mt-0.5 h-4 w-4 shrink-0 ${style.className}`} aria-hidden="true" />
                    <span>
                      {title && <span className="block font-medium">{title}</span>}
                      <span className="block text-muted-foreground">{finding.text}</span>
                    </span>
                  </li>
                );
              })}
            </ul>
          )}
        </div>
      )}
    </div>
  );
}
