# SK-01　评审工具核验

2026 年 12 月 6 日，上海时区。检查时，项目的 `.agents/skills/` 已有 `apple-design`。项目目录、本机两个个人 Skill 目录及本次会话的初始目录清单中均未发现要求的两项 Skill。项目的评审依据取自现有业务规格、实现和实际界面。

## 安装与发现

| Skill | 核对的上游版本与许可 | 项目内安装内容 | 发现结果 |
| --- | --- | --- | --- |
| Impeccable | 4.13.1，Apache-2.0，提交 `2c8eadfe116fd49e53ac8bc7e0b90495758335e5`。[原作者固定版本](https://github.com/pbakaus/impeccable/tree/2c8eadfe116fd49e53ac8bc7e0b90495758335e5) | 上游面向 Codex 的 `.agents/skills/impeccable/` 整包及根目录 LICENSE、NOTICE.md，共 71 个文件。包含方法文档、启动器、引擎校验表及包内辅助资源。 | 查询返回 `impeccable`、`scope=repo`、`enabled=true`，路径指向本项目的 SKILL.md。 |
| UX Audit | 1.4.0，MIT，提交 `f07ff7607039a846fba1e711bb99716a68b12f34`。[原作者固定版本](https://github.com/paulunemoon/ux-audit-skill/tree/f07ff7607039a846fba1e711bb99716a68b12f34) | SKILL.md、references/、scripts/、README.md、LICENSE，共 19 个文件。其对比度脚本使用 Python 3 标准库。 | 查询返回 `ux-audit`、`scope=repo`、`enabled=true`，路径指向本项目的 SKILL.md。 |

GitHub 匿名 REST 查询遇到 HTTP 403 限流。两个公开仓库的 Git HEAD 与 GitHub 下载归档上的 commit 标识逐一相符。本机 Codex 的 `skill-installer` 按固定提交下载到临时目录。检查文件后把以上内容安装到项目，逐文件核对归档字节并恢复归档中的执行权限。UX Audit 的 Claude 快捷命令留在上游。Impeccable 本次没有注册 hook、插件或全局子代理。个人 Codex 配置未更改。

发现验证使用独立的 Codex app-server，以本项目路径调用 `skills/list` 并设置 `forceReload=true`。两项均可发现，相应解析错误数为 0。入口中的本地 Markdown 链接均可解析，UX Audit 入口提及的证据、Web、移动、无障碍、输出模板和九份维度资料均已核实。当前评审直接读取固定版本资源，新一轮会话可用项目级名称调用。

## 本轮实际使用

- **Impeccable**。执行 `context --target frontend/src/components/LiveWorkspace.vue`。引擎为 Darwin arm64 0.1.35，下载写入临时缓存，SHA-256 与固定清单一致（`04bf9aec5d6718aac12c67576d693fee6c7e1b72c6fa98248ab27a69c18d1f34`）。该次调用通过进程环境关闭遥测。项目没有该工具专用的 PRODUCT.md / DESIGN.md，直接沿用项目业务文档和实际界面。执行 `detect --json frontend/src`，返回码 0，结果为空数组。源码扫描仅记录该工具在这个输入上的输出，登录后实屏、键盘顺序、任务难度仍分别取证。
- **评审采用方式**。按 critique 与 rubric 检查用户为完成任务必须记住的信息、可见的决定依据、页面主要操作和布局层级。shape 对应用途与完成标志，layout 对应不同窗口下的阅读顺序，clarify 对应操作名称和恢复提示，onboard 对应首次进入及空态，polish 对应跨步状态一致性。此次交付沿用附件规定的报告集，没有运行上游完整的原生 critique 命令编排、单独的历史评分归档或改写界面的命令。
- **UX Audit**。采用证据来源与置信度分开标注的办法。界面状态归入实机观察，路由和处理分支归入源码观察，潜在误解归入专家判断或待验证假设。已执行随附的对比度脚本，两组源码色值的计算结果如下。此处记录算法结果，全产品的可访问性结论需要更多控件和交互证据。

| 取样位置 | 前景与背景 | 计算结果 |
| --- | --- | --- |
| 左侧栏品牌说明的基础颜色 | `#a09fa6` 在 `#181819` 上 | 6.76∶1 |
| 基础样式中启用的主按钮文字 | `#172c24` 在 `#a5d6c2` 上 | 9.14∶1 |

样本来自 [frontend/src/style.css](../../../../frontend/src/style.css)。浏览器合成、禁用态和组件样式覆盖均会影响实际结果。这两组样本仅供同类设计取舍时参考。
