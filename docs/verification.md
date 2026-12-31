# 密屿工程验证与任务交接

修改前明确受影响的业务规则、允许变更的文件和失败时应看到的结果。使用同一份合成文件串联授权、版本、分享和审计。交付时提供实际检查结果及未测范围。

## 可选千问实验

常规验证不下载语料或模型。`quick` 覆盖 Java 回环客户端和失败回退，`browser` 覆盖分级提示与人工确认。按[千问指南](../training/README.md)在独立环境运行 `"$P" -B -m unittest discover -s training -v`、MLX 试跑、回归与 Java 联调探针。模型命令需要 Apple Silicon 和 JDK 21。实验结果和常规验证分开记录。

## 从干净副本开始

在仓库根目录准备 JDK 21、Maven、Python 3.12、Ruby（含 YAML 和 JSON）、Node.js 22.12 以上及 npm。macOS 入口为当前进程选择已安装的 JDK 21、Python 3.12 和 OpenSSL，不改系统配置。

```sh
npm --prefix frontend ci --no-audit --no-fund
./verify.sh quick --resolve
```

首次安装和解析依赖需要可用的软件源或已有缓存。后续执行 `./verify.sh quick` 默认让 Maven 离线运行。Java 只在空白临时副本构建。前端会重建当前副本的 `frontend/dist`，请在独立副本中验证，避免与日常工作台共用该目录。

| 命令 | 验证范围 |
|---|---|
| `./verify.sh quick` | 契约、架构、验证器自测、有限区间穷举等轻量 Java 测试、Vue 严格类型和生产构建。无需数据库、分类器或浏览器 |
| `./verify.sh backend` | 引擎检查、全新 MySQL 与 V19 存量升级、授权并发、真实 HTTPS、上传故障与传输、补充业务控制样例、合成隐私操作 |
| `./verify.sh browser` | 构建、18 组受控 Firefox 回归、真实工作台准备与重启检查 |
| `./verify.sh knowledge` | 构建、Firefox 校园目录、同一隔离库上的 MockMvc 成员和引用验证，不调用外部模型 |
| `./verify.sh model` | 合成 TXT 本机模型开启回归、浏览器分级、同文件分次审批与分享交接。临时截图核验后清理 |
| `./verify.sh recovery` | 停写恢复、持续写入恢复及同文件 26 步演练。后者要求本机模型 |
| `./verify.sh observer` | 单独复制浏览器夹具、锁文件和 ZIP 包，在副本统计 MVC、真实工作台、校园目录操作。核对成员汇总的实际响应 |
| `./verify.sh enterprise` | 分级留出集复核、企业交接、检索及重启、Dify 生命周期、Nginx、MinIO、网关与桶联合演练、两次企业入口冷启动和五个企业账号的岗位核对。真实引擎配合模型传输替身，禁止传入服务商凭据 |
| `./verify.sh full` | 串行运行以上检查，去重共同前置步骤，并核对每个已接入接口的成功及拒绝样本。仅在内存足够时使用 `--jobs 2` 并行两项独立检查 |

### 本地专项所需条件

