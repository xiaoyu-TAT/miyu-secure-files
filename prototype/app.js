/**
 * 浏览器演示原型的入口。index.html 先加载 data.js 的合成数据，再运行本文件。
 * 阅读时可从末尾的 render 开始，沿页面按钮的 data-action 找到 handleAction，再按表单的 data-form 查 processForm。
 * 账号、文件元数据和审计都在浏览器内模拟。真实工作台的身份、权限和文件交付由后端独立判断。
 */
const app = document.querySelector('#app');
const dialog = document.querySelector('#overlay');
const notice = document.querySelector('#notice');

// state 保存可恢复的演示数据，ui 只服务当前页面交互，刷新后不保留选择、队列和分享凭证。
const storageKey = 'miyu-prototype-v1';
const state = loadState();
const ui = {
  // 文件列表与导航
  page: 1, // 文件分页，从第 1 页开始
  view: 'list', // 列表或网格展示方式
  mobile: false, // 窄屏侧栏是否展开
  collapsed: false, // 宽屏侧栏是否折叠
  q: '', // 文件名或所有者关键词
  type: '', // 文件扩展名筛选项
  level: '', // 文件密级筛选项
  sort: 'UPDATED_DESC', // 文件排序方式，默认按更新时间倒序
  scope: 'ALL', // 文件范围，如全部、收藏或与我共享
  parentId: '', // 当前目录编号，空串代表根目录

  // 审计、告警与权限管理
  auditCategory: '', // 审计事件类别
  auditOutcome: '', // 审计结果，如成功或被拒绝
  auditFrom: '', // 审计起始日，包含当日
  auditTo: '', // 审计结束日，包含当日
  auditQuery: '', // 审计检索词，支持追踪号和业务编号
  alertStatus: '', // 告警处置状态筛选项
  accessTab: 'REQUESTS', // 权限管理当前页签

  // 单次交互中暂存的选择、队列与验证结果
  selected: new Set(), // 待批量操作的文件编号，集合自动去重
  uploadQueue: [], // 本轮选择的文件或演示条目
  uploading: false, // 模拟进度运行期间阻止换队列
  searchIndex: 0, // 全局搜索中键盘选中的结果下标
  shareTicket: null, // 接收人临时凭证，仅在本页内存中保留
};

// 原型按文件名后缀演示上传筛选，实际服务另有文件内容校验和大小限制。
const fileTypes = [
  'PDF',
  'XLSX',
  'XLS',
  'DOCX',
  'DOC',
  'PPTX',
  'PPT',
  'PNG',
  'JPG',
  'JPEG',
  'TXT',
  'CSV',
  'ZIP',
];

// 文件列表分页与演示时限。直接授权按天设置，分享验证凭证按毫秒计时，二者各自到期。
const pageSize = 6;
const demoShareSessionMs = 5 * 60 * 1000;
const aclDefaultDays = 7;
const aclMaxDays = 30;
const dayMs = 24 * 60 * 60 * 1000;
const aclPermissionLabels = {
  VIEW: '查看',
  DOWNLOAD: '下载',
  SHARE: '创建分享',
  MANAGE_ACL: '管理文件授权',
};

// SVG 路径由 icon 统一包装，按钮和导航只需指定图标名称。
const iconPaths = {
  shield:
    '<path d="M12 22s7-3 7-11V6l-7-3-7 3v5c0 8 7 11 7 11Z"/><path d="m9 12 2 2 4-4"/>',
  search: '<circle cx="11" cy="11" r="6.5"/><path d="m16 16 4 4"/>',
  folder:
    '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2Z"/>',
  file: '<path d="M6 3h8l4 4v14H6zM14 3v5h5M9 12h6m-6 4h6"/>',
  people:
    '<circle cx="9" cy="8" r="3"/><path d="M3 20v-2a5 5 0 0 1 5-5h2a5 5 0 0 1 5 5v2m1-14a3 3 0 0 1 0 6m2 2a4 4 0 0 1 3 4v2"/>',
  link: '<path d="m10 13 4-4m-6 6-2 2a3.5 3.5 0 0 1-5-5l5-5a3.5 3.5 0 0 1 5 0m2 2 2-2a3.5 3.5 0 0 1 5 5l-5 5a3.5 3.5 0 0 1-5 0" transform="translate(1 0)"/>',
  clock: '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
  alert:
    '<path d="M10.5 4 2.8 18a1.4 1.4 0 0 0 1.2 2h16a1.4 1.4 0 0 0 1.2-2L13.5 4a1.7 1.7 0 0 0-3 0Z"/><path d="M12 9v4m0 3v.1"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13m-8 3v7m4-7v7"/>',
  settings:
    '<path d="M4 6h16M4 12h16M4 18h16"/><circle cx="8" cy="6" r="2" fill="var(--side)"/><circle cx="16" cy="12" r="2" fill="var(--side)"/><circle cx="10" cy="18" r="2" fill="var(--side)"/>',
  upload: '<path d="M12 15V4m-4 4 4-4 4 4M4 15v4h16v-4"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  menu: '<path d="M4 6h16M4 12h16M4 18h16"/>',
  panel:
    '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M9 4v16m7-11-3 3 3 3"/>',
  args: '<circle cx="5" cy="12" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="19" cy="12" r="1"/>',
  close: '<path d="m6 6 12 12M18 6 6 18"/>',
  back: '<path d="m10 5-7 7 7 7m-7-7h18"/>',
  grid: '<rect x="4" y="4" width="6" height="6" rx="1"/><rect x="14" y="4" width="6" height="6" rx="1"/><rect x="4" y="14" width="6" height="6" rx="1"/><rect x="14" y="14" width="6" height="6" rx="1"/>',
  list: '<path d="M8 6h12M8 12h12M8 18h12M4 6h.1M4 12h.1M4 18h.1"/>',
  lock: '<rect x="5" y="10" width="14" height="11" rx="2"/><path d="M8 10V7a4 4 0 1 1 8 0v3m-4 5v2"/>',
  star: '<path d="m12 3 2.7 5.6 6.2.9-4.5 4.4 1.1 6.2-5.5-2.9-5.5 2.9 1-6.2L3 9.5l6.2-.9Z"/>',
};

/** 优先恢复本浏览器保存的状态，并为旧版受限文件补齐指定申请人。首次使用或读取失败时复制初始数据。 */
function loadState() {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey));
    if (saved?.data) {
      const example = saved.data.entries.find((file) => file.id === 'f2');
      if (example && !example.requestApplicantId)
        example.requestApplicantId = 'u2';
      return saved;
    }
  } catch {}
  return {
    data: structuredClone(seedState),
    role: 'ADMIN',
    theme: 'dark',
    hasSession: true,
  };
}

/** 写入本机浏览器存储。存储受限或空间不足时仍能在内存中继续演示，刷新后可能丢失本次改动。 */
function save() {
  try {
    localStorage.setItem(storageKey, JSON.stringify(state));
  } catch {}
}

