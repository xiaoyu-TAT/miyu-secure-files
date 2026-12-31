# 在一个终端启动企业演示

从项目根目录操作。先按[本机运行指南](local-development.md)、[网关指南](gateway.md)准备工作台、Nginx 和 OpenSSL 3，按[私有存储指南](minio.md)准备 MinIO 和 mc。工具按显式的 `MIYU_MINIO_BINARY`、`MIYU_MC_BINARY` 绝对路径、终端 `PATH`、`$HOME/miyu-minio-tools/{minio,mc}` 的顺序查找。不自动下载工具。

## 首次准备

仅在需要全新合成演示桶时运行一次。已有目录、桶或密文时保留原目录，缺失数据应按同一批备份恢复。初始化不迁移旧文件。

```sh
python3 -IB backend/local/minio_runtime.py init "$HOME/miyu-minio-demo"
```

默认回环端口为 19000。仅首次初始化可以追加 `--port` 和其他未占用的非特权端口。容器和网关不会接收存储管理口令。

## 每次演示

```sh
./start.sh enterprise
```

原本已选定企业演示库的 Mac 也可以直接双击 `启动密屿.command`。它会复用已经就绪的工作台。切换模式时请先停止原进程。全新安装可在终端显式选择本页命令，默认双击入口仍为 HTTPS 直连。

等到“密屿工作台已就绪”后按终端显示的 HTTPS 地址进入。首次启动会等待五个演示账号的初始化事务提交。默认地址是 [本机工作台](https://localhost:8443/)。在同一终端按 Control-C 收尾。

- 入口先检查专用存储目录和桶，启动本轮回环 MinIO，再执行原来的 `./start.sh gateway`。网关复用既有数据库选择、ClamAV、证书、前端构建、Spring Boot 和 Nginx。仍然只有一套业务库。
- 选定企业库的机器沿用原卷及配套配置。企业目录还在但选择标记丢失时会停止，请先核对备份。全新克隆使用相同的本机库初始化流程。首次从企业入口建空库会建立企业演示岗位，登录名为 `owner`、`applicant`、`admin`、`auditor`、`superadmin`。先前已经初始化过校园账号的电脑仍用原账号。两种情况的口令说明见[账号与权限](local-development.md#账号与权限)。不要手工补标记。
- 新文件版本加密后写入这一只私有桶。已有本机版本仍读取原私有目录。请同时保留数据库、原文件目录、文件密钥和整个专用 MinIO 目录。
- 如果专用存储位于其他位置，使用 `MIYU_MINIO_HOME` 指向项目外原有的绝对目录。不要同时传 `MIYU_MINIO_ENV_FILE`。若已有独立运行的 MinIO，请继续用[分开启动的方式](minio.md)，一体入口不会接管占用端口的进程。
- 工作台退出时依次停止本轮网关、可选编排和 MinIO。存储进程异常停止时也会关闭工作台，避免继续产生无法正确交付的文件。MySQL 与防病毒服务沿用原工作台生命周期，一体入口不会关闭其他应用、删除卷或清理存储数据。

## 可选问答

按 [Dify 指南](dify.md)准备本机镜像和项目外私有目录，关闭其他独立运行的编排窗口。只在确需启用时使用以下命令。

```sh
MIYU_ENTERPRISE_AI=true ./start.sh enterprise
```

凭据目录默认是 `$HOME/.config/miyu/enterprise`。如有自定义目录，用 `MIYU_ENTERPRISE_AI_HOME` 指向同一个项目外绝对目录。只传路径，禁止在命令行、项目或终端日志放入凭据内容。

启用后由本轮启动原有 `dify/runtime.py serve`，最长三小时。目录不合规、没有提供商凭据、端口占用或编排不可用时，继续使用本机目录和全文检索。文件管理、授权与审批可继续使用。若需再次启用问答，先停止工作台再重新运行。没有明确启用时不启动 Dify。

如遇断电或 Docker 故障导致编排未完成清理，先确认本轮前台进程已停止，按 [Dify 恢复说明](dify.md)对原目录运行 `python3 -IB backend/local/dify/runtime.py clean`。自定义目录时追加 `--home` 和同一目录。请保留恢复记录，不要手工删除整个私有目录。

## 隔离检查

```sh
python3 -IB backend/local/test_launch.py
python3 -IB backend/local/test_enterprise_runtime.py
```

前者核对原有独立入口。后者复制启动脚本，使用项目外的临时目录、随机回环端口、合成配置和子进程替身，覆盖停止、构建中断、编排降级、存储异常退出与配置冲突。两组检查都不会启动真实 Docker 服务或使用日常密钥。按[验证指南](verification.md)备好离线依赖后，运行 `python3.12 -IB backend/local/enterprise_cold.py` 可在独立副本实测两次冷启动，核对五个企业账号及岗位、网关静态资源、服务端身份拒绝、原卷与配置复用、编排开关及临时资源回收。
