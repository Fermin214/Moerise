export const repository = 'https://github.com/Fermin214/Moerise';
export const releases = `${repository}/releases`;
export const latest = `${releases}/latest`;
export const main = `${repository}/blob/main`;
export const license = `${main}/LICENSE`;
export const skill = `${main}/skills/moerise/SKILL.md`;
export const documents = {
  operations: `${main}/docs/OPERATIONS.md`,
  windows: `${main}/docs/WINDOWS.md`,
  android: `${main}/docs/android/INSTALL.md`,
  api: `${main}/docs/API-V1.md`,
  bots: `${main}/docs/BOTS.md`,
  privacy: `${main}/docs/PRIVACY.md`,
  roadmap: `${main}/docs/ROADMAP.md`,
};

export const install = [
  [latest, documents.windows],
  [documents.operations],
  [documents.android, releases],
];

// Obsidian: https://obsidian.md/ · https://obsidian.md/sync · https://community.obsidian.md/plugins/cli-rest-mcp
// Memos: https://usememos.com/docs · https://usememos.com/docs/configuration/database · https://usememos.com/docs/integrations/mcp
// flomo: https://help.flomoapp.com/basic/storage.html · https://help.flomoapp.com/advance/mcp/
export const products = ['Moerise', 'Obsidian', 'Memos', 'flomo'];