/** 将动态文本中的 HTML 特殊字符转义，再插入页面文字或带引号的属性。 */
function safe(value = '') {
  return String(value ?? '').replace(
    /[&<>"']/g,
    (char) =>
      ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[
        char
      ],
  );
}

/** 从预设路径生成装饰性图标。缺少指定图标时用文件图标代替。 */
function icon(name) {
  return `<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${iconPaths[name] || iconPaths.file}</svg>`;
}

/** 生成带动作名和对象编号的按钮。纯图标按钮另设可读名称，点击后由统一监听器分发。 */
function button(
  label,
  action,
  {
    id = '',
    style = '',
    glyph = '',
    iconOnly = false,
    disabled = false,
    current = false,
  } = {},
) {
  return `<button type="button" class="btn ${style} ${iconOnly ? 'icon-only' : ''}" data-action="${action}" data-id="${safe(id)}"${iconOnly ? ` aria-label="${safe(label)}" title="${safe(label)}"` : ''}${disabled ? ' disabled' : ''}${current ? ' aria-current="page"' : ''}>${glyph ? icon(glyph) : ''}${iconOnly ? '' : `<span>${safe(label)}</span>`}</button>`;
}

// 以下模板复用表单按钮、状态标签和品牌标记，调用方只传展示内容与样式。
const submitButton = (label) =>
  `<button class="btn primary" type="submit">${safe(label)}</button>`;
const badge = (label, tone = '') =>
  `<span class="pill ${tone}">${safe(label)}</span>`;
const brand = () =>
  `<div class="brand"><span class="brand-mark">${icon('shield')}</span><span>密屿</span></div>`;

// 页面只查当前状态中的集合。账号按 userId 定位，旧版存档未指定账号时才取角色默认成员。
const data = () => state.data;
const entry = (id) => data().entries.find((item) => item.id === id);
const person = (id) => data().users.find((item) => item.id === id);
const user = () => person(state.userId || roleUsers[state.role]);
const dept = (id) =>
  data().departments.find((item) => item.id === id)?.name || '—';

// 先看登录与账号状态，再判断角色能否使用功能。具体某个文件还要经过 hasFilePermission。
const can = (permission) =>
  state.hasSession &&
  user()?.status === 'ACTIVE' &&
  (data().rolePermissions[state.role] || []).includes(permission);
const isAdmin = () => state.role === 'ADMIN';
const demoUserIds = [...Object.values(roleUsers), 'u3'];

// 审批决定、直接授权的生效状态和分享状态分开显示，审计动作则按代码转换成可读名称。
const aclStateLabels = {
  ACTIVE: '生效中',
  EXPIRED: '授权已到期',
  REVOKED: '授权已撤销',
};
const auditActionLabels = {
  FILE_UPLOAD: '文件上传',
  FILE_VIEW: '查看文件',
  FILE_DOWNLOAD: '文件下载',
  FILE_VERSION_DOWNLOAD: '历史版本下载',
  ACCESS_REQUEST_SUBMITTED: '提交访问申请',
  ACCESS_REQUEST_DUPLICATE: '重复申请已拦截',
  ACCESS_DECISION_DUPLICATE: '重复审批已拦截',
  ACCESS_SELF_APPROVAL_DENIED: '本人申请审批已拦截',
  ACCESS_REQUEST_APPROVED: '批准访问权限',
  ACCESS_REQUEST_REJECTED: '驳回访问申请',
  ACL_GRANTED: '指定成员授权',
  ACL_REVOKED: '撤销直接授权',
  SHARE_CREATED: '创建分享',
  SHARE_REDEEM: '验证分享',
  SHARE_PREVIEW: '预览分享文件',
  SHARE_DOWNLOAD: '下载分享文件',
  SHARE_REVOKED: '撤销分享',
  SHARE_AUTHORITY_LOST: '创建者失权终止分享',
  SHARE_INVITATION_REVOKED: '撤销成员分享邀请',
};
const displayAuditAction = (event) =>
  auditActionLabels[event.action] || event.action;
const accessReasonLabels = {
  NO_GRANT: '当前没有有效的文件查看权限。',
  ACL_EXPIRED: '授权已到期，当前无法访问，可重新申请。',
  ACL_REVOKED: '授权已撤销，当前无法访问，可重新申请。',
  DOWNLOAD_NOT_GRANTED: '你可以查看此文件，但尚无下载权限。',
  NOT_FOUND: '此文件已被移除或不可见。',
};

// 各类记录用不同前缀便于追踪。这里生成的是浏览器演示编号，不参与真实服务的身份校验。
const uid = (prefix) =>
  prefix +
  (crypto.randomUUID?.() ||
    Date.now().toString(36) + Math.random().toString(36).slice(2));
const now = () => new Date().toISOString();
const typeOf = (file) => file.name.split('.').pop().toUpperCase();

// 允许登记的附件中只有部分格式提供模拟预览，下载资格另行判定。
const supportsPreview = (file) =>
  ['PDF', 'PNG', 'JPG', 'JPEG', 'TXT'].includes(typeOf(file));
const normalize = (text) =>
  String(text || '')
    .trim()
    .toLocaleLowerCase();
const includes = (text, q) => normalize(text).includes(normalize(q));

// 存档时间使用 ISO 字符串，界面统一按上海时区显示，审计和到期时间可精确到秒。
const formatTime = (date, precise = false) =>
  date
    ? new Intl.DateTimeFormat('zh-CN', {
        dateStyle: 'short',
        timeStyle: precise ? 'medium' : 'short',
        timeZone: 'Asia/Shanghai',
      }).format(new Date(date))
    : '—';
const bytes = (size) =>
  size >= 1048576
    ? (size / 1048576).toFixed(1) + ' MB'
    : size >= 1024
      ? Math.round(size / 1024) + ' KB'
      : (size || 0) + ' B';
const fileLevel = (file) =>
  badge(
    securityLevels[file.securityLevel],
    {
      PUBLIC: '',
      INTERNAL: 'accent',
      CONFIDENTIAL: 'warning',
      RESTRICTED: 'danger',
    }[file.securityLevel],
  );

/** 读取直接授权的截止时间。兼容只记录创建时间的旧授权，无法推算时返回空值。 */
function grantExpiry(grant) {
  if (grant.expiresAt) return grant.expiresAt;
  const createdAt = Date.parse(grant.createdAt);
  return Number.isFinite(createdAt)
    ? new Date(createdAt + aclDefaultDays * dayMs).toISOString()
    : null;
}

/** 撤销优先于到期。截止时间无效或已经到达时均视为失效，避免旧记录意外长期生效。 */
function grantStatus(grant) {
  if (grant.revokedAt) return 'REVOKED';
  return Date.parse(grantExpiry(grant)) > Date.now() ? 'ACTIVE' : 'EXPIRED';
}

/** 按文件和成员同时查找，保留该成员的历史授权供审计与拒绝提示使用。 */
function grantsFor(file, userId = user().id) {
  return data().grants.filter(
    (grant) => grant.fileId === file.id && grant.userId === userId,
  );
}

/** 只要仍有一条有效授权包含本次操作，就返回这条记录。撤销其他授权不会覆盖它。 */
function effectiveGrant(file, permission, actor = user()) {
  return grantsFor(file, actor.id).find(
    (grant) =>
      grantStatus(grant) === 'ACTIVE' && grant.permissions.includes(permission),
  );
}

/** 成员必须处于启用状态，且角色允许进入文件工作区，才继续判断具体文件权限。 */
function isFileMember(actor) {
  return (
    actor?.status === 'ACTIVE' &&
    (data().rolePermissions[actor.role] || []).includes('MANAGE_FILES')
  );
}

/** 原型中所有者有基础访问权。其他成员需满足共享或同部门条件，同时文件不能标记为受限或私有。 */
function baseFileAccess(file, actor = user()) {
  return (
    file.ownerId === actor.id ||
    (!file.restricted &&
      !file.private &&
      (file.shared || file.departmentId === actor.departmentId))
  );
}

/**
 * 文件权限判断的共同入口。先排除已删除文件和无文件功能的账号，再检查所有权、基础访问或直接授权。
 * 共享和同部门只提供基础查看与下载，创建分享、管理授权等能力需要单独判断。
 */
function hasFilePermission(file, permission, actor) {
  return Boolean(
    file &&
    !file.trashedAt &&
    isFileMember(actor) &&
    (file.ownerId === actor.id ||
      (['VIEW', 'DOWNLOAD'].includes(permission) &&
        baseFileAccess(file, actor)) ||
      effectiveGrant(file, permission, actor)),
  );
}

/** 查看入口要求当前浏览器有演示会话，再按当前账号核对文件。 */
function mayView(file) {
  return state.hasSession && hasFilePermission(file, 'VIEW', user());
}

/** 重命名、移动和删除等编辑操作仅向可查看文件的所有者开放。 */
function mayEdit(file) {
  return mayView(file) && file.ownerId === user().id;
}

/** 下载需要同时具备查看和下载能力，仅持有其中一项无法下载。 */
function mayDownload(file) {
  return mayView(file) && hasFilePermission(file, 'DOWNLOAD', user());
}

/** 管理文件授权独立检查 MANAGE_ACL，避免把审批能力等同于管理所有文件。 */
function mayManageAcl(file) {
  return state.hasSession && hasFilePermission(file, 'MANAGE_ACL', user());
}

/** 预览分享要求创建者具备查看与分享权。若允许接收人下载，创建者还须保有下载权。 */
function sharePermissions(permission) {
  return permission === 'DOWNLOAD'
    ? ['VIEW', 'SHARE', 'DOWNLOAD']
    : ['VIEW', 'SHARE'];
}

/** 创建时检查当前账号，日后读取分享时可传入原创建者，复核其权限是否仍完整。 */
function mayShare(file, permission = 'PREVIEW', actor = user()) {
  return sharePermissions(permission).every((action) =>
    hasFilePermission(file, action, actor),
  );
}

/** 确认申请人是文件所有者预先指定的在用文件成员。提交和审批时共用这项判断。 */
function isEligibleApplicant(file, actor) {
  return Boolean(
    file &&
    file.kind === 'FILE' &&
    !file.trashedAt &&
    file.requestApplicantId === actor?.id &&
    isFileMember(actor),
  );
}

/** 判断当前登录人能否通过文件申请入口发起流程。是否已获授权由申请处理器另查。 */
function isRequestable(file) {
  return state.hasSession && isEligibleApplicant(file, user());
}

/** 即使角色可以审批，也不能自行决定自己的申请。 */
function mayDecide(request) {
  return can('APPROVE_ACCESS') && request.applicantId !== user().id;
}

/** 审批表单和直接授权表单共用有效期控件。短时选项方便当场观察授权到期。 */
function aclDurationFields() {
  return (
    input(
      '授权有效期（天）',
      'aclDays',
      'number',
      aclDefaultDays,
      `required min="1" max="${aclMaxDays}" step="1"`,
    ) + check('30 秒（仅本地演示到期）', 'demoShortAcl', false)
  );
}

/** 天数越界或不是整数时返回 null，否则按当前时间计算截止点。短时演示固定为 30 秒。 */
function aclDeadline(values) {
  const days = Number(values.get('aclDays') ?? aclDefaultDays);
  if (!Number.isInteger(days) || days < 1 || days > aclMaxDays) return null;
  return new Date(
    Date.now() + (values.has('demoShortAcl') ? 30000 : days * dayMs),
  ).toISOString();
}

/** 在访问被拒绝后解释原因。优先查相关授权是否失效，无权获知文件信息的账号只看到不可见提示。 */
function denialReason(file, permission) {
  if (!file || file.trashedAt || !can('MANAGE_FILES'))
    return { reasonCode: 'NOT_FOUND' };
  const latest = grantsFor(file).find((grant) =>
    grant.permissions.includes(permission),
  );
  if (latest && grantStatus(latest) !== 'ACTIVE') {
    return { grant: latest, reasonCode: 'ACL_' + grantStatus(latest) };
  }
  if (permission === 'DOWNLOAD' && mayView(file))
    return { reasonCode: 'DOWNLOAD_NOT_GRANTED' };
  return { reasonCode: isRequestable(file) ? 'NO_GRANT' : 'NOT_FOUND' };
}

/** 按最新在前的顺序追加原型审计。id 识别这条事件，requestId 为演示追踪号，context 补充业务关联编号和结果原因。 */
function record(
  category,
  action,
  targetName,
  outcome = 'SUCCESS',
  detail = '',
  context = {},
) {
  data().audits.unshift({
    id: uid('e'), // 本条演示审计事件的编号
    requestId: uid('trace-'), // 本次操作的模拟追踪号，独立于业务申请编号
    actorId: user().id, // 默认取当前账号，分享接收等场景可由 context 指定
    category, // 事件类别，供审计列表分组筛选
    action, // 发生的具体业务动作
    targetName, // 展示对象名称，拒绝时可能隐藏
    outcome, // 本轮操作的执行结果
    detail, // 事件的补充说明
    occurredAt: now(), // 原型浏览器记录的发生时刻
    sourceIp: null, // 浏览器演示不采集服务端来源地址
    risk: outcome === 'DENIED' ? 'HIGH' : 'LOW', // 原型将被拒绝的操作标为高风险
    ...context, // 补充或覆盖动作特有的审计字段
  });
}

/** 把查看、下载及其拒绝关联到具体授权或基础权限。对象不可见时不把文件名带入该条记录。 */
function recordFileAccess(action, file, permission, denial) {
  const allowed = !denial;
  const grant =
    denial?.grant ||
    (allowed && !baseFileAccess(file)
      ? effectiveGrant(file, permission)
      : undefined);
  record(
    'FILE',
    action,
    denial?.reasonCode === 'NOT_FOUND' ? '' : file?.name,
    allowed ? 'SUCCESS' : 'DENIED',
    '',
    {
      targetId: file?.id,
      subjectId: user().id,
      aclId: grant?.id,
      accessRequestId: grant?.accessRequestId,
      expiresAt: grant ? grantExpiry(grant) : null,
      permissions: [permission],
      reasonCode: denial?.reasonCode || (grant ? 'ACL_ACTIVE' : 'BASE_ACCESS'),
    },
  );
}
let noticeTimer;

/** 显示短时操作反馈。新消息会取消旧计时器，避免刚出现的提示被提前关闭。 */
function notify(message) {
  clearTimeout(noticeTimer);
  notice.textContent = message;
  if (notice.showPopover) {
    notice.setAttribute('popover', 'manual');
    if (notice.matches(':popover-open')) notice.hidePopover();
    notice.showPopover();
  }
  notice.classList.add('visible');
  noticeTimer = setTimeout(() => {
    notice.classList.remove('visible');
    if (notice.matches(':popover-open')) notice.hidePopover();
  }, 2800);
}

/** 将主题偏好映射到根元素的 data-theme。选择跟随系统时，系统外观变化会重新计算。 */
function setTheme() {
  document.documentElement.dataset.theme =
    state.theme === 'system'
      ? matchMedia('(prefers-color-scheme: dark)').matches
        ? 'dark'
        : 'light'
      : state.theme;
}
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', setTheme);

/** 从地址片段读取页名，后面的文件编号或分享标识留给具体页面解析。 */
function locationPage() {
  return location.hash.slice(1).split('/')[0] || 'home';
}

/** 切换页面或文件范围时清空旧筛选和选择。地址不变时直接刷新，否则交给 hashchange 统一渲染。 */
function go(page, { q = '', parentId = '', scope = 'ALL' } = {}) {
  ui.mobile = false;
  ui.q = q;
  ui.parentId = parentId;
  ui.scope = scope;
  ui.type = '';
  ui.level = '';
  ui.page = 1;
  ui.selected.clear();
  closeDialog();
  if (locationPage() === page && location.hash) render();
  else location.hash = page;
}

/** 共用一个原生弹窗容器，替换标题和正文后聚焦首个自动聚焦控件。mode 决定普通、宽版或抽屉布局。 */
function openDialog(title, body, mode = '') {
  dialog.className = mode;
  dialog.innerHTML = `<div class="dialog-inner"><header class="dialog-head"><h2 id="dialog-title">${safe(title)}</h2>${button('关闭', 'close', { style: 'ghost', glyph: 'close', iconOnly: true })}</header>${body}</div>`;
  if (!dialog.open) dialog.showModal();
  dialog.querySelector('[autofocus]')?.focus();
}

/** 导航和取消操作共用关闭入口，当前没有弹窗时保持原状。 */
function closeDialog() {
  if (dialog.open) dialog.close();
}

/** 生成表单并写入提交类型与目标编号。接收人验证嵌在分享页中，使用页面自己的返回按钮。 */
function form(name, body, label, id = '') {
  return `<form class="form" data-form="${name}" data-id="${safe(id)}">${body}<p class="form-error" role="alert"></p><div class="form-actions">${name === 'redeem' ? '' : button('取消', 'close', { style: 'ghost cancel-form' })}${submitButton(label)}</div></form>`;
}

// 基础输入控件接收展示标签、表单键与初始值。提交时按这些键从 FormData 取值。
const input = (label, name, type = 'text', value = '', attrs = '') =>
  `<label>${safe(label)}<input name="${name}" type="${type}" value="${safe(value)}" ${attrs}></label>`;
const area = (label, name, value = '') =>
  `<label>${safe(label)}<textarea name="${name}" rows="3" required maxlength="500">${safe(value)}</textarea></label>`;
const check = (label, name, value) =>
  `<label class="check"><input name="${name}" type="checkbox"${value ? ' checked' : ''}>${safe(label)}</label>`;

/** 将代码和中文名称的映射转为选项，按当前代码标出选中项。 */
function options(map, value) {
  return Object.entries(map)
    .map(
      ([key, label]) =>
        `<option value="${safe(key)}"${key === value ? ' selected' : ''}>${safe(label)}</option>`,
    )
    .join('');
}
const select = (label, name, map, value, attrs = '') =>
  `<label>${safe(label)}<select name="${name}" ${attrs}>${options(map, value)}</select></label>`;
const error = (form, message) => {
  form.querySelector('.form-error').textContent = message;
};

// 页头、分区、空状态、表格和详情列表复用相同的页面结构。
const head = (title, summary, tools = '') =>
  `<div class="page-head"><div><h1>${safe(title)}</h1>${summary ? `<p>${safe(summary)}</p>` : ''}</div><div class="actions">${tools}</div></div>`;
const section = (title, body, tools = '') =>
  `<section class="section"><div class="section-head"><h2>${safe(title)}</h2>${tools}</div>${body}</section>`;
const empty = (title, summary, tools = '', glyph = 'folder') =>
  `<div class="empty">${icon(glyph)}<h2>${safe(title)}</h2><p>${safe(summary)}</p>${tools}</div>`;
const table = (headings, rows) =>
  `<div class="table-scroll"><table class="records"><thead><tr>${headings.map((x) => `<th scope="col" class="${Array.isArray(x) ? x[1] : ''}">${safe(Array.isArray(x) ? x[0] : x)}</th>`).join('')}</tr></thead><tbody>${rows.join('')}</tbody></table></div>`;
const detailList = (items) =>
  `<dl class="field-list">${items.map(([label, value]) => `<div><dt>${safe(label)}</dt><dd>${safe(value)}</dd></div>`).join('')}</dl>`;

// 导航项依次保存标题、图标和可选的功能权限。侧栏过滤和直接访问页面共用这份定义。
const nav = {
  home: ['工作台', 'shield'],
  files: ['全部文件', 'folder', 'MANAGE_FILES'],
  spaces: ['共享空间', 'people', 'MANAGE_FILES'],
  shares: ['我的分享', 'link', 'MANAGE_FILES'],
  access: ['权限管理', 'lock', 'MANAGE_FILES'],
  trash: ['回收站', 'trash', 'MANAGE_FILES'],
  audit: ['审计日志', 'clock', 'VIEW_AUDIT'],
  alerts: ['安全告警', 'alert', 'VIEW_AUDIT'],
  policy: ['安全策略', 'settings', 'MANAGE_POLICY'],
};

/** 按功能权限生成导航，只显示可读的固定空间。底部容量条使用固定演示数据。 */
function sidebar(page) {
  const screenLink = ([key, [name, glyph]]) =>
    `<button type="button" class="nav-item ${key === page ? 'is-active' : ''}" data-action="nav" data-id="${key}" title="${name}"${key === page ? ' aria-current="page"' : ''}>${icon(glyph)}<span>${name}</span></button>`;
  return `<aside class="sidebar"><div class="sidebar-header">${brand()}${button('折叠或展开侧栏', 'sidebar', { glyph: 'panel', style: 'ghost', iconOnly: true })}</div>
    <div class="sidebar-scroll">${can('MANAGE_FILES') ? `<span class="upload-nav-wrap"><button type="button" class="btn primary upload-nav" data-action="upload" title="上传文件">${icon('upload')}<span>上传文件</span></button></span>` : ''}
    <nav aria-label="工作区导航">${Object.entries(nav)
      .filter(([, item]) => !item[2] || can(item[2]))
      .map(screenLink)
      .join('')}</nav>
    ${
      can('MANAGE_FILES')
        ? `<p class="nav-label">固定空间</p>${data()
            .entries.filter(
              (f) =>
                f.kind === 'FOLDER' &&
                ['p4', 'p2'].includes(f.id) &&
                mayView(f),
            )
            .map(
              (f) =>
                `<button type="button" class="nav-item" data-action="open" data-id="${f.id}" title="${safe(f.name)}">${icon('folder')}<span>${safe(f.name)}</span></button>`,
            )
            .join('')}`
        : ''
    }</div>
    <div class="side-bottom">${can('MANAGE_FILES') ? `<div class="storage-line"><span>存储空间</span><span>24.8 / 100 GB · 示例</span></div><progress value="24.8" max="100" aria-label="演示存储使用率"></progress>` : ''}
    <button type="button" class="account" data-action="account"><span class="account-main"><span class="avatar">${safe(user().name.slice(-1))}</span><span class="side-meta">${safe(user().name)}<small>${safe(dept(user().departmentId))} · ${roles[state.role]}</small></span></span><span class="side-meta">${icon('settings')}</span></button></div></aside>`;
}

/** 生成可点击的文件夹卡片。工作台保留的受限演示入口以锁图标区分。 */
function folderCards(folders) {
  return `<div class="grid">${folders.map((f) => `<button type="button" class="folder-card" data-action="open" data-id="${f.id}">${icon(f.restricted && !mayView(f) ? 'lock' : 'folder')}<strong>${safe(f.name)}</strong><small>${safe(f.description || dept(f.departmentId))}</small></button>`).join('')}</div>`;
}

/** 按当前账号还原最近访问顺序，并重新排除已移除或已失权的文件。 */
function recent() {
  return (data().recent[user().id] || []).map(entry).filter(mayView);
}

/** 按文件功能切换工作台。文件成员看到固定空间与最近文件，其他演示身份看到审计与告警概况。 */
function workbench() {
  if (!can('MANAGE_FILES'))
    return (
      head(
        '审计工作台',
        '查看安全事件和团队审计记录。',
        button('查看审计日志', 'nav', { id: 'audit', style: 'primary' }),
      ) +
      stats([
        ['审计事件', data().audits.length],
        [
          '待处理告警',
          data().alerts.filter((a) =>
            ['OPEN', 'IN_PROGRESS'].includes(a.status),
          ).length,
        ],
        [
          '已拦截操作',
          data().audits.filter((a) => a.outcome === 'DENIED').length,
        ],
      ]) +
      section('安全告警', alertsTable(data().alerts.slice(0, 3)))
    );
  const folders = data().entries.filter(
    (f) => f.kind === 'FOLDER' && !f.parentId && (mayView(f) || f.id === 'p3'),
  );
  return `<section class="hero"><h1>让每一份文件，都安全有序。</h1><p>搜索、管理与分享团队文件，从这里开始。</p><form class="composer" data-form="work-search"><div class="composer-main">${icon('search')}<input name="q" aria-label="工作台搜索" placeholder="搜索文件名称或所有者"><span class="quiet">⌘ K</span></div><div class="composer-foot"><small class="quiet">仅搜索你有权访问的文件</small>${submitButton('搜索')}</div></form><div class="actions hero-actions">${button('上传文件', 'upload', { glyph: 'upload' })}${button('新建文件夹', 'folder', { glyph: 'plus' })}${button('查看共享空间', 'nav', { id: 'spaces' })}</div></section>
  ${section('固定空间', folderCards(folders), button('查看全部', 'nav', { id: 'files', style: 'ghost small' }))}
  ${section('最近使用', fileTable(recent().slice(0, 3), false), button('全部文件', 'nav', { id: 'files', style: 'ghost small' }))}
  <div class="strip">${button(isAdmin() ? '查看待审申请' : '查看我的申请', 'requests', { glyph: 'lock', style: 'ghost' })}${isAdmin() ? button('查看安全告警', 'nav', { id: 'alerts', glyph: 'alert', style: 'ghost' }) : ''}</div>`;
}

/** 把调用方已筛选的文件绘制为表格。首页关闭勾选，文件列表则允许批量选择。 */
function fileTable(files, selectable = true) {
  if (!files.length)
    return empty('这里还没有文件', '上传文件后，文件会出现在这里。');
  const labels = [
    ...(selectable ? ['选择'] : []),
    '文件名称',
    ['密级', 'mobile-hide'],
    ['所有者', 'optional'],
    ['最近修改', 'mobile-hide'],
    ['操作', 'right'],
  ];
  return table(
    labels,
    files.map(
      (
        f,
      ) => `<tr data-file-row="${f.id}">${selectable ? `<td><input type="checkbox" data-select-file="${f.id}" aria-label="选择 ${safe(f.name)}"${ui.selected.has(f.id) ? ' checked' : ''}></td>` : ''}<td>
  <button type="button" class="file-name" data-action="open" data-id="${f.id}"><span class="type-icon">${icon('file')}</span><span><strong>${safe(f.name)}</strong><small>${safe(typeOf(f))} · ${bytes(f.sizeBytes)}</small></span></button></td>
  <td class="mobile-hide">${fileLevel(f)}</td><td class="optional">${safe(person(f.ownerId)?.name)}</td><td class="mobile-hide">${formatTime(f.updatedAt)}</td>
  <td class="right"><div class="row-buttons">${selectable ? button('文件操作', 'file-menu', { id: f.id, style: 'ghost small', glyph: 'args', iconOnly: true }) : button('查看', 'open', { id: f.id, style: 'ghost small' })}</div></td></tr>`,
    ),
  );
}

/** 先筛出可读条目，再按业务范围、文件名或所有者及密级等条件缩小结果。输入关键词时允许跨目录查找。 */
function matchingEntries() {
  const mine = user().id;
  const scopes = {
    ALL: () => true,
    MINE: (f) => f.ownerId === mine,
    DEPARTMENT: (f) => f.departmentId === user().departmentId,
    SHARED: (f) => f.shared || Boolean(effectiveGrant(f, 'VIEW')),
    FAVORITES: (f) => (data().favorites[mine] || []).includes(f.id),
    RECENT: (f) => (data().recent[mine] || []).includes(f.id),
  };
  let items = data().entries.filter(mayView).filter(scopes[ui.scope]);
  if (ui.q)
    items = items.filter(
      (f) => includes(f.name, ui.q) || includes(person(f.ownerId)?.name, ui.q),
    );
  else if (ui.parentId) items = items.filter((f) => f.parentId === ui.parentId);
  if (ui.level) items = items.filter((f) => f.securityLevel === ui.level);
  if (ui.type)
    items = items.filter((f) => f.kind === 'FILE' && typeOf(f) === ui.type);
  return items.sort((a, b) =>
    ui.sort === 'NAME_ASC'
      ? a.name.localeCompare(b.name, 'zh-CN')
      : ui.sort === 'SIZE_DESC'
        ? (b.sizeBytes || 0) - (a.sizeBytes || 0)
        : b.updatedAt.localeCompare(a.updatedAt),
  );
}

/** 文件夹单独显示，文件按页排列。条件变化导致总页数减少时把当前页收回有效范围。 */
function fileResults() {
  const items = matchingEntries();
  const folders = items.filter(
    (f) => f.kind === 'FOLDER' && (ui.q || f.parentId === ui.parentId),
  );
  const files = items.filter((f) => f.kind === 'FILE');
  const last = Math.max(1, Math.ceil(files.length / pageSize));
  ui.page = Math.min(ui.page, last);
  const shown = files.slice((ui.page - 1) * pageSize, ui.page * pageSize);
  const isFiltering = ui.q || ui.level || ui.type;
  if (!items.length)
    return isFiltering
      ? empty(
          '没有找到相关文件',
          '试试其他文件名，或清除当前搜索条件。',
          button('清除搜索', 'clear-search'),
          'search',
        )
      : empty('这里还没有文件', '上传文件或切换文件范围。');
  return (
    (ui.selected.size
      ? `<div class="callout inline">已选 ${ui.selected.size} 项 ${button('批量移至回收站', 'batch-trash', { style: 'danger small' })} ${button('取消选择', 'clear-selection', { style: 'ghost small' })}</div>`
      : '') +
    (folders.length ? folderCards(folders) : '') +
    (shown.length
      ? ui.view === 'grid'
        ? `<div class="grid file-table">${shown.map((f) => `<button type="button" class="file-card" data-action="open" data-id="${f.id}">${icon('file')}<strong>${safe(f.name)}</strong><small>${safe(typeOf(f))} · ${bytes(f.sizeBytes)}</small>${fileLevel(f)}</button>`).join('')}</div>`
        : `<div class="file-table">${fileTable(shown)}</div>`
      : '') +
    (files.length
      ? `<div class="table-foot"><span>共 ${files.length} 个文件 · 第 ${ui.page} / ${last} 页</span><div class="actions">${button('上一页', 'page', { id: '-1', style: 'small', disabled: ui.page === 1 })}${button('下一页', 'page', { id: '1', style: 'small', disabled: ui.page === last })}</div></div>`
      : '')
  );
}

/** 文件区与共享空间复用目录、搜索和视图控件，具体结果由 fileResults 生成。 */
function filesPage(page) {
  const folder = entry(ui.parentId);
  const title = folder?.name || (page === 'spaces' ? '共享空间' : '全部文件');
  const scopes = {
    ALL: '全部',
    MINE: '我的文件',
    DEPARTMENT: '部门文件',
    SHARED: '与我共享',
    FAVORITES: '收藏',
    RECENT: '最近访问',
  };
  return (
    head(
      title,
      folder
        ? '全部文件 / ' + folder.name
        : '在一个地方管理你有权访问的工作文件。',
      (folder
        ? button('返回文件', 'nav', { id: 'files', glyph: 'back' })
        : '') +
        button('新建文件夹', 'folder', { glyph: 'plus' }) +
        button('上传文件', 'upload', { style: 'primary', glyph: 'upload' }),
    ) +
    `<div class="filters"><label class="field">${icon('search')}<input type="search" id="file-search" aria-label="搜索文件" placeholder="搜索文件名称或所有者" value="${safe(ui.q)}"></label>
    <div class="actions"><select data-filter="type" aria-label="文件类型">${options({ '': '全部类型', ...Object.fromEntries(fileTypes.map((t) => [t, t])) }, ui.type)}</select><select data-filter="level" aria-label="文件密级">${options({ '': '全部密级', ...securityLevels }, ui.level)}</select><select data-filter="sort" aria-label="排序">${options({ UPDATED_DESC: '最近修改', NAME_ASC: '文件名', SIZE_DESC: '文件大小' }, ui.sort)}</select>
    ${button(ui.view === 'list' ? '切换为网格' : '切换为列表', 'view', { glyph: ui.view === 'list' ? 'grid' : 'list', iconOnly: true })}</div></div>
    ${
      folder
        ? ''
        : `<div class="tabs" aria-label="文件范围">${Object.entries(scopes)
            .map(([key, label]) =>
              button(label, 'scope', {
                id: key,
                style: key === ui.scope ? 'selected small' : 'ghost small',
              }),
            )
            .join('')}</div>`
    }<div id="file-results">${fileResults()}</div>`
  );
}

/** 将一组名称与数值绘制为统计卡片，计数范围由各业务页决定。 */
function stats(items) {
  return `<div class="stat-grid">${items.map(([label, count]) => `<div class="stat"><small>${safe(label)}</small><strong>${safe(count)}</strong></div>`).join('')}</div>`;
}

/** 判断密级与分享范围是否兼容。高度机密不允许分享，持链接访问还需公开密级和策略许可。 */
function sharePolicyAllows(file, audience) {
  return (
    file.securityLevel !== 'RESTRICTED' &&
    (audience === 'LINK'
      ? file.securityLevel === 'PUBLIC' &&
        data().policy.allowPublicLinkForPublicFiles
      : ['INVITED', 'ORGANIZATION'].includes(audience))
  );
}

/** 检查原创建者是否仍能授予该分享包含的全部权限。首次失权就写入撤销时间并记审计，恢复权限也不重开旧链接。 */
function terminateShareIfUnauthorized(share, cause = {}) {
  const file = entry(share.fileId);
  if (
    share.revokedAt ||
    !file ||
    file.trashedAt ||
    share.invalidatedAt ||
    Date.parse(share.expiresAt) <= Date.now() ||
    mayShare(file, share.permission, person(share.creatorId) ?? null)
  )
    return false;
  share.revokedAt = now();
  share.revocationReason = 'CREATOR_PERMISSION_LOST';
  record('SHARE', 'SHARE_AUTHORITY_LOST', share.fileName, 'SUCCESS', '', {
    actorId: cause.actorId ?? null,
    targetId: share.fileId,
    shareId: share.linkToken ? share.id : null,
    aclId: cause.aclId ?? null,
    subjectId: share.creatorId,
    permissions: sharePermissions(share.permission),
    reasonCode: share.revocationReason,
  });
  return true;
}

/** 逐一复核已有分享，仅在确实终止分享时保存。cause 可将失权事件关联到本次撤权操作。 */
function reconcileShares(cause = {}) {
  let changed = false;
  for (const share of data().shares) {
    if (terminateShareIfUnauthorized(share, cause)) changed = true;
  }
  if (changed) save();
}

/** 先处理创建者失权，再按撤销、文件及策略可用性、到期和次数上限计算当前分享状态。 */
function statusOfShare(share) {
  if (terminateShareIfUnauthorized(share)) save();
  if (share.revokedAt) return 'REVOKED';
  const file = entry(share.fileId);
  if (
    !file ||
    file.trashedAt ||
    share.invalidatedAt ||
    !sharePolicyAllows(file, share.audience)
  )
    return 'UNAVAILABLE';
  if (Date.parse(share.expiresAt) <= Date.now()) return 'EXPIRED';
  if (share.maxAccessCount && share.usedAccessCount >= share.maxAccessCount)
    return 'EXHAUSTED';
  return 'ACTIVE';
}

/** 新版链接标识与业务编号分开存放，旧演示存档才回退到分享编号。 */
function linkTokenOf(share) {
  return share.linkToken || share.id;
}

/** 按内部编号查找仅属于当前创建人的分享，供详情、复制和撤销操作共用。 */
function managedShare(id) {
  return can('MANAGE_FILES')
    ? data().shares.find(
        (share) => share.id === id && share.creatorId === user().id,
      )
    : undefined;
}

/** 按访问范围核对接收身份。企业成员需启用，指定邀请还需账号一致且邀请未撤销。通过时返回 null。 */
function shareRecipientDenial(share, account) {
  if (share.audience === 'LINK') return null;
  if (
    account?.status !== 'ACTIVE' ||
    (share.audience === 'INVITED' && account.id !== share.inviteeId)
  )
    return 'SHARE_AUDIENCE_DENIED';
  return share.audience === 'INVITED' && share.invitationRevokedAt
    ? 'SHARE_INVITATION_REVOKED'
    : null;
}

/** 记录分享创建、验证、读取和撤销。管理事件关联受邀人，读取事件关联实际接收人，拒绝记录隐藏文件名。 */
function recordShare(
  action,
  share,
  actorId,
  reasonCode = null,
  permissions = share.permission === 'DOWNLOAD'
    ? ['VIEW', 'DOWNLOAD']
    : ['VIEW'],
) {
  record(
    'SHARE',
    action,
    reasonCode ? null : share.fileName,
    reasonCode ? 'DENIED' : 'SUCCESS',
    '',
    {
      actorId,
      targetId: share.fileId,
      // 旧演示链接曾直接使用内部编号，因此旧记录也要从审计中省略该值。
      shareId: share.linkToken ? share.id : null,
      subjectId: [
        'SHARE_CREATED',
        'SHARE_REVOKED',
        'SHARE_INVITATION_REVOKED',
      ].includes(action)
        ? share.inviteeId || null
        : actorId,
      permissions,
      expiresAt: share.expiresAt,
      reasonCode,
    },
  );
}

/** 已验证的分享每次读取仍要核对状态、凭证、接收人和操作。次数用尽只阻止新的验证，既有有效凭证仍可继续使用。 */
function sharedReadDenial(share, ticket, permission) {
  const status = statusOfShare(share);
  if (!['ACTIVE', 'EXHAUSTED'].includes(status))
    return share.revocationReason === 'CREATOR_PERMISSION_LOST'
      ? share.revocationReason
      : 'SHARE_' + status;
  if (!ticket || ticket.shareId !== share.id || ticket.expiresAt <= Date.now())
    return 'INVALID_SHARE_TICKET';
  const deniedRecipient = shareRecipientDenial(share, person(ticket.actorId));
  if (deniedRecipient) return deniedRecipient;
  if (permission === 'DOWNLOAD' && share.permission !== 'DOWNLOAD')
    return 'DOWNLOAD_NOT_GRANTED';
  if (permission === 'VIEW' && !supportsPreview(entry(share.fileId)))
    return 'PREVIEW_UNSUPPORTED';
  return null;
}

/** 只列出当前用户创建的分享，按最新状态展示到期时间、使用次数和管理入口。 */
function sharesPage() {
  const rows = data()
    .shares.filter((s) => s.creatorId === user().id)
    .map((s) => {
      const status = statusOfShare(s);
      return `<tr><td>${safe(entry(s.fileId)?.name || s.fileName)}</td><td>${badge(shareStates[status], status === 'ACTIVE' ? 'accent' : '')}</td><td>${formatTime(s.expiresAt)}</td><td>${s.usedAccessCount} / ${s.maxAccessCount || '不限'}</td><td class="right">${button('查看分享', 'share-success', { id: s.id, style: 'small' })}</td></tr>`;
    });
  return (
    head('我的分享', '查看链接状态、有效期与访问次数。') +
    (rows.length
      ? table(['文件', '状态', '到期时间', '已访问', ['操作', 'right']], rows)
      : empty(
          '还没有分享链接',
          '从任意可分享文件的详情创建链接。',
          button('进入文件列表', 'nav', { id: 'files' }),
          'link',
        ))
  );
}

/** 列出当前所有者或管理员可见的回收项，保留截止时间按删除时刻和策略天数推算。 */
function trashPage() {
  const rows = data()
    .entries.filter(
      (f) => f.trashedAt && (f.ownerId === user().id || isAdmin()),
    )
    .map(
      (f) =>
        `<tr><td>${safe(f.name)}</td><td>${safe(entry(f.parentId)?.name || '全部文件')}</td><td>${formatTime(f.trashedAt)}</td><td>${formatTime(new Date(Date.parse(f.trashedAt) + data().policy.trashRetentionDays * 86400000).toISOString())}</td><td class="right">${button('恢复', 'restore-trash', { id: f.id, style: 'small' })}${isAdmin() ? button('永久删除', 'purge-file', { id: f.id, style: 'danger small' }) : ''}</td></tr>`,
    );
  return (
    head('回收站', '恢复删除的文件，或查看保留期限。') +
    (rows.length
      ? table(['文件', '原目录', '删除时间', '保留至', ['操作', 'right']], rows)
      : empty('回收站为空', '删除的文件会暂存在这里。', '', 'trash'))
  );
}

/** 按权限生成可用页签。切换身份后若旧页签不再可见，回到申请列表。 */
function accessPage() {
  const tabs = {
    ACL: '文件授权',
    REQUESTS: isAdmin() ? '审批队列' : '我的申请',
    ...(can('MANAGE_USERS')
      ? { MEMBERS: '成员', ROLES: '角色与权限', DEPARTMENTS: '部门' }
      : {}),
  };
  if (!(ui.accessTab in tabs)) ui.accessTab = 'REQUESTS';
  const header = head(
    '权限管理',
    '审批访问、管理成员及其功能权限。',
    ui.accessTab === 'MEMBERS'
      ? button('新增成员', 'member', { style: 'primary', glyph: 'plus' })
      : ui.accessTab === 'DEPARTMENTS'
        ? button('新增部门', 'department', { style: 'primary', glyph: 'plus' })
        : button('打开申请入口', 'enter-request-link', { glyph: 'link' }),
  );
  const bar = `<div class="tabs">${Object.entries(tabs)
    .map(([key, label]) =>
      button(label, 'access-tab', {
        id: key,
        style: key === ui.accessTab ? 'selected' : 'ghost',
      }),
    )
    .join('')}</div>`;
  const views = {
    ACL: fileAclTable,
    REQUESTS: requestsTable,
    MEMBERS: membersTable,
    ROLES: rolesTable,
    DEPARTMENTS: departmentsTable,
  };
  return header + bar + views[ui.accessTab]();
}

/** 仅列出当前账号可以维护直接授权的文件，普通可读文件不会自动进入此列表。 */
function fileAclTable() {
  const files = data().entries.filter(
    (file) => file.kind === 'FILE' && mayManageAcl(file),
  );
  if (!files.length)
    return empty(
      '没有可维护的文件授权',
      '维护授权需要文件所有权或显式管理授权。',
    );
  return table(
    ['文件', ['操作', 'right']],
    files.map(
      (file) =>
        `<tr><td>${safe(file.name)}</td><td class="right">${button('管理授权', 'file-acl', { id: file.id })}</td></tr>`,
    ),
  );
}

/** 审批人可看队列，普通成员仅看本人申请。审批结果与后续授权是否到期或撤销分别显示。 */
function requestsTable() {
  const rows = data()
    .requests.filter(
      (r) => can('APPROVE_ACCESS') || r.applicantId === user().id,
    )
    .map(
      (r) =>
        `<tr><td>${safe(entry(r.fileId)?.name || '受限文件')}</td><td>${safe(person(r.applicantId)?.name)}</td><td>${r.permissions.includes('DOWNLOAD') ? '查看及下载' : '仅查看'}</td><td>${badge(requestStates[r.status], r.status === 'PENDING' ? 'warning' : r.status === 'APPROVED' ? 'accent' : '')}</td><td>${requestGrant(r) ? badge(aclStateLabels[grantStatus(requestGrant(r))]) : '—'}</td><td class="right">${button(r.status === 'PENDING' && mayDecide(r) ? '审批' : '详情', 'request-detail', { id: r.id, style: 'small' })}</td></tr>`,
    );
  return rows.length
    ? table(
        [
          '文件',
          '申请人',
          '申请权限',
          '审批状态',
          '授权状态',
          ['操作', 'right'],
        ],
        rows,
      )
    : empty(
        '暂无访问申请',
        '访问受限时可以提交申请，审批进度会显示在这里。',
        '',
        'lock',
      );
}

/** 将账号关联到部门和角色名称，并展示当前启停状态与编辑入口。 */
function membersTable() {
  return table(
    ['成员', '邮箱', '部门', '角色', '状态', ['操作', 'right']],
    data().users.map(
      (m) =>
        `<tr><td>${safe(m.name)}</td><td>${safe(m.email)}</td><td>${safe(dept(m.departmentId))}</td><td>${roles[m.role]}</td><td>${badge(m.status === 'ACTIVE' ? '正常' : '已停用', m.status === 'ACTIVE' ? 'accent' : '')}</td><td class="right">${button('编辑成员', 'member', { id: m.id, style: 'small' })}</td></tr>`,
    ),
  );
}

/** 按角色汇总成员人数，提供角色级功能权限的查看与编辑入口。 */
function rolesTable() {
  return table(
    ['角色', '成员数', ['操作', 'right']],
    Object.entries(roles).map(
      ([id, name]) =>
        `<tr><td>${name}</td><td>${data().users.filter((m) => m.role === id).length}</td><td class="right">${button('查看功能权限', 'role-edit', { id, style: 'small' })}</td></tr>`,
    ),
  );
}

/** 按部门列出直属成员数和上级部门，便于管理组织层级。 */
function departmentsTable() {
  return table(
    ['部门', '上级部门', '成员数', ['操作', 'right']],
    data().departments.map(
      (d) =>
        `<tr><td>${safe(d.name)}</td><td>${safe(dept(d.parentId))}</td><td>${data().users.filter((m) => m.departmentId === d.id).length}</td><td class="right">${button('编辑部门', 'department', { id: d.id, style: 'small' })}</td></tr>`,
    ),
  );
}

/** 普通成员查看被拒绝的分享活动时隐藏关联编号、权限和期限。返回副本，保留原始演示记录。 */
function auditForViewer(event) {
  if (
    !can('VIEW_AUDIT') &&
    event.category === 'SHARE' &&
    event.outcome === 'DENIED'
  )
    return {
      ...event,
      targetId: null,
      shareId: null,
      permissions: [],
      expiresAt: null,
    };
  return event;
}

/** 先区分本人活动和团队日志，再应用可见字段、关键词与日期筛选。结束日期取上海时区次日零点之前。 */
function filteredAudits(own) {
  return data()
    .audits.filter((a) => !own || a.actorId === user().id)
    .map(auditForViewer)
    .filter(
      (a) =>
        (!ui.auditCategory || a.category === ui.auditCategory) &&
        (!ui.auditOutcome || a.outcome === ui.auditOutcome) &&
        (!ui.auditFrom ||
          Date.parse(a.occurredAt) >=
            Date.parse(ui.auditFrom + 'T00:00:00+08:00')) &&
        (!ui.auditTo ||
          Date.parse(a.occurredAt) <
            Date.parse(ui.auditTo + 'T00:00:00+08:00') + 86400000) &&
        (!ui.auditQuery ||
          [
            person(a.actorId)?.name,
            a.targetName,
            a.action,
            displayAuditAction(a),
            a.targetId,
            a.accessRequestId,
            a.aclId,
            a.shareId,
            a.requestId,
            a.reasonCode,
          ].some((text) => includes(text, ui.auditQuery))),
    );
}

/** 渲染当前筛选后的记录，未命中时返回空状态，保留页面上的筛选控件。 */
function auditTable(own = false) {
  const rows = filteredAudits(own).map(
    (a) =>
      `<tr><td>${formatTime(a.occurredAt)}</td><td>${safe(person(a.actorId)?.name)}</td><td>${safe(displayAuditAction(a))}</td><td>${safe(a.targetName || '不可见文件')}</td><td>${badge(auditOutcomes[a.outcome], a.outcome === 'SUCCESS' ? 'accent' : 'danger')}</td><td class="right">${button('详情', 'audit-detail', { id: a.id, style: 'small' })}</td></tr>`,
  );
  return rows.length
    ? table(['时间', '操作者', '操作', '对象', '结果', ['操作', 'right']], rows)
    : empty('没有匹配的记录', '调整筛选条件，或稍后再查看。', '', 'clock');
}

/** 个人活动与团队审计共用筛选栏。仅团队页展示汇总，有导出权限时再提供 CSV 入口。 */
function auditPage(own = false) {
  return (
    head(
      own ? '个人活动' : '审计日志',
      own ? '查看本人操作与登录记录。' : '每一次关键操作，都有迹可循。',
      !own && can('EXPORT_AUDIT')
        ? button('导出日志', 'export-audit', { style: 'primary' })
        : '',
    ) +
    (!own
      ? stats([
          ['操作记录', data().audits.length],
          [
            '活跃成员',
            new Set(
              data()
                .audits.map((a) => a.actorId)
                .filter(Boolean),
            ).size,
          ],
          [
            '风险拦截',
            data().audits.filter((a) => a.outcome === 'DENIED').length,
          ],
        ])
      : '') +
    `<div class="filters"><label class="field">${icon('search')}<input type="search" id="audit-search" aria-label="搜索审计记录" placeholder="搜索操作者、文件或关联编号" value="${safe(ui.auditQuery)}"></label>
    <div class="actions"><select data-filter="auditCategory" aria-label="审计类别">${options({ '': '全部类别', ...auditCategories }, ui.auditCategory)}</select><select data-filter="auditOutcome" aria-label="操作结果">${options({ '': '全部结果', ...auditOutcomes }, ui.auditOutcome)}</select>
    <input type="date" data-filter="auditFrom" aria-label="开始日期" value="${safe(ui.auditFrom)}"><input type="date" data-filter="auditTo" aria-label="结束日期" value="${safe(ui.auditTo)}"></div></div><div id="audit-results">${auditTable(own)}</div>`
  );
}

/** 按传入顺序展示告警风险、时间和处置状态，首页摘要与告警列表共用。 */
function alertsTable(items) {
  const rows = items.map(
    (a) =>
      `<tr><td>${safe(a.title)}</td><td>${badge(riskLevels[a.risk], a.risk === 'HIGH' ? 'danger' : 'warning')}</td><td>${formatTime(a.occurredAt)}</td><td>${badge(alertStates[a.status], a.status === 'RESOLVED' ? 'accent' : '')}</td><td class="right">${button('告警详情', 'alert-detail', { id: a.id, style: 'small' })}</td></tr>`,
  );
  return rows.length
    ? table(['事件', '风险', '发生时间', '状态', ['操作', 'right']], rows)
    : empty('暂无匹配告警', '可切换告警处理状态。', '', 'alert');
}

/** 按全部告警统计各状态数量，再将用户选择的处理状态应用到下方明细。 */
function alertsPage() {
  return (
    head('安全告警', '跟踪权限拦截、异常登录和完整性失败。') +
    stats([
      ['待处理', data().alerts.filter((a) => a.status === 'OPEN').length],
      [
        '处理中',
        data().alerts.filter((a) => a.status === 'IN_PROGRESS').length,
      ],
      [
        '已关闭',
        data().alerts.filter((a) => ['RESOLVED', 'IGNORED'].includes(a.status))
          .length,
      ],
    ]) +
    `<div class="filters"><div class="actions"><select data-filter="alertStatus" aria-label="告警状态">${options({ '': '全部状态', ...alertStates }, ui.alertStatus)}</select></div></div>` +
    alertsTable(
      data().alerts.filter(
        (a) => !ui.alertStatus || a.status === ui.alertStatus,
      ),
    )
  );
}

/** 将本地策略回填为可编辑表单，文件大小从字节换算为页面使用的 MB。 */
function policyPage() {
  const p = data().policy;
  return (
    head('安全策略', '管理上传、分享及回收期限。') +
    `<div class="profile-grid"><section class="compact-panel"><h2>文件安全</h2><p class="muted">机密和高度机密文件始终要求加密。</p>${form('policy', input('上传大小上限（MB）', 'limit', 'number', p.maxUploadBytes / 1048576, 'required min="1" max="500" step="1"') + input('分享最长天数', 'shareMaxDays', 'number', p.shareMaxDays, 'required min="1" max="30"') + input('回收站保留天数', 'trashRetentionDays', 'number', p.trashRetentionDays, 'required min="1" max="365"') + check('默认加密所有文件', 'encryptAllFiles', p.encryptAllFiles) + check('允许公开级文件创建外链', 'allowPublicLinkForPublicFiles', p.allowPublicLinkForPublicFiles), '保存策略')}</section></div>`
  );
}

/** 生成演示登录页，在模拟会话过期后提示重新登录，也可直接选择内置账号。 */
function loginPage() {
  const continued = ui.sessionExpired
    ? '会话已过期，请重新登录。'
    : '登录企业工作空间，或直接进入演示账号。';
  return `<main class="login"><section class="login-intro">${brand()}<h1>文件有归处。<br>安全有边界。</h1><p class="muted">为团队构建值得信任的文件协作空间。</p><div class="inline">${badge('分级授权', 'accent')}${badge('受控分享')}${badge('全程留痕')}</div></section><section class="login-main"><h1>欢迎回来</h1><p class="muted">${continued}</p>
    <form data-form="login" class="form">${input('企业邮箱', 'email', 'email', '', 'required placeholder="name@example.com"')}${input('演示密码', 'password', 'password', '', 'required autocomplete="off"')}${check('显示密码', 'togglePassword', false)}<p class="form-error" role="alert"></p>${submitButton('登录')}</form>
    <div class="inline">${button('忘记密码？', 'password-reset', { style: 'ghost small' })}</div><div class="compact-panel demo-box"><p class="muted">演示密码为 demo。可直接选择一个演示账号。</p><div class="actions">${demoAccountButtons()}</div></div></section></main>`;
}

/** 展示当前账号的组织资料、主题和个人活动入口，显示名称可单独修改。 */
function profilePage() {
  const u = user();
  return (
    head(
      '个人设置',
      '管理演示账号资料和工作区外观。',
      button('个人活动', 'nav', { id: 'activity' }),
    ) +
    `<div class="profile-grid"><section class="compact-panel"><h2>个人资料</h2>${form(
      'profile',
      input('显示名称', 'name', 'text', u.name, 'required maxlength="32"') +
        detailList([
          ['企业邮箱', u.email],
          ['部门', dept(u.departmentId)],
          ['角色', roles[state.role]],
        ]),
      '保存资料',
    )}</section>
    <section class="compact-panel"><h2>外观与账号</h2><div class="form">${select('主题', 'theme', { dark: '深色', light: '浅色', system: '跟随系统' }, state.theme, 'data-theme-picker')}<div class="actions">${button('修改密码', 'password')}${button('退出登录', 'logout', { style: 'danger' })}</div></div></section></div>`
  );
}

/**
 * 整个原型的渲染入口。先复核分享并应用主题。分享接收页有独立的验证流程，其余页面按会话和功能权限选择视图。
 * 直接打开文件地址时先绘制工作台，再由 openFile 判断能否查看该文件。
 */
function render() {
  reconcileShares();
  setTheme();
  const page = locationPage();
  if (page === 's') {
    renderShareLink();
    return;
  }
  if (page === 'login' || !state.hasSession || user()?.status !== 'ACTIVE') {
    app.innerHTML = loginPage();
    return;
  }
  const pages = {
    home: workbench,
    file: workbench,
    files: () => filesPage(page),
    spaces: () => filesPage(page),
    shares: sharesPage,
    access: accessPage,
    trash: trashPage,
    audit: () => auditPage(false),
    alerts: alertsPage,
    policy: policyPage,
    profile: profilePage,
    activity: () => auditPage(true),
  };
  const required = nav[page]?.[2];
  const content =
    required && !can(required)
      ? empty(
          '暂无访问权限',
          '当前演示角色没有此模块的访问权限。',
          button('返回工作台', 'nav', { id: 'home' }),
          'lock',
        )
      : pages[page]?.() ||
        empty(
          '页面不存在',
          '返回工作台，或从侧栏继续。',
          button('返回工作台', 'nav', { id: 'home' }),
        );
  app.innerHTML = `<div class="shell ${ui.collapsed ? 'collapsed' : ''} ${ui.mobile ? 'nav-open' : ''}">${sidebar(page)}<button type="button" class="nav-scrim" data-action="sidebar" aria-label="关闭导航"></button>
    <div class="workspace"><header class="topbar"><div class="topbar-left"><button type="button" class="btn icon-only ghost mobile-menu" data-action="sidebar" aria-label="打开导航">${icon('menu')}</button><span>企业工作空间</span></div>
    <div class="actions"><span class="pill accent demo-mark"><span class="status-dot"></span>本地演示</span>${can('MANAGE_FILES') ? button('全局搜索', 'search', { style: 'ghost', glyph: 'search', iconOnly: true }) : ''}${button('演示帮助', 'help', { style: 'ghost small' })}</div></header><main class="content">${content}</main></div></div>`;
  if (page === 'file') openFile(location.hash.slice('#file/'.length));
}

/** 打开目录或文件前重新检查权限。受限财务文件夹在原型中指向指定的申请样例，成功查看才更新最近访问和审计。 */
function openFile(id) {
  const requested = entry(id);
  const file =
    requested?.id === 'p3' && !mayView(requested) ? entry('f2') : requested;
  if (!mayView(file)) return showAccessDenial(file, 'VIEW');
  if (file.kind === 'FOLDER') return go('files', { parentId: id });
  data().recent[user().id] = [
    file.id,
    ...(data().recent[user().id] || []).filter((item) => item !== file.id),
  ].slice(0, 12);
  recordFileAccess('FILE_VIEW', file, 'VIEW');
  save();
  fileDetail(file);
}

/** 先记录被拒绝的操作，再决定是否能提示原因和申请入口。非指定申请人无法通过此弹窗查看隐藏文件详情。 */
function showAccessDenial(file, permission, action = 'FILE_VIEW') {
  const denial = denialReason(file, permission);
  recordFileAccess(action, file, permission, denial);
  save();
  if (
    denial.reasonCode === 'NOT_FOUND' ||
    (!mayView(file) && !isRequestable(file))
  ) {
    return openDialog(
      '文件不可见',
      '<p class="muted">此文件已被移除或不可见。</p>',
    );
  }
  const request =
    !mayView(file) && isRequestable(file)
      ? button('申请访问', 'request', { id: file.id, style: 'primary' })
      : '';
  const title =
    permission === 'DOWNLOAD' ? '当前无法下载文件' : '你暂时无法访问此文件';
  return openDialog(
    title,
    `<p class="muted">${accessReasonLabels[denial.reasonCode]}</p><div class="form-actions">${button('返回文件', 'nav', { id: 'files' })}${request}</div>`,
  );
}

/** 为可读文件显示模拟预览和版本信息，再根据下载、分享与编辑权限提供对应操作。 */
function fileDetail(file) {
  const supported = supportsPreview(file);
  const sheet = supported
    ? `<div class="preview-sheet"><small>密屿 / ${safe(entry(file.parentId)?.name || '全部文件')} · 演示预览</small><h3>${safe(file.name.replace(/\.[^.]+$/, ''))}</h3><p>${file.id === 'f1' ? '安全协作，从每一次访问开始。' : '这是业务流程演示中的文件预览。'}</p></div>`
    : `<p class="callout">该格式暂不支持在线预览。有下载权限的用户可以下载演示文件。</p>`;
  const details = detailList([
    ['所有者', person(file.ownerId)?.name],
    ['部门', dept(file.departmentId)],
    ['文件大小', bytes(file.sizeBytes)],
    ['最后修改', formatTime(file.updatedAt)],
    [
      '存储策略',
      file.encrypted ? '要求加密（仅演示策略）' : '无强制加密（演示策略）',
    ],
    [
      '完整性',
      file.integrityStatus === 'VERIFIED' ? '校验通过（演示）' : '未执行校验',
    ],
  ]);
  openDialog(
    file.name,
    `<div class="inline">${fileLevel(file)}${badge('v' + file.versions[0].number)}${badge(mayDownload(file) ? '可预览与下载' : '仅可查看')}</div>${sheet}${details}
  <div class="section"><div class="section-head"><h3>SHA-256</h3>${button('复制摘要', 'copy-hash', { id: file.id, style: 'ghost small' })}</div><p class="mono muted">${safe(file.sha256 || '演示文件暂无摘要')}</p></div>
  <div class="actions">${mayDownload(file) ? button('下载文件', 'download', { id: file.id }) : ''}${mayShare(file) && file.securityLevel !== 'RESTRICTED' ? button('安全分享', 'share', { id: file.id, style: 'primary' }) : ''}${button('版本记录', 'versions', { id: file.id })}${mayEdit(file) || isAdmin() ? button('校验完整性', 'integrity', { id: file.id, style: 'ghost' }) : ''}${mayManageAcl(file) ? button('文件授权', 'file-acl', { id: file.id, style: 'ghost' }) : ''}${mayEdit(file) && file.requestApplicantId ? button('查看申请入口', 'request-link', { id: file.id }) : ''}</div>`,
    'drawer',
  );
}

/** 目标位置包括个人根目录和当前用户可编辑的文件夹，供上传、移动及复制复用。 */
function targetOptions() {
  return {
    '': '全部文件（个人根目录）',
    ...Object.fromEntries(
      data()
        .entries.filter((f) => f.kind === 'FOLDER' && mayEdit(f))
        .map((f) => [f.id, f.name]),
    ),
  };
}

/** 每次打开上传表单都重置队列与进度。当前目录不可选时默认使用个人根目录。 */
function showUpload() {
  ui.uploadQueue = [];
  ui.uploading = false;
  const targets = targetOptions();
  openDialog(
    '上传文件',
    form(
      'upload',
      `<div class="drop" id="drop-zone">${icon('upload')}<strong>拖拽文件到这里</strong>
    <small>单个文件最大 ${bytes(data().policy.maxUploadBytes)} · 仅记录所选文件的名称和大小</small>
    <div class="actions">${button('选择文件', 'choose-files', { style: 'small' })}${button('使用演示文件', 'sample-upload', { style: 'ghost small' })}</div>
    <input name="files" id="uploads" type="file" multiple hidden accept="${fileTypes.map((t) => '.' + t.toLowerCase()).join(',')}"></div>
    ${select('上传位置', 'parentId', targets, Object.hasOwn(targets, ui.parentId) ? ui.parentId : '')}${select('文件密级', 'securityLevel', securityLevels, 'INTERNAL')}${select('指定申请人（可选）', 'requestApplicantId', applicantOptions(), '')}<p class="quiet">指定后，文件仅向已授权成员开放。只有被指定成员可凭入口提交申请。</p><div id="upload-queue" aria-live="polite"></div><p class="upload-status" role="status"></p>`,
      '开始上传',
    ),
  );
}

/** 文件选择、拖放和内置示例共用此入口。队列只展示文件名与大小，模拟上传期间忽略替换。 */
function queueFiles(files) {
  if (ui.uploading || !dialog.querySelector('#upload-queue')) return;
  ui.uploadQueue = files;
  dialog.querySelector('#upload-queue').innerHTML = files
    .map(
      (f) =>
        `<div class="queued"><strong>${safe(f.name)}</strong><small>${bytes(f.size)}</small></div>`,
    )
    .join('');
}

/**
 * 先校验指定申请人、文件大小、后缀和重名冲突，整批通过后才启动模拟进度。
 * 进度完成时创建文件和首个版本的元数据，并逐项记审计。原型不上传、加密或保存所选正文。
 */
function uploadFiles(formElement, values) {
  const queue = ui.uploadQueue;
  if (!queue.length)
    return error(formElement, '请先选择文件，或使用演示文件。');
  const parentId = values.get('parentId');
  const securityLevel = values.get('securityLevel');
  const requestApplicantId = values.get('requestApplicantId') || '';
  if (
    requestApplicantId &&
    !Object.hasOwn(applicantOptions(), requestApplicantId)
  )
    return error(formElement, '请选择有效的企业员工。');
  // 将目标目录已有名称和本批刚检查过的名称放入同一集合，批内同名也会被拒绝。
  const conflict = new Set(
    data()
      .entries.filter((f) => f.parentId === parentId && !f.trashedAt)
      .map((f) => normalize(f.name)),
  );
  for (const file of queue) {
    if (!file.size || file.size > data().policy.maxUploadBytes)
      return error(formElement, file.name + ' 的大小超出限制或为空。');
    if (!fileTypes.includes(typeOf(file)))
      return error(formElement, file.name + ' 的格式不在允许列表内。');
    if (conflict.has(normalize(file.name)))
      return error(
        formElement,
        '同一目录已存在 ' + file.name + '，请先改名或上传新版本。',
      );
    conflict.add(normalize(file.name));
  }
  error(formElement, '');
  ui.uploading = true;
  const progress = formElement.querySelector('.upload-status');
  const submit = formElement.querySelector('[type=submit]');
  submit.disabled = true;
  formElement.querySelector('[data-action=close] span').textContent =
    '取消上传';
  let percent = 0;
  const timer = setInterval(() => {
    // 用户关闭或替换表单表示取消本轮操作，进度定时器不得再创建文件。
    if (!dialog.open || !formElement.isConnected) {
      clearInterval(timer);
      ui.uploading = false;
      return;
    }
    percent = Math.min(100, percent + 25);
    progress.textContent = '模拟上传进度 ' + percent + '%';
    if (percent !== 100) return;
    clearInterval(timer);
    ui.uploading = false;
    const created = queue.map((item) => {
      const id = uid('f');
      const createdAt = now();
      const ownerId = user().id;
      const file = {
        id,
        name: item.name,
        kind: 'FILE',
        ownerId,
        departmentId: user().departmentId,
        parentId,
        securityLevel,
        encrypted:
          data().policy.encryptAllFiles ||
          ['CONFIDENTIAL', 'RESTRICTED'].includes(securityLevel),
        sizeBytes: item.size,
        updatedAt: createdAt,
        // 指定申请人后将文件标记为私有，防止同部门的基础访问绕过申请演示。
        ...(requestApplicantId ? { private: true, requestApplicantId } : {}),
        versions: [
          {
            id: uid('v'),
            number: 1,
            ownerId,
            createdAt,
            sizeBytes: item.size,
            note: '首次上传',
          },
        ],
      };
      data().entries.unshift(file);
      record('FILE', 'FILE_UPLOAD', file.name, 'SUCCESS', '', {
        targetId: id,
        subjectId: requestApplicantId || null,
      });
      return file;
    });
    save();
    go('files', { parentId });
    notify('已登记 ' + created.length + ' 个演示文件');
  }, 170);
}

/** 打开全局搜索并初始化键盘选中位置，空查询默认展示最近访问。 */
function showSearch() {
  ui.searchIndex = 0;
  openDialog(
    '全局搜索',
    `<label class="field">${icon('search')}<input type="search" id="global-search" placeholder="输入文件名或所有者" aria-label="全局搜索文件" autofocus></label>
  <div id="global-results" class="result-list" role="listbox" aria-label="搜索结果"></div><p class="quiet">↑ ↓ 选择 · Enter 打开 · Esc 关闭</p>`,
  );
  updateGlobalSearch();
}

/** 只在可查看范围内搜索文件或所有者。最多显示七条，并把键盘选中位置限制在新结果内。 */
function updateGlobalSearch() {
  const query = dialog.querySelector('#global-search')?.value || '';
  const files = (
    query.trim()
      ? data().entries.filter(
          (f) =>
            mayView(f) &&
            (includes(f.name, query) ||
              includes(person(f.ownerId)?.name, query)),
        )
      : recent()
  ).slice(0, 7);
  ui.searchIndex = Math.min(ui.searchIndex, Math.max(0, files.length - 1));
  dialog.querySelector('#global-results').innerHTML = files.length
    ? files
        .map(
          (f, index) =>
            `<button type="button" role="option" class="btn ghost" data-action="open" data-id="${f.id}" aria-selected="${index === ui.searchIndex}">${icon(f.kind === 'FOLDER' ? 'folder' : 'file')}${safe(f.name)}</button>`,
        )
        .join('')
    : `<p class="callout">没有找到相关文件。 ${button('清除搜索', 'clear-global', { style: 'ghost small' })}</p>`;
}

/** 根据创建者权限和文件密级决定可选范围。创建者具备下载权时，才展示允许接收人下载的选项。 */
function showShare(file) {
  if (
    !state.hasSession ||
    !mayShare(file) ||
    file.securityLevel === 'RESTRICTED'
  )
    return;
  const audience = { INVITED: '仅指定成员', ORGANIZATION: '企业内成员' };
  if (sharePolicyAllows(file, 'LINK')) audience.LINK = '持链接者';
  openDialog(
    '安全分享',
    `<p class="muted">${safe(file.name)} · ${securityLevels[file.securityLevel]}</p>` +
      form(
        'share',
        select('访问范围', 'audience', audience, 'INVITED') +
          select(
            '邀请成员',
            'inviteeId',
            {
              '': '选择企业成员',
              ...Object.fromEntries(
                data()
                  .users.filter(
                    (m) => m.id !== user().id && m.status === 'ACTIVE',
                  )
                  .map((m) => [m.id, m.name + ' · ' + dept(m.departmentId)]),
              ),
            },
            '',
          ) +
          select(
            '访问权限',
            'permission',
            {
              PREVIEW: '仅预览',
              ...(mayDownload(file) ? { DOWNLOAD: '预览及下载' } : {}),
            },
            'PREVIEW',
          ) +
          input(
            '有效期（天）',
            'days',
            'number',
            data().policy.shareMaxDays,
            `required min="1" max="${data().policy.shareMaxDays}"`,
          ) +
          input(
            '访问口令（选填）',
            'password',
            'password',
            '',
            'minlength="6" maxlength="64" autocomplete="off"',
          ) +
          input(
            '最大访问次数（选填）',
            'maxAccessCount',
            'number',
            '',
            'min="1" max="10000" step="1"',
          ) +
          check('为预览启用访问者水印', 'watermark', true) +
          '<p class="callout">链接用于同一浏览器的本地演示。请使用演示口令。</p>',
        '创建分享链接',
        file.id,
      ),
  );
}

/** 使用当前原型页面和分享标识拼接本机接收入口，依赖同一浏览器里的演示数据。 */
function shareURL(share) {
  return location.href.split('#')[0] + '#s/' + linkTokenOf(share);
}

/** 展示分享状态和管理操作。新建成功时额外显示可复制的入口，失权终止时说明旧链接不会恢复。 */
function shareDetail(share, created = false) {
  const status = statusOfShare(share);
  openDialog(
    created ? '分享链接' : '分享详情',
    `<p>${safe(share.fileName)}</p><div class="inline">${badge(shareStates[status], status === 'ACTIVE' ? 'accent' : '')}<small>有效期至 ${formatTime(share.expiresAt)} · ${share.permission === 'PREVIEW' ? '仅预览' : '预览及下载'}</small></div>
    ${share.revocationReason === 'CREATOR_PERMISSION_LOST' ? '<p class="callout">创建者已失去此分享所需权限。恢复权限后可重新创建，旧链接和凭证保持失效。</p>' : ''}
    ${share.audience === 'INVITED' ? `<p class="muted">邀请成员 ${safe(person(share.inviteeId)?.name)} · ${share.invitationRevokedAt ? '邀请已撤销' : '已邀请'}</p>` : ''}
    ${created ? `<label class="form">分享链接<input readonly value="${safe(shareURL(share))}"></label>` : ''}
    <div class="form-actions">${button('返回文件', 'nav', { id: 'files' })}${created ? button('复制链接', 'copy-share', { id: share.id, style: 'primary' }) : ''}${button('打开演示接收页', 'open-share', { id: share.id })}${!share.revokedAt && share.audience === 'INVITED' && !share.invitationRevokedAt ? button('撤销此成员邀请', 'revoke-invitation', { id: share.id }) : ''}${!share.revokedAt ? button('撤销分享', 'revoke-share', { id: share.id, style: 'danger' }) : ''}</div>`,
  );
}

/**
 * 接收页先用地址定位分享，再检查内存中的临时凭证。凭证可用时显示预览，否则按当前分享状态显示验证表单或失效原因。
 * 已有下载失败提示时只刷新页面，避免将同一次反馈再记录为新的预览操作。
 */
function renderShareLink(message = '') {
  const linkToken = location.hash.slice(3);
  const share = data().shares.find((item) => linkTokenOf(item) === linkToken);
  const status = share ? statusOfShare(share) : 'UNAVAILABLE';
  const ticket = ui.shareTicket;
  const back = button('返回工作台', 'nav', { id: 'home' });
  let body;
  if (share && ticket?.shareId === share.id) {
    const reason = sharedReadDenial(share, ticket, 'VIEW');
    if (!message) {
      recordShare('SHARE_PREVIEW', share, ticket.actorId, reason, ['VIEW']);
      save();
    }
    if (!reason || reason === 'PREVIEW_UNSUPPORTED') {
      const file = entry(share.fileId);
      const preview = reason
        ? '<p class="callout">该文件格式暂不支持在线预览。</p>'
        : `<div class="preview-sheet"><small>密屿 · 分享预览（演示）</small><h3>${safe(file.name)}</h3>${share.watermark ? '<p>密屿 · 访问者水印示意</p>' : ''}</div>`;
      body = `<h1>${safe(file.name)}</h1>${preview}<div class="actions">${share.permission === 'DOWNLOAD' ? button('下载分享文件', 'shared-download', { id: share.id, style: 'primary' }) : ''}${button('结束本次会话', 'end-share-session')}${back}</div>`;
    } else {
      ui.shareTicket = null;
      message ||=
        reason === 'INVALID_SHARE_TICKET'
          ? '访问凭证已失效，请重新验证。'
          : reason === 'SHARE_AUDIENCE_DENIED'
            ? '当前接收身份已不具备访问资格。'
            : reason === 'SHARE_INVITATION_REVOKED'
              ? '此成员的邀请已撤销。'
              : '';
    }
  }
  if (!body && status !== 'ACTIVE') {
    body = empty(
      '分享链接不可用',
      share?.revocationReason === 'CREATOR_PERMISSION_LOST'
        ? '创建者已失去此分享所需权限，旧链接与凭证已终止。'
        : share
          ? shareStates[status]
          : '当前浏览器没有这条演示分享。',
      back,
      'lock',
    );
  }
  if (!body) {
    body =
      `<h1>访问分享文件</h1><p class="muted">${share.audience === 'INVITED' ? '仅受邀成员可访问。' : share.audience === 'ORGANIZATION' ? '仅企业成员可访问。' : '持链接者可访问。'}</p>` +
      form(
        'redeem',
        (share.audience !== 'LINK'
          ? select(
              '模拟接收身份',
              'userId',
              {
                '': '请选择',
                ...Object.fromEntries(
                  data()
                    .users.filter((m) => m.status === 'ACTIVE')
                    .map((m) => [m.id, m.name]),
                ),
              },
              '',
              'required',
            )
          : '') +
          (share.passwordHash
            ? input(
                '分享口令',
                'password',
                'password',
                '',
                'required autocomplete="off"',
              )
            : '') +
          `<p class="callout">成功验证后计入一次访问额度。演示凭证最长保留 5 分钟。</p><div>${back}</div>`,
        '验证并打开',
        share.id,
      );
  }
  app.innerHTML = `<main class="public-center"><article class="compact-panel">${brand()}${message ? `<p class="callout" role="status">${safe(message)}</p>` : ''}${body}</article></main>`;
}

/** 浏览器在本地计算演示口令的摘要，用于比对输入。该原型流程仅供合成数据演示。 */
async function digest(value) {
  const raw = await crypto.subtle.digest(
    'SHA-256',
    new TextEncoder().encode(value),
  );
  return Array.from(new Uint8Array(raw), (b) =>
    b.toString(16).padStart(2, '0'),
  ).join('');
}

/** 优先调用浏览器剪贴板。权限不足或环境不支持时改为选中文本，便于用户手动复制。 */
async function copyText(value) {
  try {
    await navigator.clipboard.writeText(value);
    notify('已复制');
  } catch {
    openDialog(
      '复制文本',
      `<label class="form">选中下方内容后复制<input value="${safe(value)}" readonly autofocus data-autoselect></label>`,
    );
    dialog.querySelector('[data-autoselect]').select();
  }
}

/** 共用确认弹窗。用户确认后才由 processForm 按表单名和对象编号执行实际变更。 */
function confirmAction(title, message, name, id, label = '确认') {
  return openDialog(
    title,
    `<p class="muted">${safe(message)}</p>` + form(name, '', label, id),
  );
}

/** 以版本列表首项为当前版本，下载与恢复分别按下载权和编辑权展示。 */
function showVersions(file) {
  openDialog(
    '版本记录',
    `<p class="muted">${safe(file.name)}</p>${file.versions
      .map(
        (
          v,
          index,
        ) => `<article class="version"><div><strong>v${v.number} ${index === 0 ? '· 当前版本' : ''}</strong><small>${formatTime(v.createdAt)} · ${safe(person(v.ownerId)?.name)} · ${bytes(v.sizeBytes)}</small><p class="muted">${safe(v.note)}</p></div>
  <div class="actions">${mayDownload(file) ? button('下载', 'download-version', { id: file.id + '|' + v.id, style: 'ghost small' }) : ''}${index && mayEdit(file) ? button('恢复', 'restore-version', { id: file.id + '|' + v.id, style: 'small' }) : ''}</div></article>`,
      )
      .join('')}
  <div class="form-actions">${button('返回文件详情', 'open', { id: file.id })}${mayEdit(file) ? button('上传新版本', 'new-version', { id: file.id, style: 'primary' }) : ''}</div>`,
    'drawer',
  );
}

/** 生成可切换的内置账号按钮。停用账号不可选，切换面板还会禁用当前账号。 */
function demoAccountButtons(disableCurrent = false) {
  return demoUserIds
    .map((id) => {
      const member = person(id);
      return button(member.name + ' · ' + roles[member.role], 'login-user', {
        id,
        disabled:
          member.status !== 'ACTIVE' || (disableCurrent && id === user().id),
        style: 'small',
      });
    })
    .join('');
}

/** 显示当前演示身份和可切换账号，便于在同一份浏览器数据中演示跨角色操作。 */
function showAccount() {
  openDialog(
    '当前演示账号',
    `<div class="inline"><span class="avatar">${safe(user().name.slice(-1))}</span><strong>${safe(user().name)}</strong>${badge(roles[state.role], 'accent')}</div><div class="actions strip">${button('个人设置', 'nav', { id: 'profile' })}${button('浅色 / 深色', 'toggle-theme')}${button('退出登录', 'logout', { style: 'ghost' })}</div>
  <h3 class="strip">切换演示账号</h3><div class="actions strip">${demoAccountButtons(true)}</div>`,
  );
}

/** 上传时只能指定其他启用且有文件功能的账号为申请人，留空表示不指定。 */
function applicantOptions() {
  return {
    '': '不指定',
    ...Object.fromEntries(
      data()
        .users.filter(
          (member) => member.id !== user().id && isFileMember(member),
        )
        .map((member) => [
          member.id,
          member.name + ' · ' + dept(member.departmentId),
        ]),
    ),
  };
}

/** 所有者为指定申请人展示文件申请入口。地址只定位文件，访问仍需经过查看权限判断。 */
function showRequestLink(file) {
  if (!mayEdit(file) || !file.requestApplicantId) return;
  const url = location.href.split('#')[0] + '#file/' + file.id;
  openDialog(
    '文件申请入口',
    `<p class="muted">指定申请人 ${safe(person(file.requestApplicantId)?.name)}。入口仅用于提交申请，内容访问由有效授权决定。</p>
      <label class="form">申请入口<input readonly value="${safe(url)}"></label><div class="form-actions">
        ${button('返回文件详情', 'open', { id: file.id })}${button('复制申请入口', 'copy-request-link', { id: file.id, style: 'primary' })}
      </div>`,
  );
}

/** 列出该文件全部直接授权及其当前状态。新增授权时仅展示操作者自己具备的权限。 */
function showFileAcl(file) {
  if (!mayManageAcl(file)) return;
  const list = data().grants.filter((g) => g.fileId === file.id);
  const existing = list
    .map(
      (g) =>
        `<div class="version"><div><strong>${safe(person(g.userId)?.name)}</strong><small>${g.permissions.map((p) => aclPermissionLabels[p] || p).join('、')} · ${grantExpiry(g) ? '至 ' + formatTime(grantExpiry(g), true) : '旧样例无有效期限'} · ${aclStateLabels[grantStatus(g)]}</small>${g.accessRequestId ? `<small>由访问审批授予</small>` : ''}</div>${grantStatus(g) === 'ACTIVE' ? button('撤销', 'revoke-acl', { id: g.id, style: 'danger small' }) : ''}</div>`,
    )
    .join('');
  const people = Object.fromEntries(
    data()
      .users.filter(
        (m) =>
          m.id !== file.ownerId &&
          m.role !== 'AUDITOR' &&
          m.status === 'ACTIVE',
      )
      .map((m) => [m.id, m.name]),
  );
  openDialog(
    '文件授权',
    `<p class="muted">${safe(file.name)}</p>${existing}` +
      form(
        'grant',
        select('成员', 'userId', { '': '请选择', ...people }, '', 'required') +
          Object.entries(aclPermissionLabels)
            .filter(([permission]) =>
              hasFilePermission(file, permission, user()),
            )
            .map(([permission, label]) =>
              check(label, 'acl-' + permission, permission === 'VIEW'),
            )
            .join('') +
          aclDurationFields(),
        '添加授权',
        file.id,
      ),
    'drawer',
  );
}

/** 新增和编辑成员共用表单，部门选项来自当前组织数据，只有已有成员才展示账号启停设置。 */
function showMember(member) {
  const departments = Object.fromEntries(
    data().departments.map((d) => [d.id, d.name]),
  );
  openDialog(
    member ? '编辑成员' : '新增成员',
    form(
      'member',
      input('姓名', 'name', 'text', member?.name, 'required maxlength="32"') +
        input(
          '企业邮箱',
          'email',
          'email',
          member?.email,
          'required maxlength="100"',
        ) +
        select('部门', 'departmentId', departments, member?.departmentId) +
        select('角色', 'role', roles, member?.role || 'EMPLOYEE') +
        (member
          ? select(
              '账号状态',
              'status',
              { ACTIVE: '正常', DISABLED: '已停用' },
              member.status,
            )
          : ''),
      '保存成员',
      member?.id,
    ),
    'drawer',
  );
}

// 角色功能决定模块与操作入口，单份文件的直接授权另由 aclPermissionLabels 描述。
const functionPermissions = {
  MANAGE_FILES: '进入文件工作区',
  MANAGE_USERS: '管理组织成员',
  MANAGE_POLICY: '编辑安全策略',
  APPROVE_ACCESS: '审批访问权限',
  VIEW_AUDIT: '查看审计日志',
  EXPORT_AUDIT: '导出审计日志',
  HANDLE_ALERTS: '处置安全告警',
};

/** 优先通过 aclId 找到审批产生的授权。旧记录缺少该编号时再按文件、申请人和截止时间匹配。 */
function requestGrant(request) {
  return data().grants.find(
    (grant) =>
      grant.id === request.aclId ||
      (!request.aclId &&
        request.status === 'APPROVED' &&
        grant.fileId === request.fileId &&
        grant.userId === request.applicantId &&
        grant.expiresAt === request.expiresAt),
  );
}

/** 申请人或审批人可查看申请详情。待审且非本人申请时才向审批人展示决定表单，已批准仍需重新检查文件权限。 */
function showRequest(request) {
  if (!request || (!can('APPROVE_ACCESS') && request.applicantId !== user().id))
    return;
  const file = entry(request.fileId);
  const grant = requestGrant(request);
  const details = detailList([
    ['申请编号', request.id],
    ['文件', file?.name || '受限文件'],
    ['申请人', person(request.applicantId)?.name],
    ['用途', request.reason],
    ['审批状态', requestStates[request.status]],
    ['审批人', person(request.decidedBy)?.name || '—'],
    ['授权状态', grant ? aclStateLabels[grantStatus(grant)] : '—'],
    ['授权截止时间', formatTime(request.expiresAt, true)],
    ['审批说明', request.decisionReason || '—'],
  ]);
  openDialog(
    '访问申请详情',
    details +
      (request.status === 'PENDING' &&
      request.applicantId === user().id &&
      can('APPROVE_ACCESS')
        ? '<p class="callout">不能审批自己的申请。请由其他有审批权限的管理员处理。</p>'
        : '') +
      (request.status === 'PENDING' && mayDecide(request)
        ? form(
            'decision',
            select(
              '审批结果',
              'decision',
              { APPROVE: '批准', REJECT: '驳回' },
              'APPROVE',
            ) +
              aclDurationFields() +
              input(
                '审批说明（驳回时必填）',
                'reason',
                'text',
                '',
                'maxlength="500"',
              ),
            '提交审批',
            request.id,
          )
        : request.status === 'APPROVED' &&
            file &&
            request.applicantId === user().id
          ? `<div class="form-actions">${button(mayView(file) ? '打开文件' : '重新检查访问', 'open', { id: file.id, style: 'primary' })}</div>`
          : ''),
    'drawer',
  );
}

/** 按文件名和版本号生成演示文本供下载，原型没有保存用户选择的原件。 */
function downloadSample(file, version) {
  const blob = new Blob(
    [
      '密屿 · 演示下载\n' +
        file.name +
        '\n版本 v' +
        (version?.number || file.versions[0].number) +
        '\n原型下载使用样例文本。',
    ],
    { type: 'text/plain;charset=utf-8' },
  );
  downloadBlob(blob, file.name + '.demo.txt');
}

/** 将内存中的 Blob 暂时转为下载地址，触发浏览器下载后延迟释放地址。 */
function downloadBlob(blob, name) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1500);
}

