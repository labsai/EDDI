/* ──────────────────────────────────────────────
   The one markdown renderer (frontend unification plan §2.5)

   Every reply an agent writes goes through here, on every surface:

   - Images in the TEXT become links. LLM output is untrusted, and a markdown
     image (or a raw `<img>`) is a request to a URL the model chose — a
     tracking pixel, or a way to carry conversation data out in a query string.
     Images an agent designer configured arrive as `image` output items and are
     rendered by `Message`, not here.
   - Raw HTML only through the sanitizer. The parser for it (rehype-raw → parse5)
     loads the first time a reply contains HTML. Whether an agent's HTML is
     rendered at all is a per-agent setting (D9, `conversationControls
     .rawHtml`): `Message` renders it only for an agent that enables it and
     otherwise shows it as text (`escapeRawHtml`).
   - Math (`$$…$$` only; single dollars are prices) through KaTeX with
     `trust: false`, and fenced code through highlight.js — each its own chunk,
     loaded the first time a reply needs it. A fenced block names its language.
   - A ```mermaid block is drawn as a diagram by Mermaid with
     `securityLevel: "strict"`, in its own chunk loaded the first time a reply
     holds one (never in any first load); until then, and when the source does
     not parse, it stays the code block it is. A diagram that would load content
     from elsewhere stays one too, with a note (mermaid-guard.ts).
   - Links open in a new tab, except same-page anchors (GFM footnotes); wide
     tables scroll inside the reply; a fenced block has its own copy button.
   ────────────────────────────────────────────── */

import {
  isValidElement,
  lazy,
  memo,
  Suspense,
  useCallback,
  useMemo,
  useRef,
  type ComponentPropsWithoutRef,
  type ReactNode,
} from "react";
import ReactMarkdown, { type Components, type Options } from "react-markdown";
import { remarkGfmParse as remarkGfm } from "./remark-gfm-parse";
import rehypeSanitize, { defaultSchema } from "rehype-sanitize";
import { useRichPlugins } from "./markdown-plugins";
import { useConversationText } from "../react/hooks";

type PluggableList = NonNullable<Options["rehypePlugins"]>;

import { CopyButton } from "./CopyButton";

export { CopyButton };

