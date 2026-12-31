# 本机私有 MinIO 演示

默认仍在原私有目录保存密文。启用 MinIO 后，新上传的原件、换版和从历史恢复出的新版才写入专用桶。V24 给每个版本增加 `storage_backend`，已有行保留 `LOCAL`。同一份文件可以同时有本地和桶中的版本。数据库、原私有目录和原加密密钥都要保留。

浏览器只请求工作台。服务端先核对当前权限，在应用内完成 AES-256-GCM 加密后才将密文发送到回环地址。对象名使用随机编号。取件仍由应用核对登记长度、认证标签和实测 SHA-256，不向用户提供对象直链。回环 HTTP 仅适用于受控本机合成演示，不能转发到局域网或公网。[社区服务端仓库](https://github.com/minio/minio)已经归档，生产选型和维护须另行评估。

## 准备工具

按[本地运行指南](local-development.md)准备 Java 21、Maven、Python 3.12、Docker、MySQL 镜像和 ClamAV。还需 `minio` 服务端及 `mc` 管理工具。可用 `MIYU_MINIO_BINARY`、`MIYU_MC_BINARY` 指定两个可执行文件的绝对路径。未指定时先查终端命令搜索路径，再找 `$HOME/miyu-minio-tools/minio` 和 `$HOME/miyu-minio-tools/mc`。企业模式可用[同一入口](enterprise-start.md)自动看管已经初始化的私有桶。

本次使用[社区服务端 2025-10-15 版](https://github.com/minio/minio/releases/tag/RELEASE.2025-10-15T17-29-55Z)和 [mc 源码](https://github.com/minio/mc/tree/77f82e18b5401a65958f1619df6ebb994634bd88)。尚未安装工具时，可在 macOS 使用 Go 1.26、curl、shasum 和 unzip 依下列命令在项目外编译。目录已存在时请换一个新目录。首次构建需要访问 Go 模块仓库。脚本只检查所列源码压缩包，依赖继续由 Go 按各自的 `go.sum` 核对。

```sh
tools="$HOME/miyu-minio-tools"
(
  set -eu
  umask 077
  mkdir "$tools"
  cd "$tools"
  for module in minio@v0.0.0-20251015172955-9e49d5e7a648 mc@v0.0.0-20251106162529-77f82e18b540
  do
    name="${module%@*}"
    version="${module#*@}"
    curl -fLsS --retry 3 "https://proxy.golang.org/github.com/minio/$name/@v/$version.zip" -o "$name.zip"
  done
  shasum -a 256 -c - <<'SUMS'
b137c35bf9708b4032a6a8301495a2563cab25111c28b80fd609812a3252a2f8  minio.zip
27e880d4a92ada3d94de0c42411864dd79bd4524f4f96f3ddcc3a2316d101078  mc.zip
SUMS
  for name in minio mc
  do
    unzip -q "$name.zip"
    (cd github.com/minio/"$name"@* && CGO_ENABLED=0 go build -mod=readonly -buildvcs=false -trimpath -o "$tools/$name" .)
  done
)
export MIYU_MINIO_BINARY="$tools/minio" MIYU_MC_BINARY="$tools/mc"
```

自行编译的程序若未嵌入发布信息，专项报告将服务端版本显示为 `custom`。可用 `go version -m "$MIYU_MINIO_BINARY"` 核对构建依赖，保留源码校验结果。

## 启动和重启

以下操作只适用于独立的合成演示。首次初始化从项目根目录执行。使用项目外全新目录，默认回环端口为 19000，需要时只在 `init` 后追加 `--port` 和空闲端口号。

```sh
python3.12 -IB backend/local/minio_runtime.py init "$HOME/miyu-minio-demo"
python3.12 -IB backend/local/minio_runtime.py serve "$HOME/miyu-minio-demo"
```

`init` 创建新目录，临时启动服务并建立专属私有桶和受限访问账号，完成后停止。重复初始化会拒绝。目录中 `server.json` 仅供服务端启动，`app.env` 仅供后端使用，二者权限均为 0600。请勿提交、截图或打印。应用账号只可检查该桶的位置和策略、列举对象和历史版本、读写对象及删除指定对象和版本，无权修改桶策略或开启版本管理。工作台每次读写前核对桶未配置对外策略。管理入口和自动更新保持关闭。

已有桶重启时不会重建或修改权限。使用旧版初始化的桶时，请管理员在启用[归档销毁](enterprise-disposal.md)前核对受限账号。除原有权限外，需在这个专属桶上允许 `s3:ListBucketVersions`，在该桶对象上允许 `s3:DeleteObjectVersion`。即使当前未启用版本管理，也要能核对历史版本。权限不足导致清理失败时，已批准的档案仍禁止取件，配额继续保留。修复后从销毁记录中重试，不要重新初始化或换桶。

保留 `serve` 所在终端。在另一个终端进入独立的演示项目，指定配置路径再启动工作台。

```sh
MIYU_MINIO_ENV_FILE="$HOME/miyu-minio-demo/app.env" ./start.sh gateway
```

也可将最后的 `gateway` 换成 `https`，复用同一个演示库和同一个对象服务，直接连接 Spring Boot。两种模式请择一运行。不要同时导出应用配置中的五个变量，不要对 `app.env` 执行 `source`。

[工作台启动器](../backend/local/launch.py)只接受工具生成的五项固定配置。使用项目外的规范绝对路径，各层目录和文件不能是符号链接。专用目录只对本人开放，文件须归当前用户所有且权限为 0600。服务必须先在独立的本机端口就绪。启动器在准备数据库前和构建完成后分别核对配置，健康探针不发送应用凭据。配置不完整、服务未就绪或端口冲突时会停止。此检查只确认服务可达，实际私有桶权限仍在应用读写时核对。

直接启动 Java 时，环境项为 `MIYU_STORAGE_PROVIDER=minio`、`MIYU_MINIO_ENDPOINT`、`MIYU_MINIO_BUCKET`、`MIYU_MINIO_ACCESS_KEY`、`MIYU_MINIO_SECRET_KEY`。仅接受 `http://127.0.0.1` 或 `https://127.0.0.1` 加显式端口，不带路径。应用不自动建桶，不更改桶权限。已有配置错误时应停止并核对。不要用新桶覆盖原配置。

停止时先停止工作台，再在存储终端按 Ctrl+C。重启只运行 `serve` 并沿用相同的 `app.env`。

如果用 `./start.sh https` 或 `./start.sh gateway` 启动却未提供原桶配置，已存入桶的版本暂时不能取件或查正文。混合查询只在本机搜索已就绪的其他文件。后台检索跳过桶内原件，保留仍有效的申请、批准和已有加密向量，到期与撤回照常生效。工作台不会将桶内文件迁回目录，也不会从目录读取同名文件。要继续使用这些版本，请先停止工作台，再用[企业入口](enterprise-start.md)或前述分开启动方式接入原桶。

已配置原桶但读取失败时，[检索重载](enterprise-retrieval.md#重启后如何恢复已建好的索引)仍会按故障规则处理。持续失败可导致本批许可结束。仅关闭 Dify 不会断开存储。

## 独立复验

先准备好 Maven 离线依赖与本机 ClamAV，按[工程验证指南](verification.md)从干净副本运行。无需事先执行 `init` 或 `serve`。

```sh
python3.12 -IB backend/local/minio_check.py
```

脚本创建临时数据库、仅回环的 MinIO 进程、受限账号和独立密钥。结束时清理本轮资源。标准错误显示阶段，标准输出仅在全部通过时打印脱敏 JSON，包含后端源码指纹、方法次数、版本数量和可识别的服务端版本。

| 阶段 | 核对内容 |
|---|---|
| 目录首版 | 合成账号和真实本地密文，按原路径取件 |
| 启用私桶 | 首传、换版及历史恢复，独立认证解密，匿名读取和修改桶策略拒绝，已有对象拒绝覆盖，事务回滚同步清理密文、版本与成功审计 |
| 服务停机 | 保留同键且可解密的目录副本，读取仍报不可用，三类写入各有失败审计，版本与配额不变 |
| 原桶重启 | 服务与应用重启后取件，明确缺失与损坏分开，恢复密文后须复检通过才解除隔离，并核对未启用版本管理时的精确清理 |
| 版本桶回滚与混合版本销毁 | 仅在本轮临时桶开启版本管理。先验证回滚只移除当次写入的版本。再确认销毁获批后立即拒绝取件，按清单移除一个目录版本与两个桶内版本，逐个核对对象历史版本和删除标记。相同前缀的对象、其他存储中的同名对象和另一份文件均保留 |

第五阶段额外上传一份合成文件，在事务结束前用另一份合成密文为同一对象再写一版，并写入同前缀的对照对象。明确回滚后，按对象名列出全部版本和删除标记。原键必须只剩后写的版本，且其密文仍可取回。对照对象的版本编号必须不变。业务版本及成功审计也必须一同回滚。仅检查普通下载是否返回“找不到对象”无法证明历史密文已清理。

专项回执中的 `localVersions`、`minioVersions` 统计登记的业务版本，包含销毁后保留的记录。`clearedVersions` 统计清单上已完成清理的业务版本，和桶内对象的历史版本数量分开。只有全部核对通过才释放该档案的配额。

明确找不到对象时返回 `FILE_CONTENT_MISSING`。服务未启用、无法连接、访问被拒或无法确认私有性时返回 `FILE_CONTENT_UNREADABLE`。长度、认证或摘要不符时返回 `FILE_INTEGRITY_FAILED`。无法写入时返回 `FILE_STORAGE_UNAVAILABLE`，本次不登记新版本。用户可提供请求号以核对失败审计。

## 恢复边界

MySQL 和 MinIO 分别提交。应用仅在事务内保留桶返回的对象版本号，业务表仍记录密屿的文件版本。明确数据库回滚时，版本桶按写入回执中的对象名和版本号精确删除。未启用版本管理的桶和私有目录按本次生成的随机编号删除。回滚补偿不会清空同键历史。只有已批准的档案销毁才核对清单并清除指定对象的全部版本。

写入回执丢失、进程突停或回滚清理自身失败可能留下孤立密文。提交结果不明时保留原件，不能推测删除。启用版本管理前应先核对应用的版本删除权限，写入或清理期间不要切换版本策略、桶或私有目录。排查应先停写，对照同一时点的数据库、私有目录与桶内编号，另行保管加密密钥和必要的服务配置。原目录恢复脚本不会备份 MinIO。本专项验证同一桶停机再启动，没有验证跨主机恢复、异地备份或持续可用性。
