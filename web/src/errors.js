import { t } from './i18n.js';
const messages = {
  INVALID_CREDENTIALS: '用户名或密码不正确。',
  SETUP_TOKEN_REJECTED: '认领令牌无效。',
  MIGRATING_FROM_MEMOS: '请完成 Memos 数据迁移后登录。',
  PASSWORD_CHANGED: '密码已更新，请重新登录。',
  ATTACHMENT_QUOTA: '附件存储空间已满。',
  IMPORT_INVALID: '导入文件格式不正确或内容不完整。',
  IMPORT_TOO_LARGE: '导入文件超过容量上限。',
  SESSION_UNAUTHORIZED: '账户信息无效或登录已失效，请检查账户后重新登录。',
  ACCOUNT_NOT_BOUND: '此账户不是该实例绑定的作者。',
  PASSWORD_LOGIN_UNSUPPORTED: '此 Memos 实例不支持密码登录，请检查 Memos 的登录设置。',
  LOGIN_RATE_LIMITED: 'Memos 登录尝试过于频繁，请稍后再试。',
  RATE_LIMITED: '登录尝试过于频繁，请稍后再试。',
  UPSTREAM_UNAVAILABLE: 'Memos 服务暂时无法连接，请稍后重试。',
  UPSTREAM_AUTH: 'Memos 身份校验失败。',
  SESSION_UNAVAILABLE: '会话服务暂时不可用，请稍后重试。',
  CSRF_REJECTED: '会话校验失败，请退出后重新登录。',
  ORIGIN_REJECTED: '访问地址不匹配。',
  AUTHORIZATION_REJECTED: '请使用 Memos 账户登录。',
  WRITE_OUTCOME_UNKNOWN: '保存结果尚未确认。',
  IDEMPOTENCY_CONFLICT: '保存内容不一致。',
  WRITE_CONFLICT: '笔记内容存在冲突。',
  SOURCE_CHANGED: '笔记已在其他入口修改，请刷新后再编辑。',
  ATTACHMENT_COUNT: '最多添加 10 个附件。',
  ATTACHMENT_EMPTY: '请选择非空附件。',
  ATTACHMENT_SIZE: '新增附件总大小不能超过 8 MiB。',
  ATTACHMENT_READ: '附件读取失败，请重新添加。',
  ATTACHMENT_REFERENCED: '正文仍在引用该图片，请先移除图片引用再保存。',
  ATTACHMENT_DELETE_REJECTED: '附件无法删除，请检查正文中的图片引用及关联的动态照片附件。',
  INVALID_PAGE_TOKEN: '分页已失效，请刷新主页。',
  SOURCE_NOT_FOUND: '这条笔记已不存在或无法访问，请刷新主页。',
  IDENTITY_MISMATCH: 'Memos 身份校验失败。',
  CORE_UNAVAILABLE: '服务暂时无法连接，请稍后重试。',
  NETWORK_ERROR: '网络连接中断，请稍后重试。',
  WEB_MODULE_UNAVAILABLE: '页面文件加载失败，请刷新页面后重试。',
  REQUEST_TIMEOUT: '请求超时，保存结果可能尚未确认。',
  CONTENT_EMPTY: '请写下正文或添加附件。',
  CONTENT_TOO_LARGE: '正文不能超过 64 KiB。',
  SESSION_RESPONSE_INVALID: '服务返回的会话信息不完整，请重试登录。',
  NOTE_LIST_INVALID: '服务返回的笔记列表格式无效，请刷新重试。',
  NOTE_SAVE_UNCONFIRMED: '保存结果尚未确认。',
  EMBEDDING_DISABLED: '请在设置中启用 Embedding，或选择关键词搜索。',
  INDEX_NOT_READY: '语义索引尚未就绪，请稍后重试或选择关键词搜索。',
  EMBEDDING_UNAVAILABLE: 'Embedding 服务暂不可用，请稍后重试或选择关键词搜索。',
  EMBEDDING_AUTH: 'Embedding 身份校验失败，请检查模型设置。',
  EMBEDDING_PROTOCOL: 'Embedding 返回格式无效，请检查模型设置。',
  EMBEDDING_RATE_LIMITED: 'Embedding 请求过于频繁，请稍后重试。',
  SEARCH_RESOURCE_LIMIT: '搜索超出资源预算，请缩小范围后重试。',
  SEARCH_SOURCE_CHANGED: '搜索来源已变化，请刷新搜索结果。',
};

export function errorText(err) {
  if (err.code === 'EXPORT_LIMIT_EXCEEDED' && err.message) {
    return t('无法导出 ZIP。') + ' ' + err.message;
  }
  return t(messages[err.code] || '请求未能完成，请稍后重试。');
}

export const errorMessage = err => () => errorText(err);
