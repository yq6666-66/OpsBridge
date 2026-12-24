# D08　监测、重启与设备履历专项

2026-12-24 在本机回环地址 18140、新建隔离库 `opsbridge_v3signal40` 完成。正文采用北京时间，JSON 中的 Z 表示 UTC。四次顺序启动原候选 `runtime/v3rc.jar`，SHA-256 为 `631f9d832335e0b9a756cc2e5d7f8be7daaa13d3734f3c81822ecd0f7ee46ca4`。第五次用修订包 `runtime/v3b.jar` 在原库单独复核日期缺陷。两次构建的结果分别列出。

使用 MySQL、演示账号、合成采样、HTTP 和 Playwright Chromium。未连接实体传感器、MQTT 网关、企业微信或 ERP。重启仅指应用进程重启。浏览器双尺寸检查没有使用实体手机，操作由开发人员自动化执行，不能代替独立用户签收。

## 监测与断报

| 编号 | 实测结果 | 记录 |
| --- | --- | --- |
| T19-01 至 06 | 流量、水温、溶解氧、压差、水位、电流各 8 次采样。每种先给 1 个正常值，再给 4 个越限值和 3 个正常值。每个点只触发一次告警，第三次正常后恢复。历史值超时仍标记断报 | [48 次历史采样](evidence/v3-final-sensor-matrix.json) |
| T19-01 至 06 | 另建 6 个点重复 48 次采样，主管大屏 1920×1080 与巡检员详情 360×800 分别核对告警、正常和断报。停发后实际等待 121 秒 | [双端读数与状态](evidence/v3-final-signal-review.json) |
| T19-07 | Chromium 拦截指标请求。首次失败显示无可验证数据，成功后刷新失败保留旧时间并提示过期，再次成功后恢复 | [模拟请求中断](evidence/v3-final-signal-network.json) |
| T03-01、04 | T-01 水温 26.2、26.4 ℃ 后重启，连续计数仍为 2。原样重传不累加，26.5 ℃ 产生告警 13。L-01 水位 100、99、98、97 cm，后三次触发低位告警 14 | [重启和水位序列](evidence/v3-final-sensor-restart.json) |
| T03-03 | 迟到值 25.2 ℃ 仅进入历史。20:11:28 至 20:12:17 为断报区间，曲线保留缺口。恢复采样后 25.8、25.7 ℃ 只有两次正常，告警仍在 | [迟到值](evidence/v3-final-late-curve.png)、[采样及缺口](evidence/v3-final-signal-gap.json)、[恢复采样后的曲线](evidence/v3-final-signal-gap.png) |
| T22-02 | 地图点 T-01 与恒温机组 T-02 详情均显示断报，保留 20:09:28 的 26.5 ℃。地图仍列出告警 13，跳转到同一设备 | [地图和详情对照](evidence/v3-final-signal-map.json) |

## 回滚和模拟重试

T11-03、T21-01 的[重启记录](evidence/v3-final-restart.json)对照 3 项任务、7 张工单、7 条工作区事件、4 条库存和 6 行流水。失败报修未留下业务记录，重启后快照一致。两次触发模拟投递时，`STOCK-6` 和 `MSG-10` 各自返回同一个回执。现场断电、外部平台去重和真实网络重连另需实测。

T16-04 先停用第二位主管，主管自报时无其他审核人，接口返回 409，随后恢复账号。拒绝前、拒绝后与应用重启后的 21 条收件箱记录按主键排序，对照全部 10 列。三组逐行摘要一致。[核验记录](evidence/v3-final-inbox-restart.json)仅保留字段名和摘要。

## 设备全生命周期

T12-01 至 04 使用同一设备。登记并启用后安排 30 日保养，再停用设备。停用期执行调度没有工单。恢复启用后连续调度两次，2026-12-24 当期仅生成保养单 11，下一期为 2027-01-23。主管 `chief` 的审核提醒 23 创建于 20:14:31，工单号匹配。未结单时报废返回 409。保养与故障两单分别经过审核、派单、接单、维修、完工、验收后才报废。报废后新建计划、派巡检和报修均返回 409。再执行调度仍只有原两单，保留 6 条履历。Chromium 从设备档案分别打开原单 11 和 12，单号相符，状态均为已验收。详见[履历与拒绝记录](evidence/v3-final-lifecycle.json)和[档案回查](evidence/v3-final-lifecycle-ui.json)。

T12-05 选用东园 B 区空样本。无设备时故障率为空。新增唯一设备并生成唯一保养单 13，审核前和验收后均为 1 台设备、0 台故障、0 张新增故障单，故障率为 0%。[验收后复核](evidence/v3-final-lifecycle-east.json)同时记录主园审核提醒的收件人和时间。

## 日期回填缺陷与复测

原候选在 P-02 保存入账日 2026-01-01 和保修截止日 2027-01-01。接口返回前一天 16 时 UTC 时间戳，浏览器两个日期框均为空。[原始记录](evidence/v3-final-asset-dates.json)的 `ok` 仅表示采集完成，业务判定 `datesCorrect=false`。修订版将启用、下次保养、入账和保修四项日历日期按年月日原值输出，保留实际事件时间戳。

`runtime/v3b.jar` 的 SHA-256 为 `0f2d9669fbd607ac5808138659b0cd5ceead0946b3481d598a832852626f2c83`。原库原设备不重新写入，检查 API 和 Chromium 两个输入框均还原原始日期。[修订版复核](evidence/v3-final-asset-dates-v3b.json)的 `datesCorrect=true`。本节之外的原候选结果没有改写为修订版重测。

## 复现条件

在专用测试库使用 `OPS_DEMO=true`、`OPS_SEED=true`，外部连接保持关闭。以下为仓库内可直接运行的三组脚本。其余场景按上文的角色、样本和次序核对。脚本会写入数据，检查点必须选用仓库外未使用的私有路径。

~~~bash
python -X utf8 scripts/sensor_matrix.py --port 18140 --isolated
python -X utf8 scripts/signal_review.py --port 18140 --isolated
python -X utf8 scripts/restart_review.py --port 18140 --isolated before "$CHECKPOINT"
~~~

首次运行 `before` 时新库没有历史投递事件，脚本对空序列取最大值而停止。先使用仓管账号在 A01 为 SP-004 正常入库 1 件，单价 38 元，建立基线后重新执行成功。重启同一专用库，再运行下列命令。

~~~bash
python -X utf8 scripts/restart_review.py --port 18140 --isolated after "$CHECKPOINT"
~~~

首次执行 `after` 时关闭了后台任务，事件仍待发送。确认两个目标只使用内部模拟模式后，以 `OPS_JOBS=true` 再启动应用，继续使用同一检查点通过核验。收件箱复测时再次关闭后台任务。测试结束后停止专用应用进程，保留测试库，不提交本地检查点。
