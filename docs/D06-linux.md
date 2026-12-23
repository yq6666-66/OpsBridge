# D06　Linux 单机部署与离线交接

本手册适用于 [OpsBridge 独立交付工具](../deploy/linux/ops.py)。网站、接口与 Excel 在一个 Java 21 应用镜像中运行。数据库、Redis、应用与监控采集端位于 Docker 内部网络。仅 Nginx 提供 HTTPS 入口，默认绑定 127.0.0.1。Grafana 是可选服务，默认仅运维主机本地访问。

## 1　准备与边界

部署机需要 Linux、Python 3.10 以上、OpenSSL、Docker Engine 和支持 `--wait` 的 Docker Compose v2 以上。构建机另需 JDK 21、Node 24、pnpm 11.25.0 和 Maven Wrapper 所需联网依赖。目标架构与制包机的 Docker 引擎须一致。用受控账号操作，Docker 管理权限可读取服务凭据。先核对可用磁盘及数据库卷容量，脚本仅检查状态目录所在文件系统至少 2 GiB 可用，无法代替实际容量评估。

每个环境使用独立项目名、目录、证书、密钥和数据卷。勿多人同时切换同一环境。运行前确认未连接错误的 Docker context。已存在同名卷时禁止重新初始化，须找回匹配的状态目录。工作目录放在仓库和公开下载范围之外。

```bash
docker context show
docker info --format '{{.OSType}}/{{.Architecture}}'
docker compose version
df -h
docker system df
(cd web && pnpm install --frozen-lockfile && pnpm build)
(cd server && ./mvnw -B -ntp -Pwith-web clean package)
JAR="$PWD/server/target/opsbridge-1.0.0-SNAPSHOT.jar"
sha256sum "$JAR"
```

## 2　在线部署

从仓库根目录执行。下例为回环地址的自签证书演练。场馆内的实际 HTTPS 入口应在第一次初始化时将 `--local-tls` 换成 `--listen 192.168.10.20 --cert /secure/fullchain.pem --key /secure/privkey.pem` 并替换为部署机实际地址和证书。DNS 名必须匹配证书，防火墙只允许授权终端，测试手机须信任签发机构。

```bash
umask 077
STATE=$HOME/opsbridge/site01
OPS=deploy/linux/ops.py
python3 "$OPS" --state "$STATE" init --project opsbridge_site01 --port 18443 --local-tls
python3 "$OPS" --state "$STATE" online "$JAR"
python3 "$OPS" --state "$STATE" status
python3 "$OPS" --state "$STATE" verify
```

需要暂停整套环境时用 `python3 "$OPS" --state "$STATE" stop`。此命令保留原数据卷。再次运行时使用原始版本目录、状态目录和 `up`，然后复验 HTTPS。更换版本时改用 [D12 的独立卷升级流程](D12-cutover.md)。

启用运维监控时在首次 online 或 pack 末尾附加 `--monitor`。脚本检查静态网页已打入 JAR，按 Dockerfile 构建应用，按摘要准备依赖镜像。版本清单和镜像 ID 保存到 installed.json。执行前验证架构、镜像 ID、证书与私钥配对、剩余有效期、目录权限、Compose 配置、监听端口。选定已授权的站点入口后用 `verify --host 实际域名` 验证。服务停止后的正常重启使用同一目录执行 `up`，无须再次 init。

首次在授权终端从状态目录 config.json 安全取用 OB_BOOTSTRAP，以 admin 登录后立即换密。按部署单为各岗创建独立账号、换密并授权，导入设备、备件和期初，核对原始单据。禁止把 config.json、私钥、数据库转储、会话和原始日志放入仓库或演示画面。配置默认关闭演示登录、样例初始化和交互式 API 文档。

### 选配内网采集与本地模型

默认不加载 connectors.yaml。需要真实服务时，先在独立受控 Docker 网络准备接收端和访问规则。备份受保护的 config.json 后，在该文件中补充下表所列字符串字段。启用任一服务时只将应用加入指定网络，数据库和 Redis 仍处于内部网络。修改后执行 preflight、up 和 verify。停用时还原配置并重新执行 up。隔离演练禁止加载该扩展。

| 字段 | 取值与复核 |
| --- | --- |
| OB_CONNECTOR_NETWORK | 运维提供的专用 Docker 网络名。仅允许获准服务连接；先确认容器内 DNS 能解析代理或模型服务 |
| OB_MQTT_URL、OB_MQTT_ENV | 前者使用 ssl://主机名:端口，证书须由 JVM 信任且域名匹配。后者使用 1 至 24 位英文字母、数字、下划线或短横线，同一代理上须避免不同实例复用同一环境身份 |
| OB_MQTT_USER、OB_MQTT_PASSWORD | 使用订阅账号，仅授权 opsbridge/{环境}/points/+/readings。以一条已知编号的样例复核采样时刻、单位、重发及断连 |
| OB_AI_ENABLED | 字符串 true 开启本地模型辅助。受控网络内 Ollama 须以 ollama 名称提供 11434 端口并已加载 qwen2.5:0.5b。模型只为候选证据排序，失败时核对检索降级提示。包内不含模型或权重 |

