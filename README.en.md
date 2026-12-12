<div align="center">
  <img src="web/src/icon-192.png" width="76" height="76" alt="Moerise">
  <h1>Moerise</h1>
  <p><strong>Paper-inspired quick notes across Web, Android, and Windows — write effortlessly, and revisit older thoughts naturally.</strong></p>
  <p>
    <a href="README.md">简体中文</a> ·
    <a href="https://moerise.hifermin.com/en/">Website</a> ·
    <a href="https://github.com/Fermin214/Moerise/releases/latest">Downloads</a> ·
    <a href="#quick-start">Quick Start</a> ·
    <a href="#documentation">Documentation</a> ·
    <a href="CONTRIBUTING.md">Contributing</a>
  </p>
</div>

<br>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/home-dark.png">
  <img src="docs/assets/home-light.png" alt="Moerise paper-inspired home timeline" width="100%">
</picture>

Most quick notes sink to the bottom of a timeline and are never read again. Moerise is built to feel like a calm stack of paper: no folder friction, no unread badges, and no streak pressure. Jot down Markdown notes, `#tags`, and attachments, then rediscover them through **Daily Review**, **Walk**, and **Bough**.

Runs across **Web, Android, and Windows** with your data stored in local SQLite files. Windows works offline out of the box with zero setup or connects to your self-hosted server; Android captures notes offline and syncs automatically when back online.

---

## Bough: Watch Your Notes Grow Into a Visual Tree

Every active note grows onto an ink-painted plum tree organized by topic or season. Filter by year, pan and zoom, and click any blossom to read the original note in place. Generated locally without external models; add an embedding provider to enrich cross-year **Echoes**.

<img src="docs/assets/bough-growth.gif" alt="Moerise Bough growth animation and blossom reader" width="100%">

---

## Daily Review & Walk: Revisit Without Pressure

- **Daily Review**: Picks a small set of mature notes each day on a fixed schedule — no unread counters, no streak guilt.
- **Walk**: Start from any note or a random prompt and wander through related older thoughts without repeating the same path.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/assets/review-dark.png">
  <img src="docs/assets/review-light.png" alt="Moerise Daily Review view" width="100%">
</picture>

---

## Consistent Across Devices, Offline-Ready

Web, Windows, and Android share the same paper aesthetic in both light and dark modes. Android keeps drafts and queued writes on device so you can jot down thoughts or walk through older notes even without a connection.

<img src="docs/assets/android-showcase.png" alt="Moerise Android app showing Notes, Bough, Walk, and Dark mode" width="100%">

---

## Thoughtful Integrations

- **Full-text & semantic search**: Fast local keyword search out of the box; optionally connect an embedding provider for semantic and hybrid search.
- **Capture & review in your messenger**: Connect your own QQ, Telegram, or Feishu bot to save notes via private message and receive scheduled Daily Reviews (Feishu group webhooks are also supported). See [Bots & Notifications](docs/BOTS.md).
- **Scoped MCP & read-only REST**: `/api/ext/v1` offers read-only access, while `/mcp` separates search, create, organize, and edit scopes with full revision history and one-click rollback for AI changes. See [Moerise Skill](skills/moerise/SKILL.md).
- **Full ownership of your data**: Export/import ZIP archives, recover from Trash, or run a one-way migration from an existing Memos instance.

---

## Quick Start

### 1. Windows Desktop (Zero Setup, Offline-Ready)

Download `moerise_*_windows_amd64.zip` from [Releases](https://github.com/Fermin214/Moerise/releases/latest), unzip, and launch. Choose **Local mode** to start writing immediately with no server required, or connect to a self-hosted Core anytime. Includes system tray and `Ctrl+Alt+M` quick capture; see [Windows Desktop](docs/WINDOWS.md).

### 2. Self-Host with Docker Compose (Web + Multi-Device Sync)

Start Core from the repository directory. On first startup, Core generates and saves its instance keys.

```bash
docker compose up -d --build moerise
```

Open `http://localhost:3000`, claim the instance using `MOERISE_SETUP_TOKEN` (or the token generated at `/data/state/.setup-token`), and create your local account. To customize the port or domain, copy `.env.example` to `.env` and edit it. For remote access, serve Core over HTTPS and set `MOERISE_PUBLIC_ORIGIN` to your public origin. See [Operations](docs/OPERATIONS.md) for the full steps.

### 3. Android App

Download the latest APK from [Releases](https://github.com/Fermin214/Moerise/releases/latest) and scan the pairing code from Windows local mode or sign in to your self-hosted server. See [Android Install](docs/android/INSTALL.md) for verification and upgrade notes.

### 4. Linux and macOS CLI

Download the archive for your platform from Releases, unpack it, and follow the Core startup commands. On macOS, choose `darwin_arm64` for Apple silicon or `darwin_amd64` for Intel. [Startup commands](docs/OPERATIONS.md#3-linux-与-macos-命令行)

Under **Settings → General**, you can import Moerise ZIP, Memos ZIP, flomo HTML or ZIP with images, and standard Markdown ZIP archives.

---

<details>
<summary><strong>Architecture & Storage</strong></summary>

<br>

`state.sqlite3` stores authoritative notes, attachment manifests, account sessions, settings, and review plans alongside the `attachments/` directory. After each commit, Core refreshes `index.sqlite3` for search, embeddings, and Bough layouts; the index database can be rebuilt from state at any time.

```mermaid
flowchart LR
    Web["Web browser"] -->|"Embedded UI / same-origin session API"| Core["Moerise Core"]
    Android["Android app"] -->|"HTTPS / delta sync"| Core
    Windows["Windows desktop app"] -->|"Local loopback / remote HTTPS"| Core
    Clients["External REST / MCP clients"] -->|"Scoped bearer token"| Core
    Bots["QQ / Telegram / Feishu"] <-->|"Private capture & scheduled reviews"| Core

    Core --> State["state.sqlite3 (authoritative state)"]
    Core --> Attachments["Attachments directory"]
    Core --> Index["index.sqlite3 (rebuildable index)"]
    Core -.-> Embedding["Embedding service (optional)"]
```

</details>

---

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
