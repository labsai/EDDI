# Table of contents

- [E.D.D.I Documentation](README.md)

## Getting Started

- [Getting Started](getting-started.md)
- [Developer Quickstart Guide](developer-quickstart.md)
- [Agent Manager Dashboard](agent-manager-gui.md)
- [Creating your first Agent](creating-your-first-agent/README.md)
- [Putting It All Together](putting-it-all-together.md)
- [Import/Export an Agent](import-export-an-agent.md)
- [Troubleshooting](troubleshooting.md)

## Architecture & Concepts

- [Architecture Overview](architecture.md)
- [Project Philosophy](project-philosophy.md)
- [ADR 0001 — Organizations](adr/0001-organizations.md)
- [Conversation Memory & State Management](conversation-memory.md)
- [Memory Policy (Commit Flags)](memory-policy.md)
- [Properties](properties.md)
- [Persistent User Memory](user-memory.md)
- [Extensions](extensions.md)

## Agent Configuration

- [Agent Config Authoring — Rules and Pitfalls](agent-config-authoring.md)
- [Behavior Rules](behavior-rules.md)
- [HTTP Calls / API Calls](httpcalls.md)
- [LLM Integration](langchain.md)
  - [LLM Parameters Reference](llm-parameters.md)
  - [Input and Output Guardrails](guardrails.md)
  - [Tool-Call Guardrails](tool-call-guardrails.md)
- [RAG (Retrieval-Augmented Generation)](rag.md)
- [Model Cascade](model-cascade.md)
  - [Model Pricing and Cost Accounting](model-pricing.md)
- [LLM Turn Resilience](llm-resilience.md)
- [Prompt Snippets](prompt-snippets-guide.md)
- [Output Configuration](output-configuration.md)
- [Output Templating](output-templating.md)
- [Semantic Parser](semantic-parser.md)
- [Passing Context Information](passing-context-information.md)
- [Multimodal Attachments](attachments-guide.md)
- [Document Handover — Chapters of a PDF](document-handover.md)

## Conversations & Orchestration

- [Conversations](conversations.md)
- [REST API Reference — Conversations & Streaming](rest-api-reference.md)
- [Group Conversations](group-conversations.md)
  - [Group Human Decisions: Tie-Breaks and Tasks](group-human-decisions.md)
  - [Group Convergence Judge: SERVICE](group-service-judge.md)
  - [Group Approved-Result Actions](group-approved-result-actions.md)
  - [Cross-Team Handoff](team-handoff.md)
  - [Team Learning Loop](team-learning-loop.md)
- [Human-in-the-Loop (HITL)](hitl.md)
  - [HITL Review & Audit](hitl-review-and-audit.md)
  - [HITL Oversight — Analytics, Sampled Audit, Earned Autonomy](hitl-oversight.md)
  - [HITL Approval Card Context](hitl-approval-context.md)
- [Long Jobs — the Conversation as the Job Log](long-jobs.md)
- [User Events — the Per-User Event Stream](user-events.md)
- [Conversation Ratings](conversation-ratings.md)
- [Alerts](alerts.md)
- [Agent Health](agent-health.md)
- [Managed Agents](managed-agents.md)
- [Scheduled Execution & Heartbeats](scheduling.md)
- [Capability Matching](capability-match-guide.md)
- [Deployment Management of Agents](deployment-management-of-agents.md)
- [Agent Testing — Golden Conversations](agent-testing.md)
- [Agent Sync (Live & ZIP)](agent-sync-guide.md)

## Protocols & Integration

- [MCP Server](mcp-server.md)
- [MCP Client](mcp-client.md)
- [A2A Protocol](a2a-protocol.md)
- [Connections](connections.md)
  - [Google Workspace — Gmail & Drive Tools](google-workspace.md)
  - [OneDrive — Files as Conversation Tools](onedrive-tools.md)
- [Slack Integration](slack-integration.md)
- [Webhook Triggers (CloudEvents)](webhook-triggers.md)
- [Email Integration](email-integration.md)
  - [Email Providers](email-providers.md)
- [Microsoft 365 Setup (Entra ID)](microsoft-365.md)
- [Microsoft Teams Integration](teams-integration.md)
- [OpenAI-Compatible API (Open WebUI)](open-webui-integration.md)
- [Embedding the Chat UI](chat-ui-embedding.md)
- [Workforce for End Users](workforce-guide.md)

## Security & Compliance

- [Security](security.md)
- [Cryptography & Post-Quantum Readiness](cryptography.md)
  - [Agent Signing Keys](agent-signing.md)
- [Workspaces (per-user isolation & sharing)](workspaces.md)
- [Multi-Org Security — Threat Model (draft)](multi-org-security.md)
- [End-User Catalog](catalog.md)
- [Secrets Vault](secrets-vault.md)
- [Global Variables](global-variables.md)
- [Audit Ledger](audit-ledger.md)
- [Configuration Change History](config-change-history.md)
- [Tenant Quotas](tenant-quotas.md)
  - [Team Budgets](team-budgets.md)
  - [Spend-Control Changes](spend-control-changes.md)
  - [Agent Operations Tools](agent-ops-tools.md)
- [GDPR / CCPA Compliance](gdpr-compliance.md)
- [HIPAA Compliance](hipaa-compliance.md)
- [Business Associate Agreement (BAA) Template](templates/baa-template.md)
- [EU AI Act Compliance](eu-ai-act-compliance.md)
- [Compliance Data Flow](compliance-data-flow.md)
- [Incident Response Plan](incident-response.md)
- [Security Review](security-review.md)
- [Privacy & Data Processing](../PRIVACY.md)

## Deployment & Infrastructure

- [Configuration Reference](configuration-reference.md)
- [White-Labeling](white-labeling.md)
- [Upgrading from EDDI 5.x](upgrading-from-5x.md)
- [Upgrading from EDDI 6.4](upgrading-from-6.4.md)
- [Upgrading from EDDI 6.5](upgrading-from-6.5.md)
- [Docker](docker.md)
- [Kubernetes](kubernetes.md)
- [Clustering (NATS)](clustering.md)
- [RedHat OpenShift](redhat-openshift.md)
- [Setting Up EDDI on AWS with MongoDB Atlas](setup-eddi-on-aws-with-mongodb-atlas.md)
- [Release & Versioning Strategy](release-versioning.md)
- [Release Signing & Verification](release-signing.md)
- [Release Notes](release-notes.md)
  - [Release Notes — 6.0.2](release-notes-6.0.2.md)
- [Metrics & Monitoring](metrics.md)
- [Monitoring & Tracing Guide](monitoring/monitoring-guide.md)
- [Log Administration](log-administration.md)
- [Coordinator & Dead Letters](coordinator-admin.md)

## Reference

- [Agent Sync Architecture](agent-sync-architecture.md)
- [Code Review Standards](code-review-standards.md)
- [Build Reproducibility](build-reproducibility.md)
- [Changelog](changelog.md)
  - [November 2026](changelog/2026-11.md)
  - [October 2026](changelog/2026-10.md)
  - [September 2026](changelog/2026-09.md)
  - [August 2026](changelog/2026-08.md)
  - [July 2026](changelog/2026-07.md)
  - [June 2026](changelog/2026-06.md)
  - [May 2026](changelog/2026-05.md)
  - [April 2026](changelog/2026-04.md)
  - [March 2026](changelog/2026-03.md)
  - [Pending entries](changelog.d/README.md)
- [FAQs](how-to....md)

## Archive

Historical material, kept for provenance. Nothing here describes current behaviour.

- [v6.0 Development Snapshot (archived)](archive/handoff-v6.0-snapshot.md)