## 3　制作及导入离线包

在准备机从项目根目录生成全新目录。首行准备在线构建，后续导入不调用构建或拉取。包中含镜像归档、版本清单、运行脚本、依赖清单、迁移 SQL、配置样例和部署恢复文档。按实际分发许可另核对基础镜像、第三方组件、模型权重及使用授权，独立移交所需许可文本。目标机没有 Docker 运行时时另外准备发行版离线安装资料。

```bash
python3 deploy/linux/ops.py pack "$JAR" "$HOME/opsbridge-release"
cd "$HOME/opsbridge-release"
sha256sum checksums.json
```

通过受控渠道单独传递上一步摘要。接收人先核对交接记录、脚本完整性和依赖清单，再执行包内脚本。保留断网条件与装入前的镜像清单。测试机应为空白独立实例，切勿清除共享主机已有镜像来模拟空白环境。

```bash
docker image ls --digests
set -e
: "${APPROVED_INDEX_SHA256:?missing trusted release hash}"
printf '%s  checksums.json\n' "$APPROVED_INDEX_SHA256" | sha256sum -c -
python3 -c 'import json,hashlib,pathlib; items=json.load(open("checksums.json")); exit(any(hashlib.file_digest(open(p,"rb"),"sha256").hexdigest()!=s for p,s in items.items()))'
STATE=$HOME/opsbridge/site02
python3 ops.py --state "$STATE" init --project opsbridge_site02 --port 19443 --local-tls
python3 ops.py --state "$STATE" offline "$APPROVED_INDEX_SHA256"
python3 ops.py --state "$STATE" verify
```

上例独立校验命令需要 Python 3.11 以上。APPROVED_INDEX_SHA256 由交接人预先提供并注入。校验失败立即中止。offline 复核全部校验值、CPU 架构、旧标签冲突，再装入镜像并复查镜像 ID。Compose 明确禁用构建和拉取。迁移由单一应用入口完成。正式交接另留空库导入、审批、领料、出库、退回再验收及重启后同单对账记录。

## 4　观测与故障定位

| 检查 | 正常结果 | 失败时优先核对 |
| --- | --- | --- |
| status、verify | 容器健康，根页面、/healthz、/api/v1/session 返回 200，Secure 会话 Cookie 生效 | 先看 Docker context、项目名、证书域名、磁盘及端口，再查相应容器健康日志 |
| 业务库和缓存 | MySQL 先就绪，Flyway 完成后应用健康 | 核对迁移历史、数据库口令引用及 Redis 地址。禁止因探针失败重放领料请求 |
| Prometheus | jobs 为 opsbridge 和 host。内网 18091 端口提供应用指标，node-exporter 采集 Linux 主机指标 | 核对指标模块、内网放行规则和只读主机挂载权限，不能把管理端映射到公网 |
| Grafana | 本机访问 127.0.0.1:18300，凭据取 OB_GRAFANA_PASSWORD。自动注册 OpsBridge 数据源 | 用 Explore 查看 up、jvm_memory_used_bytes、node_filesystem_avail_bytes、hikaricp_connections_active。无数据时先核对采集目标 |
| 日志与排错 | 每容器采用 local 日志驱动，单文件 10 MiB，最多 5 份。Nginx 关闭请求访问日志 | 按请求编号查审计，记录操作时间、容器和重试条件，摘录前先脱敏 |

监控模式的 node-exporter 只读挂载主机系统路径，需按目标环境授权；未获准时禁用该模式。离线安装、正式证书、主机监控和真机扫码的验收记录分别留存，不以单次本机登录代替。

## 5　已验证范围

2026-12-24 在 Windows 主机通过 Docker Desktop 的 Linux x86_64 引擎完成基线打包与装载。images.tar 为 431033344 字节，checksums.json 的 SHA-256 为 `1a5cb69e24e8dee6804bb1179b38af3f99945e74e6f19482959d1dd7f42564e8`。装载后四个镜像 ID 与包清单一致。该引擎已有镜像缓存，未据此判定全新断网主机验收通过。此摘要仅对应基线演练包，实际交付请使用当次独立交接的校验值。

在 A4B5B204 开头的升级候选构建中，直接从应用容器 18091 端口读取到 jvm_memory_used_bytes 和 hikaricp_connections_active。Prometheus 配置通过 promtool check config。监控与连接扩展合并后的 Compose 解析出 7 个服务，数据库仍仅连接内部网络。隔离配置尝试启用扩展时被拒。Prometheus 定时采集、Grafana 实际展示、真实 Linux 主机指标和现场接口仍需分别验证。

### 独立合成验收脚本

仅供专用空库试装。首次 init 指定项目名 opsbridge_delivery_test_final，后续 RC2 包使用 opsbridge_delivery_test_rc2。选择 --local-tls 和空闲回环端口。另行准备 Python requests。启动完成后执行下列命令。该脚本会改管理员密码、创建合成员工、写测试数据，并在受控状态目录中保存测试凭据，禁止对真实库执行。

