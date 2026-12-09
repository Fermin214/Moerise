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

export const content = {
  en: {
    lang: 'en', locale: 'en_US', path: '', share: 'og-en.png',
    title: 'Moerise — Paper-Inspired Quick Notes for Web, Windows, and Android',
    description: 'Moerise is an open-source, self-hosted notebook for quick notes on Web, Windows, and Android. Capture thoughts offline and revisit them through Daily Review, Walk, and Bough.',
    heading: 'Quick notes worth coming back to',
    lead: 'A paper-inspired notebook for one person. Capture thoughts in Markdown, then rediscover them through Daily Review, Walk, and Bough. Your notes live on your device or on a server you run.',
    download: 'Download Latest Release',
    nav: { features: 'Features', 'quick-start': 'Quick Start', faq: 'FAQ' },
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
      ['Local storage, import, and export', 'An authoritative SQLite database, a rebuildable SQLite index, and original attachments live on your device or server. Import and export active and archived notes with attachments as ZIP, or import historical notes from Memos and flomo exports. The operations guide covers full backups, encryption key protection, and migration from Moerise v0.4.0.'],
    ],
    capabilityLinks: [['API reference', 'Official Moerise Skill'], ['Bot setup'], ['Operations and recovery']],
    scopeTitle: 'What Moerise is for',
    scopeColumns: [
      ['Made for', [
        'Single-user quick capture: jot down fragments on Web, Windows, or Android without organizing folders first.',
        'Calm rediscovery: revisit older notes through Daily Review, Walk, and Bough without unread counts or streaks.',
        'Data in your hands: run locally on Windows or self-host on your own server with plain SQLite databases and ZIP exports.',
      ]],
      ['Intentionally outside scope', [
        'Multi-user teams, shared workspaces, or real-time collaborative editing.',
        'Long-form wiki systems, nested folder trees, or heavy plugin ecosystems.',
        'Mandatory cloud subscriptions or AI keys — core writing, keyword search, and review work offline without external services.',
      ]],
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
    nav: { features: '核心特性', 'quick-start': '快速开始', faq: '常见问题' },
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
      ['本地存储与导入导出', '权威状态库、可重建索引库与原始附件都保存在本机或自托管服务器中。活跃和归档笔记可连同附件以 ZIP 导入、导出，也支持从 Memos 与 flomo 导出包导入历史笔记。完整备份、加密主密钥保护及 Moerise v0.4.0 的升级迁移见运行指南。'],
    ],
    capabilityLinks: [['API 文档', 'Moerise 官方 Skill'], ['机器人接入'], ['运行与恢复']],
    scopeTitle: '适合谁，以及不做什么',
    scopeColumns: [
      ['专注做好', [
        '单人随手速记：在 Web、Windows 与 Android 上打开即写，不必先建目录或维护复杂结构。',
        '克制的旧文重读：通过每日回顾、漫步与折枝重新遇见旧笔记，没有未读红点与打卡焦虑。',
        '数据留在自己手里：既可在 Windows 本机离线使用，也可自托管部署，底层是清晰可备份的 SQLite 与原始附件。',
      ]],
      ['刻意不做', [
        '多人协作、团队空间、公开社区或实时协同编辑。',
        '重型长文知识库、多层嵌套文档树与庞大插件市场。',
        '强制云端订阅或强绑定 AI 接口——写作、检索与回顾均可离线完成，无需外部账号。',
      ]],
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
      ['MCP 能改什么？误改可以撤销吗？', '令牌可组合读取、创建、整理、编辑与回顾权限。MCP 永不开放永久删除。写入前会保留版本快照，可在 Moerise 中一键回滚。', 'api'],
      ['一定要配置 AI 或向量模型密钥吗？', '不用。写作、关键词搜索、每日回顾、漫步和折枝都可以直接使用。可选的向量服务能开启语义搜索，并增强跨年「岁月回响」。'],
      ['使用与故障统计默认开启吗？', '默认关闭，Web 和 Android 需主动开启，升级沿用选择。Core 允许转发时才会发送用户同意分享的汇总计数，不含笔记正文、标签、查询词或附件。', 'privacy'],
    ],
    docs: { operations: '运行与恢复', windows: 'Windows 桌面', android: 'Android 安装', api: 'API 文档', bots: '机器人与推送', privacy: '隐私说明', roadmap: '路线图', license: 'MIT 开源协议' },
  },
};
