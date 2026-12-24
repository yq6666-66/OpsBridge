# V3.0 候选版桌面与移动端复测

2026-12-24 使用 [D08 候选构建](D08-v3.md) 和独立 MySQL 演示库，在 Windows 本机 18141 端口运行 Playwright Chromium 151.0.7922.34。JAR 的 SHA-256 为 `631f9d832335e0b9a756cc2e5d7f8be7daaa13d3734f3c81822ecd0f7ee46ca4`。全部数据来自模拟账号和测试交易。

7 个岗位共检查 28 个岗位与页面组合，分别在 1440×900 和 360×800 视口加载，共 56 次。脚本未发现空白主区域、意外禁用入口、服务不可用提示、页面脚本异常或 HTTP 错误响应。各次页面横向溢出均为 0 像素。详见[逐项记录](evidence/v3-ui-viewport.json)，每行依次为岗位、路由、视口宽度和页面横向溢出量。

## 业务与异常结果

| 验收分支 | 实测结果 | 证据 |
| --- | --- | --- |
| T04-02 巡检错码 | 无相机授权时提示手输。对 P-01 输入 EAST-01 被拦截，改回 P-01 后取消仍可执行。同园错码另测，输入台账可见的 P-02 同样被拒，取消并刷新后 P-01 仍在待办中 | [操作记录](evidence/v3-ui-desk.json) · [同园错码](evidence/v3-ui-samepark.json) |
| T05-06、T05-08 键盘审批 | 1280×800 下按 20 次 Tab 到审核按钮，回车打开，按 Esc 后焦点回到触发按钮。重新打开后按 2 次 Tab 到提交，回车后状态为待派单。切到 640×480，标题仍含完整工单号，页面横向溢出为 0 | [键盘操作](evidence/v3-ui-keyboard.json) |
| T05-07、T08-05 触控与对比度 | 360 像素宽度下，巡检弹窗 7 个可见控件的宽和高均至少 44 像素。正文与背景对比度为 14.10，主按钮文字与底色为 6.17。追加测试按 Tab 读得焦点外框为 3 像素、颜色为 RGB(57,126,220)，与白底对比度为 4.04 | [控件尺寸和配色](evidence/v3-ui-usability.json) · [焦点样本](evidence/v3-ui-samepark.json) |
| T07-06 导入错误表 | 设备、备件、期初模板各提交 1 行，重复导入各拒绝 1 行。640×480 CSS 像素、设备像素比 2 时，错误表可视宽 578，内容宽 640，表内可横滚 62 像素，页面横向溢出为 0 | [样本准备](evidence/v3-ui-import_smoke.json) · [错误表](evidence/v3-ui-usability.json) |
| T16-01、T16-03 分类与双标签页 | 旧单保留停用分类，新单不再显示该选项，强制提交被拒。一个标签页注销后，另一页审批返回 403，按请求号查到对应审计记录。重新授权审批后重复提交返回 409。旧通知标记已办结，打开后为待派单，无审批按钮，审核通过事件和当前待办各 1 条 | [双标签页](evidence/v3-ui-tabs.json) |
| T19-07 大屏刷新失败 | 在浏览器拦截监测指标请求，首次失败显示暂无可验证的数据。恢复并刷新成功后再拦截，页面提示上次数据已过期，保留最后成功时间 | [请求失败与恢复](evidence/v3-ui-desk.json) |
| T22-01、T22-03、T22-04 定位与园区隔离 | P-01 任务定位到 Q-01。P-02 显示未定位，无选中测点，可返回设备台账。巡检员直达 EAST-01 时无权查看且未见设备名称。主管切换东园后台账出现 EAST-01，不含 P-01，再切回默认园区 | [定位与越权](evidence/v3-ui-usability.json) · [切换园区](evidence/v3-ui-desk.json) |

## 复测方法

1. 使用同一构建和新建的专用演示库，开启演示账号与样本，关闭定时任务和生成模型。以下命令会写入测试数据，仅用于独立测试实例。先准备重复导入样本，园区切换放在其他脚本结束后执行，以免影响会话。

```powershell
python -X utf8 scripts/import_smoke.py --port 18141 --isolated
python -X utf8 scripts/keyboard_review.py --port 18141 --isolated --out runtime/ui-repeat/keyboard
python -X utf8 scripts/two_tabs.py --port 18141 --isolated
python -X utf8 scripts/viewport.py --port 18141 --out runtime/ui-repeat/viewport
python -X utf8 scripts/usability_checks.py --port 18141 --isolated --out runtime/ui-repeat/usability
python -X utf8 scripts/desk_review.py --port 18141 --out runtime/ui-repeat/desk
```

2. 追加同园错码检查时，在 360×800 视口切换到巡检员，确认设备台账内同时有 P-01、P-02。从待办打开 P-01 的执行巡检窗口，填入 P-02 和巡检说明，提交后核对提示“设备编码与巡检任务不符，请重新核对。”取消并刷新，确认原任务仍可执行。按一次 Tab，读取当前焦点元素的计算样式 `outline`。
3. 归档时截短演示单号、停用分类随机后缀和请求号。时间戳为 UTC，操作记录的毫秒值从首页加载完成起累计，仅用于还原自动化操作顺序。

## 验收边界

56 次观察涵盖 7 个岗位的选定页面，不能推算[完整清单](D08-coverage.md)中 35 组页面的岗位签收率。移动端使用浏览器视口模拟，尚需验证真机摄像头、软键盘、读屏、系统放大 200%、其他浏览器与现场网络中断。对比度仅抽查指定颜色。真人培训、体验反馈和复测签认仍待现场补充。
