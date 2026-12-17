## MCP failure redaction keeps going past an apostrophe in a URL (2026-12-16)

**Repo / branch:** EDDI, `fix/review-followups-engine-llm`

**What changed:** `McpToolProviderManager.URL_IN_TEXT` no longer stops at `'`. A URL such as `https://host/o'hare/mcp?access_token=...` in a transport error message ended its match at the apostrophe, so the credential in the query string reached the log and the model unredacted. A single-quoted URL now carries its closing quote and any text up to the next whitespace into the redacted span, so the redaction errs towards hiding more. Test: `McpToolProviderManagerRedactionTest#apostropheInPathKeepsRedacting`.
