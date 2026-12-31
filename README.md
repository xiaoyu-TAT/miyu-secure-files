<p align="center"><img src="docs/images/mark.svg" width="72" alt="密屿标志"></p>

<h1 align="center">密屿 · Miyu</h1>
<p align="center">基于 Spring Boot 的企业安全文件管理系统</p>

<p align="center">
  <strong>简体中文</strong> · <a href="README.en.md">English</a>
</p>
<p align="center">
  <a href="#快速开始">快速开始</a> · <a href="#系统架构">系统架构</a> · <a href="docs/local-development.md">配置指南</a> · <a href="docs/enterprise-demo.md">五岗演示</a> · <a href="docs/enterprise-retrieval.md">文件检索</a> · <a href="docs/openapi.yaml">OpenAPI</a>
</p>

采购把一份对账说明交给财务。第一版可按授权检索和下载。第二版加入个人联系方式，确认升为机密后，旧授权和邀请随即失效。主管可另行批准一次限时预览，审计员能查清两次交接的结果。

<details>
<summary>查看早期校园演示的文件工作台截图</summary>

![早期校园演示的合成文件列表](docs/images/workspace.png)

此图使用合成教学资料。[校园公开知识库](docs/local-knowledge-retrieval.md)与企业正文检索分开。企业版当前操作见[五岗演示](docs/enterprise-demo.md)。

</details>

## 功能

- **上传与分级**　检查文件格式、大小、配额与恶意内容。对支持的中文 TXT，在本机识别常见敏感信息和业务语境，员工核对建议后确认密级。
- **文件与版本**　加密保存每版原件。换版提高密级时，立即结束原授权、邀请、已领凭证和未完成申请。降低密级需由另一名负责人批准。
- **协作与审批**　同事从工作台接收交接，分别申请查看和下载。公开、内部文件可定向邀请，机密文件先审批，高度机密禁止分享。
- **搜文件内容**　忘记文件名时，选中目录或文件，直接搜索关键字。只显示此刻可读的来源，点开来源时再核对版本和权限。
- **云端辅助**　默认关闭。获批的普通文本可生成向量。用户逐次选择是否请云端辅助，机密文件、未获准的范围和敏感问题留在本机。
- **归档与销毁**　保留期届满后停止协作，原所有者可按权限取回归档当前版。独立审批通过后才清理全部版本，失败时保留进度和重试入口。
- **审计追溯**　按文件、授权或审批编号核对操作和结果。短时间内多次下载可触发告警。审计不保存正文、问题或模型回答。
- **公开知识库**　校园公开资料仍有独立入口，和企业文件检索分开。

先看[五个岗位怎样交接一份文件](docs/enterprise-demo.md)，再看[业务与技术规划](docs/enterprise-architecture.md)、[按密级分流的检索](docs/hybrid-search-plan.md)和[本机模型评测规划](docs/local-classification-plan.md)。

[千问本机实验](training/README.md)提供真实中文公告下载、MLX 微调、分组评测和 Spring Boot 接入步骤。普通启动默认关闭千问。已有第二轮本机实验的 Mac 可双击 [试用千问.command](试用千问.command)，在“上传文件”中选择合成 TXT 并点“检查并建议密级”，对照系统与千问的判断。试用结果不参与保存或授权。

## 系统架构

浏览器通过同一 HTTPS 地址加载工作台并调用 `/api/v1`。Spring Security 过滤链统一检查登录状态，Spring Boot 业务服务在每次预览、下载、检索和打开来源时核对实际权限。

```mermaid
flowchart TD
    client["Vue 3 · 文件、审批、管理与审计工作台"] -->|HTTPS| gateway["Nginx"]
    gateway -->|本机双向 TLS| app["Spring Boot · Java 21"]
    app --> auth["Spring Security · 身份与会话"]
    auth --> work["文件与版本 · 授权与审批 · 审计与处置"]
    auth --> find["本机分级 · 先查权限再检索 · 复核来源"]
    work -->|写入前检测| scan["ClamAV"]
    work --> data["Spring JDBC · 私有存储适配"]
    find --> data
    data --> mysql[("单一业务 MySQL 8.4 · 元数据与加密向量")]
    data --> object[("私有 MinIO · 原件密文")]
    data --> local[("私有目录 · 原有本机版本")]
    find --> idx[("本机 Lucene · 可重建全文索引")]
    find --> policy{"已获准外发且通过本机检查？"}
    policy -->|否| idx
    policy -->|是| redaction["仅取必要片段并在本机脱敏"]
    redaction -->|获准的普通片段或问题| vector["云端向量模型"]
    redaction -->|本次勾选云端辅助| dify["本机 Dify 工作流"]
    dify --> relay["Java 再核对一次性调用许可"]
    relay --> ds["DeepSeek · 选择来源编号"]
    ds -->|候选编号| find
```

- 一个后端管理文件和授权，一套 MySQL 保存业务状态。向量加密存入同一业务库，Lucene 只在本机内存工作。Dify 自用的临时数据库与缓存仅在开启编排时运行。
- 原件在本机加密后保存。每个版本只从登记的位置读取，存储不可用时提示失败。浏览器和 Dify 均不持有对象存储凭据。
- [企业检索](docs/enterprise-retrieval.md)在模型停用时依然可用。只有通过外发检查的文本会进入[本机 Dify 编排](docs/dify.md)或云端向量请求。页面展示经过服务端复核的原文摘录和来源。

## 快速开始

先按系统完成配置，再运行下方命令。首次启动需要联网下载 Docker 镜像和 ClamAV 签名库。

| 系统 | 运行环境 |
| --- | --- |
| [macOS 配置](docs/local-development.md#macos) | 终端与 Docker Desktop |
| [Windows 配置](docs/local-development.md#windows) | WSL 2 的 Ubuntu 24.04 终端，启用 Docker Desktop 集成 |

```sh
git clone https://github.com/xiaoyu-TAT/miyu-secure-files.git
cd miyu-secure-files
./start.sh https
```

启动完成后，打开 [https://localhost:8443](https://localhost:8443/)。首次使用请查看[证书配置](docs/local-development.md#首次访问)和[登录账号](docs/local-development.md#账号与权限)。

### 按架构图运行企业演示

按[企业入口说明](docs/enterprise-start.md)准备 Nginx 和 [MinIO 工具](docs/minio.md)。首次使用只初始化一次私有桶，之后执行第二行即可。停止直连工作台后再启动企业入口。

```sh
python3.12 -IB backend/local/minio_runtime.py init "$HOME/miyu-minio-demo"
./start.sh enterprise
```

若要从空库创建五个企业岗位，首次启动就使用企业入口。已有账号不会因更换入口而改变。已选企业实例的 Mac 还可以直接双击 `启动密屿.command`。用[一份采购说明](docs/enterprise-demo.md)演示文件查找、交接、升密和审批。已有本地版本保留原存储位置。企业入口默认使用本机检索。需要外部模型时先核对[云端处理的前提与数据范围](docs/dify.md)，再显式启用。也可以[单独启动网关](docs/gateway.md)。

[工程验证](docs/verification.md)使用合成文件和一次性数据库。服务端下载成功表示响应准备完毕，无法证明接收人已保存文件。清理范围见[归档与销毁](docs/enterprise-disposal.md)。

## 开发

[业务规则](docs/business-analysis.md) · [接口契约](docs/api-contract.md) · [开发流程](docs/development-workflow.md) · [测试与验收](docs/security-acceptance.md)