/** 按当前团队审计筛选条件生成 CSV，导出后再记录本次操作。每列单独引用和转义，疑似公式的开头按文本处理。 */
function exportAudit() {
  const field = (value) => {
    let normalized = String(value ?? '');
    if (/^[\s]*[=+@-]/.test(normalized)) normalized = "'" + normalized;
    return '"' + normalized.replaceAll('"', '""') + '"';
  };
  if (!can('EXPORT_AUDIT')) return;
  const rows = filteredAudits(false).map((a) => [
    a.occurredAt,
    a.actorId,
    person(a.actorId)?.name,
    a.action,
    displayAuditAction(a),
    a.targetName,
    a.targetId,
    a.outcome,
    a.reasonCode,
    a.requestId,
    a.accessRequestId,
    a.aclId,
    a.shareId,
    a.subjectId,
    a.permissions?.join(' '),
    a.expiresAt,
    a.sourceIp,
    a.detail,
  ]);
  const csv = [
    [
      '时间 (UTC)',
      '操作者编号',
      '操作者',
      '动作代码',
      '操作',
      '对象',
      '文件编号',
      '结果',
      '判定原因',
      '请求追踪号',
      '申请编号',
      '授权编号',
      '分享编号',
      '授权对象编号',
      '权限',
      '授权到期时间 (UTC)',
      '来源 IP',
      '详情',
    ],
    ...rows,
  ]
    .map((row) => row.map(field).join(','))
    .join('\r\n');
  downloadBlob(
    new Blob(['\ufeff' + csv], { type: 'text/csv;charset=utf-8' }),
    '密屿-审计日志.csv',
  );
  record('ADMIN', '导出审计日志', '审计日志');
  save();
  notify('已导出演示日志');
}

