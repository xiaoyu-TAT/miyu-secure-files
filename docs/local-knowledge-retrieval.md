# 湖南工商大学知识库

[本地运行](local-development.md) · [接口契约](api-contract.md#湖南工商大学知识库) · [业务规格](business-analysis.md#102-湖南工商大学知识库)

在 macOS 终端或 Windows 的 WSL 2 中运行 `./start.sh https`，登录[密屿工作台](https://localhost:8443/)。侧栏的「湖南工商大学知识库」是唯一入口，资料查询和管理都在这里。普通文件、上传记录和指定分享独立保留，不会进入问答或联网检索。

## 查阅资料

1. 在「可查资料」按主题、标题或示例问题筛选。筛选在浏览器内完成。点击标题会在新标签页打开对应版本和校方出处。
2. 选择「填入问题」后核对文字，再提交公开问题。工作台会同时检索本地资料和公开网页，联网时将清洗后的搜索词交给 DeepSeek。请勿输入个人信息、内部资料或凭据。
3. 分别核对知识库来源和联网来源。本地资料缺少所问年份或办理细节时，页面提示依据不足。联网不可用时仍可查看已获得的本地结果。目录和示例排除教师个人档案，主动提问时可按已发布资料匹配院系。

## 核对入口与权限

| 现象 | 核对方法 |
| --- | --- |
| 侧栏没有入口 | 在「角色与权限」检查角色的 `CAMPUS_KNOWLEDGE` 菜单。隐藏菜单不会撤销阅读资格。 |
| 看得到入口，无法阅读 | 核对角色的 `USE_KNOWLEDGE` 权限，再请管理员在库内的「阅读成员」中核对账号和成员号。两项都满足后才可看目录、提问或打开引用。 |
| 可以管理，无法提问 | `MANAGE_KNOWLEDGE` 允许同步、发布、移出资料和维护阅读成员。管理权限不会自动将账号加入阅读范围。 |
| 资料为空或旧引用打不开 | 核对成员资格、发布状态和当前版本。资料被移出、换版或成员被移除后，旧引用无法打开。 |

## 同步与发布

本机 HTTPS 工作台默认启用知识库。首次使用时，由管理员在「资料与成员管理」中选择「同步桌面语料」。同时具备阅读和管理权限的账号可从问答页点「管理资料与成员」进入。

服务端从 `MIYU_HUTB_CORPUS_ROOT` 指定的目录读取 `03-导入/manifest.json`，默认根目录为 `~/Desktop/hutb`。在 WSL 2 中，`~` 指 Ubuntu 用户的主目录。若把资料放在 `~/hutb`，请在启动服务的 Ubuntu 终端先执行 `export MIYU_HUTB_CORPUS_ROOT="$HOME/hutb"`。

清单中的相对路径指向 `01-语料/` 下的 JSON 文档。每份资料包含标题、主题、示例问题、事实和校方 HTTPS 来源。整批校验通过后才写入数据库。清单缺失或格式有误时保留已有版本。

新增或更新的资料需审核后选择「发布此版」。相同内容再次同步不会增加版本，已移出的资料不会自动重新发布。核对阅读成员后，可用已加入的账号检查目录和来源。需要下架时选择「移出检索」。

本地检索默认使用词法匹配。在 macOS 上，`MIYU_KNOWLEDGE_SEMANTIC` 可启用本机句向量重排，`MIYU_HUTB_AI` 可启用本机模型选择已发布的事实原句。联网检索的密钥仅放在项目目录外的私有文件，`MIYU_KNOWLEDGE_DEEPSEEK_KEY_FILE` 只保存路径。密钥不得写入源码、项目内配置、日志或验收记录。

[清单校验](../backend/src/main/java/com/miyu/backend/ai/campus/HutbCorpus.java) · [成员与版本复核](../backend/src/main/java/com/miyu/backend/ai/campus/HutbKnowledgeStore.java) · [知识库问答](../backend/src/main/java/com/miyu/backend/ai/campus/HutbKnowledgeService.java) · [公开网页检索](../backend/src/main/java/com/miyu/backend/ai/campus/CampusDeepSeekSearch.java)
