# 密屿本机千问实验

员工主动检查待上传的 TXT 时，系统可以多问一次本机千问。默认关闭。千问只补充建议，保存时仍由现有 Java 策略决定允许的密级。下面的脚本可以独立于 Spring Boot 运行。

**先看限制。** 公开公告可以验证训练流程。受托机器标注的多档资料仅供本机研究和下述对照试用。正式端口仍拒绝加载试跑和研究权重。真实企业四档分类的结论需要获准、去标识并人工复核的语料。不要把公告批量改成其他密级。

## 在工作台试用第二轮千问

1. 在已有实验的 Mac 上先停止原工作台。双击项目根目录的 [试用千问.command](../试用千问.command)，或从项目根目录运行 `./试用千问.command`。保留终端窗口。只需启动服务时可加 `--no-open`。
2. 使用有上传权限的演示账号登录，点“上传文件”，选择一个合成 TXT。可用 [展馆公告](../backend/src/main/resources/classification/public-notice.txt)、[内部指引](../backend/src/main/resources/classification/internal-guide.txt)、[客户记录](../backend/src/main/resources/classification/confidential-record.txt)或[保管说明](../backend/src/main/resources/classification/restricted-policy.txt)。这些样例仅演示界面，不能用来评测训练效果。
3. 点“检查并建议密级”。原系统建议与“本机千问 · 第二轮微调”各自显示密级和依据。相似度只属于原分类器。两者不一致时核对正文，系统的最低保护要求继续生效。“选用”只填入原建议。未确认上传时不会保存原件。
4. 按 Control+C 停止本轮工作台和千问。下次双击原来的 `启动密屿.command` 即恢复普通模式。

启动器默认在仓库的同级目录 `miyu-model-training` 查找 `.venv/bin/python`、`models/qwen35` 和 `round2-20261231`。其他位置可通过 `MIYU_MODEL_HOME` 指定实验主目录，以 `MIYU_PREVIEW_ROOT` 指定包含第二轮评测记录的目录。使用仓库外的绝对路径。这些文件和权重不随代码发布。启动时核对基座、适配器、分区、实验清单、同版评测和第二轮记录，缺少任何一项时不切换到基座。

试用开关为 `MIYU_QWEN_PREVIEW=true`，与正式开关互斥。启动器在实验主目录创建短期专用凭据，使用 `MIYU_QWEN_KEY_FILE` 传路径，退出后清理。回环端口为 `127.0.0.1:8089`，只认 `miyu-qwen-r2-preview`。收到工作台明确发起的检查后才传入符合条件的完整 TXT。失败时显示未判断，不把结果用于权限、写入、云端检索或再次训练。仅限可信单用户电脑上的演示。

本轮数据范围、实际开销和低判情况见[本地验收](../docs/security-acceptance.md)。如本机已备好实验目录，可直接打开现有报告，无需重复下载或训练。

```sh
W="$HOME/Desktop/miyu-model-training"
P="$W/.venv/bin/python"
M="$W/models/qwen35"
open "$W/reports/pilot-report.html"
```

## 一次可复现的公开语料实验

在项目根目录操作，准备 Apple Silicon、Python 3.12 和 JDK 21。使用全新的仓库外目录保存数据、模型和报告。源代码在本目录维护，不需要再复制一份。第一次获取公开材料和依赖需要网络，训练与推理仅加载本地文件。不要把训练目录加入网盘、仓库或云端实验跟踪服务。

```sh
umask 077
W="$(mktemp -d "$HOME/Desktop/miyu-experiment.XXXXXXXX")"
python3.12 -m venv "$W/.venv"
P="$W/.venv/bin/python"
"$P" -m pip install -r training/requirements.txt
M="$W/models/qwen35"
"$P" -B training/prepare.py --work "$W" --download
"$P" -B training/fetch_model.py --root "$W" --download
"$P" -B training/dataset.py review --root "$W"
"$P" -B -m unittest discover -s training
```

已有本机环境时，使用首段设置的 W、P、M 即可。两条下载命令去掉 `--download` 可离线核验。准备工具会重建机器筛选结果。核标表、适配器和正式评测报告不覆盖，重复实验请使用新的工作目录。

