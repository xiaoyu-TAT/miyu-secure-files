/**
 * 浏览器原型的合成初始数据。先看末尾 seedState 如何组织各个集合，再按编号查对应账号、目录和文件。
 * app.js 首次打开时复制这些数据，后续操作写入本机浏览器存储。真实账号、权限策略和审计以应用后端为准。
 */
const securityLevels = {
  PUBLIC: '公开',
  INTERNAL: '内部',
  CONFIDENTIAL: '机密',
  RESTRICTED: '高度机密',
};

// 角色名称用于界面展示，实际开放哪些入口由 seedState.rolePermissions 控制。
const roles = {
  ADMIN: '系统管理员',
  EMPLOYEE: '普通员工',
  AUDITOR: '安全审计员',
};

// 每个角色有一个默认演示账号，另保留同角色的跨部门成员用于申请与审批演练。
const roleUsers = { ADMIN: 'u1', EMPLOYEE: 'u2', AUDITOR: 'u4' };

// 申请状态只记录审批过程，批准后产生的文件授权可能另外到期或被撤销。
const requestStates = {
  PENDING: '待审批',
  APPROVED: '已批准',
  REJECTED: '已驳回',
};

// 告警从待处理或处理中进入已处理、已忽略。后两项在统计中归入已关闭。
const alertStates = {
  OPEN: '待处理',
  IN_PROGRESS: '处理中',
  RESOLVED: '已处理',
  IGNORED: '已忽略',
};

// 分享状态由 app.js 按创建者权限、文件、策略、期限和次数动态推算。
const shareStates = {
  ACTIVE: '有效',
  EXPIRED: '已过期',
  REVOKED: '已撤销',
  EXHAUSTED: '次数用尽',
  UNAVAILABLE: '文件不可用',
};

// 审计按业务类别检索，执行结果和风险级别分别显示，以便区分操作失败与权限拦截。
const auditCategories = {
  FILE: '文件操作',
  LOGIN: '登录记录',
  PERMISSION: '权限变更',
  INTEGRITY: '完整性校验',
  ALERT: '安全告警',
  SHARE: '安全分享',
  ADMIN: '系统管理',
};
const auditOutcomes = { SUCCESS: '成功', FAILURE: '失败', DENIED: '已拦截' };
const riskLevels = { LOW: '低', MEDIUM: '中', HIGH: '高', CRITICAL: '严重' };

/** 初始账号。首条标明字段用途，后续账号结构相同，供同一浏览器切换角色演示。 */
const seedUsers = [
  {
    id: 'u1', // 账号编号，文件所有者、申请人和操作者都以此关联
    name: '演示管理员', // 列表与审计展示的演示姓名
    email: 'admin@example.com', // 本机登录表单使用的示例邮箱
    departmentId: 'd1', // 所属部门编号，也用于演示部门内的基础访问
    role: 'ADMIN', // 账号角色，关联功能权限集合
    status: 'ACTIVE', // 账号是否启用，停用后不能继续演示登录
  },
  {
    id: 'u2',
    name: '陈默',
    email: 'employee@example.com',
    departmentId: 'd1',
    role: 'EMPLOYEE',
    status: 'ACTIVE',
  },
  {
    id: 'u3',
    name: '林悦',
    email: 'finance@example.com',
    departmentId: 'd2',
    role: 'EMPLOYEE',
    status: 'ACTIVE',
  },
  {
    id: 'u4',
    name: '周宁',
    email: 'audit@example.com',
    departmentId: 'd3',
    role: 'AUDITOR',
    status: 'ACTIVE',
  },
];

/** 组织目录。parentId 指向上级部门，空串表示顶级部门。账号和文件均通过 departmentId 关联这里的编号。 */
const seedDepartments = [
  { id: 'd1', name: '研发部', parentId: '' },
  { id: 'd2', name: '财务部', parentId: '' },
  { id: 'd3', name: '信息安全部', parentId: '' },
];

/** 四种目录样例分别演示同部门访问、全员共享、受限申请和私有空间。末尾统一补齐类型、根目录与更新时间。 */
const seedFolders = [
  {
    id: 'p1',
    name: '项目文档',
    ownerId: 'u1',
    departmentId: 'd1',
    description: '研发部',
    securityLevel: 'INTERNAL',
  },
  {
    id: 'p2',
    name: '团队知识库',
    ownerId: 'u1',
    departmentId: 'd1',
    description: '全体业务成员',
    securityLevel: 'PUBLIC',
    shared: true, // 向具备文件功能的成员提供基础访问
  },
  {
    id: 'p3',
    name: '财务资料',
    ownerId: 'u3',
    departmentId: 'd2',
    description: '受限访问',
    securityLevel: 'CONFIDENTIAL',
    restricted: true, // 阻止仅凭同部门身份查看，工作台保留申请演示入口
  },
  {
    id: 'p4',
    name: '毕业设计',
    ownerId: 'u2',
    departmentId: 'd1',
    description: '仅所有者',
    securityLevel: 'INTERNAL',
    private: true, // 仅靠同部门关系无法访问此私有目录
  },
].map((folder) => ({
  kind: 'FOLDER',
  parentId: '',
  updatedAt: '2026-12-03T08:32:00Z',
  ...folder,
}));