/** 列表按钮和右键菜单共用此入口，依据当前文件操作权限展示编辑、复制、分享等选项。 */
function actionMenu(file) {
  openDialog(
    '文件操作',
    `<p class="muted">${safe(file.name)}</p><div class="actions">
    ${button('打开详情', 'open', { id: file.id })}${button((data().favorites[user().id] || []).includes(file.id) ? '取消收藏' : '收藏文件', 'favorite', { id: file.id, glyph: 'star' })}
    ${mayDownload(file) ? button('下载文件', 'download', { id: file.id }) : ''}${mayShare(file) && file.securityLevel !== 'RESTRICTED' ? button('安全分享', 'share', { id: file.id }) : ''}
    ${mayEdit(file) ? button('重命名', 'rename', { id: file.id }) + button('移动', 'move-file', { id: file.id }) + button('移至回收站', 'trash-file', { id: file.id, style: 'danger' }) : ''}
    ${mayDownload(file) ? button('复制到目录', 'copy-file', { id: file.id }) : ''}</div>`,
  );
}

/** 团队审计员或事件本人可查看详情。先按可见范围处理字段，再用业务编号串联文件、申请、授权和分享。 */
function auditDetail(id) {
  const event = data().audits.find((item) => item.id === id);
  if (!event || !(can('VIEW_AUDIT') || event.actorId === user().id)) return;
  const a = auditForViewer(event);
  openDialog(
    '审计详情',
    detailList([
      ['事件编号', a.id],
      ['请求追踪号', a.requestId || '—'],
      ['操作', displayAuditAction(a)],
      ['操作者', person(a.actorId)?.name],
      ['操作者编号', a.actorId || '—'],
      ['对象', a.targetName || '不可见文件'],
      ['文件编号', a.targetId || '—'],
      ['申请编号', a.accessRequestId || '—'],
      ['授权编号', a.aclId || '—'],
      ['分享编号', a.shareId || '—'],
      ['授权对象', person(a.subjectId)?.name || '—'],
      ['动作权限', a.permissions?.join(' / ') || '—'],
      ['授权截止时间', formatTime(a.expiresAt, true)],
      ['操作时间', formatTime(a.occurredAt, true)],
      ['结果', auditOutcomes[a.outcome]],
      ['判定原因', a.reasonCode || '—'],
      ['风险', riskLevels[a.risk]],
      ['来源 IP', a.sourceIp || '本地演示无服务端来源'],
      ['详情', a.detail || '—'],
    ]) +
      (a.targetId
        ? `<div class="form-actions">${button('查看该文件的事件', 'audit-file', { id: a.targetId })}</div>`
        : ''),
    'drawer',
  );
}

