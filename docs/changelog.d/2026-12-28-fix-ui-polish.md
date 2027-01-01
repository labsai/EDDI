## 🐛 fix(ui): polish findings of the 6.8.0 UI review (2026-12-28)

**Repo:** EDDI (`fix/ui-polish`)

### What changed and why

- **Chat widget:** a wide markdown table scrolls instead of breaking words
  mid-word; the small KaTeX font is shipped as a file, because the CSP
  (`font-src 'self'`) refused the inlined `data:` URL; "Try again" after a failed
  start sits under the notice instead of in an empty banner; an empty streaming
  reply no longer shows a second bubble beside the typing indicator; the demo
  intro's formula uses `$$…$$`, the only math syntax the renderer reads.
- **Manager:** long unbroken names wrap inside agent, workflow and resource cards
  and in detail titles; a long description no longer squeezes the agent header's
  actions into one column; "Acknowledge everything here" and the approvals
  refresh button stay on screen; the approvals queue is laid out as cards below
  1280px instead of scrolling sideways to Review and Cancel.
- **Shared:** "5h ago" is written in the app's language
  (`Intl.RelativeTimeFormat`; under a minute now reads "now"); a message takes
  its direction from its own text (`dir="auto"`) while code and formulas stay
  left-to-right, inline code included; inline code loses the literal backticks the typography plugin
  added.
- **Workforce:** an unavailable document library no longer offers "Try again";
  the approvals popover says which conversation each row is and since when; an
  empty chat with an agent already chosen no longer says "Select an agent";
  truncated sidebar names have a tooltip; the phone's floating button no longer
  covers the last card once scrolled to the end. A long team name on the board
  wraps instead of being cut off, so it can be read without a pointer. The
  popover's names load with the panel, which keeps the first load within its
  bundle budget.
- **Requests without a version** (answered with 400): a human turn's group on the
  approvals page and the agent details panel now wait until the version is known.
- **Placeholder:** the conversation search ends in an ellipsis where the German
  text does not fit.