/** 文件样例按相同的八列排列，末尾通过解构赋予各列名称。只保存演示元数据与版本说明，不包含文件正文。 */
const seedFiles = [
  [
    'f1',
    '企业安全文件管理方案.pdf',
    'p1',
    'u1',
    'd1',
    'INTERNAL',
    2516582,
    '2026-12-03T06:32:00Z',
  ],
  [
    'f2',
    '2026 年第四季度预算.xlsx',
    'p3',
    'u3',
    'd2',
    'CONFIDENTIAL',
    866304,
    '2026-12-03T03:08:00Z',
  ],
  [
    'f3',
    '接口与权限设计说明.docx',
    'p1',
    'u2',
    'd1',
    'INTERNAL',
    1887437,
    '2026-12-02T09:42:00Z',
  ],
  [
    'f4',
    '项目交付检查清单.pdf',
    'p1',
    'u1',
    'd1',
    'PUBLIC',
    634880,
    '2026-12-02T02:16:00Z',
  ],
  [
    'f5',
    '数据库备份与恢复规范.pdf',
    'p2',
    'u4',
    'd3',
    'INTERNAL',
    3355443,
    '2026-12-01T02:28:00Z',
  ],
  [
    'f6',
    '答辩演示说明.txt',
    'p4',
    'u2',
    'd1',
    'INTERNAL',
    2380,
    '2026-12-01T02:10:00Z',
  ],
  [
    'f7',
    '项目资料归档清单.pdf',
    'p1',
    'u2',
    'd1',
    'INTERNAL',
    147200,
    '2026-11-30T02:15:00Z',
  ],
].map(
  ([
    id, // 文件编号，各版本和业务记录共用的关联键
    name, // 带扩展名的展示名称
    parentId, // 所在文件夹的编号
    ownerId, // 文件所有者账号编号
    departmentId, // 文件所属部门编号
    securityLevel, // 文件密级，影响分享范围和演示加密要求
    sizeBytes, // 文件大小，以字节计
    updatedAt, // 列表用于排序和展示的最近更新时间
  ]) => ({
    id,
    name,
    parentId,
    ownerId,
    departmentId,
    securityLevel,
    sizeBytes,
    updatedAt,
    kind: 'FILE',
    encrypted: true, // 仅标记演示存储策略，没有真实密文
    shared: ['f4', 'f5'].includes(id), // 与文件列表的共享范围关联，独立于分享链接
    restricted: id === 'f2', // 限制同部门基础访问
    ...(id === 'f2' ? { requestApplicantId: 'u2' } : {}), // 只有指定成员可提交访问申请
    private: id === 'f6', // 私有文件不能仅因同部门或共享标记获得基础访问
    trashedAt: id === 'f7' ? '2026-12-03T03:10:00Z' : '', // 非空表示已移入回收站
    sha256: '4c84a1ae06401101982ee65e1c011f3f1d3ed92112a77ca91b940ee16cc964c4', // 固定展示摘要，仅供演示界面使用
    versions: [ // 按新到旧排列，首项代表当前版本
      {
        id: id + 'v3', // 版本编号，区别于跨版本不变的文件编号
        number: 3, // 面向用户展示的版本序号
        ownerId, // 登记此版本的账号
        createdAt: updatedAt, // 此版本创建时间
        sizeBytes, // 该版本登记的字节数
        note: '当前交付版本', // 版本变更说明
      },
      {
        id: id + 'v2',
        number: 2,
        ownerId: 'u2',
        createdAt: '2026-12-02T08:08:00Z',
        sizeBytes: Math.max(0, sizeBytes - 128),
        note: '补充访问控制说明',
      },
    ],
  }),
);

