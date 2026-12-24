# D04　数据库设计与接口映射

系统使用 MySQL。精确列长、索引、默认值和外键以交付 JAR 内的 [Flyway 脚本](../server/src/main/resources/db/migration) 为准。enterprise-rc1 含 V1 至 V6 的 36 张业务表，另有 flyway_schema_history 记录已执行版本。V6 增加 bridge_outbox.last_error 和 device(lifecycle,next_due) 查询索引，业务表总数不变。后续增量脚本须连同对应 JAR 一起核对。试装版本与升级数据见 [D12](D12-cutover.md)。

## 1　实体关系

图中为主要业务关联。员工、历史分类、单据编号与消息业务键等部分关联由应用维护，不能据图推断每一条都存在物理外键。

```mermaid
erDiagram
    STAFF ||--o{ INSPECTION_TASK : assigned
    DEVICE ||--o{ INSPECTION_TASK : inspected
    INSPECTION_TASK o|--o| WORK_ORDER : reports
    DEVICE ||--o{ WORK_ORDER : requires
    WORK_ORDER ||--o{ ORDER_EVENT : timeline
    WORK_ORDER ||--o{ PICKING : requests
    PICKING ||--|{ PICKING_ITEM : items
    PART ||--o{ PICKING_ITEM : references
    PART ||--o{ STOCK : bins
    PART ||--o{ STOCK_BOOK : valuations
    WORK_ORDER o|--o{ STOCK_MOVEMENT : charged
    STOCK_MOVEMENT ||--o{ STOCK_RETURN : returns
    WORK_ORDER ||--o| LABOR_ENTRY : labor
    DEVICE ||--o{ MONITOR_POINT : owns
    MONITOR_POINT ||--|{ MONITOR_RULE : revisions
    MONITOR_RULE ||--o{ MONITOR_READING : applies
    MONITOR_RULE ||--o{ MONITOR_ALARM : triggers
    WORK_ORDER o|--o{ MONITOR_ALARM : linked
    IMPORT_BATCH ||--o{ IMPORT_ERROR : fails
    BRIDGE_OUTBOX ||--o| SIMULATED_RECEIPT : acknowledgement
```

## 2　关键字段字典

| 领域与表 | 业务键、字段与约束 |
| --- | --- |
| staff、category | username 为账号主键。password_hash 存密码哈希，enabled、must_change 和 auth_version 控制可用性与会话。department 和 role_code 分别为部门与岗位。site_code、extra_site、area_scope、warehouse_scope、price_access、import_until 控制附加范围。分类以 name 作主键 |
| device、part | code 各自在本表内唯一。设备使用 site_code、area、status、lifecycle、enabled_on 区分所在地、使用状态、生命周期和启用日期。next_due、cycle_days 用于保养。备件记录 name、category、spec、unit |
| inspection_task、work_order | 巡检任务按 device_code、period 唯一。工单内部主键 id，对外 no 唯一，可选 task_id 唯一。order_type 区分 FAULT 和 MAINT。reporter、assignee、first_reviewer、review_round、priority、estimate、policy_limit 保留分工与审批条件。version 递增 |
| order_event、maintenance_run、sla_signal | order_event 以 order_id 关联操作人、动作、说明和时间。maintenance_run 以设备和计划日唯一识别保养发生记录。sla_signal 以工单和提醒阶段去重，保存接收人 |
| picking、picking_item、issue_attempt | 一张申请关联一张工单，出库后 issue_no 唯一。明细以 picking_id、part_code、bin 为主键，qty 大于零。issue_attempt 以 actor 和 op_key 标识出库尝试，记录请求号和办理状态 |
| stock、stock_ledger | WH01 实物数量以 part_code 和 bin 为主键，qty 非负，threshold 为下限。主仓流水以 voucher、part_code、bin 去重，delta 为有符号变动，历史 price 可空，迁移前核实缺价 |
| stock_aux_bin、stock_book、stock_movement | WH02 库位分开存放。账簿按 warehouse 与 part_code 汇总结余数量和金额，金额为 decimal(30,2)。明细按仓库、凭证、料号与库位唯一，可关联工单和供应商。详见 [库存专项](D04-stock.md) |
| stock_supplier、stock_return、stock_take、labor_entry | 供应商名称与料号组合唯一，报价及交期独立维护。退料按 issue_line_id 指向原出库行。盘点保留 expected 与 actual、状态、复核人和凭证。工时按 order_id 唯一，hours、rate、reviewer 记录数量、费率与核定人 |
| inbox、operation_log、audit_log、config_revision | inbox 以 username、done 查询待办，seen 表示已读。operation_log 按 actor、op_key 唯一，保存 signature、route、result_text 及 request_id。audit_log 记录请求和响应状态。config_revision 保留配置对象、前后值、变更人与时刻 |
| bridge_outbox、simulated_receipt、connector_mode | 目标 target 与 event_key 联合去重。事件保存 payload、state、tries 与 receipt。模拟接收方按同一业务键保存回执，connector_mode 控制测试情形。V6 增补 last_error 字段 |
| import_gate、import_batch、import_error | 每个模板类型对应一行并发锁。batch_id 唯一，operator_name 隔离操作员，content 为 MEDIUMBLOB 原件，file_digest 为 64 字符 SHA-256。version、status、row_count、error_count、voucher_no 跟踪预检入账。错误表记录页、行、列、原值及说明 |
| monitor_point、monitor_rule | 测点 code 关联设备。坐标 0 至 100，last_cycle 与 active_id 跟踪应用进度和活动告警。规则以 point_code 和 revision 唯一，starts 为起效周期，min_value 小于 max_value，连续次数 1 至 60 |
| monitor_reading、monitor_alarm、monitor_gap | 读数以 point_code 和 message_id 去重，sampled_ms、received_ms 为毫秒，amount 为 decimal(18,5)，applied 表示参与判断。告警记录规则版本、峰值、恢复、确认、核查和关联工单号。断报按测点与起始毫秒标识。详见 [监测专项](D04-monitor.md) |

