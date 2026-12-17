import DOMPurify from "dompurify";
import type { Config as DomPurifyConfig } from "dompurify";

/**
 * Shared hardening for rendering untrusted LLM / agent output as sanitized HTML
 * (the opt-in "render HTML" view of a group response). Markdown goes through
 * the one renderer, @eddi/conversation's `MarkdownContent` (via
 * `ConversationMarkdown`), which applies the same image rule; a test in that
 * package fails on any other `react-markdown` import (§2.5).
 *
 * Two zero-click risks are closed here, both independent of any CSP:
 *
 * 1. **Image beacons.** A markdown image `![](https://attacker/pixel.png)` (or a
 *    raw `<img>`) is fetched the instant the message renders — a beacon to an
 *    arbitrary host and an exfil channel for anything reflected into the reply.
 *    {@link sanitizeAgentHtml} renders every image as a plain link instead, so
 *    the URL stays visible and reachable but nothing loads until a human clicks.
 *
 * 2. **Injected forms / inline style.** The opt-in "render HTML" path runs
 *    DOMPurify; its defaults still allow `<form>`, form controls, inline
 *    `style` and `<style>` elements. {@link SAFE_HTML_SANITIZE_OPTIONS} forbids those so agent output
 *    cannot draw a fake form or restyle the page.
 */

/**
 * DOMPurify options for the opt-in HTML render path: forbid interactive form
 * elements, inline style (attribute AND `<style>` element — DOMPurify keeps the
 * element by default, and a nested stylesheet restyles the whole Manager), and
 * the media / legacy attributes that fetch a URL on render (`<video>`,
 * `<audio>`, `<source>`, `<track>`, `<picture>`, `srcset`, `background`). None
 * of these fall back to a CSP directive, so they must be denied at sanitize
 * time. `<img>` is kept here only so {@link sanitizeAgentHtml} can turn it into
 * a link — never pass these options to DOMPurify directly for insertion.
 */
export const SAFE_HTML_SANITIZE_OPTIONS: DomPurifyConfig = {
  FORBID_TAGS: [
    "form",
    "input",
    "button",
    "textarea",
    "select",
    "style",
    "video",
    "audio",
    "source",
    "track",
    "picture",
    // Embedded SVG / MathML: `<svg><image href>` and `<feImage>` fetch a URL on
    // render exactly like the `<img>` this module turns into a link, and
    // `<use href>` pulls in an external document. Agent output has no need to
    // draw vectors, so the whole foreign-content family is denied rather than
    // having each URL-bearing element rewritten one by one.
    "svg",
    "math",
    "image",
    "feimage",
    "use",
  ],
  // `class` is denied because the Manager ships Tailwind: an agent that may
  // write `class="fixed inset-0 z-50 bg-background"` can paint a full-viewport
  // fake prompt (a credential or approval dialog) over the real UI.
  FORBID_ATTR: ["class", "style", "srcset", "background"],
};

/**
 * Sanitizes untrusted agent HTML for `dangerouslySetInnerHTML`: DOMPurify with
 * {@link SAFE_HTML_SANITIZE_OPTIONS}, then every `<img>` rewritten to a plain
 * link — the HTML-path counterpart of the markdown renderer's image rule, so a raw
 * `<img src="https://attacker/pixel">` is not fetched until a human clicks.
 * Only http(s) sources become links; anything else is reduced to its label.
 */
export function sanitizeAgentHtml(html: string): string {
  // Every surviving link opens in a new browsing context without a reference
  // back to the Manager (no `window.opener`). The hook is registered for this
  // call only: DOMPurify's hook list is global to the module.
  const linkHook = (node: Element) => {
    if (node.tagName === "A") {
      node.setAttribute("target", "_blank");
      node.setAttribute("rel", "noopener noreferrer");
    }
  };
  // DOMPurify 3.5 types the fragment as nullable. No fragment means nothing
  // survived sanitizing, so nothing is rendered.
  let fragment: DocumentFragment | null;
  DOMPurify.addHook("afterSanitizeAttributes", linkHook);
  try {
    fragment = DOMPurify.sanitize(html, {
      ...SAFE_HTML_SANITIZE_OPTIONS,
      RETURN_DOM_FRAGMENT: true,
    });
  } finally {
    DOMPurify.removeHook("afterSanitizeAttributes", linkHook);
  }
  if (!fragment) {
    return "";
  }
  fragment.querySelectorAll("img").forEach((img) => {
    const src = img.getAttribute("src") ?? "";
    const label = img.getAttribute("alt")?.trim() || src || "image";
    let replacement: HTMLElement;
    if (/^https?:\/\//i.test(src)) {
      const link = document.createElement("a");
      link.href = src;
      link.target = "_blank";
      link.rel = "noopener noreferrer";
      link.title = src;
      link.className = "text-primary underline underline-offset-2";
      link.dataset.testid = "markdown-image-link";
      link.textContent = label;
      replacement = link;
    } else {
      replacement = document.createElement("span");
      replacement.className = "text-muted-foreground italic";
      replacement.textContent = label;
    }
    img.replaceWith(replacement);
  });
  const container = document.createElement("div");
  container.appendChild(fragment);
  return container.innerHTML;
}
