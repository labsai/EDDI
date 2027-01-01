import { describe, it, expect, vi, afterEach } from "vitest";
import { act, screen, waitFor } from "@testing-library/react";
import { http, HttpResponse } from "msw";
import { server } from "@eddi/app-kit/test/mocks/server";
import { renderWithProviders, userEvent } from "@eddi/app-kit/test/test-utils";
import { EmailSelfTestPanel, SELF_TEST_POLL_MS } from "@/components/channels/email-self-test";

const TOKEN = "A".repeat(43);
/** Where the panel keeps the waiting test of integration mail1 for this tab. */
const STORED = "eddi.emailSelfTest.mail1";

/**
 * Wait until the panel's poll timer runs. "waiting" is on screen a moment before
 * React has run the effect that starts the timer, and on a busy machine a test
 * could move the clock in between: the timer then started too late and no poll came.
 */
async function pollTimerStarted() {
  await waitFor(() => expect(setInterval).toHaveBeenCalledWith(expect.any(Function), SELF_TEST_POLL_MS));
}

describe("EmailSelfTestPanel", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.useRealTimers();
    window.sessionStorage.clear();
  });

  it("takes a waiting test up again after a remount (the page remounts the panel on every save) and asks for it at once", async () => {
    let polls = 0;
    let starts = 0;
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () => {
        starts++;
        return HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() + 900_000).toISOString(), signed: true });
      }),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => {
        polls++;
        return HttpResponse.json({ status: "done", signed: true, findings: [{ code: "smime.verified", level: "ok", text: "Verified." }] });
      }),
    );
    const user = userEvent.setup();
    const first = renderWithProviders(<EmailSelfTestPanel key="mail1@1" integrationId="mail1" hasSmtp />);
    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    expect(JSON.parse(window.sessionStorage.getItem(STORED) ?? "null")).toEqual({ token: TOKEN, signed: true });
    expect(polls).toBe(0);

    // The save: the panel of version 1 goes, the panel of version 2 comes.
    first.unmount();
    renderWithProviders(<EmailSelfTestPanel key="mail1@2" integrationId="mail1" hasSmtp />);

    // No new test was started (it would count against the five per hour); the one
    // that waits is asked for without waiting for the first interval.
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "done"));
    expect(starts).toBe(1);
    expect(polls).toBe(1);
    expect(screen.getByTestId("email-self-test-finding-smime.verified")).toBeInTheDocument();
    expect(screen.getByTestId("email-self-test-start")).toBeEnabled();
    // Closed: nothing is kept, so a later remount starts clean.
    expect(window.sessionStorage.getItem(STORED)).toBeNull();
  });

  it("takes up a start still pending when the panel is remounted, instead of offering a second run", async () => {
    let starts = 0;
    let answer: () => void = () => {};
    const answered = new Promise<void>((resolve) => {
      answer = resolve;
    });
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", async () => {
        starts++;
        await answered;
        return HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() + 900_000).toISOString(), signed: false });
      }),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => HttpResponse.json({ status: "waiting", signed: false })),
    );
    const user = userEvent.setup();
    const first = renderWithProviders(<EmailSelfTestPanel key="mail1@1" integrationId="mail1" hasSmtp />);
    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(starts).toBe(1));

    // A save while the start is still pending remounts the panel.
    first.unmount();
    renderWithProviders(<EmailSelfTestPanel key="mail1@2" integrationId="mail1" hasSmtp />);
    expect(screen.getByTestId("email-self-test-start")).toBeDisabled();

    answer();
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    expect(screen.getByTestId("email-self-test-start")).toBeDisabled();
    expect(starts).toBe(1);
    expect(screen.getByTestId("email-self-test-earlier-settings")).toBeInTheDocument();
    expect(JSON.parse(window.sessionStorage.getItem(STORED) ?? "null")).toEqual({ token: TOKEN, signed: false });
  });

  it("says that a resumed test ran with the settings saved before, and a test started here does not", async () => {
    window.sessionStorage.setItem(STORED, JSON.stringify({ token: TOKEN, signed: true }));
    server.use(
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () =>
        HttpResponse.json({ status: "done", signed: true, findings: [] }),
      ),
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({ status: "waiting", token: "B".repeat(43), expiresAt: new Date(Date.now() + 900_000).toISOString() }),
      ),
    );
    const user = userEvent.setup();
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "done"));
    expect(screen.getByTestId("email-self-test-earlier-settings")).toBeInTheDocument();

    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    expect(screen.queryByTestId("email-self-test-earlier-settings")).toBeNull();
  });

  it("shows a resumed test as waiting, and forgets it when the server no longer knows it", async () => {
    window.sessionStorage.setItem(STORED, JSON.stringify({ token: TOKEN, signed: false }));
    server.use(http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => new HttpResponse("gone", { status: 404 })));

    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting");
    expect(screen.getByTestId("email-self-test-start")).toBeDisabled();
    await waitFor(() => expect(screen.getByTestId("email-self-test-start")).toBeEnabled());
    expect(screen.queryByTestId("email-self-test-result")).toBeNull();
    expect(window.sessionStorage.getItem(STORED)).toBeNull();
  });

  it("keeps one integration's waiting test away from another's panel, and ignores an entry it cannot read", () => {
    window.sessionStorage.setItem(STORED, JSON.stringify({ token: TOKEN }));
    window.sessionStorage.setItem("eddi.emailSelfTest.mail2", "not json");

    renderWithProviders(<EmailSelfTestPanel integrationId="mail2" hasSmtp />);

    expect(screen.queryByTestId("email-self-test-result")).toBeNull();
    expect(screen.getByTestId("email-self-test-start")).toBeEnabled();
  });

  it("starts the test, then polls until the mail came back and shows the findings by level", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.spyOn(globalThis, "setInterval");
    let polls = 0;
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() + 900_000).toISOString(), signed: true }),
      ),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => {
        polls++;
        return HttpResponse.json({
          status: "done",
          signed: true,
          findings: [
            { code: "dkim.unaligned", level: "problem", text: "Your provider signs as x.gappssmtp.com, not example.com." },
            { code: "smime.verified", level: "ok", text: "The S/MIME signature verified." },
            { code: "dmarc.absent", level: "warning", text: "No DMARC record is published." },
          ],
        });
      }),
    );
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    expect(screen.getByTestId("email-self-test-start")).toBeDisabled();

    await pollTimerStarted();
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS + 10);
    });
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "done"));
    expect(polls).toBe(1);
    expect(screen.getByTestId("email-self-test-finding-dkim.unaligned")).toHaveAttribute("data-level", "problem");
    expect(screen.getByTestId("email-self-test-finding-dkim.unaligned")).toHaveTextContent("DKIM signs for another domain");
    expect(screen.getByTestId("email-self-test-finding-dkim.unaligned")).toHaveTextContent("not example.com");
    expect(screen.getByTestId("email-self-test-finding-smime.verified")).toHaveAttribute("data-level", "ok");
    expect(screen.getByTestId("email-self-test-signed")).toHaveTextContent("(sent S/MIME-signed)");

    // Done: no further polling.
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS * 3);
    });
    expect(polls).toBe(1);
  });

  it("keeps asking after the expiry time passed, so the server's last word ends the wait", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.spyOn(globalThis, "setInterval");
    let polls = 0;
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() - 60_000).toISOString() }),
      ),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => {
        polls++;
        return HttpResponse.json({ status: "expired", findings: [{ code: "test.expired", level: "problem", text: "It did not come back." }] });
      }),
    );
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    await pollTimerStarted();
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS + 10);
    });
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "expired"));
    expect(polls).toBe(1);
    expect(screen.getByTestId("email-self-test-start")).toBeEnabled();
  });

  it("clears a failed poll's error once a later poll succeeds", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.spyOn(globalThis, "setInterval");
    let polls = 0;
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() + 900_000).toISOString() }),
      ),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => {
        polls++;
        return polls === 1 ? new HttpResponse("boom", { status: 500 }) : HttpResponse.json({ status: "done", findings: [] });
      }),
    );
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    await pollTimerStarted();
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS + 10);
    });
    expect(await screen.findByTestId("email-self-test-error")).toBeInTheDocument();
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS + 10);
    });
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "done"));
    expect(screen.queryByTestId("email-self-test-error")).toBeNull();
  });

  it("stops polling and frees the button after a permanent answer (the integration is gone)", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    vi.spyOn(globalThis, "setInterval");
    let polls = 0;
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({ status: "waiting", token: TOKEN, expiresAt: new Date(Date.now() + 900_000).toISOString() }),
      ),
      http.get(`*/channelstore/channels/mail1/email-self-test/${TOKEN}`, () => {
        polls++;
        return new HttpResponse("gone", { status: 404 });
      }),
    );
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "waiting"));
    await pollTimerStarted();
    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS + 10);
    });
    expect(await screen.findByTestId("email-self-test-error")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("email-self-test-start")).toBeEnabled());
    expect(screen.queryByTestId("email-self-test-result")).toBeNull();

    await act(async () => {
      vi.advanceTimersByTime(SELF_TEST_POLL_MS * 3);
    });
    expect(polls).toBe(1);
  });

  it("says so when five tests ran this hour", async () => {
    server.use(http.post("*/channelstore/channels/mail1/email-self-test", () => new HttpResponse("limit", { status: 429 })));
    const user = userEvent.setup();
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);

    await user.click(screen.getByTestId("email-self-test-start"));
    expect(await screen.findByTestId("email-self-test-error")).toHaveTextContent("At most 5 self-tests per hour");
  });

  it("cannot run without an SMTP relay, and points out unsaved changes", () => {
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp={false} dirty />);
    expect(screen.getByTestId("email-self-test-start")).toBeDisabled();
    expect(screen.getByTestId("email-self-test-no-smtp")).toBeInTheDocument();
    expect(screen.getByTestId("email-self-test-dirty")).toBeInTheDocument();
  });

  it("shows a send failure with its reason", async () => {
    server.use(
      http.post("*/channelstore/channels/mail1/email-self-test", () =>
        HttpResponse.json({
          status: "send_failed",
          signed: false,
          findings: [{ code: "send.failed", level: "problem", text: "The test mail could not be sent (authentication): rejected." }],
        }),
      ),
    );
    const user = userEvent.setup();
    renderWithProviders(<EmailSelfTestPanel integrationId="mail1" hasSmtp />);
    await user.click(screen.getByTestId("email-self-test-start"));
    await waitFor(() => expect(screen.getByTestId("email-self-test-result")).toHaveAttribute("data-status", "send_failed"));
    expect(screen.getByTestId("email-self-test-finding-send.failed")).toHaveTextContent("rejected");
  });
});