- 企业专项和全量验证需要 [Nginx 和 OpenSSL 3](gateway.md)、[两个 MinIO 工具](minio.md)与 [Dify、PostgreSQL、Redis 的固定镜像](dify.md)。先停止自己的演示编排，保留回环端口 18981 和 18847 给隔离编排使用。冷启动检查在独立副本执行两次构建，需有完整的 npm、Maven 离线缓存。脚本创建新桶和独立 Dify 应用，外部模型只用本地传输替身。临时会话使用独立的数据库、缓存和密钥，测试后核对回收。不要把真实提供商凭据传给验证器。
- 需要复查上传建议时按[真实语料补充规划](local-classification-plan.md)区分本机合成回归和未来的真实语料评测。要复算响应耗时，可单独运行[本机检索规模对照](enterprise-retrieval.md#单线程本机查找)。这些结果不混入接口通过率。

- 按[本地运行指南](local-development.md#隔离验证)准备 Docker Desktop、Compose、项目 MySQL 镜像、完整 Maven 测试缓存与 [ClamAV](../backend/local/antivirus/README.md)。执行前核对引擎状态。验证入口不自动更新签名、不启动日常数据库。使用本机默认 Docker 上下文。
- 按[浏览器准备步骤](local-development.md#浏览器验收)在同一终端导出绝对路径 `MIYU_PLAYWRIGHT_DIR`，安装 Playwright 和 Firefox。独立浏览器验证使用合成会话，证书信任和主机名由独立传输测试核验。验证码人工交互另计。
- 模型和完整演练需要 macOS 的本机合成分类器。按[本机分级说明](local-development.md#本机分级与版本恢复)准备，不提供任何云端密钥。所有合成实例使用随机项目名、独立的临时库和文件目录。结束后核查本轮实例已释放。若进程被强制终止，只核对本轮标识，禁止批量清理 Docker 或重置日常卷。

## 如何判断一次结果

进度写入标准错误，标准输出为本次脱敏 JSON。保留原退出码，失败后先看具体阶段，再单独重跑对应命令。对比报告时同时核对后端摘要、验证输入摘要、前端构建摘要与模型开关。不同模式的输入范围不同，不合并历史或重叠测试数。

```sh
report="$(mktemp -t miyu-verification.XXXXXXXX)"
./verify.sh full > "$report"
```

| 状态 | 判读 |
|---|---|
| `passed` | 所选检查全部通过才返回 0 |
| `failed` | 命令失败、关键证据缺失或不一致、输入发生变化，返回 1 |
| `unavailable` | 缺少可识别的前置条件，在无其他失败时返回 2 |
| `skipped` | 依赖的前置步骤未通过，不能计入成功。其他独立项目继续 |

- 后端检查从新建副本的 Surefire XML 逐项核对测试类、方法、参数序号、计数和失败记录。两种知识库失效和两种分享接续状态各自具名。修改必要场景时，同时复核 [必测表](../backend/local/security_check.py)和[独立合成报告](../backend/local/test_security_check.py)。不能用维持测试总数代替原有断言。
- 区间参照逐微秒合并当时有效的动作。仅穷举四个相邻时刻、最多三条有序记录和两种分享方式，按记录数递增寻找反例。保持仓储查询的起点排序。参照结果限定在这个空间内。
- [契约](../backend/local/assessment/check_contract.py)按当前已实现操作比对路径，核对成员访问汇总、分享确认字段、审批请求和回执、复检目标及可空实测摘要。[架构检查](../backend/local/assessment/check_architecture.py)识别项目当前声明形式与调用顺序。扩展映射、上传策略例外或新正文入口须先用反例验证规则，再核对实际允许、拒绝及审计分支。静态检查无法判定运行中哪个分支生效。
- 受控响应、真实服务、独立传输、浏览器观察的统计分开。观察到某个响应码不自动证明全部字段或所有用户路径正确。任何个人复核都应与独立第三方测评分开记录。

## 分享、审批与版本变更的复验入口

| 要回答的问题 | 可复核的证据 |
|---|---|
| 旧表单是否仍可能交付新内容或新增意外权限 | `backend` 中的 `ShareCreationTests`、`ContentSecurityTests` 和 `FileWorkflowTests`。同一操作并发提交最多生成一份，旧版本和旧动作冲突拒绝。复算覆盖已有授权到期、撤销和另授，核对实际新增动作及之后的历史回执 |
| 前端有无未经确认的重提 | `browser` 中的 `mock-share-confirmation`、`mock-workspace-boundaries`、`mock-history-check`。受控响应覆盖版本变化、回执残缺、撤销未确认、会话换人、超时后迟到的刷新、待审范围改变和历史复检。`model` 的 `flow` 还使用真实浏览器与 HTTPS 核对上传版本、审批提交与回执 |
| 快速回收和恢复能否复活旧任务 | [升级演练](../backend/local/upgrade_check.py)在独立库先迁移到 V19，构造未回收和已回收恢复的旧记录，再运行所有新增迁移。全新数据库另由 `backend` 建立。[校验回归](../backend/src/test/java/com/miyu/backend/security/IntegrityLifecycleTests.java)核对旧任务终止、权限范围、历史修复与实际 SHA-256 |
| 忙碌时能否正确撤销，优化是否减少数据库工作 | 常规验收逐项核对 `RevocationRaceTests`，包含真实凭证、回滚和不同文件对照。另按[并发和规模实验](lifecycle-experiments.md)运行 `python3 -IB backend/local/lifecycle_measure.py`，复算同文件 100、1,000、10,000 条的换版与状态末页。规模实验单独运行，避免并行构建负载混入计时 |

每次复验先核对目标后端摘要。旧版和新版应使用同一份规模实验夹具，分开保存结果。状态计数、网络传输、浏览器行为和数据库锁等待分别取证，不能互相替代。

## 变更范围与交接

1. 记录基线提交与已有改动。为一次任务列出允许写入的逐文件清单，使用仓库外的 UTF-8 文件，每行一个仓库相对路径，无空行、通配符或重复项。重命名需同时列出两端。已有无关改动应通过独立副本隔离。
2. 先证明原问题能复现，或建立同输入的行为基线。若协作，按文件划分唯一写入者。读者可以并行核对规则和证据，合并验证由同一负责人完成。
3. 在交付副本运行下面的命令。清单由负责人确定。脚本只读检查暂存区、未暂存区及未忽略的新文件。附带基线时还覆盖基线至 HEAD 的变更。路径通过后仍需人工核对差异和敏感内容。

```sh
python3 -IB backend/local/check_scope.py --allow-file "$MIYU_SCOPE_FILE" --base "$MIYU_BASE_SHA"
git diff --check
```

只传 `--base` 用于 CI 私有路径防护，`allowlistChecked=0`，不能视作任务范围授权。范围检查返回 0 表示通过，1 表示越界或命中禁止路径，2 表示输入或 Git 错误。被忽略的 OpenSpec 和私有工具另行人工对照，不进入提交。

4. 按影响选择检查。文件授权关联 `backend` 与 `browser`，问答还需 `knowledge`，模型分级需 `model`，存储变化需 `recovery`。若涉及验证器自身或稳定交付，准备完整环境后运行 `full`。
5. 交接写明基线、允许范围、实际变更、复现方式、运行命令、状态、摘要、失败原因与剩余风险。保留合成计数，排除请求原文、口令、会话、链接、凭据与原始日志。只有通过上述核对才扩大并行任务范围，提交、推送、合并和发布仍需明确授权。

[轻量工作流](../.github/workflows/verify.yml)在 main、dev 的推送、面向这两个分支的拉取请求及手动触发时运行。它只读代码，推送时检查推送前后的路径差异，拉取请求使用目标提交作为基线。它运行 quick，不提供业务凭据，不上传原始产物，不部署或合并。手动触发没有变更基线，需另行执行范围核对。

## 复核本地验收记录

完整验收合并同一轮的三类状态样本。观察器记录 MockMvc 和 Firefox 的实测状态，补充业务用例检查个人和整条分享的撤销，恢复演练提供两个真实 HTTPS 分级请求。分级建议还必须来自本机模型并且可用。合成分类器无法使用时，单独运行 `observer` 仍能核对成员汇总，但不生成完整覆盖结论。

每个已接入操作都要有至少一次 2xx 和一次 4xx。5xx、未匹配的路径、受控前端响应和以前批次均不能补位。覆盖率只描述状态抽样，具体权限、错误和审计语义由业务用例断言。

[首次验收存档](security-evidence/verification-2026-12-29.json)对应提交 `85b13d2`，可在该版本按当时手册复核。[上一轮状态样本](security-evidence/operation-coverage-2026-12-29.json)也应配合当时的代码。以下命令复核[企业流程完整输出](security-evidence/enterprise-2026-12-31.json)。请在对应提交 `088282a` 的干净副本执行，从三个来源重新统计。后续千问接入已更改后端与验证输入摘要。需要 Python 和 Ruby，不启动业务服务。

```sh
python3 -IB - <<'PY'
import json, sys
from pathlib import Path
sys.path.insert(0, "backend/local")
import verify
from assessment.observe_controls import operations

data = json.loads(Path("docs/security-evidence/enterprise-2026-12-31.json").read_text())
plan = list(verify.plan("full"))
assert data["mode"] == "full" and data["status"] == "passed"
assert data["backendSha256"] == verify.fingerprint(Path("backend"))
assert data["inputsSha256"] == verify.input_digest(plan)
assert [s.name for s in plan] == [s["name"] for s in data["steps"]]
assert all(s["status"] == "passed" for s in data["steps"])
results = {s["name"]: s["evidence"] for s in data["steps"]}
samples = [results[name]["operations"] for name in ("observer", "examples", "journey")]
_, routes = operations()
coverage = verify.operation_coverage(routes, *samples)
assert coverage == data["operationCoverage"]
print("全量步骤", len(plan), "同时观察到成功和拒绝", coverage["both"], "/", len(routes))
PY
```

摘要可用来发现版本不一致，无法证明结果由谁出具。每次变更仍需事先明确允许写入的文件，不能从实际差异反向生成授权清单。