```bash
python3 acceptance.py "$STATE" --new-isolated-run
python3 ops.py --state "$STATE" stop
python3 ops.py --state "$STATE" up
python3 acceptance.py "$STATE"
```

第二次检查只重新登录并读取结果。预期出现六个登录成功、一个已验收工单、一条已报修任务、一张出库凭证和结存 2 件。中途异常时先保存失败步骤并核对当前数据，禁止在同一实例再次执行首次写入。

## 6　enterprise-rc1 离线包对照记录

2026-12-24 北京时间 01:03:53 至 01:05:46 制包。未选择 --monitor。以下校验值仅适用于此次包，不能用来认可其他备选版本。包内说明为制包时快照，以下复装记录在制包后补入仓库。

| 核对项 | 实测 |
| --- | --- |
| 合包 JAR | SHA-256 为 `597ed5b56825c1b3f42853d7fc24fadc21e07ee1d968291e47289c2e1e3e019e` |
| checksums.json | SHA-256 为 `48ff10406dde8180f580cc06fa02455e4812803dd7d3110242c8c98d920a8252`，覆盖 22 个文件。实测错误索引摘要在加载前被拒 |
| images.tar | 434647552 字节，SHA-256 为 `f239958218e9d72e43f35cdf797cd2a3438d5750805bb075ed45e1d41f6ed4b2` |
| 资源 | 4 个镜像、6 份数据库脚本、128 项应用依赖清单，完整目录 23 个文件共 434728996 字节 |
| 目标 | 与制包机共用 Docker Desktop Linux x86_64 引擎。独立项目 opsbridge_delivery_test_final，端口 19445，新证书、新凭据、新数据库卷。offline 从归档装载，核对镜像 ID，Compose 禁用拉取和构建 |
| 复装 | 01:08:37 空库完成 V1 至 V6，01:09:05 完成三项 HTTPS 200 和六岗位业务检查。新工单 WO-20261224-F55734B6 已验收，发料后余 2 件 20 元 |
| 无模型分支 | 未启用本地模型。维修员查询循环泵手册和 P-IMP01 相似案例各返回一条依据，报修草稿提示不可用并返回两条参考资料 |
| 重启与恢复 | 01:10:49 重启复验通过。V6 备份在独立 MySQL 容器中完成还原并核对 37 表、135 行，详细记录见 [D10](D10-recovery.md) |

新项目验证了空数据库初始化与包内命令。宿主机仍有网络并保留构建缓存，不能据此排除其他主机上因缺少运行时、镜像、证书或架构差异引起的问题。独立验收须在无相应镜像的全新 Linux 引擎上，记录装载前镜像列表、断网状态、安装与运行结果，再核对六岗位及重启后的原单。切勿为了测试清理共享引擎。

## 7　enterprise-rc2 离线包对照记录

2026-12-24 北京时间 01:11:41 开始制作 RC2，01:13:22 复核到完整索引。未选择监控扩展，未嵌入账号、私钥、模型、业务库或前次快照。分发时分别保管制包目录和独立传递的索引摘要。RC1 与 RC2 是不同目录。

| 核对项 | RC2 实测 |
| --- | --- |
| 合包 JAR | SHA-256 为 `bbd7bc1b276d8c96440ade49fa4b3f9e7c4311aafa4135141576bc4bbd8d3f7a` |
| checksums.json | SHA-256 为 `0640e54677591bfcd8ecbacae3645c422379d3d9ce523486309cc59483fcbc9e`。23 个条目逐项核验。传入错误索引摘要被拒 |
| images.tar | 435026944 字节，SHA-256 为 `60a0bdecadf744dab0f323de5459bfbcb48ecd5b704cf23a2224c4b322c8bf3a` |
| 完整目录 | 24 个文件共 435112750 字节，含 4 个镜像、V1 至 V7 迁移及 128 项应用依赖清单 |
| 空卷复装 | 01:13:21 后以包内工具在回环端口 19446、新项目 opsbridge_delivery_test_rc2 加载归档并部署。01:15:18 迁移历史确认 7 项成功。01:15:56 三项 HTTPS 探测均为 200，已完成六个合成账号登录和业务脚本 |
| 业务核对 | 三类模板各导入一次，任务 1 异常报修，工单 WO-20261224-EB35C153 退回返修后验收通过。期初 3 件 30 元，出库 CK-60D88992AEDA4AB7A6794818360BF29D 发出 1 件 10 元，结余 2 件 20 元。导入原件摘要差异 0 |
| 关闭模型时 | 技术员查询循环泵手册与 P-IMP01 相似案例，分别得到一条依据。报修草稿显示不可用并保留两条参考资料 |

RC2 的空库试装与旧快照迁移均复用原 Docker 引擎。以下记录只覆盖指定构建和合成数据。无缓存断网 Linux 主机仍需单独验收。
