# 密屿本机恶意内容检测

本机 Docker 上运行 ClamAV。首次上传、上传新版本及历史恢复成新版本的应用判定由后端的 `ClamAvScanner` 和 `UploadInspection` 负责。Java 只向 `127.0.0.1:3310` 流式发送原件字节。站点使用本机合成账号和文件，检测服务不挂载用户目录、业务库、密钥或原件目录。

## 启动与验证

本轮验证环境为 macOS、Docker Desktop 的 Linux ARM64 引擎与 Python 3.12。Docker 需有足够余量同时运行 MySQL 与检测容器。检测容器上限为 3 GiB，临时文件系统上限为 768 MiB，首次启动需联网获取官方镜像和签名。操作在项目根目录执行。

```sh
python3 -IB backend/local/antivirus/runtime.py start
python3 -IB backend/local/antivirus/runtime.py status
python3 -IB backend/local/antivirus/runtime.py verify
python3 -IB backend/local/antivirus/test_runtime.py
```

- `start` 检查镜像、专用卷、端口和引擎就绪状态。专用卷首次创建时使用 FreshClam 更新。再次启动时若日库构建已满 48 小时，会停止当前检测服务并更新。更新失败会返回非零状态。
- `status` 只核对服务和版本。日库达到七天时，网关停止工作，需更新后重启。未配置后台定时任务。长期运行时在维护时段执行下方更新命令。
- `verify` 只在内存生成两个正常样本和两个带 [EICAR 无害测试标记](https://www.eicar.org/download-anti-malware-testfile/) 的样本，用普通文本、20,000,000 字节文本、单独标记和含标记的 ZIP 核验结果。通过时输出脱敏 JSON。测试标记不得作为业务材料上传至真实环境。输出包含引擎版本、三个签名库的版本和检查结果。业务写入验证见[本地验收](../../../docs/security-acceptance.md)。
- `test_runtime.py` 只使用模拟输入检查签名时钟、同名冲突、本机访问、重复启动、更新失败和版本异常，运行时不需要 Docker。

按需手动更新、重新验证或停止。更新期间暂时拒绝新写入。停止保留 Docker 镜像、专用网络和签名卷，下次可复用。停止不会删除业务文件。

```sh
python3 -IB backend/local/antivirus/runtime.py update
python3 -IB backend/local/antivirus/runtime.py verify
python3 -IB backend/local/antivirus/runtime.py stop
```

## 数据边界和维护

采用 [ClamAV 官方 Docker 镜像](https://docs.clamav.net/manual/Installing/Docker.html)的 1.5.5-debian 多架构清单，以摘要固定程序版本。日库、主库和字节码库使用官方 [FreshClam 更新流程](https://docs.clamav.net/manual/Usage/SignatureManagement.html)，只有独立更新容器对专属签名卷具备写权限。验收会额外使用同一镜像的 sigtool 核对三个库。升级引擎需要重新核对受支持的程序版本、清单摘要及版本断言，随后复测原件和压缩包。

[ClamD 协议](https://docs.clamav.net/manual/Usage/ClamdProtocol.html)仅在容器内本地套接字提供。Docker 对本机发布一个回环端口，应用侧网关仅接受 `zINSTREAM` 和只读的 `zPING`、`zVERSION`。每连接只处理一条命令，最多八个并发连接。扫描容器以非特权身份运行，根文件系统与签名卷只读，只有两个固定的网关和配置文件从本机只读挂载。临时目录位于容器内存中。容器桥接网络关闭同网容器互通，未配置整个宿主机的出站防火墙。端口仅用于可信本机，未提供多用户身份认证，不应转发至外网。

流长度和成员文件上限各为 32 MiB，累计展开上限为 128 MiB，最大递归深度 12，文件数上限 4096。启用加密内容和超出限制启发式告警。业务允许的单文件上限默认为 20,000,000 字节，调整时需同步核对上述上限、内存、并发和服务时限。出现连接、签名或协议异常时核对服务状态和日志，避免在日志或工单中保存原件和个人信息。放行表明本次检测未告警，仍有未知样本、检测能力和受限格式等边界。历史版本恢复成新版本时会重新检测，普通回收站还原与存量文件没有批量重扫。
