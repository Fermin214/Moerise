# Moerise

Moerise 0.5.1 · A single-user, self-hosted personal note system.

[简体中文](README.md) · [Getting Started](docs/GETTING-STARTED.md) · [Operations](docs/OPERATIONS.md) · [API Documentation](docs/API-V1.md) · [Contributing](CONTRIBUTING.md)

Moerise stores notes, tags, and attachments locally and provides an embedded bilingual Web UI, a native Android app, hybrid full-text and semantic search, plus Review, Walk, and optional Stargazing. Private QQ, Telegram, and Feishu bots also support quick note capture and scheduled review delivery.

Core commits each note write to the local database and refreshes its search index before responding.

## Features

- **Web & Android Clients**: Web uses an in-memory note replica for paging, filtering, and reading, and lets you keep writing while saves complete. The native Android app supports offline capture, filtering, and draft recovery. Both clients support Markdown, `#tags`, and attachments.
- **Full-Text & Semantic Search**: SQLite FTS5 with Chinese bigram segmentation for keyword filtering; optional OpenAI-compatible or Alibaba Bailian embeddings for semantic search and Reciprocal Rank Fusion (RRF) hybrid ranking.
- **Walk**: Start from any note or a random seed and step through semantically related notes with per-walk deduplication.
- **Stargazing**: Balanced UMAP projects note embeddings into 2D clusters with incremental updates (unchanged notes keep their positions), topic naming, pan/zoom, fullscreen, and click-to-read. A private Python service computes snapshots in the background; see the [Stargazing guide](docs/STARGAZING.md).
- **Daily Review**: Randomly picks older notes using configurable maturity delay and recent-repeat filters into a fixed daily plan split across scheduled time slots. No unread badges or streaks. Optional delivery to a private QQ bot, Telegram, a Feishu app, or a Feishu group webhook.
- **Read-only REST and scoped MCP**: `/api/ext/v1` stays read-only. `/mcp` supports search and research tools, with separate permissions for creating, organizing, and editing notes. Create or revoke tokens and roll back AI changes in Web or Android. See the [Moerise Skill](skills/moerise/SKILL.md).
- **Single-author storage**: `state.sqlite3` and the attachments directory hold notes, accounts, settings, and reviews. Core rebuilds `index.sqlite3` from that state.

Basic writing, reading, keyword search, and daily reviews work without external models. Semantic search, Walk, and Stargazing require an embedding provider. When embeddings are enabled, relevant note text is sent to the model provider you configure.

## Architecture

```mermaid
flowchart LR
    Web["Web Browser"] -->|"Embedded Web / Same-Origin Cookie API"| Core["Moerise Core"]
    Android["Android App"] -->|"HTTPS / Cookie API + Delta Sync"| Core
    Agent["External Agent / MCP Client"] -->|"Scoped Bearer Token"| Core
    Bots["QQ / Telegram / Feishu Bots"] <-->|"Private Capture & Review Delivery"| Core

    Core --> State["state.sqlite3 (Application State)"]
    Core --> Index["index.sqlite3 (Rebuildable Index)"]
    Core -->|"Vectors / Background Layout"| Layout["Private Python Layout Service"]
    Core -.-> Embedding["Embedding Provider (Optional)"]
```

## Quick start

Copy the environment template and set independent keys for cursor signing and encrypted settings.

```bash
cp .env.example .env
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
docker compose up -d --build moerise
```

Open `http://localhost:3000` and claim the instance using `MOERISE_SETUP_TOKEN` or the token in `/data/state/.setup-token`. Set your local username and password. Android uses the same account. Remote access requires HTTPS and a matching `MOERISE_PUBLIC_ORIGIN`.

Use **Settings → General → Sync and data** to import or export ZIP files and manage Trash. See the [Operations Guide](docs/OPERATIONS.md) for backups, account commands, and migration from Memos.

## Documentation

Full index: [Documentation Index](docs/README.md) (detailed guides are written in Simplified Chinese).

| Area | Document | Summary |
| --- | --- | --- |
| **Setup & Operations** | [Getting Started](docs/GETTING-STARTED.md) | First-time setup, account binding, and upgrades |
| | [Operations](docs/OPERATIONS.md) | Configuration, resource profiles, backups, and rollback |
| | [Android Install](docs/android/INSTALL.md) | APK verification, installation, and in-place upgrades |
| **Features** | [Web Interface](docs/WEB.md) | UI behavior, bilingual support, Stargazing, and local builds |
| | [Stargazing](docs/STARGAZING.md) | Balanced UMAP, topic naming, incremental snapshots, and layout service |
| | [Daily Review](docs/DAILY-REVIEW.md) | Sampling rules, daily plans, and slot allocation |
| | [Notifications](docs/NOTIFICATIONS.md) | Review scheduling, delivery retries, and bot channels |
| | [Feishu](docs/FEISHU.md) | Feishu app private capture and group webhook delivery |
| | [QQ](docs/QQ.md) | Private QQ bot note capture and reviews |
| | [Telegram](docs/TELEGRAM.md) | Telegram private capture and scheduled review delivery |
| | [Embeddings](docs/EMBEDDING.md) | Vector providers (OpenAI / Bailian), chunking, and generations |
| | [Search & Walk](docs/SEARCH.md) | FTS5 search, cosine similarity, RRF ranking, and random walk |
| | [System Settings](docs/SETTINGS.md) | Layered config, encrypted secrets, and versioned updates |
| | [Privacy & Telemetry](docs/PRIVACY.md) | Optional usage/error counters, retention, and opt-out |
| **Architecture & Dev** | [Product Architecture](docs/PRODUCT-ARCHITECTURE.md) | Components, dual-database split, and security boundaries |
| | [Codebase Guide](docs/CODEBASE.md) | Source map and change checklists |
| | [System Design](docs/DESIGN.md) | Embedded Web design and frontend modules |
| | [API v1](docs/API-V1.md) | Client `/api/app/v1`, read-only `/api/ext/v1`, and `/mcp` |
| | [Development Guide](docs/DEVELOPMENT.md) | Local tooling, test suites, and release workflow |
| | [Android Development](docs/ANDROID.md) | Android modules, toolchain, benchmarks, and releases |
| | [Scripts](scripts/README.md) | Acceptance, benchmark, and evaluation scripts |
| | [Roadmap](docs/ROADMAP.md) | Delivered milestones and future plans |

## License

Licensed under the [MIT License](LICENSE). Reused Memos styles and assets retain their [upstream license](web/MEMOS-LICENSE).
