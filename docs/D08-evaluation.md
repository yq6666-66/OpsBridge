# D08　OpsBridge 工程评测与验收边界

2026-12-24，北京时间。企业独立交付候选，使用合成业务样本和实测请求。业务签收由接收方另行确认。逐条判定见 [130 个分支及 35 组页面](D08-coverage.md)。本文中的测试数量、HTTP 请求数和分支覆盖数分属不同口径，不能相加。

## 1　版本与环境

| 批次 | 构建与用途 | 可查结果 |
| --- | --- | --- |
| 首次演练 | 24cf712 | [最初测试报告](D08-first-run.md)，保留早期材料 |
| RC1 | 539eb09 功能阶段。本地合包包括该阶段不同时间的前端修订 | [实机视频](evidence/demo.mp4) 使用首个集成包，录制后修正了菜单和巡检排序。[第一次完整 CI](https://github.com/yq6666-66/OpsBridge/actions/runs/51389657348) |
| RC2 | c8a91a8。JAR 的 SHA-256 为 bbd7bc1b276d8c96440ade49fa4b3f9e7c4311aafa4135141576bc4bbd8d3f7a | [42 项测试](evidence/rc2-tests.txt)、专项性能与恢复。两台独立 Ubuntu 运行机完成 [在线制包和归档重装](https://github.com/yq6666-66/OpsBridge/actions/runs/51391122549) |
| RC3 | 2de47e1。JAR 的 SHA-256 为 f4269ee36acc3272acea9ad76afca00eb929736c8606ce283a8b4119ce8ed57b | [45 项测试](evidence/rc3-tests.txt) 无失败、错误、跳过。触控与地图修订，新增事务交界测试。[Ubuntu 运行记录](https://github.com/yq6666-66/OpsBridge/actions/runs/51393348124) |
| RC4 | 2be4423。审计修订前 JAR 的 SHA-256 为 bf31fa80818817b4715908e25610ea06d561a5747a603dd554b86bf0cf171a3d | [空目录重建后 70 项](evidence/rc4-clean-tests.txt) 失败、错误、跳过均为 0。[Ubuntu 自动化](https://github.com/yq6666-66/OpsBridge/actions/runs/51396248360) |
| RC4 审计修订版 | 846f77d。交付 JAR 的 SHA-256 为 2030a08105c3cba00da354c1ea57a8f6d1ea7a9e81c3abcb9988a2243648da35 | [70 项全部通过](evidence/rc4-final-tests.txt) · [Ubuntu 自动化](https://github.com/yq6666-66/OpsBridge/actions/runs/51398717167) · [交付归档与复装](D06-final.md) |

本地为 Windows x64、JDK 21、Node 24、pnpm、Docker Desktop、MySQL 8.4、Redis 7.4 和 Playwright Chromium。后端隔离测试使用 H2 MySQL 模式。演示 HTTP 使用独立 MySQL 库。桌面测试和容器测试并非专用性能主机。真实联网的消息代理验证另见 [MQTT 记录](evidence/monitor-broker.txt)。

## 2　实际观察

| 核对事项 | 结果及证据 |
| --- | --- |
| 巡检至验收 | [RC2 HTTP](evidence/rc2-smoke.json) 包括误码、退回补充、禁止自批、改派、两次提交完工及独立验收。原单保留返修历史 |
| 库存 | 8 个并发请求、5 个不同操作标识，对同一领料单只扣一次，生成 CK-0392B3EBF02E4B8D899DF0E1CA873337，余 2 件。缺料回滚后两个库位仍是 3 件与 1 件。用原标识查为 NOT_ISSUED，陌生标识为 UNRESOLVED。两张单争最后 1 件仅一次扣减 |
| 计价与并发 | [库存测试](../server/src/test/java/cn/opsbridge/StockIntegrationTest.java) 核对 39 元材料、30 元人工、69 元总额与变价退料结存。调入失败、两种完工与退料锁等待顺序、账实不符阻止迁移由 [边界测试](../server/src/test/java/cn/opsbridge/StockBoundaryTest.java) 验证。录像使用另一张 40 元单据 |
| Excel | [3 类导入](evidence/rc2-import.json) 分别有真实模板导入、重复拒绝、错误簿、原批次重放、导出和越权拒绝。A01 与 B01 各 3 件 |
| 身份与复审 | [补充演练](evidence/rc2-enterprise.json) 验证授权与撤权、触发条件、旧轮次失效、独立复审、未结工单限制报废、断连及人工补发。临时到期和并发撤权在测试库验证 |
| 采样与故障率 | [回放](evidence/rc2-monitor.json) 8 条历史，7 条用于推进，恢复时工单仍待审核，审批后 A 区 2 台故障设备除以 5 台为 40%。[六类测点](evidence/rc2-matrix.json) 另建流量、水温、溶解氧、压差、水位、电流测点，每类 8 条，第三次连续越限开告警，第三次连续正常恢复，过期后双岗显示断报。历史时间回放不代表真实等待时长 |
| 助手 | [五次请求](evidence/rc2-ai.json) 首次查手册降级到原文，随后本地 Qwen 参与排查、报修和月报。相同请求[再次核对](evidence/rc2-ai-repeat.json) 命中 OB-M02。默认演示库当日 A 区 1/3 为 33.33%，和问答相同。两个故障率来自不同库，不能混算。单次返回无法证明检索准确率 |
| 浏览器 | [RC2 双视口](evidence/rc2-viewport.json) 共 56 个岗位、路由和宽度组合。另测 [键盘审批](evidence/rc2-keyboard.json)，Esc 关闭后回到触发控件，再次回车提交成功。焦点验证限于浏览器页面。实际读屏、手机相机及软键盘待测 |
| 重启与投递 | [应用重启](evidence/rc2-restart.json) 前后比较 4 个任务、90 张工单、127 条事件、6 个库存余额行和 10 条流水。故意使自报工单无其他可接手主管，失败未留下工单。重启后恢复两种模拟目标，STOCK-11 与 MSG-145 分别收到唯一回执，再试未增加业务记录 |
| 安装与恢复 | RC2 在本地空卷完成六个合成账号的非演示 HTTPS 登录、三类导入、出库、返修与验收。独立副本升级后，隔离恢复 37 张表 142 行用时 25.27 秒。详见 [D06](D06-linux.md)、[D10](D10-recovery.md)、[D12](D12-cutover.md)。云端第二台 Ubuntu 从归档加载镜像，安装时禁止拉取镜像，但下载归档和准备 Python 依赖时能联网 |

### RC3、RC4 补测与交付件

RC3 重跑了[工单与仓储](evidence/rc3-smoke.json)、[模板](evidence/rc3-import.json)、[企业规则](evidence/rc3-enterprise.json)、[监测](evidence/rc3-monitor.json)和[岗位操作](evidence/rc3-desk.json)。浏览器在岗位切换时[遇到一次 401](evidence/rc3-viewport-first.json)，改为校验实际岗位后[复跑 56 个组合](evidence/rc3-viewport.json)。[独立复装](D06-rc3.md)只核对到 13 条待发送事件，异步投递另在 RC4 实测。

| 项目 | 样本与结果 |
| --- | --- |
| 触控与可读性 | [360 像素宽度](evidence/rc3-access.json) 七个控件至少 44×44。错误表 640 像素，容器 578，独立滚动 62，页面溢出 0。首次脚本把透明底当黑色，基线正文比值作废。按实际底色复算正文 14.10、主按钮 6.17、焦点与白底 4.04。未覆盖所有控件和主题 |
| 六类采样 | [真实等待](evidence/rc3-live-signals.json) 使用六个新测点、每个八次历史及当前模拟读数。每类持续越限仅一条告警，第三次正常恢复。停止发送 121 秒后均显示断报。两次登录分别核对大屏和详情，未使用真机。另测[跨 JVM 重启与超时](evidence/rc3-sensors.txt) |
| RC4 库存 | [MySQL 演练](evidence/rc4-smoke.json) 同一领料单并发 8 次，使用 5 个操作标识，仅扣 1 次，凭证 CK-3FE48FD1EFE04E7DAFDDD7573D0A4C7A，余额 2。另见[并发、计价和回执](evidence/rc3-materials.txt) |
| 回归 | [Excel](evidence/rc4-import_smoke.json)、[企业规则](evidence/rc4-enterprise_smoke.json)、[监测](evidence/rc4-monitor_smoke.json)通过。[园区切换](evidence/rc4-inbox_scope.json)后旧通知、重放和审批均为 403，旧会话 401。首次[连接失败](evidence/rc4-before-start.json)发生在数据库迁移期间，执行检查数为 0，等待健康检查通过后重跑 |
| 界面 | [RC4 七岗 56 个组合](evidence/rc4-viewport.json)无脚本捕获的 HTTP、页面和整页溢出错误。[专项操作](evidence/rc4-desk.json)包含错码、手输、取消、仓储切岗、跨园区及读数失败后的过期标记 |
| 部署 | [RC3 失败保护](evidence/rc3-preflight.txt)包含端口冲突、镜像缺失与旧库缺价。RC4 [六岗 HTTPS 与回执](D06-rc4.md)记录待发 13 条，2 条确认、11 条已办失效、0 条失败。[审计修订前复装](D06-clean.md)另列 |

RC4 首次打包运行 [58 项](evidence/rc4-tests.txt)，随后补入仓储和审批专项，[完整执行 70 项](evidence/rc4-all-tests.txt)。本地 HTTP 和视口回归使用该次开发包。本阶段洁净构建从同一应用源码在空目录重新编译，BOOT-INF 下保留的 203 份文件与开发包逐项同摘要，包括 47 个应用类和 7 份 SQL。差异为开发目录多出的 63 个过往构建静态资源。交付件仅保留 10 个 JS，另执行完整的 70 项测试。分阶段运行的次数不累加。

### 交付构建 846f77d 的最终复测

审计过滤器提前记录请求号，覆盖注销后提交被拒的场景。相较 2be4423 的洁净构建，BOOT-INF 下的 203 份文件仅 SecurityConfig.class 有变动。[RC4 录像](evidence/demo-rc4.mp4)在该次审计调整前录制，前端文件相同。视频展示的工单与 HTTP 检查和安装验收来自不同数据库。

| 复核目标 | 实际观察 |
| --- | --- |
| 工单与仓库 | [MySQL HTTP 演练](evidence/rc4-final-smoke.json)中 8 个请求、5 个操作标识仅扣一次，凭证 CK-1187F18A9F3F4D56BCDE9636B9C3F06D，剩 2 件。[三类导入与导出](evidence/rc4-final-import_smoke.json)核对重试、重复拒绝和库存 |
| 权限与审计 | [双标签页](evidence/rc4-final-two_tabs.json)登出后重交审批返回 403，按响应请求号查到匿名审计，旧单未改变。随后正常审批一次，旧通知打开已办单，重复审批拒绝。[停用账号](evidence/rc4-final-acceptance_trace.json)旧会话 401，日志不含审批备注。[旧园区消息](evidence/rc4-final-inbox_scope.json)重放与新写均被拒 |
| 设备与监测 | [企业规则](evidence/rc4-final-enterprise_smoke.json)生成的保养设备在[补测](evidence/rc4-final-lifecycle.json)完成保养、维修与报废，三个新业务均返回 409。原单链接仍可打开。[监测回放](evidence/rc4-final-monitor_smoke.json)仅生成一个告警，停止采样后[地图和监测详情](evidence/rc4-final-asset-ui.json)均显示断报及 01:50:33 的 25.8 ℃ 读数。首次页面脚本匹配多个台账链接，按可见链接角色定位后重测通过 |
| 浏览器与助手 | 首次视口复跑因环境中断没有结果，恢复后[56 个组合](evidence/rc4-final-viewport.json)无捕获错误。[操作记录](evidence/rc4-final-desk.json)含手输、误码、取消和园区切换。演示实例[本地模型预加载后](evidence/rc4-final-ai.json)命中 OB-M02 第 3 节。隔离库关模型时同义提问均引用 OB-M01 第 2 节，未知问题仅请求补充资料 |
| 安装和重启 | [独立非演示部署](D06-final.md)从初始化中断处继续，六岗验收后重启应用并再次对账。两张模拟回执与原库存不变。[双 Ubuntu 运行任务](https://github.com/yq6666-66/OpsBridge/actions/runs/51572577288)使用单独重建的镜像，准备阶段可联网，与本机交付归档分开核查 |

## 3　性能抽样

### RC4 审计修订版

[实测原始数据](evidence/rc4-final-bench.json)来自 Windows 隔离演示库，JVM 上限 512 MiB。先完成业务、权限、双标签页和资产履历演练。此时巡检员可见 10 台设备、19 张工单。按下方相同的计时方法，每个组合 24 次，共 216 次，非预期结果 0。预检预期返回重复编码，未测批量正常入账。下表单位为毫秒。

| 操作 | 1 并发 P95 | 2 并发 P95 | 4 并发 P95 |
| --- | ---: | ---: | ---: |
| 工作区 | 45.39 | 36.70 | 35.15 |
| 设备预检 | 177.09 | 109.08 | 137.42 |
| 新建报修 | 46.37 | 60.70 | 106.47 |

样本量、机器负载和初始工单数量不支持推算生产容量或断言相对历史版的性能提升。

### RC2 历史基线

在 RC2 的独立演示库，巡检员可见 10 台设备、14 张初始工单。单机进程以 -Xmx420m 启动。按 1、2、4 并发顺序，每个组合 24 次请求。复用已登录会话，不计登录。HTTP 客户端测量从发出请求到解析响应，P95 取升序第 23 项。每批预检使用同一份一行设备样例，预期检测到编码重复并返回 INVALID。报修会写入 72 张新单。以下不包括批量成功入账性能。

| 请求 | 并发 | 请求/秒 | P95 毫秒 | 非预期结果 |
| --- | ---: | ---: | ---: | ---: |
| 工作区 | 1 | 23.12 | 100.22 | 0/24 |
| 工作区 | 2 | 55.87 | 43.80 | 0/24 |
| 工作区 | 4 | 117.76 | 38.22 | 0/24 |
| 设备预检 | 1 | 12.45 | 105.29 | 0/24 |
| 设备预检 | 2 | 18.06 | 154.33 | 0/24 |
| 设备预检 | 4 | 18.33 | 345.32 | 0/24 |
| 新建报修 | 1 | 7.60 | 318.79 | 0/24 |
| 新建报修 | 2 | 16.16 | 218.15 | 0/24 |
| 新建报修 | 4 | 14.37 | 458.87 | 0/24 |

[原始样本](evidence/rc2-bench.json) 共 216 次，非预期结果 0。[Java 进程采样](evidence/rc2-resources.json) 共 33 次，最大工作集 312.8 MiB，累计 CPU 时间增加约 8.80 秒。未计入数据库、缓存和浏览器。[RC1 对照](evidence/rc1-bench.json) 的四并发预检 P95 达到 12,544.05 毫秒，当时同机有镜像和数据库操作，两次机器负载不同，不能把差值归因为代码优化。建议以下一轮同配置、独占机器、固定初始库连续三批作为复测目标，分别检查工作区 200 毫秒、预检 1 秒、报修 800 毫秒的 P95 参考线，现场 SLA 由接收方按业务量另定。

## 4　复演与限制

在全新、允许写入的本地演示库启用 OPS_DEMO 和 OPS_SEED。使用空白 T-01，关闭 MQTT。依次执行下列脚本，端口替换为专用测试实例。测试会停用演示账号、变更园区、写入库存和工单，严禁在用户工作库执行。

```bash
python -m pip install requests playwright
python -m playwright install chromium
python scripts/smoke.py --port 18107 --isolated
python scripts/import_smoke.py --port 18107 --isolated
python scripts/enterprise_smoke.py --port 18107 --isolated
python scripts/monitor_smoke.py --port 18107 --isolated
python scripts/inbox_scope.py --port 18107 --isolated
python scripts/acceptance_trace.py --port 18107 --isolated
python scripts/two_tabs.py --port 18107 --isolated
python scripts/usability_checks.py --port 18107 --isolated --out runtime/access
python scripts/desk_review.py --port 18107 --out runtime/desk
python scripts/viewport.py --port 18107 --out runtime/screens
```

复演 T19 时在专用库另运行 `python scripts/signal_review.py --port 18107 --isolated`，等待至少 121 秒。需要复核性能时，在独立副本按前四个脚本准备数据，再运行 scripts/benchmark.py。切勿复用已执行过性能写入的初始库。重启测试分两次执行 scripts/restart_review.py，使用同一检查点文件，先 before 再重启应用服务后 after。检查点包含业务记录，须单独保管。现场签收、手机扫码、彻底断网、真实接口和真实用户反馈不能从本批推导。问题与复测见 [D11](D11-iterations.md)。