/** 预置的审计样例。运行中由 app.js 的 record 在列表头部追加新事件，并按操作补充申请、授权或分享编号。 */
const seedAudit = [
  {
    id: 'e1', // 审计事件编号
    category: 'FILE', // 事件所属的业务类别
    action: '文件下载', // 样例动作名称，新增事件也支持动作代码
    actorId: 'u1', // 执行该动作的账号
    targetName: seedFiles[0].name, // 操作对象名称
    outcome: 'SUCCESS', // 执行结果，成功、失败或被拒绝
    risk: 'LOW', // 该事件的风险等级
    occurredAt: '2026-12-03T06:32:08Z', // 事件发生时间，页面按上海时区展示
    detail: '所访问的版本为 v3。', // 供详情页展示的说明
  },
  {
    id: 'e2',
    category: 'FILE',
    action: '版本更新',
    actorId: 'u2',
    targetName: seedFiles[2].name,
    outcome: 'SUCCESS',
    risk: 'LOW',
    occurredAt: '2026-12-03T06:18:52Z',
    detail: '创建文件版本 v3。',
  },
  {
    id: 'e3',
    category: 'PERMISSION',
    action: '访问文件',
    actorId: 'u2',
    targetName: seedFiles[1].name,
    outcome: 'DENIED',
    risk: 'HIGH',
    occurredAt: '2026-12-03T05:54:10Z',
    detail: '缺少文件查看权限，已拒绝访问。',
  },
  {
    id: 'e4',
    category: 'LOGIN',
    action: '企业邮箱登录',
    actorId: 'u4',
    targetName: '企业工作空间',
    outcome: 'SUCCESS',
    risk: 'LOW',
    occurredAt: '2026-12-03T04:22:30Z',
    detail: '登录模拟记录。',
  },
];

/** 预置告警用于演示处置流程。提交处理后还会补上处理人、处理时间与处置说明。 */
const seedAlerts = [
  {
    id: 'a1', // 告警编号，处置表单据此定位记录
    title: '无权限访问财务文件', // 列表和详情共用的摘要标题
    type: 'ACCESS_DENIED', // 告警类型，如无权访问或连续登录失败
    risk: 'HIGH', // 告警的风险等级
    status: 'OPEN', // 处置进度，独立于事件的执行结果
    description:
      '研发部成员陈默打开了财务预算文件的直接访问入口。服务端业务规则应阻止未授权内容读取。',
    occurredAt: '2026-12-03T05:54:10Z', // 原告警发生时刻，后续处置另外记录时间
  },
  {
    id: 'a2',
    title: '连续登录失败',
    type: 'LOGIN_FAILURES',
    risk: 'MEDIUM',
    status: 'IN_PROGRESS',
    description: '企业账号在短时间内多次登录失败。',
    occurredAt: '2026-12-03T03:11:00Z',
  },
];

/** 首次启动时复制的业务数据。文件、直接授权和分享分别保存，彼此通过编号关联。 */
const seedState = {
  users: seedUsers, // 账号及当前启停状态
  departments: seedDepartments, // 部门及上下级关系
  entries: [...seedFolders, ...seedFiles], // 统一存放文件夹与文件，以 kind 字段区分
  favorites: { u1: ['f1'], u2: ['f3'] }, // 按账号编号保存收藏条目
  recent: { u1: ['f1', 'f3', 'f4'], u2: ['f3', 'f5', 'f6'] }, // 按账号记录最近访问顺序，展示前重新检查可见性
  shares: [], // 分享记录，包括访问范围、次数与撤销状态
  requests: [], // 访问申请及审批历史，批准后可关联授权编号
  audits: seedAudit, // 演示审计，包含成功、失败和拒绝事件
  alerts: seedAlerts, // 告警及其处理进度
  grants: [], // 直接文件授权，来自审批通过或手动授予
  policy: { // 本机原型的初始演示策略
    maxUploadBytes: 104857600, // 单个文件登记时的大小上限，单位为字节
    shareMaxDays: 7, // 创建分享可选的最长天数
    trashRetentionDays: 30, // 用于推算回收站显示的保留截止时间
    encryptAllFiles: true, // 是否将全部新文件标记为要求加密
    allowPublicLinkForPublicFiles: false, // 是否允许公开密级文件开启持链接访问
  },
  // 角色层面的功能权限决定可进入的模块。文件所有权与直接授权仍由文件权限函数逐项核对。
  rolePermissions: {
    ADMIN: [
      'MANAGE_USERS',
      'MANAGE_POLICY',
      'APPROVE_ACCESS',
      'VIEW_AUDIT',
      'EXPORT_AUDIT',
      'HANDLE_ALERTS',
      'MANAGE_FILES',
    ],
    EMPLOYEE: ['MANAGE_FILES'],
    AUDITOR: ['VIEW_AUDIT', 'EXPORT_AUDIT'],
  },
};
