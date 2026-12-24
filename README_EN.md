# AgentHub

[![CI](https://github.com/yinmakes/agenthub/actions/workflows/ci.yml/badge.svg)](https://github.com/yinmakes/agenthub/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/yinmakes/agenthub?include_prereleases)](https://github.com/yinmakes/agenthub/releases)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](pom.xml)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F.svg)](pom.xml)

[简体中文](README.md) | English

AgentHub is a standalone Java agent workbench built with **Java 21**, **Spring Boot 3.5**, **AgentScope Java 2.0.5**, and a zero-build vanilla HTML/CSS/ES Modules frontend. It focuses on **live model-driven orchestration, read-only data Q&A, multi-agent delegation, full observable tracing, and deterministic regression evaluations**.

---

## Screenshots

> Captured at `1440×900` against a live local instance running in offline demo mode.

| Multi-Turn Chat & Native SVG Charts (`#/chat`) | Parent-Child Runs & Full Trace (`#/runs`) |
| --- | --- |
| ![Chat and native SVG chart](docs/images/chat-multi-agent.png) | ![Run detail and trace](docs/images/run-trace.png) |

| Agent & Sub-Agent Delegation Config (`#/agents`) | Deterministic Eval Regression (`#/evals`) |
| --- | --- |
| ![Agent configuration](docs/images/agents-config.png) | ![Eval regression report](docs/images/evals-regression.png) |

---

## Key Capabilities

- **Multi-Turn Chat with True SSE Streaming**
  - Dual-pane chat workbench (`#/chat`) with conversation management (create, switch, confirmed delete) and a collapsible main sidebar.
  - Real token-by-token streaming for both OpenAI-compatible (`stream: true` + `stream_options.include_usage`) and DashScope models, with chunked `tool_calls` aggregation, trailing token usage capture, and fallback compatibility.
  - Automatically carries the last **6 turns / ≤8000 characters** of successful history, supports live cancellation (**Stop**), and renders zero-dependency **CSP-safe native SVG charts** (bar, line, pie) alongside collapsible execution traces.
- **Multi-Agent Dynamic Delegation (`Agent-as-a-Tool`)**
  - Attach any configured agent as a domain specialist via `subAgentIds`. At runtime, `DelegateTool` (`delegate_<id>`, 120s independent timeout, `boundedElastic` concurrency) lets the coordinator dispatch single, sequential, or parallel specialists dynamically.
  - **Model Tiering**: Each specialist strictly uses its own bound model (e.g., strong coordinator model + lightweight specialist models).
  - **Safety Guards**: Creation/update validation enforces existence, disallows self-references, performs **DFS DAG cycle detection**, and protects referenced specialists from deletion. Runtime guards enforce max depth `2`, max `6` delegations per run, shared remaining timeout, and **cascading parent-to-child cancellation**.
  - **Parent-Child `Run` Tree**: Top-level runs hide child runs from the main list and display each specialist's full trace, model, latency, and token usage inside the parent run detail and chat reply.
- **Model Management & Per-Agent Binding**
  - Store multiple **OpenAI-compatible** (vLLM / Ollama / private gateways) and **DashScope** model profiles, switch the global default model persistently, bind a specific model per agent, and block deletion of models still in use.
- **Unified External Capabilities & Encrypted Credentials**
  - Connect **HTTP APIs**, **read-only JDBC data sources**, and **Streamable HTTP MCP** servers with online connectivity tests and MCP tool discovery (`POST /api/capabilities/mcp-tools`).
  - External JDBC data sources are managed by **HikariCP pools** (cached by connection digest, idle eviction, recycled on edit/delete, graceful shutdown) and protected by read-only database accounts, read-only transactions, and `SqlGuard`.
  - Model API keys and HTTP/JDBC/MCP secrets are stored encrypted with **AES-256-GCM (`SecretVault`)** or referenced by environment variable name; plaintext secrets are never returned to the UI, API responses, logs, or snapshots.
- **Skill Packs & Built-In Utility Tools**
  - Create, edit, ZIP-import, dry-run draft skills (`SKILL.md` + `queries/`), and publish immutable releases with automatic reference checks before deletion.
  - Pure in-memory built-in utility tools (`util_*`): `datetime` (current time & date ranges), `calculator` (`BigDecimal` arithmetic & grouped stats), and `export` (Markdown/CSV tables & `chart` blocks with one-click CSV download).
- **Full Trace, Deterministic Evals, RBAC & Open API**
  - Every chat turn and task produces a standard `Run` persisted across `runs` / `run_snapshots` / `run_events` with model decisions, tool inputs/outputs, latency, and token totals.
  - Built-in deterministic evaluation suites (`eval_runs` / `eval_case_results`) support one-click run-to-case conversion, draft regression runs, and baseline comparisons.
  - Optional `ADMIN` / `BUILDER` / `VIEWER` RBAC, `HttpOnly; SameSite=Lax` sessions, audit logs, per-user chat isolation, and resource ownership/visibility (`PRIVATE` / `SHARED` / `RESTRICTED`).
  - **Open API Key Access (`/api/v1/**`)**: Create agent-scoped API keys in `#/api-keys` (stored as SHA-256 hashes only; plaintext shown once). Supports `Authorization: Bearer ahk_...` or `X-API-Key` for `GET /api/v1/agents`, `GET /api/v1/models`, `POST /api/v1/agents/{id}/invoke`, `POST /api/v1/chat/completions` (sync & SSE streaming), and `GET /api/v1/runs/{id}`. Effective access is the intersection of key scope and owner permissions.
  - **Demo Switch**: Set `AGENTHUB_DEMO_ENABLED=false` to disable demo data seeding and `/api/demo/report`.

---

## Quick Start

Prerequisites: **JDK 21** and **Maven 3.9+** (or Docker).

### Option 1: Start from Source

```bash
# Linux / macOS
./start.sh
```

```powershell
# Windows PowerShell
.\start.ps1
```

The start scripts locate Java/Maven from `PATH` / `JAVA_HOME` / `MAVEN_HOME` (set `AGENTHUB_MAVEN_ARGS` for custom Maven options). Open <http://127.0.0.1:18180> once started. If `deploy/application-local.yml` exists, it is loaded automatically (see [deploy/application-local.example.yml](deploy/application-local.example.yml)).

### Option 2: Docker Compose

```bash
docker compose up --build
```

### Option 3: Prebuilt Image (GHCR) or Release JAR

Once published via GitHub Releases, pull the multi-arch container image (`linux/amd64`, `linux/arm64`):

```bash
docker run --rm -p 127.0.0.1:18180:18180 -v ./data:/app/data ghcr.io/yinmakes/agenthub:latest
```

Or download `agenthub-server-<version>.jar` from [GitHub Releases](https://github.com/yinmakes/agenthub/releases) (requires JDK 21):

```bash
java -jar agenthub-server-0.1.0.jar
```

By default, AgentHub uses embedded H2 (`data/catalog.mv.db`) and cleans up temporary run workspaces under `data/workspaces/`. **Flyway** automatically applies `deploy/db/migration/V001__catalog.sql` through `V008__api_keys.sql` on startup (`baseline-on-migrate` enabled).

For **PostgreSQL**, set `AGENTHUB_DB_URL`, `AGENTHUB_DB_USER`, and `AGENTHUB_DB_PASSWORD` (see [docker-compose.yml](docker-compose.yml)).

---

## Walkthrough

> Note: On first start (when `AGENTHUB_DEMO_ENABLED=true`), `DemoCatalog` seeds sample agents, skills, capabilities, and an eval suite for evaluation and walkthrough purposes.

1. **Chat (`#/chat`)**: Select **综合运营总控助手** and click a suggested prompt to observe multi-agent delegation, streaming output, and native SVG chart rendering.
2. **Runs (`#/runs`)**: Review top-level runs, open details to inspect every model decision, tool payload, latency, token summary, and delegated specialist run tree, or cancel / convert a run into an eval case.
3. **Models**: Click **模型** at the bottom-left corner to save multiple OpenAI-compatible or DashScope model configurations (encrypted or env-var backed) and switch the global default.
4. **Agents (`#/agents`)**: Configure system instructions, routing descriptions, bound skill releases, capabilities, built-in tools, per-agent models, and delegated specialists (`subAgentIds`).
5. **Skills, Capabilities & Evals**: Edit `SKILL.md` and `queries/*.sql`, import ZIP skill packs, register HTTP/JDBC/MCP capabilities, and run deterministic regression suites under **评测**.

---

## Configuration

| Area | Environment Variables | Notes |
| --- | --- | --- |
| Database | `AGENTHUB_DB_URL`, `AGENTHUB_DB_USER`, `AGENTHUB_DB_PASSWORD` | Defaults to local H2 `data/catalog.mv.db`; set for PostgreSQL (`V001`–`V008` via Flyway) |
| OpenAI-compatible Model | `AGENTHUB_MODEL_BASE_URL` (empty), `AGENTHUB_MODEL` (`qwen-27b`), `AGENTHUB_MODEL_COMPLETIONS_PATH` (`/v1/chat/completions`), `AGENTHUB_MODEL_API_KEY` (empty) | Takes priority over DashScope; enables SSE streaming, token accounting, and AI skill drafting. Falls back to offline demo mode when unset |
| DashScope Model | `DASHSCOPE_API_KEY`, `AGENTHUB_MODEL` | Enables DashScope streaming and AI skill drafting |
| HTTP Capability | `AGENTHUB_HTTP_ORIGIN`, optional `AGENTHUB_HTTP_TOKEN` | Per-capability URL/method/auth/headers/body templates supported; `{{param}}` maps to tool arguments |
| JDBC Data Source | `AGENTHUB_QUERY_JDBC_URL`, `AGENTHUB_QUERY_JDBC_USER`, `AGENTHUB_QUERY_JDBC_PASSWORD`, `AGENTHUB_QUERY_ADHOC` (`false`), `AGENTHUB_QUERY_POOL_MAX_SIZE` (`6`), `AGENTHUB_QUERY_POOL_MAX_COUNT` (`16`) | Pooled via HikariCP with read-only transactions and optional ad-hoc SQL |
| MCP Capability | `AGENTHUB_MCP_ENDPOINT`, optional `AGENTHUB_MCP_TOKEN` | Streamable HTTP transport with per-capability endpoint/token and live tool discovery |
| Encryption Master Key | `AGENTHUB_SECRET_KEY` (optional) | AES-256-GCM key for stored secrets; auto-generated at `data/workspaces/.secret.key` if omitted |
| Auth & Audit | `AGENTHUB_AUTH_ENABLED` (`false`), `AGENTHUB_ADMIN_USER`, `AGENTHUB_ADMIN_PASSWORD` (≥8 chars), `AGENTHUB_SESSION_HOURS` (`24`), `AGENTHUB_LOGIN_MAX_ATTEMPTS` (`5`), `AGENTHUB_LOGIN_WINDOW_MINUTES` (`15`), `AGENTHUB_LOGIN_LOCK_MINUTES` (`15`), `AGENTHUB_ALLOWED_ORIGINS` | Enables multi-user login, RBAC, password change (`POST /api/auth/password`), rate limiting (429), session cleanup, and audit logs |
| Demo Data | `AGENTHUB_DEMO_ENABLED` (`true`) | Set to `false` in production to disable `DemoCatalog` seeding and `/api/demo/report` |
| Outbound & JDBC Guard | `AGENTHUB_BLOCK_PRIVATE_NETWORK` (`false`), `AGENTHUB_ALLOWED_OUTBOUND_HOSTS` (empty), `AGENTHUB_ALLOW_H2_EXTERNAL` (`true`), `AGENTHUB_FORWARD_HEADERS_STRATEGY` (`none`) | Unconditionally blocks cloud metadata / link-local addresses for HTTP/MCP and dangerous JDBC params (`INIT`, `RUNSCRIPT`, `socketFactory`, `autoDeserialize`, etc.). Set `native` behind a reverse proxy |
| Execution Pool | `AGENTHUB_EXECUTION_CORE_POOL_SIZE` (`2`), `AGENTHUB_EXECUTION_MAX_POOL_SIZE` (`2`), `AGENTHUB_EXECUTION_QUEUE_CAPACITY` (`8`) | Controls in-process concurrency and queue capacity (returns HTTP 429 when full) |
| Docker Sandbox | `AGENTHUB_DOCKER_SANDBOX_ENABLED` (`false`), `AGENTHUB_DOCKER_SANDBOX_IMAGE` (`python:3.12-slim`), `AGENTHUB_DOCKER_SANDBOX_NETWORK` (`none`), `AGENTHUB_DOCKER_SANDBOX_MEMORY_MB` (`512`), `AGENTHUB_DOCKER_SANDBOX_CPUS` (`1`), `AGENTHUB_DOCKER_SANDBOX_WORKSPACE_ROOT` (`/workspace`), `AGENTHUB_DOCKER_SANDBOX_ARGS` (`--pids-limit=128,--security-opt=no-new-privileges`) | Enables optional per-agent Docker sandboxing for skill scripts (`scripts/*.py`); isolated network, resource limits, and ephemeral containers |

---

## Declarative SQL Queries in Skill Packs

Databases are registered as capability connections; queries live inside skill packs under `queries/queries.yaml` and matching `.sql` files (single `SELECT` / `WITH` using `:param` named parameters):

```yaml
queries:
  report_by_name:
    description: Fuzzy-search report definitions by name
    params:
      keyword:
        description: Report name keyword
        pattern: '[\p{L}\p{N}_-]{1,64}'
        type: text        # text | integer | number | date
```

```sql
SELECT id, report_name, report_type
FROM report_catalog
WHERE report_name LIKE '%' || :keyword || '%'
ORDER BY id
LIMIT 20
```

Draft saves and releases validate parameter consistency, `SqlGuard` read-only rules, and tool name collisions.

To run scripts such as `scripts/main.py` inside a Docker sandbox:
1. Ensure Docker Daemon is running and pull the base image (`docker pull python:3.12-slim` or a custom image).
2. Start AgentHub with `AGENTHUB_DOCKER_SANDBOX_ENABLED=true`.
3. Enable **代码执行沙箱（Docker）** on the agent editor page.

---

## Architecture & Modules

| Module | Responsibility |
| --- | --- |
| `agenthub-server` | Spring Boot API, business rules, persistence, scheduling, auth, open API, HikariCP/HTTP/MCP connections, `SecretVault`, and Flyway migrations (`agent`, `plugin`, `skill`, `execution`, `eval`, `security`, `credential`, `storage`, `config`). |
| `agenthub-runtime` | Standalone single-run execution engine: `api` (zero Spring/AgentScope deps), `agentscope` (Harness, OpenAI/DashScope SSE streaming, `TraceSanitizer`, offline demo model), `skill`, `source`, `policy`, and `tool` (`ReadOnlyTool`, `DelegateTool`, `builtin`, `query`/`http`/`jdbc`/`mcp`). |
| `agenthub-web` | Zero-build, zero-external-dependency vanilla HTML/CSS/ES Modules frontend packaged inside the server JAR. |
| `deploy` | Local config template ([application-local.example.yml](deploy/application-local.example.yml)), startup scripts, and Flyway SQL migrations `V001`–`V008`. |

Dependency direction is strictly `Server → Runtime`, enforced by `ArchitectureTest` (`jdeps`). See [ARCHITECTURE.md](ARCHITECTURE.md) and [AGENTS.md](AGENTS.md) for details.

---

## Build & Verify

```bash
mvn clean verify
```

Runs the full unit, contract, and architecture test suite (SSE streaming, multi-turn chat, multi-agent delegation & model tiering, Flyway `V001`–`V008`, HikariCP pooling, `SecretVault`, `OutboundGuard`, built-in tools, SVG charts, Eval regression, and RBAC isolation). Health endpoint: `GET /api/health`.

---

## Open Source & Security

- **License**: [Apache License 2.0](LICENSE)
- **Changelog**: [CHANGELOG.md](CHANGELOG.md)
- **Security Policy**: [SECURITY.md](SECURITY.md)
- **Contributing Guide**: [CONTRIBUTING.md](CONTRIBUTING.md)