| 记录 | 用途 |
|---|---|
| [Tongda / Qiaowenshu，Bid Announcement](https://huggingface.co/datasets/Qiaowenshu/bid-announcement-zh-v1.0) | 数据卡标 MIT。2,000 条中文招投标资料，只读 input。舍弃任务指令和抽取回答 |
| [Chen、Zhou、Li、Zhao，DocFEE v3](https://doi.org/10.6084/m9.figshare.28632464.v3) | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)。18,244 份训练来源公告、800 份原任务测试公告。只从训练来源取 content，舍弃人机协作生成的事件标签。原任务测试资料不进入实验 |
| [Qwen3.5-2B MLX 4bit](https://huggingface.co/mlx-community/Qwen3.5-2B-4bit) | Apache 2.0，基座与模板固定在 fetch_model.py 所列版本。与 Ollama 安装互不影响，两种运行环境的结果不混算 |

仅保留来源标志完整的短公告，规范化文本、排除联系方式等风险线索、去链接、掩码数字并按主体或项目与相似模板去重。登记版本、改动与摘要见本机 `reports/prepare.json`。筛选不能保证去除全部个人信息，也不能替代正式标注时的用途、原件权利和接收范围复核。不要分享原件、清单和模型产物。

```sh
"$P" -B training/evaluate.py --root "$W" --pilot --model "$M"
"$P" -B training/train.py --root "$W" --model "$M" --mode pilot
"$P" -B training/contrast.py --root "$W" --model "$M"
"$P" -B training/regression.py --root "$W" --model "$M"
"$P" -B training/report.py --root "$W" --mode pilot --include-checks
open "$W/reports/pilot-report.html"
```

1. 先用 100 份公告候选比较号码规则、现有字符 TF-IDF 最近邻、Java 组合及未微调的千问。数字已掩码，不能用这批资料判断号码检出效果。
2. 用 10 份候选更新 10 步，另 2 份检查验证损失。只按公开来源给出临时 PUBLIC / PUBLIC_NOTICE 目标，未采用人工四档真值。4bit QLoRA 调整最后四层，秩 8，批量 1，最长 512 tokens，预热后学习率从 0.00001 余弦下降。模板强制关闭思考，损失只计算答案及结束标记。保存并重新加载适配器，合成探针仅检查结构。
3. 排除训练、验证家族后比较同一批其余公告的输出分布。该批是公开材料观察，未独立核标。再单独读取项目已有的合成留出样例检查低判风险，合成样例只推理、不训练千问。
4. `reports/pilot-report.html` 在本机离线查看。原始文件、单件判断和身份不会出现在报告里。计算期间有其他进程时，延迟不代表独占机器的性能。

## 受托机器标注的离线研究

用单独目录存放已核对来源和使用范围的去标识材料。按原始业务场景分组，同一项目的通知、附件、修订版和由它们计算的表格都放在同一分区。先固定分区和标注，再运行模型。只使用原有文件正文，不把机器生成的文档、原任务问答、文件名、标注理由或历史模型输出放入正文。推算的表格应单独登记来源和算法，并与只用原文的实验对照。

准备 `data/processed/train.jsonl`、`valid.jsonl` 和 `test.jsonl`，每行包含 `id`、`group`、`source` 和 `messages`。前三项为不含个人资料的标识，用 [prompt.messages](prompt.py) 传入完整正文和下表中的依据码生成最后一项。来源、依据、是否派生和标注争议保存在本机分区外。不要填写人工签认列，也不要复用正式目录。

以下命令在项目根目录运行。将 `R` 指向已准备好三个分区的独立目录，`P`、`M` 沿用前面核对过的解释器和基座。

```sh
umask 077
R="$HOME/Desktop/miyu-research"
"$P" -B training/research_train.py --root "$R" --model "$M"
"$P" -B training/research_eval.py --root "$R" --model "$M"
```

每次从相同的 4 bit 基座开始，冻结前面的层，只在最后一个完整注意力层训练秩为 8 的 LoRA。批量为 1，训练两轮，完整样本上限为 2,048 个词元。先核对选择性词表投影与原损失的差异，训练时只监督答案和结束符。按验证损失选权重，重新加载后写入 `adapters/research` 和 `reports/training.json`。

评测写入 `reports/evaluation.json`。比较规则、近邻、原组合、字符逻辑回归、千问基座、研究适配器和两种取较严建议的组合。转人工计入总数。缺档时四档宏 F1 留空，`presentMacroF1` 只平均有标注样本的档。单列机密或高度机密被判为公开、内部的次数，以及高度机密被判成机密的次数。测试集独立场景过少或与训练集来源不同，须同时说明覆盖范围。所有结果只反映与当前研究标签的一致程度。

## 有获准的四档资料后

为新的一批核标资料单独设置仓库外的 `W`，可保留原环境 `P` 和基座路径 `M`。在新的工作目录准备 `data/labeled/review.tsv`。列顺序如下，UTF-8、制表符分隔。可参考 review 命令生成的空白标注列。各项声明必须对应实际证据，机器不替人签认。已看过模型结果的公告不能作为独立盲测。

| 列 | 内容 |
|---|---|
| id、group、source | 匿名文档号、文档家族、已核对的来源批号。使用 ASCII 字母、数字、点、下划线或短横线。同一主体、事件、模板、版本或派生文本必须同组 |
| original、permitted、deidentified | 分别核查真实原文、训练和评测许可、去标识。通过才逐项填 YES |
| review | 本人复核填 SELF，确有他人独立复核才填 INDEPENDENT。无法确定填 EXCLUDE。禁止自动采纳模型输出 |
| level、reason | 依据接收范围、披露状态和泄露后果，按下表填写一对编码。不确定或场景不适用时排除 |
| text | 实际核标的完整去标识正文。不要加入文件名、标注说明、原始账号、密级印章或可直接泄露答案的字段 |

| 级别 | 可用依据 |
|---|---|
| PUBLIC | PUBLIC_NOTICE 已公开通知 |
| INTERNAL | INTERNAL_GUIDE 一般内部指引 |
| CONFIDENTIAL | BUSINESS_RECORD 限经办人员使用的业务记录 |
| RESTRICTED | PAYROLL_DETAIL 工资明细、BID_FLOOR 未开标底价、SECRET_CUSTODY 核心凭据保管场景，禁止使用真实凭据 |

```sh
"$P" -B training/dataset.py split --root "$W"
"$P" -B training/dataset.py verify --root "$W"
"$P" -B training/train.py --root "$W" --model "$M" --mode formal --epochs 2 --limit 2048
"$P" -B training/evaluate.py --root "$W" --model "$M" --adapter "$W/adapters/formal"
"$P" -B training/report.py --root "$W" --mode formal
```

分组目标为 70%、15%、15%。三个分区各自覆盖四档只是可计算条件。首轮每档目标 100 份，扩充后 500 份，按独立来源数量判断证据强度。脚本检查缺档、跨组近重复、版本变化、超长正文和标签错配。训练时整篇放不下就中止，不能把前半篇标成整份。正式模式用验证损失选择权重，保留训练末步副本。冻结参数后才对留出组运行一次五组对照。重点复核敏感低判、转人工、高度机密降为机密、覆盖率、宏 F1 和推理耗时。

## 本机服务与 Spring Boot

仅在可信的单用户电脑、获准范围内试用。先以未微调基座启动服务。正式适配器需完成上述复核和评测，确认收益后才考虑额外指定 `--adapter "$W/adapters/formal"`。试跑权重不能用于此处。

```sh
"$P" -B training/server.py --root "$W" --model "$M"
```

在第二个终端的项目根目录，可先执行只发送一条合成文本的 Java 联调探针。两端 W 必须相同，使用新目录时请替换下面的默认路径。使用验证副本和 JDK 21，依赖已缓存时可加 `-o`。

```sh
W="$HOME/Desktop/miyu-model-training"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
mvn -f backend/pom.xml -B -ntp -Dtest=LocalQwenLoopbackProbe -Dmiyu.test.qwen.key-file="$W/loopback.key" test
```

按[本机配置指南](../docs/local-development.md)准备 HTTPS 工作台后，显式启用可选功能。

```sh
MIYU_QWEN_ENABLED=true MIYU_QWEN_KEY_FILE="$W/loopback.key" ./start.sh https
```

选择获准分析的中文 TXT，点击“检查并建议密级”。原建议不足或千问给出更严等级时，才会看到“本机千问建议，请核对”。无相似度分数，采用后仍须本人确认。服务在加载正式适配器前会核对四档数据、基座、适配器和同版评测报告。该核对只能验证版本与汇总数量，模型收益须另行判断。服务固定监听 127.0.0.1 的 8088 端口，采用 [MLX LM](https://github.com/ml-explore/mlx-lm) 直接推理与定制的非流式聊天接口。独立服务会生成仓库外的 0600 随机文件。Java 在同一连接中先验证服务再提交正文，禁用代理和重定向。不能直接换成通用模型服务器，也不要复用云端密钥。

接口只处理完整 UTF-8 TXT，最大 64 KiB。长文本按字符切分并重叠，校验实际 token 数，取最严有效建议。任一分片未判定、服务忙碌、握手失败、超时或格式异常时回退到原有分级。无响应不会切换云端。按 Ctrl+C 关闭推理服务，下次启动工作台时去掉上述两个环境变量即可完全关闭。文件保存、版本、授权和检索逻辑继续独立运行。
