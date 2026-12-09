## Agent Health 6/N conforms to the repo-wide guards (2026-12-09)

Branch `feat/agent-health-h4`. The shared report endpoint is `@OrgBound`, like the other anonymous-reachable endpoints. `update_agent_health_profile` is `@McpAudited` (the class gains `@McpAuditBinding`) and the two read tools are classified read-only. A malformed profile no longer echoes parser text to the MCP caller. `GET /agents/{agentId}/health/profile` has its own operationId `readAgentHealthProfile` (it collided with `readProfile`). The `health:` alert dedupe prefix is classified as not a principal.