## 3　接口及写入边界

路径统一加 /api/v1。登录态与业务授权由服务端校验。工单状态、库存数量、费用和权限均须从持久化记录重查，客户端提交的展示值不能替代复核依据。

| 接口族 | 数据与事务 |
| --- | --- |
| /session、/users、/password、/enterprise/scope、/enterprise/switch | 员工和配置记录。账号停用、授权切换及改密更新授权版本 |
| /enterprise/assets、/inspection-tasks、/work-orders、/inbox | 锁定目标设备、任务或工单，核对版本和轮次，同一业务动作内保存结果、事件及待办。外部投递结果单独办理 |
| /pickings、/pickings/{id}/issue-result、/receipts | 校验岗位和仓库、锁定相应物料并校验可用量。以出库凭证、请求号和库存流水复核结果 |
| /materials、/material-returns、/stocktakes、/transfers、/suppliers、/labor-entries、/work-orders/{id}/cost | 处理分仓余额、调拨双边流水、退料核收、盘点、工时与成本。按 warehouse、part_code 和业务单据核对 |
| /imports/templates/{type}、/imports/preview、/imports/{id}/commit、/imports/{id}/export | 每次预检或确认锁定对应模板行。确认按批次重验原件和数据。业务数据与凭证一起提交，重复确认已入账批次只返回原结果 |
| /monitor、/monitor/points、/monitor/{point}/rules、/monitor/alarms/{id}、/reports/operations | 同测点按行锁串行更新。读数和规则版本保留。告警可关联实际故障设备的工单。报表按当前权限和日期聚合 |
| /assistant | 使用受限手册、已验收案例或授权报表作为依据。模型可选，接口不直接创建工单或过账。知识内容和模型依赖须随发布资料另行核对 |

## 4　迁移与核对

V7 的 [人工补发增量](../server/src/main/resources/db/migration/V7__operator_replay.sql) 在原表增加字段和索引，适用于 RC2 及后续含此迁移的构建。V6 快照恢复后应先核对原记录，待迁移完成再检查新增字段。

| 字段或接口 | 约束与用途 |
| --- | --- |
| bridge_outbox.failures | 非空整数，迁移时从 0 开始。与累计尝试次数 tries 分开。人工补发将 failures 清零，保留 target 和 event_key |
| config_revision.request_id | 可空字符串，最长 40 字符。旧配置记录允许为空。changes_request 和 audit_request 两个索引支持按请求号分别查询配置变更及审计 |
| POST /api/v1/enterprise/retry | 管理员按事件 id 将待人工补发改为待发送，并在同一事务登记配置变化。其他状态拒绝 |
| GET /api/v1/enterprise/diagnostics/{id} | 管理员按请求号检索 audit 和 changes。并非所有请求都产生配置变更 |

V1 建立核心工单和主仓，V2 引入导入批次。V3 向原员工和设备补充 MAIN、区域、仓库与审批设置，原主管与仓管员获得两仓范围，原仓管员获得价格权限。升级后须逐人复核，按职责收窄权限。V4 建立双仓、工时和成本表，历史主仓数据由应用按流水重建账簿。V5 加入监测与告警，V6 增补投递错误记录和查询索引。升级中不得改写已执行的迁移文件。任何版本失败均在副本定位，保留旧库。

在获准的只读连接上执行以下检查。第一个查询按顺序核对发布清单，第二个结果应为 0。最后一个查询用于核对已建立账簿的差异，返回行时逐笔复算。导入后还未触发建账的物料须另行按库位、主仓流水和权限触发条件复核。

```sql
SELECT version, description, success
FROM flyway_schema_history ORDER BY installed_rank;

SELECT COUNT(*) AS damaged_originals
FROM import_batch WHERE NOT (SHA2(content, 256) <=> file_digest);

SELECT b.warehouse, b.part_code, b.qty, b.amount,
       COALESCE(SUM(m.delta), 0) AS posted_qty,
       COALESCE(SUM(m.amount), 0) AS posted_amount
FROM stock_book b LEFT JOIN stock_movement m
  ON b.warehouse = m.warehouse AND b.part_code = m.part_code
GROUP BY b.warehouse, b.part_code, b.qty, b.amount
HAVING b.qty <> posted_qty OR b.amount <> posted_amount;
```

员工资料、业务单据、导入原件和错误原值都可能含敏感信息。按岗位及现场保留制度控制可见范围、备份和销毁。禁止将真实数据转储提交到代码仓库。
