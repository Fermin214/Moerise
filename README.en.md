# Moerise

Moerise 0.5.1 · A single-user, self-hosted note system built on local SQLite, with an embedded bilingual web UI and an offline-first native Android app.

[简体中文](README.md) · [Getting Started](docs/GETTING-STARTED.md) · [Operations](docs/OPERATIONS.md) · [API Documentation](docs/API-V1.md) · [Contributing](CONTRIBUTING.md)

## Features

- **Write and read on Web and Android**: The web app keeps an in-memory replica for paging, filtering, and reading, and lets you keep writing right after submitting a note. Android stores drafts and queued writes locally for offline capture and filtering, then syncs when back online. Both clients support Markdown, `#tags`, and attachments.
- **Full-text and semantic search**: Core runs keyword search on SQLite FTS5 with pre-tokenized Chinese text. Configuring an OpenAI-compatible or Alibaba Cloud Bailian embedding provider adds semantic search and hybrid ranking with Reciprocal Rank Fusion (RRF).
- **Daily Review**: Randomly samples older notes using a configurable minimum age and recent-repeat filter, generating a fixed daily plan distributed across scheduled time slots. No unread badges or streaks. Supports scheduled delivery to private QQ chats, Telegram, Feishu app chats, and Feishu group webhooks.
- **Walk**: Starts from a chosen or random note and steps through older notes via vector similarity and controlled random sampling, skipping notes already visited on the same path. Offline, Android samples randomly from local unarchived notes.
- **Optional Stargazing**: Projects note embeddings into 2D clusters with balanced UMAP, topic naming, pan/zoom, fullscreen, and click-to-read. Incremental updates keep unchanged notes in place. A separate Python service computes layouts in the background while clients read published snapshots; see the [Stargazing guide](docs/STARGAZING.md).
- **Private chat bot capture**: Send notes directly to a QQ, Telegram, or Feishu app bot, and query the day's review in private chat.
- **Read-only REST and scoped MCP**: `/api/ext/v1` offers read-only queries, while `/mcp` provides search and topic exploration plus separately scoped tools to create, organize, and edit notes. Create or revoke tokens, inspect AI changes, and roll them back in either client; see the [Moerise Skill](skills/moerise/SKILL.md).
- **Dual local SQLite storage**: `state.sqlite3` holds note bodies, attachment metadata, account state, settings, and review plans, with attachment files stored alongside it. After each commit, Core refreshes the rebuildable index in `index.sqlite3`.

Writing, reading, keyword search, and daily reviews work without external models. Semantic search, online semantic Walk, and Stargazing require an embedding provider; when enabled, Core sends the relevant note text to the service you configure.

## Architecture

```mermaid
flowchart LR
    Web["Web browser"] -->|"Embedded pages / same-origin session API"| Core["Moerise Core"]
    Android["Android app"] -->|"HTTPS / session API and delta sync"| Core
    Clients["External REST / MCP clients"] -->|"Scoped bearer token"| Core
    Bots["QQ / Telegram / Feishu bots"] <-->|"Private note capture and review"| Core

    Core --> State["state.sqlite3 (authoritative notes and app state)"]
    Core --> Attachments["Attachment directory"]
    Core --> Index["index.sqlite3 (rebuildable index)"]
    Core -.-> Layout["Private Python layout service (optional)"]
    Core -.-> Embedding["Embedding service (optional)"]
```

## Quick start

From the repository root, copy the environment template, generate separate keys for cursor signing and state encryption, add them to `.env`, and start Core:

```bash
cp .env.example .env
openssl rand -hex 32     # MOERISE_CURSOR_SECRET
openssl rand -base64 32  # MOERISE_STATE_ENCRYPTION_KEY
docker compose up -d --build moerise
```

Open `http://localhost:3000`, claim the instance using `MOERISE_SETUP_TOKEN` (or the generated token in `/data/state/.setup-token`), and set your local username and password. You can also stop Core and [create an account with Compose](docs/OPERATIONS.md#1-部署与账号). Android uses the same account; for remote access, put Core behind HTTPS and set `MOERISE_PUBLIC_ORIGIN` to the origin users visit.

Use **Settings → General → Sync and data** to export a ZIP, preview and import archives, or restore and permanently delete notes in Trash. Existing Memos instances can import historical data one-way by following the [migration guide](docs/OPERATIONS.md#五从-memos-迁移与回退).

## Documentation

Full index: [Documentation Index](docs/README.md) (detailed guides are written in Simplified Chinese).

| Area | Document | Summary |
| --- | --- | --- |
| **Setup & Operations** | [Getting Started](docs/GETTING-STARTED.md) | Installation, instance setup, and first sign-in |
| | [Operations](docs/OPERATIONS.md) | Configuration, resource profiles, backup, restore, and rollback |
| | [Android Install](docs/android/INSTALL.md) | APK verification, installation, and in-place updates |
| **Features** | [Web Interface](docs/WEB.md) | Interface behavior, language selection, Stargazing, and local builds |
| | [Stargazing](docs/STARGAZING.md) | Balanced UMAP, topic naming, incremental snapshots, and layout service |
| | [Daily Review](docs/DAILY-REVIEW.md) | Sampling rules, daily plans, and time slots |
| | [Notifications](docs/NOTIFICATIONS.md) | Scheduling, delivery records, retries, and bot channels |
| | [Feishu](docs/FEISHU.md) | Private app chats and group webhooks |
| | [QQ](docs/QQ.md) | Private note capture and reviews |
| | [Telegram](docs/TELEGRAM.md) | Private note capture and scheduled reviews |
| | [Embeddings](docs/EMBEDDING.md) | Embedding protocols, chunking, and index generations |
| | [Search & Walk](docs/SEARCH.md) | FTS5 tokenization, vector search, RRF, and random walks |
| | [System Settings](docs/SETTINGS.md) | Configuration layers, encrypted credentials, and versioned updates |
| | [Privacy & Telemetry](docs/PRIVACY.md) | Optional counters, retention, and how to turn sharing off |
| **Architecture & Development** | [Product Architecture](docs/PRODUCT-ARCHITECTURE.md) | Components, data flow, and permissions |
| | [Codebase Guide](docs/CODEBASE.md) | Source map and change checklists |
| | [System Design](docs/DESIGN.md) | Embedded web design, communication, and frontend modules |
| | [API v1](docs/API-V1.md) | Client `/api/app/v1`, read-only `/api/ext/v1`, and scoped `/mcp` |
| | [Development Guide](docs/DEVELOPMENT.md) | Local tooling, tests, and releases |
| | [Android Development](docs/ANDROID.md) | Project structure, toolchain, performance, and releases |
| | [Scripts](scripts/README.md) | Acceptance checks, benchmarks, and quality evaluation |
| | [Roadmap](docs/ROADMAP.md) | Delivered features and future plans |

## License

Licensed under the [MIT License](LICENSE). Reused Memos styles and assets retain their [upstream license](web/MEMOS-LICENSE).