/** 展示告警及处理记录。只有具备处置能力且告警尚未关闭时，才提供下一步状态和说明表单。 */
function alertDetail(id) {
  const a = data().alerts.find((item) => item.id === id);
  if (!a) return;
  const changes = {
    ...(a.status === 'OPEN' ? { IN_PROGRESS: '标记为处理中' } : {}),
    RESOLVED: '标记为已处理',
    IGNORED: '忽略',
  };
  openDialog(
    a.title,
    `<p class="muted">${safe(a.description)}</p>` +
      detailList([
        ['风险', riskLevels[a.risk]],
        ['状态', alertStates[a.status]],
        ['发生时间', formatTime(a.occurredAt)],
        ['处理人', person(a.handledBy)?.name || '—'],
        ['处置记录', a.resolution || '—'],
      ]) +
      (can('HANDLE_ALERTS') && ['OPEN', 'IN_PROGRESS'].includes(a.status)
        ? form(
            'alert',
            select('处理结果', 'status', changes, 'RESOLVED') +
              area('处置说明', 'resolution'),
            '提交处置',
            id,
          )
        : ''),
    'drawer',
  );
}

/** 在同一浏览器切换演示账号。清除旧的分享凭证，更新身份和申请页签，记录模拟登录后返回首页。 */
function loginAs(member) {
  if (!member || member.status !== 'ACTIVE')
    return notify('此演示账号已停用。');
  ui.shareTicket = null;
  state.role = member.role;
  state.userId = member.id;
  state.hasSession = true;
  ui.sessionExpired = false;
  ui.accessTab = 'REQUESTS';
  record('LOGIN', '企业邮箱登录', '企业工作空间');
  save();
  go('home');
  notify('当前身份为' + member.name + ' · ' + roles[member.role]);
}