export const content = {
  en: {
    lang: 'en', locale: 'en_US', path: '', share: 'og-en.png',
    title: 'Moerise — Paper-Inspired Quick Notes for Web, Windows, and Android',
    description: 'Moerise is an open-source, self-hosted notebook for quick notes on Web, Windows, and Android. Capture thoughts offline and revisit them through Daily Review, Walk, and Bough.',
    heading: 'Quick notes worth coming back to',
    lead: 'A paper-inspired notebook for one person. Capture thoughts in Markdown, then rediscover them through Daily Review, Walk, and Bough. Your notes live on your device or on a server you run.',
    download: 'Download Latest Release',
    nav: { features: 'Features', compare: 'Compare', 'quick-start': 'Quick Start', faq: 'FAQ' },
    navigation: 'Site navigation', skip: 'Skip to content',
    theme: ['Switch to light theme', 'Switch to dark theme'],
    homeAlt: 'Moerise home timeline with the Markdown editor, calendar, and tags',
    showcase: [
      ['Bough', 'An ink-painted plum tree grows from your notes, grouped by topic or season. Spotlight a year and select a blossom to read the original note. The tree is drawn locally. Optional embeddings enrich cross-year Echoes.', 'Bough drawing branches and blossoms from notes in the Moerise app'],
      ['Daily Review & Walk', 'Daily Review picks a small set of older notes and keeps the same selection all day, without unread badges or streaks. Walk moves through related and randomly selected notes without revisiting a note in the same walk.', 'Moerise Daily Review with older notes and the Walk entry point'],
      ['Across devices, ready offline', 'Unzip the portable Windows app and use it offline or connect to your server. The tray and Ctrl+Alt+M bring the editor into reach. Android saves notes offline and syncs changes when you reconnect. The Core binary serves the built-in Web client.', 'Moerise on Android showing the timeline, Bough, Walk, and dark theme'],
    ],
    motion: ['Play animation', 'Pause animation'],
    ecosystem: 'Integrations and data ownership',
    capabilities: [
      ['Scoped MCP and read-only REST', 'Combine notes:read, notes:create, notes:organize, notes:edit, and reviews:read on one token. MCP cannot permanently delete notes. Writes preserve prior revisions for one-click rollback. The /api/ext/v1 REST API provides read-only queries.'],
      ['Private bot chats and scheduled reviews', 'Connect your own QQ, Telegram, or Feishu app to capture notes and receive scheduled reviews in a private chat. Feishu group webhooks can also deliver reviews.'],
      ['Local storage, import, and export', 'An authoritative SQLite database, a rebuildable SQLite index, and original attachments live on your device or server. Import and export active and archived notes with attachments as ZIP. Memos ZIP import covers historical notes. The operations guide covers full backups, encryption key protection, and migration from Moerise v0.4.0.'],
    ],
    capabilityLinks: [['API reference', 'Official Moerise Skill'], ['Bot setup'], ['Operations and recovery']],
    compare: 'How Moerise fits your workflow',
    compareTopic: 'What to compare',
    comparison: [
      ['Focus', 'Single-user quick capture and rediscovery with Daily Review, Walk, and Bough.', 'Linked notes, deep writing, and personal knowledge bases.', 'Open-source, self-hosted Markdown memos in a server-backed timeline.', 'Hosted card notes for everyday capture and review.'],
      ['Storage', 'Two local SQLite databases and original attachment files. Run on your own server or on Windows.', 'A vault of local Markdown files and attachments.', 'Self-hosted server with SQLite by default and support for MySQL and PostgreSQL.', 'Managed cloud storage with note export.'],
      ['AI and MCP', 'Built-in MCP with combinable read, create, organize, edit, and review scopes. Writes preserve prior revisions for one-click rollback. Permanent deletion stays outside MCP.', 'AI and MCP integrations are available through community plugins.', 'Built-in MCP uses the account’s API permissions and supports listing, creating, updating, and deleting memos.', 'Hosted AI features and MCP integration for searching notes and saving ideas from AI chats.'],
      ['Devices and offline', 'Built-in Web client, portable offline Windows app, and Android offline capture with incremental sync.', 'Desktop and mobile apps use local files offline. Obsidian Sync is optional.', 'Use the Web app against your Memos server.', 'Web, desktop, and mobile clients with cloud sync.'],
      ['How they fit', 'Capture fragments as they occur and revisit them over time.', 'Complement quick capture in Moerise by developing longer, linked writing in an Obsidian vault.', 'Both are self-hosted. Moerise focuses on single-user use, portable offline Windows, and built-in ways to revisit notes.', 'Both focus on quick capture and review. Moerise is MIT-licensed and keeps the SQLite files in your hands without a subscription.'],
    ],
    setup: [
      ['Windows', 'Download the Windows AMD64 ZIP, extract it, and run the app. Choose local use to start taking notes without a server.', ['Download Windows ZIP', 'Windows guide']],
      ['Docker', 'Clone the repository and copy .env.example to .env. Set MOERISE_CURSOR_SECRET and MOERISE_STATE_ENCRYPTION_KEY, then run docker compose up -d moerise. Open http://localhost:3000 and claim the instance with the setup token.', ['Docker Compose guide']],
      ['Android', 'Download and install the APK. Enter your self-hosted server address and sign in with the same account.', ['Android installation guide', 'Browse releases']],
    ],
    faq: [
      ['Is Moerise free and open source?', 'Yes. Moerise is free to use and is distributed under the MIT license.', 'license'],
      ['Where are my notes stored, and how do I back them up?', 'Notes live in state.sqlite3 and original files in attachments/. To restore a full instance, back up both and keep the state encryption key from .env or config.json. The index database can be rebuilt.', 'operations'],
      ['Can I use Moerise on Windows without a server?', 'Yes. Unzip the Windows release and choose local use. The app runs offline and keeps its data on your computer. You can also connect it to your own Moerise server.', 'windows'],
      ['How does Moerise compare with Obsidian, Memos, and flomo?', 'Moerise focuses on quick capture and rediscovery. Obsidian complements it with longer, linked writing. Memos is a self-hosted timeline with built-in MCP. flomo offers hosted card notes, cloud sync, and its own MCP integration.'],
      ['What can MCP change? Can I undo an edit?', 'Each token can combine separate read, create, organize, edit, and review permissions. Permanent deletion is never exposed through MCP. Writes preserve prior revisions and you can roll them back in Moerise.', 'api'],
      ['Do I need an AI or embedding API key?', 'No. Writing, keyword search, Daily Review, Walk, and Bough work without an AI key. An optional embedding provider enables semantic search and enriches cross-year Echoes.'],
      ['Is usage telemetry enabled by default?', 'No. Web and Android usage and failure statistics are opt-in, and upgrades keep your choice. Core only forwards consented aggregate counts when forwarding is allowed. Note text, tags, queries, and attachments are excluded.', 'privacy'],
    ],
    docs: { operations: 'Operations and recovery', windows: 'Windows guide', android: 'Android installation', api: 'API reference', bots: 'Bots and notifications', privacy: 'Privacy', roadmap: 'Roadmap', license: 'MIT license' },
  },
  zh: {
    lang: 'zh-Hans', locale: 'zh_CN', path: 'zh/', share: 'og-zh.png',
    title: 'Moerise — 素纸风格的跨端随手记与自托管碎片笔记',
    description: 'Moerise 是面向个人的开源自托管随手记，支持 Web、Windows 与 Android。离线写下零散念头，在每日回顾、漫步与折枝中重读旧笔记。',
    heading: ['写下随手记，', '重读旧时光'],
    lead: '一款素纸风格的个人随手记。用 Markdown 记下零散念头，在每日回顾、漫步与折枝中重读旧笔记。数据保存在你的设备或自托管服务器中。',
    download: '下载发行版',
    nav: { features: '核心特性', compare: '定位对比', 'quick-start': '快速开始', faq: '常见问题' },
    navigation: '站点导航', skip: '跳到正文',
    theme: ['切换为浅色主题', '切换为深色主题'],
    homeAlt: 'Moerise 随笔主页，包含 Markdown 写作框、日历与标签',
    showcase: [
      ['折枝', '旧笔记按主题或四时长成一株宋画水墨古梅。聚焦某个年份，点开枝头花朵就能读到原文。古梅在本地生成，配置向量服务后还可串联跨年的「岁月回响」。', 'Moerise 折枝从笔记中生成树枝与花朵'],
      ['每日回顾与漫步', '每日回顾从旧笔记里选出几条，全天保持同一份回顾清单，没有未读红点与打卡计数。漫步沿语义关联与随机线索浏览往事，同一次漫步不会重访同一条笔记。', 'Moerise 每日回顾中的旧笔记与漫步入口'],
      ['跨端同源，离线可用', 'Windows 免安装，解压即可离线使用，也能连接自托管服务器。托盘和 Ctrl+Alt+M 随时唤起写作框。Android 离线保存笔记，联网后自动增量同步。Web 随 Core 内嵌提供。', 'Moerise Android 的随笔、折枝、漫步与深色模式'],
    ],
    motion: ['播放动图', '暂停动图'],
    ecosystem: '开放集成与数据主权',
    capabilities: [
      ['分级 MCP 与只读 REST', '同一令牌可组合 notes:read、notes:create、notes:organize、notes:edit 与 reviews:read。MCP 永不开放永久删除，写入前保留版本快照，可一键回滚。/api/ext/v1 提供只读查询。'],
      ['私聊速记与定时推送', '接入自建 QQ、Telegram 或飞书应用，在私聊里存笔记、定时收回顾，也可用飞书群 Webhook 接收回顾。'],
      ['本地存储与导入导出', '权威状态库、可重建索引库与原始附件都保存在本机或自托管服务器中。活跃和归档笔记可连同附件以 ZIP 导入、导出，历史 Memos 笔记支持 ZIP 导入。完整备份、加密主密钥保护及 Moerise v0.4.0 的升级迁移见运行指南。'],
    ],
    capabilityLinks: [['API 文档', 'Moerise 官方 Skill'], ['机器人接入'], ['运行与恢复']],
    compare: '四类笔记工具对比',
    compareTopic: '对比维度',
    comparison: [
      ['核心定位', '面向单用户的碎片捕捉，内置每日回顾、漫步与折枝。', '关联笔记、长文写作与个人知识库。', '开源自托管 Markdown 随手记，围绕服务端时间线组织。', '托管式云端卡片笔记，侧重日常记录与回顾。'],
      ['运行与存储', '双 SQLite 数据库及原始附件文件，可自托管，也可在 Windows 本机运行。', '本地 Markdown 文件与附件组成的笔记库。', '自托管服务默认使用 SQLite，也支持 MySQL 和 PostgreSQL。', '托管云存储，支持导出笔记。'],
      ['AI / MCP', '内置 MCP，读取、创建、整理、编辑和回顾权限可组合。写前保留快照，可一键回滚。永久删除不对 MCP 开放。', '可用社区插件接入 AI 和 MCP。', '内置 MCP 沿用账号 API 权限，可查询、创建、更新和删除笔记。', '提供云端 AI 和 MCP，可查找旧笔记、将 AI 对话中的想法写回。'],
      ['跨端与离线', '内嵌 Web、Windows 便携离线版与 Android 离线速记，支持增量同步。', '桌面与移动端均可离线使用本地文件，可选 Obsidian Sync。', '通过 Web 访问自己的 Memos 服务。', 'Web、桌面与手机端支持云同步。'],
      ['与 Moerise 的关系', '随手捕捉片段，并在之后重读。', '与 Moerise 互补：从随手记捕捉片段，到 Obsidian 沉淀长文与知识关联。', '均可自托管。Moerise 侧重单用户、Windows 便携离线及内置回顾。', '均侧重随手记与回顾。Moerise 采用 MIT 协议，用户掌握自己的 SQLite 文件，无需订阅。'],
    ],
    setup: [
      ['Windows', '下载 Windows AMD64 ZIP，解压并启动应用。选择「本机使用」即可离线记笔记。', ['下载 Windows ZIP', 'Windows 桌面指南']],
      ['Docker', '克隆仓库，将 .env.example 复制为 .env。填写 MOERISE_CURSOR_SECRET 和 MOERISE_STATE_ENCRYPTION_KEY，执行 docker compose up -d moerise。打开 http://localhost:3000，用认领令牌初始化实例。', ['Docker Compose 部署指南']],
      ['Android', '下载并安装 APK，填写自托管服务地址，使用同一账号登录。', ['Android 安装指南', '查看发行列表']],
    ],
    faq: [
      ['Moerise 免费且开源吗？', '是。Moerise 免费使用，采用 MIT 开源协议。', 'license'],
      ['笔记存在哪里？怎么完整备份？', '笔记保存在 state.sqlite3，原始附件在 attachments/。恢复整套实例时，需要备份两者和 .env 或 config.json 中的状态加密主密钥。索引库可重建。', 'operations'],
      ['没有服务器，Windows 还能用吗？', '可以。解压 Windows 发行包后选择「本机使用」，应用可离线运行，数据留在本机。也可以连接自己的 Moerise 服务。', 'windows'],
      ['Moerise 与 Obsidian、Memos 和 flomo 有什么区别？', 'Moerise 侧重随手捕捉和重读。Obsidian 适合承接长文和知识关联。Memos 是内置 MCP 的自托管时间线笔记。flomo 提供托管卡片笔记、云同步及 MCP 集成。'],
      ['MCP 能改什么？误改可以撤销吗？', '令牌可组合读取、创建、整理、编辑与回顾权限。MCP 永不开放永久删除。写入前会保留版本快照，可在 Moerise 中一键回滚。', 'api'],
      ['一定要配置 AI 或向量模型密钥吗？', '不用。写作、关键词搜索、每日回顾、漫步和折枝都可以直接使用。可选的向量服务能开启语义搜索，并增强跨年「岁月回响」。'],
      ['使用与故障统计默认开启吗？', '默认关闭，Web 和 Android 需主动开启，升级沿用选择。Core 允许转发时才会发送用户同意分享的汇总计数，不含笔记正文、标签、查询词或附件。', 'privacy'],
    ],
    docs: { operations: '运行与恢复', windows: 'Windows 桌面', android: 'Android 安装', api: 'API 文档', bots: '机器人与推送', privacy: '隐私说明', roadmap: '路线图', license: 'MIT 开源协议' },
  },
};
