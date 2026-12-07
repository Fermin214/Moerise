# Moerise

Moerise is a paper-inspired app for quick notes. Write and sync across Web, Android, and Windows, then revisit older notes in Daily Review and Bough. Windows works offline with no setup or connects to a self-hosted server. Android saves notes offline and syncs when you reconnect.

[简体中文](README.md) · [Operations](docs/OPERATIONS.md) · [Windows Desktop](docs/WINDOWS.md) · [API Documentation](docs/API-V1.md) · [Contributing](CONTRIBUTING.md)

## Features

- **Write and read across devices**: All three clients support Markdown, `#tags`, and attachments. Web and Windows keep a note replica for paging, filtering, and reading during the session. Android stores drafts and queued notes on the device.
- **Daily Review**: Randomly samples older notes using a configurable minimum age and recent-repeat filter, generating a fixed daily plan distributed across scheduled time slots. No unread badges or streaks. Supports scheduled delivery to private QQ chats, Telegram, Feishu app chats, and Feishu group webhooks.
- **Walk**: Starts from a chosen or random note and steps through older notes via vector similarity and controlled random sampling, skipping notes already visited on the same path. Offline, Android samples randomly from local unarchived notes.
- **Bough** displays every active note on an ink-painted plum tree. Focus by year or branch, pan and zoom, and open notes from blossoms. Core builds the layout and uses existing embeddings to enrich Echoes when available. See [Features & Internals](docs/FEATURES.md#四折枝-bough).
- **Full-text and semantic search**: Search by keyword, or configure an embedding provider to use semantic and hybrid search.
- **Private chat bot capture**: Send notes directly to a QQ, Telegram, or Feishu app bot, and query the day's review in private chat.
- **Read-only REST and scoped MCP**: `/api/ext/v1` offers read-only queries, while `/mcp` provides search and topic exploration plus separately scoped tools to create, organize, and edit notes. Create or revoke tokens, inspect AI changes, and roll them back in either client; see the [Moerise Skill](skills/moerise/SKILL.md).
- **Dual local SQLite storage**: `state.sqlite3` holds note bodies, attachment metadata, account state, settings, and review plans, with attachment files stored alongside it. After each commit, Core refreshes the rebuildable index in `index.sqlite3`.

Writing, reading, keyword search, daily reviews, and Bough work without external models. Semantic search and online semantic Walk require an embedding provider; when enabled, Core sends the relevant note text to the service you configure.

## Architecture

```mermaid
flowchart LR
    Web["Web browser"] -->|"Embedded pages / same-origin session API"| Core["Moerise Core"]
    Android["Android app"] -->|"HTTPS / session API and delta sync"| Core
    Windows["Windows desktop app"] -->|"Local loopback / remote HTTPS"| Core
    Clients["External REST / MCP clients"] -->|"Scoped bearer token"| Core
    Bots["QQ / Telegram / Feishu bots"] <-->|"Private note capture and review"| Core

    Core --> State["state.sqlite3 (authoritative notes and app state)"]
    Core --> Attachments["Attachment directory"]
    Core --> Index["index.sqlite3 (rebuildable index)"]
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
| **Setup & Usage** | [Operations](docs/OPERATIONS.md) | Deployment, configuration, backup, restore, and Memos migration |
| | [Windows Desktop](docs/WINDOWS.md) | Local and remote modes, shortcuts, backup, and Android sync |
| | [Android Install](docs/android/INSTALL.md) | APK verification, installation, and in-place updates |
| | [Bots & Notifications](docs/BOTS.md) | QQ, Telegram, and Feishu private capture and scheduled reviews |
| | [Features & Internals](docs/FEATURES.md) | Daily Review, Search, Embeddings, Walk, and Bough |
| | [Privacy & Telemetry](docs/PRIVACY.md) | Optional counters, retention, and how to turn sharing off |
| **API & Development** | [API v1](docs/API-V1.md) | Client `/api/app/v1`, read-only `/api/ext/v1`, and scoped `/mcp` |
| | [Architecture & Codebase](docs/ARCHITECTURE.md) | Dual-SQLite boundaries, auth/idempotency, and source map |
| | [Development & Releases](docs/DEVELOPMENT.md) | Go, Web, and Android tooling, tests, and releases ([scripts](scripts/README.md)) |
| | [Roadmap](docs/ROADMAP.md) | Delivered features and future plans |

## License

Licensed under the [MIT License](LICENSE). Reused Memos styles and assets retain their [upstream license](web/MEMOS-LICENSE).