/** 只更新文件结果区域，保留搜索框焦点和现有筛选控件。 */
function redrawFileResults() {
  const result = app.querySelector('#file-results');
  if (result) result.innerHTML = fileResults();
}

/** 按当前页选择个人活动或团队审计，局部更新列表，避免搜索输入被重置。 */
function redrawAuditResults() {
  const result = app.querySelector('#audit-results');
  if (result) result.innerHTML = auditTable(locationPage() === 'activity');
}

/**
 * 点击事件的分发入口。action 对应按钮的 data-action，id 按动作表示文件、成员、分享等对象，trigger 是触发控件。
 * 只读操作可直接渲染详情，需填写或确认的操作先打开表单，随后由 processForm 处理。
 */
function handleAction(action, id, trigger) {
  const file = entry(id);
  const handlers = {
    nav: () => go(id || 'home', { scope: id === 'spaces' ? 'SHARED' : 'ALL' }),
    requests: () => {
      ui.accessTab = 'REQUESTS';
      go('access');
    },
    sidebar: () => {
      if (matchMedia('(max-width: 760px)').matches) ui.mobile = !ui.mobile;
      else ui.collapsed = !ui.collapsed;
      const shell = app.querySelector('.shell');
      shell.classList.toggle('nav-open', ui.mobile);
      shell.classList.toggle('collapsed', ui.collapsed);
    },
    close: closeDialog,
    account: showAccount,
    'login-user': () => {
      if (demoUserIds.includes(id)) loginAs(person(id));
    },
    // 退出或模拟会话过期时同时清除接收页凭证，防止下一位演示用户沿用。
    logout: () => {
      ui.shareTicket = null;
      state.hasSession = false;
      save();
      go('login');
    },
    'toggle-theme': () => {
      state.theme =
        document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
      setTheme();
      save();
    },
    help: () =>
      openDialog(
        '演示帮助',
        `<ol class="help-list"><li>陈默上传合成文件并指定林悦可申请，在详情中复制申请入口。</li><li>切换到林悦提交申请，再由演示管理员审批。</li><li>林悦查看或下载。陈默可撤销授权，林悦重新打开入口验证拒绝。</li><li>周宁从审计详情按文件编号查看完整记录。</li></ol>${button('模拟会话过期', 'session-expire', { style: 'ghost small' })}`,
      ),
    'session-expire': () => {
      ui.shareTicket = null;
      state.hasSession = false;
      ui.sessionExpired = true;
      save();
      go('login');
    },
    search: showSearch,
    'clear-global': () => {
      const input = dialog.querySelector('#global-search');
      input.value = '';
      ui.searchIndex = 0;
      updateGlobalSearch();
      input.focus();
    },
    'clear-search': () => {
      ui.q = '';
      ui.type = '';
      ui.level = '';
      ui.page = 1;
      render();
      app.querySelector('#file-search')?.focus();
    },
    open: () => openFile(id),
    'file-menu': () => actionMenu(file),
    upload: showUpload,
    'choose-files': () => dialog.querySelector('#uploads').click(),
    // 演示文件只需名称和大小，与手动选取的文件共用同一套上传校验。
    'sample-upload': () =>
      queueFiles([
        {
          name: '毕业设计演示资料-' + (data().entries.length + 1) + '.pdf',
          size: 640512,
        },
      ]),
    folder: () => {
      const targets = targetOptions();
      openDialog(
        '新建文件夹',
        form(
          'folder',
          input(
            '名称',
            'name',
            'text',
            '',
            'required maxlength="100" autofocus',
          ) +
            select(
              '所在目录',
              'parentId',
              targets,
              Object.hasOwn(targets, ui.parentId) ? ui.parentId : '',
            ) +
            select('文件密级', 'securityLevel', securityLevels, 'INTERNAL'),
          '创建文件夹',
        ),
      );
    },
    view: () => {
      ui.view = ui.view === 'list' ? 'grid' : 'list';
      render();
    },
    page: () => {
      ui.page = Math.max(1, ui.page + Number(id));
      redrawFileResults();
    },
    scope: () => {
      ui.scope = id;
      ui.parentId = '';
      ui.page = 1;
      ui.selected.clear();
      render();
    },
    'clear-selection': () => {
      ui.selected.clear();
      redrawFileResults();
    },
    'batch-trash': () =>
      confirmAction(
        '批量移至回收站',
        '仅处理当前账号拥有删除权限的选中文件。',
        'trash-files',
        'batch',
        '移至回收站',
      ),
    favorite: () => {
      const list = data().favorites[user().id] || [];
      const had = list.includes(id);
      data().favorites[user().id] = had
        ? list.filter((x) => x !== id)
        : [...list, id];
      save();
      closeDialog();
      redrawFileResults();
      notify(had ? '已取消收藏' : '已收藏');
    },
    'trash-file': () =>
      confirmAction(
        '移至回收站',
        file.name + ' 将被移入回收站，关联分享会失效。',
        'trash-files',
        id,
        '移至回收站',
      ),
    'restore-trash': () =>
      confirmAction(
        '恢复文件',
        '文件将恢复到原目录，原分享仍保持失效。',
        'restore-trash',
        id,
        '恢复',
      ),
    'purge-file': () =>
      openDialog(
        '永久删除文件',
        form(
          'purge-file',
          `<p class="callout">演示记录将永久移除。输入「永久删除」确认。</p>` +
            input('确认文字', 'confirmation', 'text', '', 'required'),
          '永久删除',
          id,
        ),
      ),
    rename: () =>
      openDialog(
        '重命名文件',
        form(
          'rename',
          input(
            '文件名称',
            'name',
            'text',
            file.name,
            'required maxlength="180" autofocus',
          ),
          '保存名称',
          id,
        ),
      ),
    'move-file': () =>
      openDialog(
        '移动文件',
        form(
          'move-file',
          select('目标目录', 'parentId', targetOptions(), file.parentId),
          '移动',
          id,
        ),
      ),
    'copy-file': () =>
      openDialog(
        '复制文件',
        form(
          'copy-file',
          select('目标目录', 'parentId', targetOptions(), ''),
          '复制',
          id,
        ),
      ),
    'copy-hash': () => {
      if (!mayView(file)) return showAccessDenial(file, 'VIEW');
      return file.sha256
        ? copyText(file.sha256)
        : notify('该演示文件暂无摘要。');
    },
    // 触发下载时重新检查权限，避免菜单打开到点击之间授权已经到期。
    download: () => {
      if (!mayDownload(file))
        return showAccessDenial(file, 'DOWNLOAD', 'FILE_DOWNLOAD');
      downloadSample(file);
      recordFileAccess('FILE_DOWNLOAD', file, 'DOWNLOAD');
      save();
      notify('已生成演示下载副本');
    },
    // 历史版本按文件和版本两个编号定位，仍使用当前文件的下载授权。
    'download-version': () => {
      const [fileId, versionId] = id.split('|');
      const f = entry(fileId);
      if (!mayDownload(f))
        return showAccessDenial(f, 'DOWNLOAD', 'FILE_VERSION_DOWNLOAD');
      const version = f.versions.find((v) => v.id === versionId);
      if (!version) return notify('版本当前不可用。');
      downloadSample(f, version);
      recordFileAccess('FILE_VERSION_DOWNLOAD', f, 'DOWNLOAD');
      save();
    },
    versions: () =>
      mayView(file) ? showVersions(file) : showAccessDenial(file, 'VIEW'),
    'new-version': () =>
      openDialog(
        '上传新版本',
        form(
          'new-version',
          input('选择版本文件', 'versionFile', 'file', '', 'required') +
            area('版本说明', 'note'),
          '上传新版本',
          id,
        ),
      ),
    'restore-version': () =>
      confirmAction(
        '恢复历史版本',
        '恢复将创建一个新的当前版本，原版本记录保留。',
        'restore-version',
        id,
        '恢复为新版本',
      ),
    // 完整性按钮仅切换演示状态并留下记录，不对用户文件执行真实校验。
    integrity: () => {
      file.integrityStatus = 'VERIFIED';
      record('INTEGRITY', 'SHA-256 校验', file.name, 'SUCCESS', '模拟通过。');
      save();
      fileDetail(file);
      notify('完整性校验已通过（演示）');
    },
    share: () => showShare(file),
    'share-success': () => {
      const share = managedShare(id);
      if (share) shareDetail(share);
    },
    'copy-share': () => {
      const share = managedShare(id);
      if (share) return copyText(shareURL(share));
    },
    'open-share': () => {
      const share = managedShare(id);
      if (!share) return;
      closeDialog();
      ui.shareTicket = null;
      location.hash = 's/' + linkTokenOf(share);
    },
    'end-share-session': () => {
      ui.shareTicket = null;
      renderShareLink();
    },
    'revoke-share': () => {
      if (!managedShare(id)) return;
      confirmAction(
        '撤销分享',
        '撤销后，已有链接及访问凭证立即失效。',
        'revoke-share',
        id,
        '撤销分享',
      );
    },
    'revoke-invitation': () => {
      if (!managedShare(id)) return;
      confirmAction(
        '撤销此成员邀请',
        '只撤销此成员的分享访问。直接文件授权需在文件授权中单独处理。',
        'revoke-invitation',
        id,
        '撤销邀请',
      );
    },
    // 分享读取使用接收页凭证，不能使用当前工作台用户的直接授权替代。
    'shared-download': () => {
      const share = data().shares.find((item) => item.id === id);
      if (!share || location.hash !== '#s/' + linkTokenOf(share)) return;
      const ticket = ui.shareTicket;
      const reason = sharedReadDenial(share, ticket, 'DOWNLOAD');
      recordShare('SHARE_DOWNLOAD', share, ticket?.actorId ?? null, reason, [
        'DOWNLOAD',
      ]);
      save();
      if (reason) {
        const feedback = {
          DOWNLOAD_NOT_GRANTED: '此分享只允许预览。',
          INVALID_SHARE_TICKET: '访问凭证已失效，请重新验证。',
          SHARE_AUDIENCE_DENIED: '当前接收身份已不具备访问资格。',
          SHARE_INVITATION_REVOKED: '此成员的邀请已撤销。',
        };
        renderShareLink(feedback[reason] || '当前无法下载，请检查分享状态。');
        return;
      }
      downloadSample(entry(share.fileId));
    },
    'request-link': () => showRequestLink(file),
    'copy-request-link': () => {
      if (mayEdit(file) && file.requestApplicantId)
        return copyText(location.href.split('#')[0] + '#file/' + file.id);
    },
    'enter-request-link': () =>
      openDialog(
        '打开申请入口',
        form(
          'request-link',
          input(
            '申请入口地址',
            'url',
            'text',
            '',
            'required autofocus placeholder="#file/…"',
          ),
          '打开入口',
        ),
      ),
    // 打开申请表之前先查现有待审批记录。提交表单时还会再查一次。
    request: () => {
      if (!isRequestable(file) || mayView(file)) return openFile(id);
      const existing = pendingRequest(id);
      if (existing) return showDuplicateRequest(existing);
      openDialog(
        '申请文件访问',
        form(
          'request',
          select(
            '申请权限',
            'permission',
            { VIEW: '仅查看', DOWNLOAD: '查看及下载' },
            'VIEW',
          ) + area('申请原因', 'reason'),
          '提交申请',
          id,
        ),
      );
    },
    'request-detail': () =>
      showRequest(data().requests.find((r) => r.id === id)),
    'file-acl': () => showFileAcl(file),
    'revoke-acl': () =>
      confirmAction(
        '撤销直接授权',
        '此授权将立即停止。接收者的有效分享邀请继续独立生效，需由分享创建者分别撤销。若该授权是创建者分享所需能力的最后来源，相关旧分享会终止。已有的下载副本无法远程收回。',
        'revoke-acl',
        id,
        '撤销授权',
      ),
    'access-tab': () => {
      ui.accessTab = id;
      render();
    },
    member: () => showMember(person(id)),
    department: () => {
      const d = data().departments.find((item) => item.id === id);
      openDialog(
        d ? '编辑部门' : '新增部门',
        form(
          'department',
          input(
            '部门名称',
            'name',
            'text',
            d?.name,
            'required maxlength="64"',
          ) +
            select(
              '上级部门',
              'parentId',
              {
                '': '无',
                ...Object.fromEntries(
                  data()
                    .departments.filter((department) => department.id !== id)
                    .map((department) => [department.id, department.name]),
                ),
              },
              d?.parentId || '',
            ),
          '保存部门',
          id,
        ),
      );
    },
    'role-edit': () =>
      openDialog(
        roles[id],
        form(
          'role',
          Object.entries(functionPermissions)
            .map(([key, label]) =>
              check(label, key, data().rolePermissions[id].includes(key)),
            )
            .join('') +
            '<p class="muted">内置管理员保持全部管理能力。审计员账号保持文件内容隔离。</p>',
          '保存角色权限',
          id,
        ),
      ),
    'audit-detail': () => auditDetail(id),
    // 按文件追溯时移除其他条件，避免前一轮筛选遗漏相关申请、授权或分享事件。
    'audit-file': () => {
      ui.auditQuery = id;
      ui.auditCategory = '';
      ui.auditOutcome = '';
      ui.auditFrom = '';
      ui.auditTo = '';
      closeDialog();
      render();
    },
    'alert-detail': () => alertDetail(id),
    'export-audit': exportAudit,
    'password-reset': () =>
      openDialog(
        '忘记密码',
        form(
          'password-reset',
          input('企业邮箱', 'email', 'email', '', 'required'),
          '提交重置申请',
        ),
      ),
    password: () =>
      openDialog(
        '修改密码',
        form(
          'password',
          input(
            '当前演示密码',
            'currentPassword',
            'password',
            '',
            'required autocomplete="off"',
          ) +
            input(
              '新密码（仅演示）',
              'newPassword',
              'password',
              '',
              'required minlength="8" autocomplete="off"',
            ),
          '确认修改',
        ),
      ),
  };
  handlers[action]?.(trigger);
}

