# 团队文件与可选知识库

[项目首页](../README.md) · [接口契约](api-contract.md) · [业务规格](business-analysis.md)

## 企业示例

团队范围只读取已登记版本。常规上传不会自动参与检索。资料的密级、版本、完整性、当前成员资格与文件查看权共同决定可用范围。授权或撤权后再次检索，失效内容不应进入新答复。换版不会把旧来源改指向新正文，回收后恢复也不会自动重新登记。

`./start.sh enterprise` 首次在独立空库读取[企业流程清单](../backend/src/main/resources/knowledge/enterprise-playbooks.tsv)。[初始化程序](../backend/src/main/java/com/miyu/backend/config/EnterpriseExamples.java)通过文件上传服务生成 24 份合成原件并核对版本，所有者、指定申请人与内容依据一一对应。8 个主题各有 3 个场景，每个场景有 4 个示例问题。问答使用本机匹配与摘取，无需模型密钥。

从资料专员的团队知识库中查找“供应商准入材料核对”，选用示例问题并提交。再使用协作成员账号检查目录，申请查看，批准后重试，最后收回授权并用相同问题复测。其他可见文件仍可能提供答案，复核时请比对引用的来源和版本。

需要对照原件时，在新的空目录内用[离线生成器](../backend/local/knowledge/enterprise/generate.py)复建同一份清单。生成过程不连接工作台或修改数据库。

```sh
python3 -B backend/local/knowledge/enterprise/generate.py "$(mktemp -d)/corpus"
```

## 校园扩展

校园模式的资料开关默认关闭。已按清单登记资料的实例可在私有运行配置中设置 `MIYU_KNOWLEDGE_DEMO=true` 和 `MIYU_HUTB_KNOWLEDGE=true`，分别启用团队检索与校园公开资料。配置只控制入口和服务能力，不会自动下载、导入或发布资料。企业示例关闭校园范围。

- [校园合成资料生成器](../backend/local/campus/generate_materials.py)与[场景清单](../backend/local/campus/scenarios.tsv)用于准备校园文件。按脚本说明准备 Python 依赖，使用新的输出目录。首次导入须选择已初始化校园账号、尚无用户文件的专用实例。
- 公开资料按核准清单单独登记。校园资料目录、筛选和示例排除教师个人档案。成员主动提问时的匹配范围见[业务规格](business-analysis.md)。阅读成员资格、知识库功能和入口显示独立判定。团队资料不会混入校园联网查询。
- 校园提问时，工作台会说明联网检索的范围。可选密钥只允许放在项目目录之外的私有文件中，配置仅保存路径。不要向仓库、前端或验收记录写入密钥，企业示例无需启用此项。
- 旧的合成报销样例拥有独立的范围与生成开关。此次企业演示仅启动团队资料范围，避免依赖旧演示实例或将企业文件转发给外部服务。

## 代码入口

[权限复查](../backend/src/main/java/com/miyu/backend/ai/knowledge/KnowledgeAccess.java) · [团队资料检索](../backend/src/main/java/com/miyu/backend/ai/knowledge/TeamKnowledgeDocuments.java) · [问答编排](../backend/src/main/java/com/miyu/backend/ai/knowledge/KnowledgeWorkflow.java) · [资料与成员](../backend/src/main/java/com/miyu/backend/ai/campus/HutbKnowledgeStore.java)
