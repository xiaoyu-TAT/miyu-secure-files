# 合成知识库的语义检索与生成适配

## 启动和试用

在有 Xcode SDK 和简体中文句向量的 Mac 上，从项目根目录启动现有的隔离答辩实例。

~~~sh
MIYU_KNOWLEDGE_SEMANTIC=true ./start.sh defense
~~~

打开 [本机工作台](https://localhost:18443/)，用合成上传员工登录并进入「团队知识库」。问「垫付费用后要准备什么凭证？」可看到「本机语义检索 · 摘取式答复」。申请员工自己有受理时间资料的查看权，问「什么时候可以办理费用申领？」可得到受理时间。两份资料各自需要当下的文件查看权。

| 配置 | 默认值和使用范围 |
| --- | --- |
| `MIYU_KNOWLEDGE_SEMANTIC` | `false`。设置为 `true` 启用本机句向量。编译、模型或向量处理故障回到词法检索 |
| `MIYU_KNOWLEDGE_GENERATOR` | `OFF`。回归使用 `LOOPBACK_STUB`。需要执行真实生成时，须单独确认本轮合成输入与费用后临时使用 `DEEPSEEK` |
| `MIYU_KNOWLEDGE_STUB_URL` | 空。替身只接受 `http://127.0.0.1:<端口>/chat/completions` |
| `MIYU_KNOWLEDGE_DEEPSEEK_APPROVED_CASE` | 空。真实模式只接受 `REIMBURSEMENT_MATERIALS`，对应固定问句、登记资料和已列明的三条合成材料。回环模式可用同一值实测这层限制 |
| `MIYU_KNOWLEDGE_GENERATION_MAX_CALLS` | 默认 `0`。授权启用需显式配置 1–100 次，本机真实联调建议 1 次。缺失、为零或无效时只摘取 |
| `MIYU_KNOWLEDGE_GENERATION_MAX_INPUT_BYTES` | 默认 `4096`，可配 1–16,384 字节。按提交前完整 UTF-8 JSON 请求体计量，包含系统提示词、问题和短条目 |
| `MIYU_KNOWLEDGE_GENERATION_MAX_OUTPUT_TOKENS` | 默认 `384`，可配 1–2,048 个输出 token，传入 `max_tokens` |
| `MIYU_KNOWLEDGE_GENERATION_TIMEOUT_MS` | 默认 `2500`，应用限制在 100–10,000 毫秒。超时使用已有依据摘取 |
| `MIYU_KNOWLEDGE_DEEPSEEK_MODEL` | `deepseek-flash`。依照当期官方接口，未来真实联调前再核对可用模型 |
| `MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE` | 空。真实生成通过合成输入、请求体和额度校验后，才可读取项目目录之外、权限为 `0600` 或 `0400` 的私有常规文件。配置值只填绝对路径。项目内的路径（包括 `backend/.local/`）及解析后指回项目的路径均拒绝 |

配置启动时生效。答辩实例的数据库为项目独立的 MySQL 8.4，HTTPS 绑定 `127.0.0.1:18443`。本机句向量进程使用系统模型并禁止联网，项目只编译 Swift 可执行文件。

生成调用预算由同一 Java 进程内的所有账号和并发请求共用。发送前原子预占一次额度，超时、供应方错误、密钥文件不可用或答复发布前撤权都不退回预占额度。重启会重置本次进程的预算。请求体超限不会占用额度。启动脚本将 JDK HTTP 尝试数设为一次，同时关闭连接重试。应用禁用重定向和代理，真实模式的目的地固定为官方 HTTPS Chat Completions。[JDK 21 网络配置](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/module-summary.html)

## 检索和答复的权限顺序

1. 从当前会话核对知识库范围，只读取现可查看、登记版本与密级一致且正文已校验的资料。
2. Apple Natural Language 简体中文句向量 revision 1 生成 640 维向量。问题、原主题与短条目组成的片段、以及内置合成资料的参考问法都当轮计算。Spring Boot 4.1.3 / Java 21 在内存归一化后比较余弦相似度。一份资料通过片段、问法和领先阈值才召回。否则使用原来的二字词匹配。内存结果当轮使用，不建向量数据库或跨账号缓存。阈值只用当前两份合成资料验证。[Apple 句向量文档](https://developer.apple.com/documentation/naturallanguage/finding-similarities-between-pieces-of-text)
3. 摘取或生成前复核选中的源。模型配置只有生成能力，且每轮最多使用一份来源。只有列出的合成问题、逐字匹配的内置资料、短条目和临时引用编号进入请求。请求没有文件名、文件编号、账号、历史或工具。适配使用 Chat Completions 的 JSON 输出、非流式模式和关闭思考。应用检查结构与本轮引用编号，重新组装实际文件引用。429、服务错误、超时或结构无效时摘取回退。[DeepSeek Chat Completions](https://api-docs.deepseek.com/api/create-chat-completion/)
4. 发布事务再次复核该答复用到的全部来源。如果生成过程中丧失权限，响应不含答复、引用或检索模式，审计不记录失权来源。旧引用走现有文件入口，当下的文件权限仍决定能否打开。审计不保留问题、片段和答复。

接口字段见 [知识库接口契约](api-contract.md#合成知识库摘取式问答)。回环替身只验证上述接口行为及权限路径，真实模型的答案质量留待后续合成验收。

## 复验回环生成

先在一个终端启动隔离服务。本阶段只使用回环替身。

~~~sh
MIYU_TEST_MYSQL=true MIYU_KNOWLEDGE_SEMANTIC=true MIYU_KNOWLEDGE_GENERATOR=LOOPBACK_STUB \
  MIYU_KNOWLEDGE_STUB_URL=http://127.0.0.1:18765/chat/completions \
  MIYU_KNOWLEDGE_GENERATION_TIMEOUT_MS=800 MIYU_KNOWLEDGE_GENERATION_MAX_CALLS=16 ./start.sh defense
~~~

另开终端执行。用本机已有的 Python 3.12 和项目 CA 进行 HTTPS 校验。使用 Bash 加载项目路径，终端默认 shell 可以是 zsh。

~~~sh
bash -c 'source backend/local/defense/environment.sh && python3.12 backend/local/https/verify-semantic-knowledge.py'
~~~

脚本自动启动回环替身并用合成账号验证。它会撤销自己为合成资料申请的临时授权，保留审计记录。要在 Firefox 中观察成功的替身标记，先在另一个终端运行 `python3.12 backend/local/https/verify-semantic-knowledge.py --serve`，再运行 `MIYU_VERIFY_SEMANTIC_GENERATION=stub bash backend/local/defense/check.sh browser`。停止该替身后用 `MIYU_VERIFY_SEMANTIC_GENERATION=fallback bash backend/local/defense/check.sh browser` 可复验失败回退。

要复验一次预算，启动时将 `MIYU_KNOWLEDGE_GENERATION_MAX_CALLS` 改为 `1`，增加 `MIYU_KNOWLEDGE_DEEPSEEK_APPROVED_CASE=REIMBURSEMENT_MATERIALS`，在上述 Python 命令末尾加 `--suite one-call`。用全新进程执行 `--suite timeout-budget` 可验超时不退回额度。使用有效的一次预算和 80 字节输入上限，或使用无效预算，执行 `--suite blocked` 应得到零次替身请求。共用的替身默认端口为 18765。

实测结果见 [语义检索与回环生成验收](security-acceptance.md#语义检索与回环生成验收)及[单次联调预算验收](security-acceptance.md#单次联调预算验收)。

## 校园知识库的 DeepSeek 联网补充

开启校园知识库后，每次提问都自动联网。DeepSeek 密钥默认读取项目外的 `~/.config/miyu/DEEPSEEK_API_KEY`。已有外部文件可用 `MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE` 指定路径。独立 Search API 按成功请求计费，摘要按模型用量计费。[DeepSeek 计费说明](https://api-docs.deepseek.com/guides/search/index.html#billing)

```sh
MIYU_KNOWLEDGE_SEMANTIC=true ./start.sh defense
```

校园页面并行执行本地检索和公开网页搜索。DeepSeek 接收去除链接、凭据、联系信息及内部编号的搜索词。搜索覆盖一般主题及其他公开站点，网页标题、站点、可用日期、短摘要和链接先显示。DeepSeek 随后根据公开摘要及临时数字引用整理联网答复。摘要超时或缺少证据时保留网页。相同搜索词的并发请求合并，搜索结果和摘要缓存两分钟。每步复核成员及关联资料权限，知识库正文与引用留在本机。工作台分别标注知识库和联网来源，点击引用在新标签页查看。[DeepSeek Search API](https://api-docs.deepseek.com/api/search/)

「计算机学院」和「计院」会补充学校和机构的规范名称。程序自带教学机构、党政管理和教辅机构快照，可用 `python3 backend/local/knowledge/sync-campus-organizations.py` 更新本机索引，重启后生效。完整的校外问题保留自身的搜索语义。[学校教学机构目录](https://www.hutb.edu.cn/jgsz/jxyb)

## 校园知识库的本机 AI 整理

Apple Silicon Mac 可以使用项目本地的 llama.cpp 和 Qwen2.5-1.5B-Instruct。安装脚本下载固定版本的公开运行时和权重，校验 SHA-256 后放到 Git 忽略的 `backend/.local/campus-ai/`，约需 1.2 GB。模型在禁网进程内运行，接收单轮问题，以及一份已复核资料的标题和编号事实。

```sh
bash backend/local/knowledge/prepare-campus-ai.sh
MIYU_HUTB_AI=true MIYU_KNOWLEDGE_SEMANTIC=true ./start.sh defense
```

用获准的上传员工打开「湖南工商大学知识库」，输入「栖贤路 27 号是哪个校区」。使用模型时页面显示「本机 AI 整理」，可打开原资料引用。模型只选取和排序已发布的事实原句。模型不可用时显示摘取回退。成员和来源版本在模型调用前后均复核，超出资料范围的问题照常提示资料不足。`MIYU_HUTB_AI_DIRECTORY` 可指定其他已准备好的本机运行目录。

## 真实 DeepSeek 最小联调

经 项目负责人 单次授权，已在本机隔离答辩实例验证真实生成。仅提交固定合成问句「垫付费用后要准备什么凭证？」和内置材料清单的三条短条目。MySQL 继续保存现有业务数据。结果见 [真实 DeepSeek 单次联调](security-acceptance.md#真实-deepseek-单次联调)。

### 在项目外导入密钥

在项目根目录的本机终端执行。提示出现后粘贴密钥并按回车，输入不回显。

~~~sh
python3 backend/local/knowledge/import-deepseek-key.py
~~~

导入只创建 `$HOME/.config/miyu/DEEPSEEK_API_KEY`，文件权限为 `0600`。已有文件时停止，密钥目录解析后若位于项目内也会停止。该命令不启动服务、不发送请求，也不会将密钥写入项目的源码、配置或 `.env`。启动配置只接收密钥文件的绝对路径。

### 就绪检查

- [ ] 确认允许发送的合成问句与材料清单短条目，复核当时的模型标识、数据处理条件和费用。请求字段限于短条目、问句及临时引用编号。
- [ ] 由 项目负责人 使用上面的本机导入命令准备专用密钥。密钥只存放在项目外。不要把密钥放进聊天、命令行参数、日志或录屏。保持默认 `OFF`。
- [ ] 确定真实模型和费用上限。建议先用 `deepseek-flash`、4,096 字节输入、384 个输出 token、一次调用，禁止自动重试。应用限制调用数和输入输出量，金额上限需结合获准模型的实际计费确认。
- [ ] 复查现有回环证据中的会话、授权、登记版本、合成输入校验与引用映射。确认真实模式只向官方 Chat Completions 地址发起请求。
- [ ] 获准后临时启用真实生成，用有权合成账号跑一次。核对返回 `DEEPSEEK` 状态、答复只含三项合成材料及对应的文件和版本。用无权与撤权账号复验空答复、空引用、旧引用拒绝，并确认这两条路径没有增加外部调用。
- [ ] 如果出现结构、事实、引用、权限或费用偏差，关闭真实生成并保留摘取模式。验收只记录模型、计量、结果状态和必要的应用审计编号。运行结束后恢复答辩入口的默认配置。

每次重新启用真实模式前均需 项目负责人 确认外部调用、允许的合成输入及费用上限。首次验收已经结束，默认模式保持关闭。

### 获准后的临时启动

仅在上述检查完成后使用下面的真实模式。获准案例限于「垫付费用后要准备什么凭证？」及「合成申请单」「合成收据」「项目编号 ZX-42」。命令只包含专用密钥文件的路径。

~~~sh
MIYU_KNOWLEDGE_SEMANTIC=true MIYU_KNOWLEDGE_GENERATOR=DEEPSEEK \
  MIYU_KNOWLEDGE_DEEPSEEK_APPROVED_CASE=REIMBURSEMENT_MATERIALS \
  MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE="$HOME/.config/miyu/DEEPSEEK_API_KEY" \
  MIYU_KNOWLEDGE_DEEPSEEK_MODEL=deepseek-flash MIYU_KNOWLEDGE_GENERATION_TIMEOUT_MS=8000 \
  MIYU_KNOWLEDGE_GENERATION_MAX_INPUT_BYTES=4096 MIYU_KNOWLEDGE_GENERATION_MAX_OUTPUT_TOKENS=384 \
  MIYU_KNOWLEDGE_GENERATION_MAX_CALLS=1 ./start.sh defense
~~~

只启动一个联调进程。若唯一一次请求失败，先核对计量和结果，再决定是否申请新的额度。关闭时按 Ctrl+C，再用 `MIYU_KNOWLEDGE_GENERATOR=OFF MIYU_KNOWLEDGE_SEMANTIC=true ./start.sh defense` 恢复语义检索与摘取。原答辩启动命令继续可用。
