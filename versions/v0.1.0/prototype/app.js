const app = document.querySelector('#app');
const dialog = document.querySelector('#overlay');
const notice = document.querySelector('#notice');
const storageKey = 'miyu-prototype-v1';
const state = loadState();
const ui = {
  page: 1,
  view: 'list',
  mobile: false,
  collapsed: false,
  q: '',
  type: '',
  level: '',
  sort: 'UPDATED_DESC',
  scope: 'ALL',
  parentId: '',
  auditCategory: '',
  auditOutcome: '',
  auditFrom: '',
  auditTo: '',
  auditQuery: '',
  alertStatus: '',
  accessTab: 'REQUESTS',
  selected: new Set(),
  uploadQueue: [],
  uploading: false,
  searchIndex: 0,
  shareTicket: '',
};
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
const pageSize = 6;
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

function loadState() {
  try {
    const saved = JSON.parse(localStorage.getItem(storageKey));
    if (saved?.data) return saved;
  } catch {}
  return {
    data: structuredClone(seedState),
    role: 'ADMIN',
    theme: 'dark',
    hasSession: true,
  };
}
function save() {
  try {
    localStorage.setItem(storageKey, JSON.stringify(state));
  } catch {}
}
function safe(value = '') {
  return String(value ?? '').replace(
    /[&<>"']/g,
    (char) =>
      ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[
        char
      ],
  );
}
function icon(name) {
  return `<svg class="icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${iconPaths[name] || iconPaths.file}</svg>`;
}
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
const submitButton = (label) =>
  `<button class="btn primary" type="submit">${safe(label)}</button>`;
const badge = (label, tone = '') =>
  `<span class="pill ${tone}">${safe(label)}</span>`;
const brand = () =>
  `<div class="brand"><span class="brand-mark">${icon('shield')}</span><span>密屿</span></div>`;
const data = () => state.data;
const entry = (id) => data().entries.find((item) => item.id === id);
const person = (id) => data().users.find((item) => item.id === id);
const user = () => person(roleUsers[state.role]);
const dept = (id) =>
  data().departments.find((item) => item.id === id)?.name || '—';
const can = (permission) =>
  (data().rolePermissions[state.role] || []).includes(permission);
const isAdmin = () => state.role === 'ADMIN';
const uid = (prefix) =>
  prefix +
  (crypto.randomUUID?.() ||
    Date.now().toString(36) + Math.random().toString(36).slice(2));
const now = () => new Date().toISOString();
const typeOf = (file) => file.name.split('.').pop().toUpperCase();
const normalize = (text) =>
  String(text || '')
    .trim()
    .toLocaleLowerCase();
const includes = (text, q) => normalize(text).includes(normalize(q));
const formatTime = (date) =>
  date
    ? new Intl.DateTimeFormat('zh-CN', {
        dateStyle: 'short',
        timeStyle: 'short',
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

function grantsFor(file) {
  return data().grants.filter(
    (g) =>
      g.fileId === file.id &&
      g.userId === user().id &&
      (!g.expiresAt || Date.parse(g.expiresAt) > Date.now()),
  );
}
function mayView(file) {
  if (!file || file.trashedAt || !can('MANAGE_FILES')) return false;
  if (
    file.ownerId === user().id ||
    grantsFor(file).some((g) => g.permissions.includes('VIEW'))
  )
    return true;
  if (file.restricted || file.private) return false;
  return file.shared || file.departmentId === user().departmentId;
}
function mayEdit(file) {
  return mayView(file) && file.ownerId === user().id;
}
function mayDownload(file) {
  return (
    mayView(file) &&
    (!file.restricted ||
      file.ownerId === user().id ||
      grantsFor(file).some((g) => g.permissions.includes('DOWNLOAD')))
  );
}
function record(
  category,
  action,
  targetName,
  outcome = 'SUCCESS',
  detail = '',
) {
  data().audits.unshift({
    id: uid('e'),
    actorId: user().id,
    category,
    action,
    targetName,
    outcome,
    detail,
    occurredAt: now(),
    risk: outcome === 'DENIED' ? 'HIGH' : 'LOW',
  });
}
let noticeTimer;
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
function setTheme() {
  document.documentElement.dataset.theme =
    state.theme === 'system'
      ? matchMedia('(prefers-color-scheme: dark)').matches
        ? 'dark'
        : 'light'
      : state.theme;
}
matchMedia('(prefers-color-scheme: dark)').addEventListener('change', setTheme);
function locationPage() {
  return location.hash.slice(1).split('/')[0] || 'home';
}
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
function openDialog(title, body, mode = '') {
  dialog.className = mode;
  dialog.innerHTML = `<div class="dialog-inner"><header class="dialog-head"><h2 id="dialog-title">${safe(title)}</h2>${button('关闭', 'close', { style: 'ghost', glyph: 'close', iconOnly: true })}</header>${body}</div>`;
  if (!dialog.open) dialog.showModal();
  dialog.querySelector('[autofocus]')?.focus();
}
function closeDialog() {
  if (dialog.open) dialog.close();
}
function form(name, body, label, id = '') {
  return `<form class="form" data-form="${name}" data-id="${safe(id)}">${body}<p class="form-error" role="alert"></p><div class="form-actions">${name === 'redeem' ? '' : button('取消', 'close', { style: 'ghost cancel-form' })}${submitButton(label)}</div></form>`;
}
const input = (label, name, type = 'text', value = '', attrs = '') =>
  `<label>${safe(label)}<input name="${name}" type="${type}" value="${safe(value)}" ${attrs}></label>`;
const area = (label, name, value = '') =>
  `<label>${safe(label)}<textarea name="${name}" rows="3" required maxlength="500">${safe(value)}</textarea></label>`;
const check = (label, name, value) =>
  `<label class="check"><input name="${name}" type="checkbox"${value ? ' checked' : ''}>${safe(label)}</label>`;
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
function folderCards(folders) {
  return `<div class="grid">${folders.map((f) => `<button type="button" class="folder-card" data-action="open" data-id="${f.id}">${icon(f.restricted && !mayView(f) ? 'lock' : 'folder')}<strong>${safe(f.name)}</strong><small>${safe(f.description || dept(f.departmentId))}</small></button>`).join('')}</div>`;
}
function recent() {
  return (data().recent[user().id] || []).map(entry).filter(mayView);
}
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
function matchingEntries() {
  const mine = user().id;
  const scopes = {
    ALL: () => true,
    MINE: (f) => f.ownerId === mine,
    DEPARTMENT: (f) => f.departmentId === user().departmentId,
    SHARED: (f) => f.shared || grantsFor(f).length,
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
function stats(items) {
  return `<div class="stat-grid">${items.map(([label, count]) => `<div class="stat"><small>${safe(label)}</small><strong>${safe(count)}</strong></div>`).join('')}</div>`;
}
function statusOfShare(share) {
  if (share.revokedAt) return 'REVOKED';
  const file = entry(share.fileId);
  if (!file || file.trashedAt || share.invalidatedAt) return 'UNAVAILABLE';
  if (Date.parse(share.expiresAt) <= Date.now()) return 'EXPIRED';
  if (share.maxAccessCount && share.usedAccessCount >= share.maxAccessCount)
    return 'EXHAUSTED';
  return 'ACTIVE';
}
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
function accessPage() {
  const tabs = {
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
        : '',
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
    REQUESTS: requestsTable,
    MEMBERS: membersTable,
    ROLES: rolesTable,
    DEPARTMENTS: departmentsTable,
  };
  return header + bar + views[ui.accessTab]();
}
function requestsTable() {
  const rows = data()
    .requests.filter(
      (r) => can('APPROVE_ACCESS') || r.applicantId === user().id,
    )
    .map(
      (r) =>
        `<tr><td>${safe(entry(r.fileId)?.name || '受限文件')}</td><td>${safe(person(r.applicantId)?.name)}</td><td>${r.permissions.includes('DOWNLOAD') ? '查看及下载' : '仅查看'}</td><td>${badge(requestStates[r.status], r.status === 'PENDING' ? 'warning' : r.status === 'APPROVED' ? 'accent' : '')}</td><td class="right">${button(r.status === 'PENDING' && can('APPROVE_ACCESS') ? '审批' : '详情', 'request-detail', { id: r.id, style: 'small' })}</td></tr>`,
    );
  return rows.length
    ? table(['文件', '申请人', '申请权限', '状态', ['操作', 'right']], rows)
    : empty(
        '暂无访问申请',
        '访问受限时可以提交申请，审批进度会显示在这里。',
        '',
        'lock',
      );
}
function membersTable() {
  return table(
    ['成员', '邮箱', '部门', '角色', '状态', ['操作', 'right']],
    data().users.map(
      (m) =>
        `<tr><td>${safe(m.name)}</td><td>${safe(m.email)}</td><td>${safe(dept(m.departmentId))}</td><td>${roles[m.role]}</td><td>${badge(m.status === 'ACTIVE' ? '正常' : '已停用', m.status === 'ACTIVE' ? 'accent' : '')}</td><td class="right">${button('编辑成员', 'member', { id: m.id, style: 'small' })}</td></tr>`,
    ),
  );
}
function rolesTable() {
  return table(
    ['角色', '成员数', ['操作', 'right']],
    Object.entries(roles).map(
      ([id, name]) =>
        `<tr><td>${name}</td><td>${data().users.filter((m) => m.role === id).length}</td><td class="right">${button('查看功能权限', 'role-edit', { id, style: 'small' })}</td></tr>`,
    ),
  );
}
function departmentsTable() {
  return table(
    ['部门', '上级部门', '成员数', ['操作', 'right']],
    data().departments.map(
      (d) =>
        `<tr><td>${safe(d.name)}</td><td>${safe(dept(d.parentId))}</td><td>${data().users.filter((m) => m.departmentId === d.id).length}</td><td class="right">${button('编辑部门', 'department', { id: d.id, style: 'small' })}</td></tr>`,
    ),
  );
}
function filteredAudits(own) {
  return data()
    .audits.filter((a) => !own || a.actorId === user().id)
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
          [person(a.actorId)?.name, a.targetName, a.action].some((text) =>
            includes(text, ui.auditQuery),
          )),
    );
}
function auditTable(own = false) {
  const rows = filteredAudits(own).map(
    (a) =>
      `<tr><td>${formatTime(a.occurredAt)}</td><td>${safe(person(a.actorId)?.name)}</td><td>${safe(a.action)}</td><td>${safe(a.targetName)}</td><td>${badge(auditOutcomes[a.outcome], a.outcome === 'SUCCESS' ? 'accent' : 'danger')}</td><td class="right">${button('详情', 'audit-detail', { id: a.id, style: 'small' })}</td></tr>`,
  );
  return rows.length
    ? table(['时间', '操作者', '操作', '对象', '结果', ['操作', 'right']], rows)
    : empty('没有匹配的记录', '调整筛选条件，或稍后再查看。', '', 'clock');
}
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
          ['活跃成员', new Set(data().audits.map((a) => a.actorId)).size],
          [
            '风险拦截',
            data().audits.filter((a) => a.outcome === 'DENIED').length,
          ],
        ])
      : '') +
    `<div class="filters"><label class="field">${icon('search')}<input type="search" id="audit-search" aria-label="搜索审计记录" placeholder="搜索操作者或文件" value="${safe(ui.auditQuery)}"></label>
    <div class="actions"><select data-filter="auditCategory" aria-label="审计类别">${options({ '': '全部类别', ...auditCategories }, ui.auditCategory)}</select><select data-filter="auditOutcome" aria-label="操作结果">${options({ '': '全部结果', ...auditOutcomes }, ui.auditOutcome)}</select>
    <input type="date" data-filter="auditFrom" aria-label="开始日期" value="${safe(ui.auditFrom)}"><input type="date" data-filter="auditTo" aria-label="结束日期" value="${safe(ui.auditTo)}"></div></div><div id="audit-results">${auditTable(own)}</div>`
  );
}
function alertsTable(items) {
  const rows = items.map(
    (a) =>
      `<tr><td>${safe(a.title)}</td><td>${badge(riskLevels[a.risk], a.risk === 'HIGH' ? 'danger' : 'warning')}</td><td>${formatTime(a.occurredAt)}</td><td>${badge(alertStates[a.status], a.status === 'RESOLVED' ? 'accent' : '')}</td><td class="right">${button('告警详情', 'alert-detail', { id: a.id, style: 'small' })}</td></tr>`,
  );
  return rows.length
    ? table(['事件', '风险', '发生时间', '状态', ['操作', 'right']], rows)
    : empty('暂无匹配告警', '可切换告警处理状态。', '', 'alert');
}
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
function policyPage() {
  const p = data().policy;
  return (
    head('安全策略', '管理上传、分享及回收期限。') +
    `<div class="profile-grid"><section class="compact-panel"><h2>文件安全</h2><p class="muted">机密和高度机密文件始终要求加密。</p>${form('policy', input('上传大小上限（MB）', 'limit', 'number', p.maxUploadBytes / 1048576, 'required min="1" max="500" step="1"') + input('分享最长天数', 'shareMaxDays', 'number', p.shareMaxDays, 'required min="1" max="30"') + input('回收站保留天数', 'trashRetentionDays', 'number', p.trashRetentionDays, 'required min="1" max="365"') + check('默认加密所有文件', 'encryptAllFiles', p.encryptAllFiles) + check('允许公开级文件创建外链', 'allowPublicLinkForPublicFiles', p.allowPublicLinkForPublicFiles), '保存策略')}</section></div>`
  );
}
function loginPage() {
  const continued = ui.sessionExpired
    ? '会话已过期，请重新登录。'
    : '登录企业工作空间，或直接进入演示账号。';
  return `<main class="login"><section class="login-intro">${brand()}<h1>文件有归处。<br>安全有边界。</h1><p class="muted">为团队构建值得信任的文件协作空间。</p><div class="inline">${badge('分级授权', 'accent')}${badge('受控分享')}${badge('全程留痕')}</div></section><section class="login-main"><h1>欢迎回来</h1><p class="muted">${continued}</p>
    <form data-form="login" class="form">${input('企业邮箱', 'email', 'email', '', 'required placeholder="name@example.com"')}${input('演示密码', 'password', 'password', '', 'required autocomplete="off"')}${check('显示密码', 'togglePassword', false)}<p class="form-error" role="alert"></p>${submitButton('登录')}</form>
    <div class="inline">${button('忘记密码？', 'password-reset', { style: 'ghost small' })}</div><div class="compact-panel demo-box"><p class="muted">演示密码为 demo。可直接选择一种角色。</p><div class="actions">${Object.entries(
      roles,
    )
      .map(([id, label]) => button(label, 'login-role', { id, style: 'small' }))
      .join('')}</div></div></section></main>`;
}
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
function render() {
  setTheme();
  const page = locationPage();
  if (page === 's') {
    renderShareLink();
    return;
  }
  if (page === 'login' || !state.hasSession) {
    app.innerHTML = loginPage();
    return;
  }
  const pages = {
    home: workbench,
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
}
function openFile(id) {
  const file = entry(id);
  if (!file)
    return openDialog(
      '文件不存在',
      '<p class="muted">此文件已被移除或不可见。</p>',
    );
  if (!mayView(file)) {
    if (file.restricted && can('MANAGE_FILES')) {
      const target = file.kind === 'FOLDER' ? entry('f2') : file;
      if (mayView(target)) return openFile(target.id);
      record(
        'PERMISSION',
        '访问文件',
        target.name,
        'DENIED',
        '缺少查看权限，演示访问已拦截。',
      );
      save();
      return openDialog(
        '你暂时无法访问此文件',
        `<p class="muted">文件所有者尚未授予你访问权限。</p><div class="form-actions">${button('返回文件', 'nav', { id: 'files' })}${button('申请访问', 'request', { id: target.id, style: 'primary' })}</div>`,
      );
    }
    return openDialog('文件不存在', '<p class="muted">该文件当前不可见。</p>');
  }
  if (file.kind === 'FOLDER') return go('files', { parentId: id });
  data().recent[user().id] = [
    id,
    ...(data().recent[user().id] || []).filter((item) => item !== id),
  ].slice(0, 12);
  save();
  fileDetail(file);
}
function fileDetail(file) {
  const supported = ['PDF', 'PNG', 'JPG', 'JPEG', 'TXT'].includes(typeOf(file));
  const sheet = supported
    ? `<div class="preview-sheet"><small>密屿 / ${safe(entry(file.parentId)?.name || '全部文件')} · 演示预览</small><h3>${safe(file.name.replace(/\.[^.]+$/, ''))}</h3><p>${file.id === 'f1' ? '安全协作，从每一次访问开始。' : '这是业务流程演示中的文件预览。'}</p></div>`
    : `<p class="callout">该格式暂不支持在线预览。有下载权限的用户可以下载演示文件。</p>`;
  const details = detailList([
    ['所有者', person(file.ownerId)?.name],
    ['部门', dept(file.departmentId)],
    ['文件大小', bytes(file.sizeBytes)],
    ['最后修改', formatTime(file.updatedAt)],
    ['加密状态', file.encrypted ? '已加密（演示）' : '未加密（演示）'],
    [
      '完整性',
      file.integrityStatus === 'VERIFIED' ? '校验通过（演示）' : '未执行校验',
    ],
  ]);
  openDialog(
    file.name,
    `<div class="inline">${fileLevel(file)}${badge('v' + file.versions[0].number)}${badge(mayDownload(file) ? '可预览与下载' : '仅可查看')}</div>${sheet}${details}
  <div class="section"><div class="section-head"><h3>SHA-256</h3>${button('复制摘要', 'copy-hash', { id: file.id, style: 'ghost small' })}</div><p class="mono muted">${safe(file.sha256 || '演示文件暂无摘要')}</p></div>
  <div class="actions">${mayDownload(file) ? button('下载文件', 'download', { id: file.id }) : ''}${mayEdit(file) && file.securityLevel !== 'RESTRICTED' ? button('安全分享', 'share', { id: file.id, style: 'primary' }) : ''}${button('版本记录', 'versions', { id: file.id })}${mayEdit(file) || isAdmin() ? button('校验完整性', 'integrity', { id: file.id, style: 'ghost' }) : ''}${mayEdit(file) || isAdmin() ? button('文件授权', 'file-acl', { id: file.id, style: 'ghost' }) : ''}</div>`,
    'drawer',
  );
}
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
    ${select('上传位置', 'parentId', targets, Object.hasOwn(targets, ui.parentId) ? ui.parentId : '')}${select('文件密级', 'securityLevel', securityLevels, 'INTERNAL')}<div id="upload-queue" aria-live="polite"></div><p class="upload-status" role="status"></p>`,
      '开始上传',
    ),
  );
}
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
function uploadFiles(formElement, values) {
  const queue = ui.uploadQueue;
  if (!queue.length)
    return error(formElement, '请先选择文件，或使用演示文件。');
  const parentId = values.get('parentId');
  const securityLevel = values.get('securityLevel');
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
      record('FILE', '文件上传', file.name);
      return file;
    });
    save();
    go('files', { parentId });
    notify('已登记 ' + created.length + ' 个演示文件');
  }, 170);
}
function showSearch() {
  ui.searchIndex = 0;
  openDialog(
    '全局搜索',
    `<label class="field">${icon('search')}<input type="search" id="global-search" placeholder="输入文件名或所有者" aria-label="全局搜索文件" autofocus></label>
  <div id="global-results" class="result-list" role="listbox" aria-label="搜索结果"></div><p class="quiet">↑ ↓ 选择 · Enter 打开 · Esc 关闭</p>`,
  );
  updateGlobalSearch();
}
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
function showShare(file) {
  const audience = { INVITED: '仅指定成员', ORGANIZATION: '企业内成员' };
  if (
    file.securityLevel === 'PUBLIC' &&
    data().policy.allowPublicLinkForPublicFiles
  )
    audience.LINK = '持链接者';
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
function shareURL(share) {
  return location.href.split('#')[0] + '#s/' + share.id;
}
function shareDetail(share) {
  const status = statusOfShare(share);
  openDialog(
    '分享' + (status === 'ACTIVE' ? '链接' : '详情'),
    `<p>${safe(share.fileName)}</p><div class="inline">${badge(shareStates[status], status === 'ACTIVE' ? 'accent' : '')}<small>有效期至 ${formatTime(share.expiresAt)} · ${share.permission === 'PREVIEW' ? '仅预览' : '预览及下载'}</small></div><p class="callout mono">${safe(shareURL(share))}</p>
    <div class="form-actions">${button('返回文件', 'nav', { id: 'files' })}${status === 'ACTIVE' ? button('复制链接', 'copy-share', { id: share.id, style: 'primary' }) : ''}${button('打开接收页', 'open-share', { id: share.id })}${!share.revokedAt ? button('撤销分享', 'revoke-share', { id: share.id, style: 'danger' }) : ''}</div>`,
  );
}
function renderShareLink() {
  const id = location.hash.slice(3);
  const share = data().shares.find((item) => item.id === id);
  const status = share ? statusOfShare(share) : 'UNAVAILABLE';
  const hasTicket =
    share &&
    ui.shareTicket === share.id &&
    ['ACTIVE', 'EXHAUSTED'].includes(status);
  const back = button('返回工作台', 'nav', { id: 'home' });
  let body;
  if (hasTicket) {
    const file = entry(share.fileId);
    body = `<h1>${safe(file.name)}</h1><div class="preview-sheet"><small>密屿 · 分享预览（演示）</small><h3>${safe(file.name)}</h3>${share.watermark ? '<p>密屿 · 访问者水印示意</p>' : ''}</div><div class="actions">${share.permission === 'DOWNLOAD' ? button('下载分享文件', 'shared-download', { id: share.id, style: 'primary' }) : ''}${back}</div>`;
  } else if (status !== 'ACTIVE') {
    body = empty(
      '分享链接不可用',
      share ? shareStates[status] : '当前浏览器没有这条演示分享。',
      back,
      'lock',
    );
  } else {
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
          `<p class="callout">此入口使用本机演示数据，消耗一次模拟访问额度。</p><div>${back}</div>`,
        '验证并打开',
        share.id,
      );
  }
  app.innerHTML = `<main class="public-center"><article class="compact-panel">${brand()}${body}</article></main>`;
}
async function digest(value) {
  const raw = await crypto.subtle.digest(
    'SHA-256',
    new TextEncoder().encode(value),
  );
  return Array.from(new Uint8Array(raw), (b) =>
    b.toString(16).padStart(2, '0'),
  ).join('');
}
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
function confirmAction(title, message, name, id, label = '确认') {
  return openDialog(
    title,
    `<p class="muted">${safe(message)}</p>` + form(name, '', label, id),
  );
}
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
function showAccount() {
  openDialog(
    '当前演示账号',
    `<div class="inline"><span class="avatar">${safe(user().name.slice(-1))}</span><strong>${safe(user().name)}</strong>${badge(roles[state.role], 'accent')}</div><div class="actions strip">${button('个人设置', 'nav', { id: 'profile' })}${button('浅色 / 深色', 'toggle-theme')}${button('退出登录', 'logout', { style: 'ghost' })}</div>
  <h3 class="strip">切换演示角色</h3><div class="actions strip">${Object.entries(
    roles,
  )
    .map(([id, label]) =>
      button(label, 'login-role', {
        id,
        disabled: id === state.role,
        style: 'small',
      }),
    )
    .join('')}</div>`,
  );
}
function showFileAcl(file) {
  const list = data().grants.filter((g) => g.fileId === file.id);
  const existing = list
    .map(
      (g) =>
        `<div class="version"><div><strong>${safe(person(g.userId)?.name)}</strong><small>${g.permissions.includes('DOWNLOAD') ? '查看及下载' : '仅查看'} · ${g.expiresAt ? '至 ' + formatTime(g.expiresAt) : '长期有效'}</small></div>${button('撤销', 'revoke-acl', { id: g.id, style: 'danger small' })}</div>`,
    )
    .join('');
  const people = Object.fromEntries(
    data()
      .users.filter((m) => m.id !== file.ownerId && m.role !== 'AUDITOR')
      .map((m) => [m.id, m.name]),
  );
  openDialog(
    '文件授权',
    `<p class="muted">${safe(file.name)}</p>${existing}` +
      form(
        'grant',
        select('成员', 'userId', { '': '请选择', ...people }, '', 'required') +
          select(
            '权限',
            'permission',
            { VIEW: '仅查看', DOWNLOAD: '查看及下载' },
            'VIEW',
          ) +
          input('到期日（可选）', 'expiry', 'date'),
        '添加授权',
        file.id,
      ),
    'drawer',
  );
}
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
const functionPermissions = {
  MANAGE_FILES: '进入文件工作区',
  MANAGE_USERS: '管理组织成员',
  MANAGE_POLICY: '编辑安全策略',
  APPROVE_ACCESS: '审批访问权限',
  VIEW_AUDIT: '查看审计日志',
  EXPORT_AUDIT: '导出审计日志',
  HANDLE_ALERTS: '处置安全告警',
};

function showRequest(request) {
  const file = entry(request.fileId);
  const details = detailList([
    ['文件', file?.name || '受限文件'],
    ['申请人', person(request.applicantId)?.name],
    ['用途', request.reason],
    ['状态', requestStates[request.status]],
    ['有效期', formatTime(request.expiresAt)],
    ['审批说明', request.decisionReason || '—'],
  ]);
  openDialog(
    '访问申请详情',
    details +
      (request.status === 'PENDING' && can('APPROVE_ACCESS')
        ? form(
            'decision',
            select(
              '审批结果',
              'decision',
              { APPROVE: '批准', REJECT: '驳回' },
              'APPROVE',
            ) +
              input(
                '授权有效期（天）',
                'days',
                'number',
                7,
                'required min="1" max="365"',
              ) +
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
        : request.status === 'APPROVED' && mayView(file)
          ? `<div class="form-actions">${button('打开文件', 'open', { id: file.id, style: 'primary' })}</div>`
          : ''),
    'drawer',
  );
}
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
function downloadBlob(blob, name) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1500);
}
function exportAudit() {
  const field = (value) => {
    let normalized = String(value ?? '');
    if (/^[\s]*[=+@-]/.test(normalized)) normalized = "'" + normalized;
    return '"' + normalized.replaceAll('"', '""') + '"';
  };
  const rows = filteredAudits(false).map((a) => [
    formatTime(a.occurredAt),
    person(a.actorId)?.name,
    a.action,
    a.targetName,
    auditOutcomes[a.outcome],
    a.detail,
  ]);
  const csv = [['时间', '操作者', '操作', '对象', '结果', '详情'], ...rows]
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
function actionMenu(file) {
  openDialog(
    '文件操作',
    `<p class="muted">${safe(file.name)}</p><div class="actions">
    ${button('打开详情', 'open', { id: file.id })}${button((data().favorites[user().id] || []).includes(file.id) ? '取消收藏' : '收藏文件', 'favorite', { id: file.id, glyph: 'star' })}
    ${mayDownload(file) ? button('下载文件', 'download', { id: file.id }) : ''}${mayEdit(file) && file.securityLevel !== 'RESTRICTED' ? button('安全分享', 'share', { id: file.id }) : ''}
    ${mayEdit(file) ? button('重命名', 'rename', { id: file.id }) + button('移动', 'move-file', { id: file.id }) + button('移至回收站', 'trash-file', { id: file.id, style: 'danger' }) : ''}
    ${mayDownload(file) ? button('复制到目录', 'copy-file', { id: file.id }) : ''}</div>`,
  );
}
function auditDetail(id) {
  const a = data().audits.find((item) => item.id === id);
  if (!a || !(can('VIEW_AUDIT') || a.actorId === user().id)) return;
  openDialog(
    '审计详情',
    detailList([
      ['事件编号', a.id],
      ['操作', a.action],
      ['操作者', person(a.actorId)?.name],
      ['对象', a.targetName],
      ['操作时间', formatTime(a.occurredAt)],
      ['结果', auditOutcomes[a.outcome]],
      ['风险', riskLevels[a.risk]],
      ['来源 IP', '192.0.2.10（示例）'],
      ['详情', a.detail || '—'],
    ]),
    'drawer',
  );
}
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
function roleLogin(role) {
  const member = person(roleUsers[role]);
  if (!member || member.status !== 'ACTIVE')
    return notify('此演示账号已停用。');
  state.role = role;
  state.hasSession = true;
  ui.sessionExpired = false;
  ui.accessTab = 'REQUESTS';
  record('LOGIN', '企业邮箱登录', '企业工作空间');
  save();
  go('home');
  notify('当前身份为' + roles[role]);
}
function redrawFileResults() {
  const result = app.querySelector('#file-results');
  if (result) result.innerHTML = fileResults();
}
function redrawAuditResults() {
  const result = app.querySelector('#audit-results');
  if (result) result.innerHTML = auditTable(locationPage() === 'activity');
}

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
    'login-role': () => roleLogin(id),
    logout: () => {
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
        `<ol class="help-list"><li>上传演示文件，进入详情查看模拟的安全属性。</li><li>切换为普通员工，在工作台点击财务资料，提交文件访问申请。</li><li>切换管理员审批，再切回员工打开获批文件。</li><li>管理员处理安全告警，安全审计员查看处理记录。</li></ol>${button('模拟会话过期', 'session-expire', { style: 'ghost small' })}`,
      ),
    'session-expire': () => {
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
    'copy-hash': () =>
      file.sha256 ? copyText(file.sha256) : notify('该演示文件暂无摘要。'),
    download: () => {
      if (!mayDownload(file)) return;
      downloadSample(file);
      record('FILE', '文件下载', file.name);
      save();
    },
    'download-version': () => {
      const [fileId, versionId] = id.split('|');
      const f = entry(fileId);
      if (!mayDownload(f)) return;
      downloadSample(
        f,
        f.versions.find((v) => v.id === versionId),
      );
      record('FILE', '历史版本下载', f.name);
      save();
    },
    versions: () => showVersions(file),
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
    integrity: () => {
      file.integrityStatus = 'VERIFIED';
      record('INTEGRITY', 'SHA-256 校验', file.name, 'SUCCESS', '模拟通过。');
      save();
      fileDetail(file);
      notify('完整性校验已通过（演示）');
    },
    share: () => showShare(file),
    'share-success': () => shareDetail(data().shares.find((s) => s.id === id)),
    'copy-share': () =>
      copyText(shareURL(data().shares.find((s) => s.id === id))),
    'open-share': () => {
      closeDialog();
      ui.shareTicket = '';
      location.hash = 's/' + id;
    },
    'revoke-share': () =>
      confirmAction(
        '撤销分享',
        '撤销后，已有链接及访问凭证立即失效。',
        'revoke-share',
        id,
        '撤销分享',
      ),
    'shared-download': () => {
      const s = data().shares.find((item) => item.id === id);
      if (
        s?.permission === 'DOWNLOAD' &&
        ui.shareTicket === id &&
        ['ACTIVE', 'EXHAUSTED'].includes(statusOfShare(s))
      )
        downloadSample(entry(s.fileId));
    },
    request: () => {
      const existing = data().requests.find(
        (r) =>
          r.fileId === id &&
          r.applicantId === user().id &&
          r.status === 'PENDING',
      );
      if (existing) return showRequest(existing);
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
        '撤销后需要重新申请或重新授权。',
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
function duplicate(name, parentId, except = '') {
  return data().entries.some(
    (f) =>
      f.id !== except &&
      !f.trashedAt &&
      f.parentId === parentId &&
      normalize(f.name) === normalize(name),
  );
}
function commit(message, { next = '', detail = '' } = {}) {
  save();
  closeDialog();
  if (next) go(next);
  else render();
  if (detail) openFile(detail);
  notify(message);
}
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
function addGrant(fileId, userId, permission, expiresAt = '') {
  const permissions =
    permission === 'DOWNLOAD' ? ['VIEW', 'DOWNLOAD'] : ['VIEW'];
  data().grants.push({ id: uid('g'), fileId, userId, permissions, expiresAt });
}
async function processForm(kind, id, values, formNode) {
  const file = entry(id);
  const get = (key) => String(values.get(key) || '').trim();
  const reject = (message) => error(formNode, message);
  const [fileId, versionId] = id.split('|');
  const handlers = {
    'work-search': () => go('files', { q: get('q') }),
    login: () => {
      const role = Object.entries(roleUsers).find(
        ([, member]) => person(member).email === get('email'),
      )?.[0];
      if (!role || get('password') !== 'demo')
        return reject('邮箱或演示密码错误。也可以直接选择演示身份。');
      roleLogin(role);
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
    share: async () => {
      const audience = get('audience'),
        inviteeId = get('inviteeId');
      if (audience === 'INVITED' && !inviteeId)
        return reject('请先选择邀请成员。');
      const days = Number(get('days'));
      const passwordHash = get('password') ? await digest(get('password')) : '';
      if (!dialog.open || !formNode.isConnected) return;
      const share = {
        id: uid('s'),
        fileId: id,
        fileName: file.name,
        creatorId: user().id,
        audience,
        inviteeId,
        permission: get('permission'),
        createdAt: now(),
        expiresAt: new Date(Date.now() + days * 86400000).toISOString(),
        passwordHash,
        maxAccessCount: Number(get('maxAccessCount')),
        usedAccessCount: 0,
        watermark: values.has('watermark'),
      };
      data().shares.unshift(share);
      record('SHARE', '创建分享', file.name);
      save();
      shareDetail(share);
      notify('分享链接已创建');
    },
    redeem: async () => {
      const share = data().shares.find((s) => s.id === id);
      if (!share || statusOfShare(share) !== 'ACTIVE')
        return reject('分享链接已失效。');
      const account = person(get('userId'));
      if (
        share.audience !== 'LINK' &&
        (!account || account.status !== 'ACTIVE')
      )
        return reject('请选择有效的企业成员身份。');
      if (share.audience === 'INVITED' && account.id !== share.inviteeId)
        return reject('当前身份不在受邀范围内。');
      if (
        share.passwordHash &&
        (await digest(get('password'))) !== share.passwordHash
      )
        return reject('分享口令错误。');
      if (!formNode.isConnected || statusOfShare(share) !== 'ACTIVE') return;
      share.usedAccessCount++;
      ui.shareTicket = id;
      save();
      render();
    },
    'revoke-share': () => {
      const share = data().shares.find((s) => s.id === id);
      share.revokedAt = now();
      record('SHARE', '撤销分享', share.fileName);
      commit('分享已撤销', { next: 'shares' });
    },
    request: () => {
      if (mayView(file)) return reject('你已拥有此文件的查看权限。');
      if (!get('reason')) return reject('请输入申请原因。');
      const permission = get('permission');
      data().requests.unshift({
        id: uid('r'),
        fileId: id,
        applicantId: user().id,
        permissions: permission === 'VIEW' ? ['VIEW'] : ['VIEW', 'DOWNLOAD'],
        reason: get('reason'),
        status: 'PENDING',
        createdAt: now(),
      });
      record('PERMISSION', '提交访问申请', file.name);
      commit('访问申请已提交', { next: 'access' });
    },
    decision: () => {
      const r = data().requests.find((req) => req.id === id),
        decision = get('decision');
      if (r.status !== 'PENDING') return reject('这条申请已经处理。');
      if (decision === 'REJECT' && !get('reason'))
        return reject('驳回时请填写原因。');
      if (!entry(r.fileId) || entry(r.fileId).trashedAt)
        return reject('文件当前不可用。');
      r.status = decision === 'APPROVE' ? 'APPROVED' : 'REJECTED';
      r.decisionReason = get('reason');
      r.decidedAt = now();
      if (decision === 'APPROVE') {
        r.expiresAt = new Date(
          Date.now() + Number(get('days')) * 86400000,
        ).toISOString();
        addGrant(
          r.fileId,
          r.applicantId,
          r.permissions.includes('DOWNLOAD') ? 'DOWNLOAD' : 'VIEW',
          r.expiresAt,
        );
      }
      record(
        'PERMISSION',
        decision === 'APPROVE' ? '批准访问权限' : '驳回访问申请',
        entry(r.fileId)?.name,
        'SUCCESS',
        r.decisionReason,
      );
      commit('审批结果已保存');
    },
    grant: () => {
      const expiry = get('expiry')
        ? new Date(get('expiry') + 'T23:59:59+08:00').toISOString()
        : '';
      if (expiry && Date.parse(expiry) <= Date.now())
        return reject('授权到期日必须晚于当前时间。');
      addGrant(id, get('userId'), get('permission'), expiry);
      record('PERMISSION', '指定成员授权', file.name);
      save();
      showFileAcl(file);
      notify('授权已添加');
    },
    'revoke-acl': () => {
      const grant = data().grants.find((g) => g.id === id);
      data().grants = data().grants.filter((g) => g.id !== id);
      record('PERMISSION', '撤销直接授权', entry(grant.fileId)?.name);
      save();
      showFileAcl(entry(grant.fileId));
      notify('授权已撤销');
    },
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
      if (
        roleUsers.ADMIN === id &&
        (get('role') !== 'ADMIN' || get('status') !== 'ACTIVE')
      )
        return reject('保留演示管理员账号，否则无法继续跨角色流程。');
      if (Object.values(roleUsers).includes(id) && get('role') !== member.role)
        return reject('内置演示账号的角色固定，可新增账号体验角色分配。');
      const payload = {
        name: get('name'),
        email,
        departmentId: get('departmentId'),
        role: get('role'),
        status: get('status') || 'ACTIVE',
      };
      if (member) Object.assign(member, payload);
      else data().users.push({ id: uid('u'), ...payload });
      record('ADMIN', member ? '更新成员' : '新增成员', payload.name);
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
    role: () => {
      if (id === 'ADMIN') return reject('内置管理员保留全部必需权限。');
      const allowed =
        id === 'AUDITOR' ? ['VIEW_AUDIT', 'EXPORT_AUDIT'] : ['MANAGE_FILES'];
      data().rolePermissions[id] = allowed.filter((key) => values.has(key));
      record('ADMIN', '更新角色权限', roles[id]);
      commit('角色权限已保存');
    },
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

document.addEventListener('click', (event) => {
  const trigger = event.target.closest('[data-action]');
  if (trigger)
    handleAction(trigger.dataset.action, trigger.dataset.id || '', trigger);
  else if (event.target === dialog) closeDialog();
});
document.addEventListener('contextmenu', (event) => {
  const row = event.target.closest('[data-file-row]');
  if (row) {
    event.preventDefault();
    actionMenu(entry(row.dataset.fileRow));
  }
});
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
window.addEventListener('hashchange', () => {
  closeDialog();
  render();
  window.scrollTo(0, 0);
});
render();
