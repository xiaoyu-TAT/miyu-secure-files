# SEC-08/09 漏洞修复率台账

截至 2026-12-12，**整站高危和中危修复率均未测**。现有自动化回归和三项工程整改有复测记录，尚无独立整站测评确认的漏洞清单。项目要求的高危 100% 和中危 ≥95% 仍为验收目标。

| 范围 | 高危 | 中危 | 计数依据 |
| --- | --- | --- | --- |
| 整站应用 | 未测 | 未测 | 未登记整站测评。确认数、关闭数、修复率和达标判断均为 `null` |
| 第三方依赖 | 不适用 | 不适用 | [离线公告统计](security-evidence/dependencies-2026-12-12.json)覆盖 65 个后端库和 79 个前端包，匹配 0 条。此范围内两级分母均为 0 |
| 工程整改 | 不分级 | 不分级 | [FIX-01 至 FIX-03](security-assessment.md#3-工程整改与漏洞修复率)已复验，分别涉及正文长度、响应策略和外发说明，均不计入上述分子或分母 |

[验收口径](business-analysis.md#61-安全需求与验收口径2026-12-12) · [本次台账](../backend/local/assessment/ledger.json) · [脱敏结果](security-evidence/remediation-2026-12-12.json) · [只读工具](../backend/local/assessment/remediation.py)

## 复算和验收

在项目根目录使用 Python 3.12。工具只读取本地记录，向标准输出打印 JSON，不联网、扫描、签字或更新台账。

```sh
python3 -B backend/local/assessment/remediation.py --check
python3 -B -m unittest discover -s backend/local/assessment -v
python3 -B backend/local/assessment/remediation.py --check --require-targets
```

本次第一条命令退出 0，复算结果与留档逐字节一致。第二条命令运行 [15 项规则测试](../backend/local/assessment/test_remediation.py)，全部通过。模拟问题只在临时目录生成。第三条命令退出 1，整站两项指标尚不能确认达标。记录缺失、摘要不符、表间矛盾或输出与留档不一致时退出 2，停止输出统计。

去掉 `--check` 可查看实时复算结果。仅在需要检查整站目标时加入 `--require-targets`，它要求两个等级均有实际分母且都达标。未测和不适用都不会通过这个检查，也不被解释成实测未达标。

### 判定方法

按严重度分别计算，**修复率 = 独立复测通过且已关闭的唯一问题数 ÷ 同级已确认的唯一问题数**。以测评清单固定分母。已提交、待复核、接受风险、复测失败或重新打开的问题仍留在分母中，不放入关闭表。输入已按同一问题去重，发现重复编号或同一编号重复关闭时中止，避免静默丢弃相互冲突的记录。

| 状态 | 条件 | 达标判断 |
| --- | --- | --- |
| `not_measured` | 未开展该范围测评 | 无 |
| `not_applicable` | 已测且该级别确认数为 0 | 无 |
| `met` | 有分母，关闭数 × 100 ≥ 目标百分数 × 确认数 | 是 |
| `below_target` | 有分母，关闭数 × 100 低于目标百分数 × 确认数 | 否 |

整数交叉相乘决定达标状态。`ratePercent` 仅供展示，截断到两位小数。规则测试中，中危 19/20 恰好达标，94,999/100,000 显示 94.99%，判为未达标。

## 后续如何登记真实测评

将新台账和证据放在仓库外的受控目录，用 `--ledger` 指向新台账。保留每个截止日的快照，不覆盖历史记录。问题详情、真实姓名、原始报告、请求内容和凭据不进入公开材料。字段中的 `Ref` 使用可在受控档案中核对的编号，人员使用稳定的匿名代号。编号、代号和版本限 1–80 个字符，以英文字母或数字开头，其余可用英文字母、数字、点、横线和下划线。

### 台账与原始测评分开保存

台账顶层沿用现有四个字段。日期均采用 `YYYY-MM-DD`。摘要均为文件原始字节的 SHA-256，以 64 位小写十六进制表示。应用测评和复测记录分别存为台账旁的 `proofs/<摘要>.json`。可用 `shasum -a 256` 核对各文件后再填入台账。

| 台账字段 | 含义 |
| --- | --- |
| `asOf` | 本次统计截止日期 |
| `application.assessmentSha256` | 独立整站测评记录摘要。未测时保持 `null`，同时 `application.closures` 为空数组 |
| `application.closures` | 截止日仍有效的关闭记录数组。登记要求见下表 |
| `dependencySnapshot` | `date` 与 `sha256` 定位并核对 `docs/security-evidence/dependencies-日期.json`。核验两种输出退出码、清单和公告库摘要格式、运行包和锁文件一致性、包数及匹配数。若出现公告匹配则中止，需另行确认、去重和分级 |
| `engineeringRechecked` | 已复测的工程问题编号数组，仅统计不同的 `FIX-` 数字编号 |

应用测评记录的 `kind` 固定为 `application_assessment`。登记受测版本 `version`、完成日 `completedOn`、测评人代号 `assessor`、自动化与人工证据编号 `automatedRef`、`manualRef`。两项证据分别索引。用 `confirmed.high` 和 `confirmed.medium` 固定两级总数。每条 `findings` 记录包含唯一 `id`（以 `APP-` 开头，后接大写字母、数字或横线）、`severity`（`high` 或 `medium`）、定级依据 `basisRef` 和影响说明 `impactRef`。两级数量必须分别与逐条清单相符。

### 复测通过后才可关闭

| 记录 | 必需字段与核对事项 |
| --- | --- |
| 台账内的关闭项 | `findingId`、`status`（固定为 `closed`）、修复日 `fixedOn`、修复人 `fixedBy`、修复版本 `fixedVersion`、修复措施编号 `fixRef`、复测摘要 `retestSha256` 和关闭日 `closedOn` |
| 单独的复测记录 | `kind` 固定为 `application_retest`。用 `assessmentSha256`、`findingId`、`fixedVersion` 和 `fixRef` 对应原测评与整改。另填复测人 `reviewer`、复测日 `retestedOn`、复测凭据编号 `evidenceRef` 及结果 `result`。只有 `passed` 可用于关闭 |

工具检查测评、修复、复测、关闭和截止日期依次不早于前一项，并要求复测人与修复人代号不同。缺少复测文件、摘要不符、对应关系错误或结果未通过时，关闭记录无效，整次复算中止。重新打开的问题从新快照的关闭表移出，继续保留测评清单和历史快照。

**核验边界**　摘要用于发现文件与登记内容不一致。真实身份、测评覆盖是否完整、分级是否合理、编号所指原始证据是否可信以及签验结论，仍需项目负责人和测评人员独立核对。当前留档不包含这类签验。
