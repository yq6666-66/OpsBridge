# D06 附录　RC4 洁净构建的交付与复测

交付目录为 `runtime/delivery/enterprise-rc4-clean`。源代码取自提交 `2be4423` 的新目录，独立构建前端和服务端。本文在制包后编写，校验值只适用于这次归档。时间均为 2026-12-24 北京时间。

## 交付清单

| 核查项 | 实测 |
| --- | --- |
| 构建 | 01:39:24 Maven 报告 BUILD SUCCESS，70 项测试，失败、错误、跳过均为 0 |
| JAR | SHA-256 为 `bf31fa80818817b4715908e25610ea06d561a5747a603dd554b86bf0cf171a3d` |
| 前后端对照 | JAR 内有 10 个 JS、7 个 CSS、47 个应用 class 及 7 份迁移 SQL。以上文件按路径与前一版 RC4 比较，逐项字节一致，旧前端的其余哈希版本未打入新 JAR |
| 包目录 | 24 个文件共 433528918 字节。含应用、MySQL、Redis、Nginx 四个镜像，另含 128 项应用依赖清单。未选择可选监控扩展 |
| checksums.json | SHA-256 为 `e552fc4ac8031721360c830a68774441b8ea448663da5821db75d49269041417`。覆盖 23 个文件，逐一比对通过。传入全零错误索引值，装载前收到 Package index checksum mismatch |
| images.tar | 433439232 字节，SHA-256 为 `c8890caa0346e01ec41b7da4964a3ea50b940d9ad6bd19039a3f953ccdedc4d7` |
| 应用镜像 | ID 为 `sha256:30f4402cf33e44ec49c9259a127a0933f31c664daed8b7320fd112f5d4d02dcb` |

## 复现命令

在准备机按 [D06 主手册](D06-linux.md) 构建含前端的 JAR。在仓库根目录将 JAR 变量设为已批准构建的实际路径。以下使用 Linux 命令，制包目录与运行目录均须为新路径。

```bash
set -e
umask 077
python3 deploy/linux/ops.py pack "$JAR" "$HOME/enterprise-rc4-clean"
```

接收人在空白验收机进入包目录，从独立交接记录取得 APPROVED_INDEX_SHA256，先核对索引和包内脚本。下列示例使用 Python 3.11 以上和 requests。若专用项目名已存在，保留旧环境并改用另一台空白测试机。验收脚本会改初始密码并写入合成业务数据，禁止对已有业务库运行。

```bash
set -e
umask 077
printf '%s  checksums.json\n' "$APPROVED_INDEX_SHA256" | sha256sum -c -
python3 -c 'import json,hashlib; exit(any(hashlib.file_digest(open(k,"rb"),"sha256").hexdigest()!=v for k,v in json.load(open("checksums.json")).items()))'
STATE="$HOME/opsbridge/rc4-clean"
python3 ops.py --state "$STATE" init --project opsbridge_delivery_test_rc4 --port 19451 --local-tls
python3 ops.py --state "$STATE" offline "$APPROVED_INDEX_SHA256"
python3 ops.py --state "$STATE" verify
python3 acceptance.py "$STATE" --new-isolated-run
# Check the event list and simulated receipts before stopping.
python3 ops.py --state "$STATE" stop
```

本次实测在 Windows 主机的 Docker Desktop Linux x86_64 引擎执行等价命令。包内验收脚本允许的七个测试项目名均已有保留卷。为保护原数据，仅在包外的临时验收脚本副本增加了专用项目名 `opsbridge_delivery_test_rc4_clean`，其余测试步骤和断言未变。包内脚本、原有目录和旧卷保持不变。测试采用 127.0.0.1:19451 自签 HTTPS、新状态目录、新凭据与空卷。

## 实测记录

| 北京时间 | 核查项与结果 |
| --- | --- |
| 01:39:45 至 01:40:20 | 从确认摘要一致的洁净 JAR 制包。索引复核通过 |
| 01:41:25 | 在空库执行 Flyway V1 至 V7，7 项成功，共 37 张表。根页面、/healthz、/api/v1/session 返回 200，演示模式关闭 |
| 01:41:48 | 管理员、主管、巡检员、维修员、仓管员、验收员六个合成账号完成改密登录。三类模板导入后，巡检任务 1 报修，工单 WO-20261224-DC33C144 经过审批、派单、维修、领料、完工、退回返修、再交验，最终已验收 |
| 01:41:49 | SP-IMP01 期初 3 件 30 元，出库凭证 CK-BFA79FD6BD0C4205BC92650AC468B68C 对应 1 件 10 元，结存 2 件 20 元。导入原件摘要差异 0 |
| 01:41:55 | 主管列表不显示巡检员的消息 1，直接请求已读返回 403，原消息仍为未读。巡检员本人请求后已读生效。管理员观察到 12 条 WECOM 和 1 条 ERP 事件待发送 |
| 01:41:58 | 等待调度后，ERP 的 STOCK-2 和 WECOM 的 MSG-9 各确认 1 条。其余 11 条事件均已失效，逐条关联到已办结消息。13 条事件累计尝试 13 次，失败 0、待发送 0。双向核对 2 个模拟回执，无缺失 |
| 01:41:59 | 通过 HTTPS 获取全部 10 个 JS 和 7 个 CSS，共 1165353 字节，逐字节与 JAR 内文件一致 |
| 01:42:09 | 停止此次专用实例，检查无同名容器运行，保留试装卷和验证记录 |

本轮使用离线归档加载镜像，启动阶段禁用拉取和构建。制包与复测共用 Docker 引擎，宿主机可联网且保留缓存。仍需独立验证全新断网 Linux 主机、正式证书、现场设备和真实用户操作。消息回执均来自本地模拟服务。升级、回退和隔离恢复另见 [D12](D12-cutover.md) 和 [D10](D10-recovery.md)，本次仅复装空库。
