# 密屿答辩演示

[中文口述稿](defense-speech.md) · [现场式彩排记录与截图清单](defense-rehearsal-evidence.md)

## 启动与账号

在 Mac 上打开本机 Docker Desktop，确认 JDK 21、Maven、Node.js、Python 3 和现有 Xcode 可用。在项目根目录执行：

```sh
MIYU_TEST_MYSQL=true ./start.sh defense
```

工作台为 [https://localhost:18443/](https://localhost:18443/)。答辩模式同时开启真实本机 TXT 分级和合成知识库。MySQL 绑定 `127.0.0.1:13406`，Compose 项目与数据卷分别为 `miyu-defense` 和 `miyu-defense_mysql-data`。独立证书、账号、存储、前端产物和模型只放在 `backend/.local/defense/`。初次启动迁移到 V6，准备四个合成账号、两份知识库 TXT 和本机分类模型。重启复用这一套资源，保留演示记录。

日志出现应用启动成功后，用另一个终端检查：

```sh
curl --fail --cacert backend/.local/defense/https/ca.pem https://localhost:18443/actuator/health
bash backend/local/defense/check.sh manual
```

预期健康响应为 `{"status":"UP"}`。手动模式开一个隔离 Firefox，只在该临时配置中信任答辩 CA。四个账号口令保存在 `backend/.local/defense/https/demo.env`，现场从本地文件私下取用。共享屏幕或截图前关掉口令文件和含分享链接的界面。

| 账号 | 演示职责 | 口令字段 |
| --- | --- | --- |
| `owner@miyu.example` | 上传员工，文件和分享的创建者 | `MIYU_DEMO_OWNER` |
| `applicant@miyu.example` | 申请员工、受邀收件人 | `MIYU_DEMO_APPLICANT` |
| `admin@miyu.example` | 审批管理员 | `MIYU_DEMO_ADMIN` |
| `auditor@miyu.example` | 安全审计员 | `MIYU_DEMO_AUDITOR` |

截图和录屏使用合成数据。角色切换用侧栏「退出登录」后登录下一位。申请入口和分享链接可在同一隔离浏览器地址栏打开。

## 现场演示顺序

在项目根目录生成一份带唯一名称的合成 TXT。重复演示时重跑该命令即可。

```sh
umask 077
sample_dir="$(mktemp -d backend/.local/defense/demo.XXXXXX)"
sample_file="$sample_dir/答辩合成材料-${sample_dir##*.}.txt"
printf '%s\n' '密屿答辩合成材料。南楼试点使用合成表单与合成记录。' > "$sample_file"
printf '%s\n' "$sample_file"
```

| 步骤 | 操作 | 预期 |
| --- | --- | --- |
| 1. 上传与审批 | 上传员工上传这份 TXT，选择「机密」，指定申请员工并勾选最终密级确认。记下申请入口。申请员工打开入口，申请「查看及下载」。审批管理员在「审批工作台」批准 | 初次受限、待审批、获批后可下载。下载文件的合成文字与上传一致 |
| 2. 两条授权路径 | 上传员工为同一文件给申请员工创建一条「允许下载」的分享。撤销该邀请或整条分享，再用申请员工打开分享及普通文件入口。然后创建第二条分享，再撤普通文件直接授权 | 第一次撤分享，普通文件仍能下载。第二次撤直接授权，普通入口拒绝，仍有效的第二条分享可兑换并下载。撤掉第二条分享后，该链接也拒绝 |
| 3. 本机 TXT 分级 | 上传员工在「本机模型（仅合成 TXT）」载入「合成展馆公告」，主动点击「用本机模型分析」。先查看建议，再点「采用建议」并确认密级。可再载入「合成客户业务记录」展示不同建议 | 显示 `miyu-zh-v1`，两份样例分别建议公开和机密。采用只填充表单。普通文件继续手动定级 |
| 4. 权限感知知识库 | 上传员工在「团队知识库」问「报销需要哪些材料？」并记录来源入口。申请员工问同题。若现场需要对照，可让申请员工从原文件入口申请仅查看，审批后再问，最后由上传员工撤掉该查看权 | 上传员工得到三项材料和一条引用。申请员工无权时只见「当前可用资料不足，无法确认」。审批后能看到引用，撤权后再问没有引用，打开旧入口也会被拒 |
| 5. 审计追溯 | 审计员用步骤 1 的文件编号、步骤 2 的分享编号或验收的请求号在「审计工作台」检索 | 可看到上传、审批、下载、撤销或拒绝的结果。问答审计按请求号关联，未发布的答复没有来源编号 |

第 4 步使用本机词法检索及短条目摘取。对外说明限定为合成资料的权限验证。

## 复验与证据索引

在答辩工作台运行时，从另一终端依次执行：

```sh
bash backend/local/defense/check.sh api
bash backend/local/defense/check.sh browser
```

两种回归都会短时授予再撤销同一知识库文件的查看权。按顺序执行即可。证据每次写入 `backend/.local/defense/evidence/` 下新目录，终端只打印路径和测试结果。

| 方向二对应项 | 证据 |
| --- | --- |
| 加密传输 | API 日志的证书、主机名和 TLS 1.3 协商结果。隔离 Firefox 通过答辩 CA 验证工作台及上传下载 |
| 访问管控 | API 日志核对上传审批、到期撤销、两条授权路径独立与本机分级。浏览器截图 `local-classifier.png`、`knowledge-authorized.png` 和 `knowledge-revoked.png` 对应真实模型和问答权限 |
| 操作追溯 | `file-audit.png` 和 API 日志。审计员按文件、分享或请求编号联查，问答只记录实际披露的来源编号 |
| 自动测试 | 使用 `MIYU_TEST_MYSQL=true` 启动时，Maven 在答辩数据库运行 15 项测试，包含并发配额及摘取期间提交撤权。前端构建包含 TypeScript 类型检查 |

详细的实测范围和限制见 [答辩版总验收](security-acceptance.md#答辩版总验收)。学校方向的口径见 [业务规格第 6 节](business-analysis.md#6-学校方向二对照)。

## 常见启动问题

| 现象 | 检查 |
| --- | --- |
| 无法连接 Docker | 启动 Docker Desktop，使用本机 Unix socket 的 Docker context |
| 端口已占用 | 用 `/usr/sbin/lsof -nP -iTCP:18443 -iTCP:13406 -sTCP:LISTEN` 确认占用者，先处理该明确的本机冲突 |
| 健康检查失败 | 先等启动终端完成 Maven 和容器初始化。使用上面的答辩 CA 和 18443 端口 |
| Firefox 报证书错误 | 用 `check.sh manual` 打开隔离浏览器，不修改系统钥匙串 |
| 本机模型不可用 | 检查 `xcode-select -p` 和 `xcrun --find coremlcompiler`。修复现有 Xcode 选择后重启答辩模式，文件上传仍可手动定级 |
| 一直打不开旧文件或账号无法登录 | 确认使用答辩环境原有 `runtime.env`、`demo.env` 和 `mysql.env`。已有数据时应恢复与卷配套的原文件 |
| 上传提示同名 | 重新生成带唯一名称的合成 TXT，再从文件工作台上传 |

## 停止与清理

在启动终端按 `Ctrl+C` 停止应用。保留答辩数据时，只停止同名数据库：

```sh
MIYU_DB_PORT=13406 docker compose --project-name miyu-defense \
  --env-file backend/.local/defense/mysql.env \
  -f backend/local/mysql/compose.yaml stop
```

只有确定不再需要本轮答辩数据库时，才用下列命令删除其容器和数据卷。它不会备份数据库。随后把答辩本地目录移到单独的归档目录，可保留验收证据，下一次能从空答辩实例初始化。

```sh
MIYU_DB_PORT=13406 docker compose --project-name miyu-defense \
  --env-file backend/.local/defense/mysql.env \
  -f backend/local/mysql/compose.yaml down --volumes
archive="$(mktemp -d backend/.local/defense-archive.XXXXXX)"
mv backend/.local/defense "$archive/state"
```

历史演示的数据卷是 `miyu-local_mysql-data`，使用原 `backend/.local/https/`、`files/` 和 `mysql.env`。选择清理资源时以上述答辩前缀为准。