/** 检查同一目录内未删除条目的名称。重命名和移动时传入 except，避免自己与自己冲突。 */
function duplicate(name, parentId, except = '') {
  return data().entries.some(
    (f) =>
      f.id !== except &&
      !f.trashedAt &&
      f.parentId === parentId &&
      normalize(f.name) === normalize(name),
  );
}

/** 常用的表单成功收尾流程。保存状态并关闭弹窗，按需跳转、刷新或重新打开文件，最后展示反馈。 */
function commit(message, { next = '', detail = '' } = {}) {
  save();
  closeDialog();
  if (next) go(next);
  else render();
  if (detail) openFile(detail);
  notify(message);
}

/** 新上传和恢复旧版本都向列表头部追加新记录，同步当前大小与摘要，并清除上一版本的模拟校验状态。 */
function appendVersion(file, sizeBytes, note, sha256 = '') {
  const createdAt = now();
  file.versions.unshift({
    id: uid('v'),
    number: file.versions[0].number + 1,
    ownerId: user().id,
    createdAt,
    sizeBytes,
    note,
    sha256,
  });
  file.sizeBytes = sizeBytes;
  file.sha256 = sha256;
  file.integrityStatus = '';
  file.updatedAt = createdAt;
}

/** 按当前申请人与文件编号定位尚未处理的申请。同一文件上其他人的申请不影响本次判断。 */
function pendingRequest(fileId) {
  return data().requests.find(
    (request) =>
      request.fileId === fileId &&
      request.applicantId === user().id &&
      request.status === 'PENDING',
  );
}

/** 重复提交时记录拦截事件并打开原申请，避免生成第二条待审记录。 */
function showDuplicateRequest(request) {
  record(
    'PERMISSION',
    'ACCESS_REQUEST_DUPLICATE',
    entry(request.fileId).name,
    'DENIED',
    '',
    {
      targetId: request.fileId,
      accessRequestId: request.id,
      subjectId: request.applicantId,
      reasonCode: 'REQUEST_PENDING',
    },
  );
  save();
  showRequest(request);
  notify('已有待审批申请，已打开原申请');
}

/** 审批通过和手动授权共用的写入入口。先检查创建者此前是否已失权，避免新授权让应当终止的旧分享继续生效。 */
function addGrant(
  fileId,
  userId,
  permissions,
  expiresAt = new Date(Date.now() + aclDefaultDays * dayMs).toISOString(),
  accessRequestId = '',
) {
  reconcileShares();
  const grant = {
    id: uid('g'), // 直接授权记录编号，按此编号单独撤销
    fileId, // 本次授权涉及的文件
    userId, // 被授权的成员
    permissions, // 允许该成员执行的文件操作
    expiresAt, // 到达该时刻后授权自动失效
    accessRequestId, // 审批产生的授权关联原申请，手动授权时为空串
    createdAt: now(), // 本条授权的创建时间
  };
  data().grants.unshift(grant);
  return grant;
}

/** 将直接授权映射为统一审计字段。手动授权没有来源申请，关联申请编号留空。 */
function grantContext(grant) {
  return {
    targetId: grant.fileId,
    subjectId: grant.userId,
    aclId: grant.id,
    accessRequestId: grant.accessRequestId || null,
    permissions: grant.permissions,
    expiresAt: grantExpiry(grant),
  };
}

/**
 * 表单提交的分发入口。kind 选择业务处理器，id 定位目标，values 保存本次输入，formNode 用于就地显示错误。
 * 各分支先核对当前状态，再写入演示集合和审计。需要异步计算的分享流程还会确认原表单仍然有效。
 */