/** The language a fenced block names (`language-ts` on its `<code>`), if any. */
export function codeLanguage(children: ReactNode): string | null {
  if (!isValidElement<{ className?: unknown }>(children)) return null;
  const className = children.props.className;
  if (typeof className !== "string") return null;
  const match = /(?:^|\s)language-([\w+#.-]+)/.exec(className);
  return match ? match[1]!.toLowerCase() : null;
}

/** The text of a rendered node, highlight spans and all. */
function textOf(node: ReactNode): string {
  if (typeof node === "string" || typeof node === "number") return String(node);
  if (Array.isArray(node)) return node.map(textOf).join("");
  if (isValidElement<{ children?: ReactNode }>(node)) return textOf(node.props.children);
  return "";
}

/** The diagram, and Mermaid behind it: loaded the first time a reply holds one. */
const MermaidDiagram = lazy(() => import("./MermaidDiagram").then((m) => ({ default: m.MermaidDiagram })));

/** A fenced code block with its language and its own copy button. */
function CodeBlock({ node: _node, children, ...props }: ComponentPropsWithoutRef<"pre"> & { node?: unknown }) {
  const t = useConversationText();
  const preRef = useRef<HTMLPreElement>(null);
  const getText = useCallback(() => preRef.current?.textContent ?? "", []);
  const language = codeLanguage(children);
  const block = (
    <div className="code-block">
      {language && (
        <span className="code-block__lang" data-testid="code-language">
          {language}
        </span>
      )}
      <pre {...props} ref={preRef}>
        {children}
      </pre>
      <CopyButton getText={getText} label={t("conversation.copy.code")} className="code-block__copy" />
    </div>
  );
  if (language === "mermaid") {
    return (
      <Suspense fallback={block}>
        <MermaidDiagram source={textOf(children)} fallback={block} />
      </Suspense>
    );
  }
  return block;
}

/**
 * GitHub's default sanitize schema. It keeps `<img>` so that the component
 * override below can see it. rehype-raw runs in front of it only for a reply
 * that contains HTML, once its chunk has loaded; without HTML in the text it
 * has nothing to parse, so leaving it out changes nothing but the bundle.
 */
const BASE_REHYPE: PluggableList = [rehypeSanitize];
/** The prefix the default schema puts on every `id` (its `clobberPrefix`). */
const SANITIZED_ID_PREFIX = defaultSchema.clobberPrefix ?? "user-content-";
const REMARK_PLAIN: PluggableList = [remarkGfm];

interface MdastNode {
  type: string;
  value?: string;
  children?: MdastNode[];
}

/**
 * Raw HTML as the text it is (`escapeRawHtml`): every `html` node becomes a
 * `text` node, so `<conversationId>` in third-party notes reads as written
 * instead of vanishing as an unknown tag. Without it, raw HTML is either
 * sanitised and rendered (`enableRawHtml`) or dropped.
 */
function remarkHtmlAsText() {
  const visit = (node: MdastNode): void => {
    if (node.type === "html") node.type = "text";
    node.children?.forEach(visit);
  };
  return (tree: MdastNode) => visit(tree);
}

const REMARK_ESCAPED: PluggableList = [remarkGfm, remarkHtmlAsText];

/**
 * Whether a URL is protocol-relative (`//host`) the way a browser reads it: tab
 * and newline characters are dropped everywhere, leading whitespace and control
 * characters are skipped, and `\` counts as `/` (`/\host`, `\\host`).
 */
function isProtocolRelative(url: string | undefined): boolean {
  if (!url) return false;
  const cleaned = url
    .replace(/[\t\n\r]/g, "")
    // eslint-disable-next-line no-control-regex
    .replace(/^[\u0000-\u0020\u007f-\u00a0\u2000-\u200b\u3000\ufeff]+/, "");
  return /^[/\\]{2}/.test(cleaned);
}

/**
 * What a link's tooltip says: where it goes, then the title the text gave it.
 * The title alone could name a different place than the link opens.
 */
function linkTooltip(href: string, title: string | undefined): string {
  return title && title !== href ? `${href} (${title})` : href;
}

/**
 * Links open in a new tab. A plain link navigated the page itself away —
 * inside the widget's iframe that is the whole chat, and the conversation was
 * lost. Same-page anchors (`#…`, GFM footnote references) stay in the page.
 * `node` is react-markdown's AST node, not an attribute.
 */
function MarkdownLink({ node: _node, ...props }: ComponentPropsWithoutRef<"a"> & { node?: unknown }) {
  // A protocol-relative `//host/…` is an off-site link whose scheme the
  // sanitizer's allow-list never sees (it is a relative URL to it): show the
  // text, not a link.
  if (isProtocolRelative(props.href)) return <span>{props.children}</span>;
  if (props.href?.startsWith("#")) {
    // rehype-sanitize prefixes every id (clobber protection) but leaves hrefs
    // alone, so a GFM footnote's `#user-content-fn-1` pointed at nothing once
    // its target became `user-content-user-content-fn-1`. Point same-page
    // links at the ids the sanitizer actually produced.
    const fragment = props.href.slice(1);
    return <a {...props} href={fragment ? `#${SANITIZED_ID_PREFIX}${fragment}` : props.href} />;
  }
  const title = props.href && props.title ? linkTooltip(props.href, props.title) : props.title;
  return <a {...props} title={title} target="_blank" rel="noopener noreferrer" />;
}

/**
 * Every image node as a plain link instead of a live `<img>`: both a markdown
 * image and a raw `<img>` (the same hast node after sanitizing) would otherwise
 * be fetched the instant the reply renders — a zero-click beacon to an
 * arbitrary host. The URL stays visible and reachable; nothing is fetched until
 * a human clicks. rehype-sanitize still strips onerror, srcset and the rest.
 */
function MarkdownImage({ src, alt, title }: ComponentPropsWithoutRef<"img"> & { node?: unknown }) {
  const href = typeof src === "string" ? src : undefined;
  // An image that points at `//host` is not offered as a link either: only its
  // alt text (or "image") is shown, and the address is not.
  if (isProtocolRelative(href)) return <span>{(alt && alt.trim()) || "image"}</span>;
  const label = (alt && alt.trim()) || href || "image";
  if (!href) return <span style={{ fontStyle: "italic", opacity: 0.7 }}>{label}</span>;
  return (
    <a href={href} target="_blank" rel="noopener noreferrer" title={linkTooltip(href, title)} data-testid="markdown-image-link">
      {label}
    </a>
  );
}

/** Wide tables scroll inside the reply instead of widening the transcript. */
function ScrollableTable({ node: _node, ...props }: ComponentPropsWithoutRef<"table"> & { node?: unknown }) {
  return (
    <div className="table-scroll">
      <table {...props} />
    </div>
  );
}

const COMPONENTS: Components = {
  a: MarkdownLink,
  img: MarkdownImage,
  pre: CodeBlock,
  table: ScrollableTable,
};

export interface MarkdownContentProps {
  /** The markdown an agent wrote. */
  children: string;
  /** KaTeX for `$$…$$`. Default on. */
  enableMath?: boolean;
  /** highlight.js for fenced code. Default on. */
  enableCodeHighlight?: boolean;
  /**
   * Sanitised raw HTML. Default OFF: the HTML is dropped. A host passes the
   * agent's `conversationControls.rawHtml` (D9) — `Message` and the Manager and
   * Workforce chat do — so HTML renders only for an agent that enabled it.
   */
  enableRawHtml?: boolean;
  /**
   * Show raw HTML as text instead of rendering or dropping it — for
   * third-party text whose angle brackets are prose (release notes). Implies
   * `enableRawHtml={false}`.
   */
  escapeRawHtml?: boolean;
}

/** Render an agent's markdown under the one policy above. */
export const MarkdownContent = memo(function MarkdownContent({
  children,
  enableMath = true,
  enableCodeHighlight = true,
  enableRawHtml = false,
  escapeRawHtml = false,
}: MarkdownContentProps) {
  const rich = useRichPlugins(children, enableMath, enableCodeHighlight, enableRawHtml && !escapeRawHtml);
  // Sanitising runs FIRST, on the model's markup. KaTeX and highlight.js then
  // build their own markup from the sanitised text, so their classes and spans
  // are neither subject to nor stripped by the schema.
  const remark = useMemo<PluggableList>(
    () => {
      const base = escapeRawHtml ? REMARK_ESCAPED : REMARK_PLAIN;
      return rich.math ? [...base, rich.math.remarkMath] : base;
    },
    [rich.math, escapeRawHtml],
  );
  const rehype = useMemo<PluggableList>(() => {
    if (!rich.math && !rich.highlight && !rich.raw) return BASE_REHYPE;
    const plugins: PluggableList = rich.raw ? [rich.raw.rehypeRaw, ...BASE_REHYPE] : [...BASE_REHYPE];
    if (rich.math) plugins.push(rich.math.rehypeKatex);
    if (rich.highlight) plugins.push(rich.highlight.rehypeHighlight);
    return plugins;
  }, [rich.math, rich.highlight, rich.raw]);
  return (
    <ReactMarkdown remarkPlugins={remark} rehypePlugins={rehype} components={COMPONENTS}>
      {children}
    </ReactMarkdown>
  );
});
