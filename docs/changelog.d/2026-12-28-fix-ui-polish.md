## 🐛 fix(ui): polish findings of the 6.8.0 UI review (2026-12-28)

**Repo:** EDDI (`fix/ui-polish`)

### What changed and why

- **Chat widget:** a wide markdown table scrolls instead of breaking words
  mid-word; the small KaTeX font is shipped as a file, because the CSP
  (`font-src 'self'`) refused the inlined `data:` URL; "Try again" after a failed
  start sits under the notice instead of in an empty banner; an empty streaming
  reply no longer shows a second bubble beside the typing indicator; the demo
  intro's formula uses `$$…$$`, the only math syntax the renderer reads.