async function processForm(kind, id, values, formNode) {
  const file = entry(id);
  const get = (key) => String(values.get(key) || '').trim();
  const reject = (message) => error(formNode, message);
  const [fileId, versionId] = id.split('|');
  const handlers = {
    'work-search': () => go('files', { q: get('q') }),
    login: () => {
      const member = demoUserIds
        .map(person)
        .find((account) => account.email === get('email'));
      if (!member || get('password') !== 'demo')
        return reject('邮箱或演示密码错误。也可以直接选择演示身份。');
      loginAs(member);
    },
    upload: () => uploadFiles(formNode, values),
    folder: () => {
      const name = get('name'),
        parentId = get('parentId');
      if (!name || duplicate(name, parentId))
        return reject('请输入可用且不重复的名称。');
      const folder = {
        id: uid('p'),
        kind: 'FOLDER',
        name,
        parentId,
        ownerId: user().id,
        departmentId: user().departmentId,
        securityLevel: get('securityLevel'),
        updatedAt: now(),
      };
      data().entries.unshift(folder);
      record('FILE', '新建文件夹', name);
      save();
      go('files', { parentId });
      notify('文件夹已创建');
    },
    // 创建时重新检查访问范围、下载能力、受邀账号和限额，不能仅依靠表单中可见的选项。
    share: async () => {
      const audience = get('audience');
      const inviteeId = audience === 'INVITED' ? get('inviteeId') : '';
      const permission = get('permission');
      const days = Number(get('days'));
      const maxAccessCount = Number(get('maxAccessCount'));
      if (
        !state.hasSession ||
        !mayShare(file) ||
        !sharePolicyAllows(file, audience)
      )
        return reject('当前文件权限或策略不允许此分享范围。');
      if (
        !['PREVIEW', 'DOWNLOAD'].includes(permission) ||
        (permission === 'DOWNLOAD' && !mayDownload(file))
      )
        return reject('当前文件不允许授予所选分享权限。');
      if (audience === 'INVITED' && person(inviteeId)?.status !== 'ACTIVE')
        return reject('请先选择有效的邀请成员。');
      if (
        !Number.isInteger(days) ||
        days < 1 ||
        days > data().policy.shareMaxDays ||
        !Number.isInteger(maxAccessCount) ||
        maxAccessCount < 0 ||
        maxAccessCount > 10000
      )
        return reject('请检查分享有效期和访问次数。');
      const passwordHash = get('password') ? await digest(get('password')) : '';
      if (!dialog.open || !formNode.isConnected) return;
      // 业务编号关联分享管理、临时凭证和审计，地址另用独立标识，口令摘要仅供本地验证。
      const share = {
        id: uid('s'), // 内部业务编号，供管理和审计关联
        linkToken: uid('link-'), // 接收页定位此分享使用的独立标识
        fileId: id, // 指向原文件，后续读取时重新判断其可用性
        fileName: file.name, // 创建分享当时的文件名称
        creatorId: user().id, // 需要持续保有分享能力的创建者
        audience, // 限定指定成员、企业内部或持链接者
        inviteeId, // 仅指定成员分享需要接收人编号
        permission, // 仅预览，或允许预览与下载
        createdAt: now(), // 创建这条分享的时间
        expiresAt: new Date(Date.now() + days * 86400000).toISOString(), // 链接截止时间，也是临时凭证的最晚截止点
        passwordHash, // 演示口令的本地摘要，未设置时为空串
        maxAccessCount, // 允许成功验证的总次数，零表示不设上限
        usedAccessCount: 0, // 验证成功才增加，预览和下载不重复扣减
        watermark: values.has('watermark'), // 预览页是否显示水印示意
      };
      data().shares.unshift(share);
      recordShare('SHARE_CREATED', share, user().id);
      save();
      shareDetail(share, true);
      notify('分享链接已创建');
    },
    // 接收人先验证链接、受邀资格和可选口令。失败只记录拒绝原因，不占访问次数。
    redeem: async () => {
      const share = data().shares.find((item) => item.id === id);
      if (!share || location.hash !== '#s/' + linkTokenOf(share))
        return reject('分享链接不可用。');
      const account = share.audience === 'LINK' ? null : person(get('userId'));
      const actorId = account?.id ?? null;
      const refuse = (reason, message) => {
        recordShare('SHARE_REDEEM', share, actorId, reason);
        save();
        return reject(message);
      };
      const unavailableReason = (status) =>
        share.revocationReason === 'CREATOR_PERMISSION_LOST'
          ? share.revocationReason
          : 'SHARE_' + status;
      const status = statusOfShare(share);
      if (status !== 'ACTIVE')
        return refuse(unavailableReason(status), '分享链接不可用。');
      const deniedRecipient = shareRecipientDenial(share, account);
      if (deniedRecipient)
        return refuse(
          deniedRecipient,
          deniedRecipient === 'SHARE_INVITATION_REVOKED'
            ? '此成员的邀请已撤销。'
            : '当前身份不在可访问范围内。',
        );
      const passwordMatches =
        !share.passwordHash ||
        (await digest(get('password'))) === share.passwordHash;
      if (!formNode.isConnected) return;
      if (!passwordMatches)
        return refuse('SHARE_PASSWORD_INVALID', '分享口令错误。');
      // 等待摘要计算期间分享可能到期。再次检查后扣减一次额度，临时凭证不得晚于链接过期。
      const latestStatus = statusOfShare(share);
      if (latestStatus !== 'ACTIVE')
        return refuse(unavailableReason(latestStatus), '分享链接不可用。');
      share.usedAccessCount++;
      ui.shareTicket = {
        shareId: share.id, // 仅供本次验证的分享使用
        actorId, // 演示接收账号，持链接访问时为空
        expiresAt: Math.min( // 毫秒时间戳，取链接与临时凭证中更早的到期时间
          Date.parse(share.expiresAt),
          Date.now() + demoShareSessionMs,
        ),
      };
      recordShare('SHARE_REDEEM', share, actorId);
      save();
      render();
    },
    'revoke-share': () => {
      const share = managedShare(id);
      if (!share) return reject('当前账号不能撤销此分享。');
      statusOfShare(share);
      if (!share.revokedAt) {
        share.revokedAt = now();
        share.revocationReason = 'MANUAL';
        recordShare('SHARE_REVOKED', share, user().id);
      }
      commit('分享已撤销', { next: 'shares' });
    },
    // 单独撤销成员邀请不会删除该成员在文件上的直接授权。
    'revoke-invitation': () => {
      const share = managedShare(id);
      if (!share || share.audience !== 'INVITED')
        return reject('当前账号不能撤销此邀请。');
      if (!share.invitationRevokedAt) {
        share.invitationRevokedAt = now();
        recordShare('SHARE_INVITATION_REVOKED', share, user().id);
      }
      commit('成员邀请已撤销', { next: 'shares' });
    },
    // 申请入口必须指向当前原型的同源同路径地址，只取文件编号交给 openFile。
    'request-link': () => {
      let url;
      try {
        url = new URL(get('url'), location.href);
      } catch {
        return reject('请输入有效的本地申请入口地址。');
      }
      if (
        url.origin !== location.origin ||
        url.pathname !== location.pathname ||
        !/^#file\/[a-zA-Z0-9-]+$/.test(url.hash)
      )
        return reject('此地址不是当前原型的申请入口。');
      closeDialog();
      if (location.hash === url.hash) openFile(url.hash.slice('#file/'.length));
      else location.hash = url.hash;
    },
    // 提交只追加待审记录。选择下载时连同查看一起申请，此时还没有生效的授权。
    request: () => {
      if (!isRequestable(file)) return reject('此文件已被移除或不可见。');
      if (mayView(file)) return reject('你已拥有此文件的查看权限。');
      const existing = pendingRequest(id);
      if (existing) return showDuplicateRequest(existing);
      if (!get('reason')) return reject('请输入申请原因。');
      const permissions =
        get('permission') === 'DOWNLOAD' ? ['VIEW', 'DOWNLOAD'] : ['VIEW'];
      const request = {
        id: uid('r'), // 申请单编号，串联提交、审批与获批后的直接授权
        fileId: id, // 申请访问的文件
        applicantId: user().id, // 当前提出申请的账号
        permissions, // 本次申请的查看或查看及下载权限
        reason: get('reason'), // 申请人填写的用途说明
        status: 'PENDING', // 初始状态待审，处理后改为已批准或已驳回
        createdAt: now(), // 提交时间，与后续的审批时间分开保存
      };
      data().requests.unshift(request);
      record(
        'PERMISSION',
        'ACCESS_REQUEST_SUBMITTED',
        file.name,
        'SUCCESS',
        '',
        {
          targetId: id,
          accessRequestId: request.id,
          subjectId: request.applicantId,
          permissions,
        },
      );
      commit('访问申请已提交', { next: 'access' });
    },
    // 审批人、申请人和文件分别记录。自审与重复处理都会写拒绝事件，仅批准会创建直接授权。
    decision: () => {
      if (!can('APPROVE_ACCESS')) return reject('当前账号没有审批权限。');
      const request = data().requests.find((item) => item.id === id);
      if (!request) return reject('申请当前不可用。');
      const target = entry(request.fileId);
      const context = {
        targetId: request.fileId,
        subjectId: request.applicantId,
        accessRequestId: request.id,
        permissions: request.permissions,
      };
      if (!mayDecide(request)) {
        record(
          'PERMISSION',
          'ACCESS_SELF_APPROVAL_DENIED',
          target?.name,
          'DENIED',
          '',
          { ...context, reasonCode: 'SELF_APPROVAL_FORBIDDEN' },
        );
        save();
        return reject('不能审批自己的申请。');
      }
      if (request.status !== 'PENDING') {
        record(
          'PERMISSION',
          'ACCESS_DECISION_DUPLICATE',
          target?.name,
          'DENIED',
          '',
          { ...context, reasonCode: 'REQUEST_DECIDED' },
        );
        save();
        return reject('这条申请已经处理。');
      }
      const approved = get('decision') === 'APPROVE';
      if (!approved && !get('reason')) return reject('驳回时请填写原因。');
      if (!isEligibleApplicant(target, person(request.applicantId)))
        return reject('文件或申请人当前不可用。');
      const expiresAt = approved ? aclDeadline(values) : null;
      if (approved && !expiresAt) return reject('授权有效期须为 1–30 天。');
      request.status = approved ? 'APPROVED' : 'REJECTED';
      request.decisionReason = get('reason');
      request.decidedAt = now();
      request.decidedBy = user().id;
      if (approved) {
        request.expiresAt = expiresAt;
        // 保存申请与授权两个方向的关联，后续可从审批记录定位具体授权及其到期或撤销状态。
        const grant = addGrant(
          request.fileId,
          request.applicantId,
          request.permissions,
          request.expiresAt,
          request.id,
        );
        request.aclId = grant.id;
        Object.assign(context, grantContext(grant));
      }
      record(
        'PERMISSION',
        approved ? 'ACCESS_REQUEST_APPROVED' : 'ACCESS_REQUEST_REJECTED',
        target.name,
        'SUCCESS',
        '',
        context,
      );
      commit('审批结果已保存');
    },
    // 管理授权的资格与可授予的动作分开核对，操作者不能转授自己不具备的权限。
    grant: () => {
      if (!mayManageAcl(file)) return reject('当前账号没有文件授权权限。');
      const member = person(get('userId'));
      if (
        !member ||
        member.id === file.ownerId ||
        member.status !== 'ACTIVE' ||
        member.role === 'AUDITOR'
      )
        return reject('请选择可授权的企业成员。');
      const expiresAt = aclDeadline(values);
      if (!expiresAt) return reject('授权有效期须为 1–30 天。');
      const permissions = Object.keys(aclPermissionLabels).filter(
        (permission) => values.has('acl-' + permission),
      );
      if (
        !permissions.length ||
        permissions.some(
          (permission) => !hasFilePermission(file, permission, user()),
        )
      )
        return reject('请至少选择一项当前账号可授予的权限。');
      const grant = addGrant(id, member.id, permissions, expiresAt);
      record(
        'PERMISSION',
        'ACL_GRANTED',
        file.name,
        'SUCCESS',
        '',
        grantContext(grant),
      );
      save();
      showFileAcl(file);
      notify('授权已添加');
    },
    // 撤销前后各复核一次分享。只有创建者因此失去最后一份所需权限时，才将终止原因关联到本次撤销。
    'revoke-acl': () => {
      const grant = data().grants.find((item) => item.id === id);
      const target = grant && entry(grant.fileId);
      if (!mayManageAcl(target)) return reject('当前账号没有文件授权权限。');
      if (!grant.revokedAt) {
        reconcileShares();
        grant.revokedAt = now();
        record(
          'PERMISSION',
          'ACL_REVOKED',
          target.name,
          'SUCCESS',
          '',
          grantContext(grant),
        );
        reconcileShares({ actorId: user().id, aclId: grant.id });
        save();
      }
      showFileAcl(target);
      notify('直接授权已撤销，分享邀请单独管理');
    },
    // 批量操作逐个筛选仍可编辑的文件。移入回收站同时标记旧分享失效，恢复文件也不清除此标记。
    'trash-files': () => {
      const ids = id === 'batch' ? [...ui.selected] : [id];
      const items = ids.map(entry).filter(mayEdit);
      if (!items.length) return reject('选中的文件没有可操作项。');
      items.forEach((f) => {
        f.trashedAt = now();
        data()
          .shares.filter((s) => s.fileId === f.id)
          .forEach((s) => {
            s.invalidatedAt = now();
          });
        record('FILE', '移至回收站', f.name);
      });
      ui.selected.clear();
      commit('已移入回收站 ' + items.length + ' 个文件');
    },
    'restore-trash': () => {
      if (duplicate(file.name, file.parentId, id))
        return reject('原目录已有同名文件，先移走或重命名后再恢复。');
      file.trashedAt = '';
      record('FILE', '回收站恢复', file.name);
      commit('文件已恢复');
    },
    'purge-file': () => {
      if (get('confirmation') !== '永久删除') return reject('确认文字不匹配。');
      data().entries = data().entries.filter((f) => f.id !== id);
      record('FILE', '永久删除', file.name);
      commit('演示文件已永久删除');
    },
    rename: () => {
      const name = get('name');
      if (!name || duplicate(name, file.parentId, id))
        return reject('请输入可用且不重复的名称。');
      file.name = name;
      file.updatedAt = now();
      record('FILE', '重命名文件', name);
      commit('已重命名');
    },
    'move-file': () => {
      const parentId = get('parentId');
      if (duplicate(file.name, parentId, id))
        return reject('目标目录已有同名文件。');
      file.parentId = parentId;
      file.updatedAt = now();
      record('FILE', '移动文件', file.name);
      commit('文件已移动');
    },
    // 复制件由当前账号拥有，从新编号和首个版本开始，原件已有的直接授权不会随之迁移。
    'copy-file': () => {
      const parentId = get('parentId');
      if (duplicate(file.name, parentId))
        return reject('目标目录已有同名文件。');
      const created = structuredClone(file),
        copyId = uid('f'),
        createdAt = now();
      Object.assign(created, {
        id: copyId,
        parentId,
        ownerId: user().id,
        departmentId: user().departmentId,
        updatedAt: createdAt,
        shared: false,
        restricted: false,
        private: false,
        requestApplicantId: '',
        versions: [
          {
            ...created.versions[0],
            id: uid('v'),
            number: 1,
            createdAt,
            ownerId: user().id,
            note: '由现有文件复制',
          },
        ],
      });
      data().entries.unshift(created);
      record('FILE', '复制文件', file.name);
      commit('文件已复制');
    },
    'new-version': () => {
      const upload = values.get('versionFile');
      if (
        !upload?.size ||
        upload.size > data().policy.maxUploadBytes ||
        !fileTypes.includes(typeOf(upload))
      )
        return reject('请选择大小和格式符合要求的文件。');
      if (typeOf(upload) !== typeOf(file))
        return reject('新版本应使用相同的文件格式。');
      appendVersion(file, upload.size, get('note'));
      record('FILE', '上传新版本', file.name);
      save();
      showVersions(file);
      notify('已登记新版本');
    },
    // 恢复历史版本会追加新版本，保留全部已有记录供后续追溯。
    'restore-version': () => {
      const f = entry(fileId),
        version = f.versions.find((v) => v.id === versionId);
      appendVersion(
        f,
        version.sizeBytes,
        '恢复自 v' + version.number,
        version.sha256 || '',
      );
      record(
        'FILE',
        '恢复历史版本',
        f.name,
        'SUCCESS',
        '恢复自 v' + version.number,
      );
      save();
      showVersions(f);
      notify('已生成新的当前版本');
    },
    alert: () => {
      const a = data().alerts.find((item) => item.id === id);
      if (!get('resolution')) return reject('请填写处置说明。');
      a.status = get('status');
      a.resolution = get('resolution');
      a.handledBy = user().id;
      a.handledAt = now();
      record('ALERT', '处理安全告警', a.title, 'SUCCESS', a.resolution);
      commit('告警处置已记录');
    },
    member: () => {
      const email = get('email'),
        member = person(id);
      if (
        !get('name') ||
        data().users.some((m) => m.id !== id && m.email === email)
      )
        return reject('请输入姓名并使用未被占用的邮箱。');
      // 保留可用的内置管理账号，避免原型失去跨角色审批和演示维护入口。
      if (
        roleUsers.ADMIN === id &&
        (get('role') !== 'ADMIN' || get('status') !== 'ACTIVE')
      )
        return reject('保留演示管理员账号，否则无法继续跨角色流程。');
      if (demoUserIds.includes(id) && get('role') !== member.role)
        return reject('内置演示账号的角色固定，可新增账号体验角色分配。');
      const payload = {
        name: get('name'),
        email,
        departmentId: get('departmentId'),
        role: get('role'),
        status: get('status') || 'ACTIVE',
      };
      reconcileShares();
      if (member) Object.assign(member, payload);
      else data().users.push({ id: uid('u'), ...payload });
      record('ADMIN', member ? '更新成员' : '新增成员', payload.name);
      reconcileShares({ actorId: user().id });
      commit('成员信息已保存');
    },
    department: () => {
      const name = get('name'),
        parentId = get('parentId');
      if (
        !name ||
        data().departments.some(
          (d) => d.id !== id && d.parentId === parentId && d.name === name,
        )
      )
        return reject('请输入可用且不重复的部门名称。');
      // 从拟定的上级逐层向上查找，遇到本部门说明这次调整将造成循环。
      let ancestor = parentId;
      while (ancestor) {
        if (ancestor === id) return reject('此调整会产生循环层级。');
        ancestor = data().departments.find((d) => d.id === ancestor)?.parentId;
      }
      const existing = data().departments.find((d) => d.id === id);
      if (existing) Object.assign(existing, { name, parentId });
      else data().departments.push({ id: uid('d'), name, parentId });
      record('ADMIN', '更新部门', name);
      commit('部门已保存');
    },
    // 角色权限只接受该角色允许的子集，保存后重新判断创建者是否仍具备分享能力。
    role: () => {
      if (id === 'ADMIN') return reject('内置管理员保留全部必需权限。');
      const allowed =
        id === 'AUDITOR' ? ['VIEW_AUDIT', 'EXPORT_AUDIT'] : ['MANAGE_FILES'];
      reconcileShares();
      data().rolePermissions[id] = allowed.filter((key) => values.has(key));
      record('ADMIN', '更新角色权限', roles[id]);
      reconcileShares({ actorId: user().id });
      commit('角色权限已保存');
    },
    // 表单按 MB 填写，内部按字节比较。原型配置只影响当前浏览器中的演示。
    policy: () => {
      Object.assign(data().policy, {
        maxUploadBytes: Number(get('limit')) * 1048576,
        shareMaxDays: Number(get('shareMaxDays')),
        trashRetentionDays: Number(get('trashRetentionDays')),
        encryptAllFiles: values.has('encryptAllFiles'),
        allowPublicLinkForPublicFiles: values.has(
          'allowPublicLinkForPublicFiles',
        ),
      });
      record('ADMIN', '更新安全策略', '文件安全');
      commit('安全策略已保存');
    },
    profile: () => {
      if (!get('name')) return reject('请输入显示名称。');
      user().name = get('name');
      commit('资料已保存');
    },
    'password-reset': () => {
      closeDialog();
      notify('已模拟提交重置申请。正式系统通过邮件处理。');
    },
    password: () => {
      if (get('currentPassword') !== 'demo')
        return reject('当前演示密码为 demo。');
      closeDialog();
      notify('改密流程演示完成。');
    },
  };
  await handlers[kind]?.();
}

// 统一监听页面事件。各视图通过 innerHTML 重建后，新按钮仍能按 data-action 分发。
document.addEventListener('click', (event) => {
  const trigger = event.target.closest('[data-action]');
  if (trigger)
    handleAction(trigger.dataset.action, trigger.dataset.id || '', trigger);
  else if (event.target === dialog) closeDialog();
});

// 文件行的右键菜单与普通操作按钮共用同一组权限判断。
document.addEventListener('contextmenu', (event) => {
  const row = event.target.closest('[data-file-row]');
  if (row) {
    event.preventDefault();
    actionMenu(entry(row.dataset.fileRow));
  }
});

// 同一张表单处于异步提交期间时忽略重复点击，成功或异常结束后都释放提交标记。
document.addEventListener('submit', async (event) => {
  const formNode = event.target.closest('[data-form]');
  if (!formNode) return;
  event.preventDefault();
  if (formNode.dataset.pending) return;
  formNode.dataset.pending = '1';
  try {
    await processForm(
      formNode.dataset.form,
      formNode.dataset.id || '',
      new FormData(formNode),
      formNode,
    );
  } catch {
    if (formNode.querySelector('.form-error'))
      error(formNode, '演示操作未完成，请重试。');
    else notify('演示操作未完成，请重试。');
  } finally {
    delete formNode.dataset.pending;
  }
});

// 搜索输入只刷新对应结果，文件条件改变后清空旧勾选和页码。
document.addEventListener('input', (event) => {
  const { target } = event;
  if (target.id === 'file-search') {
    ui.q = target.value.trim();
    ui.page = 1;
    ui.selected.clear();
    redrawFileResults();
  }
  if (target.id === 'audit-search') {
    ui.auditQuery = target.value.trim();
    redrawAuditResults();
  }
  if (target.id === 'global-search') {
    ui.searchIndex = 0;
    updateGlobalSearch();
  }
});

// 文件选择、业务筛选、主题和勾选状态共用 change 监听器，按控件标记更新相应状态。
document.addEventListener('change', ({ target }) => {
  if (target.id === 'uploads') queueFiles(Array.from(target.files));
  if (target.dataset.filter) {
    ui[target.dataset.filter] = target.value;
    if (target.dataset.filter.startsWith('audit')) redrawAuditResults();
    else if (target.dataset.filter === 'alertStatus') render();
    else {
      ui.page = 1;
      ui.selected.clear();
      redrawFileResults();
    }
  }
  if (target.dataset.selectFile) {
    if (target.checked) ui.selected.add(target.dataset.selectFile);
    else ui.selected.delete(target.dataset.selectFile);
    redrawFileResults();
    app
      .querySelector(
        '[data-select-file="' + CSS.escape(target.dataset.selectFile) + '"]',
      )
      ?.focus();
  }
  if (target.hasAttribute('data-theme-picker')) {
    state.theme = target.value;
    save();
    setTheme();
  }
  if (target.name === 'togglePassword')
    target.form.querySelector('[name=password]').type = target.checked
      ? 'text'
      : 'password';
});

// 文件成员可在工作区用快捷键搜索。方向键循环选择结果，回车复用正常打开流程。
document.addEventListener('keydown', (event) => {
  if (
    (event.metaKey || event.ctrlKey) &&
    event.key.toLowerCase() === 'k' &&
    state.hasSession &&
    can('MANAGE_FILES') &&
    !['login', 's'].includes(locationPage())
  ) {
    event.preventDefault();
    showSearch();
    return;
  }
  if (
    event.target.id === 'global-search' &&
    ['ArrowUp', 'ArrowDown', 'Enter'].includes(event.key)
  ) {
    const choices = [...dialog.querySelectorAll('[role=option]')];
    if (!choices.length) return;
    event.preventDefault();
    if (event.key === 'Enter') choices[ui.searchIndex]?.click();
    else {
      ui.searchIndex =
        (ui.searchIndex +
          (event.key === 'ArrowDown' ? 1 : -1) +
          choices.length) %
        choices.length;
      updateGlobalSearch();
    }
  }
});

// 仅在上传区域接管拖放事件，离开整个区域才移除高亮。拖放和文件选择共用上传队列。
document.addEventListener('dragover', (event) => {
  const zone = event.target.closest('#drop-zone');
  if (zone) {
    event.preventDefault();
    zone.classList.add('drag-over');
  }
});
document.addEventListener('dragleave', (event) => {
  const zone = event.target.closest('#drop-zone');
  if (zone && !zone.contains(event.relatedTarget))
    zone.classList.remove('drag-over');
});
document.addEventListener('drop', (event) => {
  const zone = event.target.closest('#drop-zone');
  if (zone) {
    event.preventDefault();
    zone.classList.remove('drag-over');
    queueFiles(Array.from(event.dataTransfer.files));
  }
});

// 浏览器前进、后退或应用内跳转改变地址片段时关闭旧弹窗，重新判断当前页面并回到顶部。
window.addEventListener('hashchange', () => {
  closeDialog();
  render();
  window.scrollTo(0, 0);
});

// 初次进入时没有地址变更事件，需要主动绘制首页或地址指定的页面。
render();
