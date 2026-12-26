# Dayflow

Flutter 原生 Android 应用。Hermes 编排任务，手表执行任务、专注计时，按需开启夜间睡眠监测和晨起恢复分析。手机编辑作为备用入口。手表、手机与 Hermes 直连同一个自托管 MySQL 数据库。

本项目以源码形式个人自托管：需要自建 MySQL、填入自己的连接配置后自行编译安装，公开仓库不提供可直接安装的 APK。手表、手机和运行 Hermes 的机器直连同一个数据库。

每轮迭代的改进、修复和验证见 [更新记录](CHANGELOG.md)；公开版本与源码附件见 [GitHub Releases](https://github.com/xiaoj655/dayflow/releases)。

## 目录

- [功能](#功能)
- [手表界面](#手表界面)
- [部署与兼容性](#部署与兼容性)
- [开发与验证](#开发与验证)
- [导出公开源码](#导出公开源码)
- [许可证](#许可证)

## 功能

### 任务与日期

- 首页默认今日任务，左滑下一天、右滑前一天，可连续快速查看明天、后天；日期入口保留日历选择。手表使用按周排列的日历，附近日期点选即打开，支持滑动和表冠浏览，手机使用日历选择。已完成任务默认收起，点完成数量展开、恢复待办；完成提示仍可直接撤销，恢复后回到原排列顺序。
- 其他日期未完成的任务可手动“加入今天”，保留原日期记录与重复规则；今天已有同一任务时去重，不重置完成状态。Hermes skill 的 `carry --id` 支持同样操作。
- 任务字段：标题、内容、可选技巧/教程，以及任务价值、最低目标、完成标准、启动动作、预估分钟数。支持单次、每天、指定星期重复；新增信息可留空，预估时长不覆盖番茄钟的记忆时长。
- 复杂任务可让 Hermes 拆成少量执行步骤，手表详情和任务要点支持勾选、撤销；专注设置显示当前一步，计时中可直接勾选并接着做下一步，计时继续。步骤全部完成后，整项任务仍由你确认完成。进度离线保存后同步，工作跨日保留，生活重复任务每天独立；手动“加入今天”在新建记录时复制来源进度，今天已有记录则保留自己的进度。
- 定时任务主动提醒、稍后再做及今天跳过暂不实现。

### 工作与生活空间

- 工作和生活空间分别展示任务，编辑任务可调整归属；旧数据默认属于生活。工作首页为本周任务池：待推进、等待中、本周已完成。未完成任务跨周保留，完成记录可独立查看；顶部胶囊左生活、右工作，下方显示日期或本周范围，生活继续按天安排。
- 首页的深灰进度胶囊显示已完成数字与进度条，生活按所选日期统计，工作按本周任务池统计（含等待中与跨周未完成任务，不含往周完成项）。
- 任务卡片左侧可完成或撤销，右侧显示已完整结束的番茄钟次数；每次有效专注计一个，休息和提前结束不计入。生活按当天任务记录统计，工作随同一任务跨周累计，离线完成也会保留次数。

### 睡眠监测

- 小米手表 6 为当前适配目标。在生活列表底部进入「睡眠」，首次开启时按提示授予通知、心率权限。默认按上海时间 23:00–次日 12:00 监测，开始和最晚结束时间可通过表冠调整。关闭开关或点击通知中的「关闭监测」可停止。
- 夜间由 Android 前台服务记录动作、心率及可用的佩戴信号。后台启动受限时使用静默常驻通知，白天停止采集。系统回收常驻服务或重启后，可能需要重新打开 Dayflow。原始样本在手表私有目录保留 7 天，按 30 秒保存特征。
- 开始监测时立即测量心率，此后每隔 60 秒启动一次。每轮收到第一条有效的新读数就停止心率监听，最长等待 15 秒。系统延迟时不补测错过的轮次。为避免持续启用光学传感器，新记录不再采集逐搏信号，已有的实验性 RMSSD 仍可查看。
- 「采集诊断」区分发现传感器与实际监听，展示覆盖率、最长断档、延迟和起止电量。心率样本数只统计有效实测值。心率覆盖率按有可用心率的 30 秒窗口占比计算，包括沿用上次有效读数的窗口，最长沿用 90 秒。
- 用普通模式和系统睡眠模式分别熄屏测试 30 分钟，再脱离调试连接和充电器进行整夜测试。与同样设置下关闭 Dayflow 监测的夜间耗电比较，目标为额外耗电不超过 10 个百分点。小米手表 6 的整夜采集效果和功耗仍待实测。
- 手表本地估计入睡、晨醒、睡眠与夜间清醒时长、睡眠心率。15 分钟内有至少 10 分钟睡眠才作为边界依据；06:00 以后持续清醒 30 分钟且已有至少 90 分钟主睡眠时可提前停止。离腕或缺测时段记为未知，不累加到任一时长。可在「睡眠记录」查看最近 60 次监测。
- 监测结束后，系统在联网时安排同步。以醒来的上海日期归档，Hermes 可用 `sleep --date YYYY-MM-DD` 查询。首次同步前请按[数据库升级说明](docs/setup.md#5-已有数据库升级)创建睡眠表。使用明文连接时，30 秒特征和分析结果的传输也未经加密。

### 晨起恢复与趋势

- 「睡眠分期 · 实验」仅在主睡眠区间内显示清醒、浅睡、深睡、REM 与未分期时段，点时间轴可查看对应时刻。公开数据上有夜醒、深睡漏检，不能将分期当作医疗结论。详见[训练方法、混淆矩阵与复现步骤](docs/sleep-model.md)。
- 睡眠页展示恢复等级、睡眠总时长和相对平时的变化。基线只用此前 28 天的有效主睡眠，每个醒来日取最长一条。至少 14 晚后，睡眠时长低于个人第 25 百分位、睡眠心率或夜醒时长高于第 75 百分位各记一项。零项显示「恢复平稳」，一项「留意恢复」，两项及以上「恢复偏低」。分期和逐搏指标均不影响评级。可以点「感觉与估计不符」或撤销，反馈仅用于复盘。
- 手表可查看近 7 天或 28 天的睡眠趋势。Hermes 用 `recovery --date YYYY-MM-DD` 查看晨起评估，用 `sleep-trends --start YYYY-MM-DD --end YYYY-MM-DD` 查看趋势。至少 7 天有睡眠与专注配对记录且指标存在变化时，才计算睡眠时长、入睡时间与醒后当天专注时长的秩相关。专注记录不能直接衡量主观精力，相关性也不能证明因果。

### 工作提醒

- 工作空间内手动开启工作提醒，喝水和远眺提醒间隔可配置（默认 60 / 30 分钟，也可关闭），默认 12:00–14:00、18:00–19:00 暂停、22:00 自动关闭，可在工作提醒页调整。提醒通过本地系统闹钟调度，专注期间延后，提醒卡片关闭后保留间隔。
- 工作提醒通过本周范围旁的铃铛单击开启或关闭，长按进入设置；开启提示提供设置入口，关闭提示支持撤销。提醒独立于任务专注，不计入专注时长。

### 专注

- 专注时长 5–180 分钟、每格 5 分钟，表冠与鼠标滚轮切换带平滑动画；记忆上次实际启动的时长。计时页使用带文字的暂停／继续胶囊，完整点按高度为 40／44 dp；暂停与休息时回归灰阶。支持提前结束；结束短震两次，不自动休息或完成任务。
- 首页进行中卡片突出状态与倒计时，提供 40 dp 的暂停／继续按钮，点击标题或倒计时进入完整计时页；自由专注入口放在已完成任务之前，全部任务完成后也可直接开始。
- 首页任务播放键直接进入专注设置，标题与番茄次数查看详情；任务卡给长标题留出更多宽度，有步骤时优先显示已完成步骤数。任务详情首尾仍有随内容滚动的专注按钮，任务内容按需展开。从任务进入设置时自动关联任务；通用入口保留选择功能。开始前和专注中显示任务名称，有启动动作时同步显示。
- 在专注设置与计时页点击任务标题或信息图标，可查看 Hermes 已填的启动动作、最低目标、完成标准与完整内容；返回保留时长或当前计时，启动动作也可直接展开全文。
- 专注选任务页可直接切换生活／工作，按所选生活日期或本周工作池选择待办，也可开始对应空间的自由专注；切换不改变首页空间或工作提醒。
- 专注自动开启 App 自有勿扰规则，并通过小米系统联动手机；暂停、结束或提前停止后撤销本轮开启的勿扰，休息不启用。开始前已有勿扰时不接管；专注中观察到手动接管后不再撤销。首次开始前需授予通知、闹钟、勿扰控制和小米联动所需权限。
- 完成页首屏以红色主按钮继续当前任务，灰阶按钮可休息（默认 5 分钟）或直接换任务；任务勾选支持完成与撤销，不自动完成任务。下一轮无需返回旧详情，返回任务直接回首页。
- 提前结束专注或休息后也保留收尾页，按实际计时时长显示，可直接完成任务、休息或开始下一轮。提前结束不计完整番茄钟；专注不足 3 分钟显示“未记录”，不会进入分析。

### 手表交互与视觉

- 手表采用 Wear OS 圆屏设计与 Material 控件，完整圆屏布局、普通纵向滚动、表冠滚动（2.04 倍，带轻微触感）；触摸操作优先，左边缘跟手右滑返回；列表边缘轻微缩小淡出，顶部弧形时间随滚动隐藏。
- 界面以黑白灰为主，生活／工作选中胶囊使用白底黑字；任务、进度摘要和任务要点以不同深灰层次区分，首页任务进度使用淡薄荷绿。红色集中在主要操作及运行中的专注圆环、状态，暂停与休息回归灰阶；分析时间轴局部用颜色区分记录。

### 离线与数据

- Android 使用持久化计时状态和系统精确闹钟，独立于 Flutter 页面；支持熄屏、后台及重启后恢复。需允许系统闹钟/提醒和通知权限，遵循系统勿扰设置。
- 本地缓存任务和待同步的完成状态、专注记录；联网后重放，专注记录按会话 ID 去重。

### 专注分析

- 专注时段按上海日期查看起止时间和实际时长，支持工作、生活及全部筛选，休息不计入专注总量。
- 分析页使用单行 00–24 时间轴，按真实起止时间绘制，点击或转表冠逐条选择记录，下方卡片展示实际时长。不推断暂停发生的位置。

<!-- BEGIN WATCH SCREENSHOTS -->
## 手表界面

以下图片由实际 Flutter 页面自动渲染，使用固定演示任务、时间和字体；尺寸为 480×480、density 320，非实机截图。

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/tasks.png" width="200" height="200" alt="生活任务"><br>生活任务</td>
    <td align="center"><img src="docs/screenshots/work-tasks.png" width="200" height="200" alt="工作任务"><br>工作任务</td>
    <td align="center"><img src="docs/screenshots/tasks-focusing.png" width="200" height="200" alt="首页专注中"><br>首页专注中</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/tasks-paused.png" width="200" height="200" alt="首页已暂停"><br>首页已暂停</td>
    <td align="center"><img src="docs/screenshots/tasks-resting.png" width="200" height="200" alt="首页休息中"><br>首页休息中</td>
    <td align="center"><img src="docs/screenshots/tasks-empty.png" width="200" height="200" alt="空任务"><br>空任务</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/calendar.png" width="200" height="200" alt="日期日历"><br>日期日历</td>
    <td align="center"><img src="docs/screenshots/task-detail.png" width="200" height="200" alt="任务详情"><br>任务详情</td>
    <td align="center"><img src="docs/screenshots/task-steps.png" width="200" height="200" alt="任务步骤"><br>任务步骤</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/task-editor.png" width="200" height="200" alt="任务编辑"><br>任务编辑</td>
    <td align="center"><img src="docs/screenshots/focus-setup.png" width="200" height="200" alt="关联任务专注"><br>关联任务专注</td>
    <td align="center"><img src="docs/screenshots/focus-task-brief.png" width="200" height="200" alt="专注任务要点"><br>专注任务要点</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/focus-start-action.png" width="200" height="200" alt="完整启动动作"><br>完整启动动作</td>
    <td align="center"><img src="docs/screenshots/free-focus-setup.png" width="200" height="200" alt="自由专注设置"><br>自由专注设置</td>
    <td align="center"><img src="docs/screenshots/task-picker.png" width="200" height="200" alt="选择关联任务"><br>选择关联任务</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/focus-running.png" width="200" height="200" alt="专注计时"><br>专注计时</td>
    <td align="center"><img src="docs/screenshots/focus-task-steps.png" width="200" height="200" alt="专注推进步骤"><br>专注推进步骤</td>
    <td align="center"><img src="docs/screenshots/focus-paused.png" width="200" height="200" alt="专注暂停"><br>专注暂停</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/focus-finished.png" width="200" height="200" alt="专注结束"><br>专注结束</td>
    <td align="center"><img src="docs/screenshots/focus-interrupted.png" width="200" height="200" alt="提前结束"><br>提前结束</td>
    <td align="center"><img src="docs/screenshots/focus-unrecorded.png" width="200" height="200" alt="短专注未记录"><br>短专注未记录</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/rest-running.png" width="200" height="200" alt="休息计时"><br>休息计时</td>
    <td align="center"><img src="docs/screenshots/rest-finished.png" width="200" height="200" alt="休息结束"><br>休息结束</td>
    <td align="center"><img src="docs/screenshots/analysis.png" width="200" height="200" alt="专注分析"><br>专注分析</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/analysis-empty.png" width="200" height="200" alt="空分析"><br>空分析</td>
    <td align="center"><img src="docs/screenshots/work-mode.png" width="200" height="200" alt="工作提醒已关闭"><br>工作提醒已关闭</td>
    <td align="center"><img src="docs/screenshots/work-active.png" width="200" height="200" alt="工作提醒已开启"><br>工作提醒已开启</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/work-reminders.png" width="200" height="200" alt="休息提醒设置"><br>休息提醒设置</td>
    <td align="center"><img src="docs/screenshots/work-schedule.png" width="200" height="200" alt="提醒时段设置"><br>提醒时段设置</td>
    <td align="center"><img src="docs/screenshots/reminder-interval.png" width="200" height="200" alt="提醒间隔"><br>提醒间隔</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/work-end-time.png" width="200" height="200" alt="自动关闭时间"><br>自动关闭时间</td>
    <td align="center"><img src="docs/screenshots/work-history.png" width="200" height="200" alt="工作完成记录"><br>工作完成记录</td>
    <td align="center"><img src="docs/screenshots/sleep-monitor.png" width="200" height="200" alt="睡眠监测"><br>睡眠监测</td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/sleep-night.png" width="200" height="200" alt="夜间睡眠"><br>夜间睡眠</td>
    <td align="center"><img src="docs/screenshots/sleep-stages.png" width="200" height="200" alt="实验性睡眠分期"><br>实验性睡眠分期</td>
    <td align="center"><img src="docs/screenshots/sleep-trends.png" width="200" height="200" alt="睡眠趋势"><br>睡眠趋势</td>
  </tr>
</table>

更新全部图片与此区块：

```bash
python3 scripts/capture_watch_ui.py
```

<!-- END WATCH SCREENSHOTS -->

## 部署与兼容性

对外名称为 Dayflow。内部 Flutter 包名 `life_assistant`、Android 包名 `com.example.life_assistant` 保留，已有安装和数据库无需因改名迁移。Hermes skill 使用 `skills/dayflow/`，命令为 `/dayflow`，可选安装。主要实测设备为小米手表 5（480×480、density 320）。其他圆屏、矩形 Android 设备可尝试使用，但表冠、触感和后台行为尚未全面验证。小米手机勿扰联动依赖厂商系统；不支持 Web 或多用户数据隔离。Android 最低版本为 8.0，专注和工作提醒已接入持续活动通知；小米手表亮屏后停留效果待安装后实测，普通浏览无限停留尚未实现。

完整步骤见 **[从零部署](docs/setup.md)**，包括数据库与权限、TLS 指纹、手表授权、Hermes 安装和数据库升级。已有数据库升级前先备份，再运行 `scripts/migrate_database.py`（使用已配置的 Python 依赖环境）幂等执行增量迁移（如 `006_task_steps.sql`、`007_sleep.sql`）；迁移仅添加缺失字段和表，不覆盖历史记录。

```bash
# Python 3.10+；只创建缺失文件，不覆盖已有配置。
python3 scripts/configure.py init
# 编辑 config/database.json，填写自己的数据库与证书指纹。
python3 scripts/configure.py check
flutter pub get --enforce-lockfile
flutter analyze
flutter test --exclude-tags=database
flutter build apk --release --target-platform android-arm,android-arm64
```

常用操作已收进 `Makefile`，`make help` 查看全部目标。`make check` 运行离线回归，`make build` 构建双架构 release APK，`make deploy DEVICE=<设备地址>` 构建并安装，`make screenshots` 更新手表截图；已安装 `dayflow-build.slice` 时构建自动套用内存限制。

`make install` 安装已构建的 APK：单台在线设备自动选择，同一设备的多个无线连接入口按设备序列号识别；有不同设备或无法核实时，使用 `make install DEVICE="<设备序列号>"` 指定。带空格、括号的无线调试名称同样支持。`make deploy` 和 `make grant` 使用相同的设备选择规则。

验证环境为 Flutter 3.47.8 / Dart 3.13.7、JDK 21。首次使用需要先创建数据库和导入表结构；应用不会自动建表或插入示例任务。

**配置在本地明文保存，也会被打进 APK。不要公开分发自己的 APK、连接配置或个人任务数据。** 真实配置和证书已加入 Git 忽略规则，公开模板为 `config/database.example.json` 与 `skills/dayflow/connection.example.json`。连接默认校验 TLS 证书指纹；仅支持明文的数据库可显式设置 `allowInsecureConnection: true`。详见 [SECURITY.md](SECURITY.md)。

当前 release 构建仍采用本机 debug 密钥签名，供个人自行编译使用；正式签名及安装后配置界面不在本次源码首版范围。

## 开发与验证

共用 Linux 服务器可安装 `scripts/dayflow-build.slice` 到 `/etc/systemd/system/`，执行 `systemctl daemon-reload` 后使用 `bash scripts/run_build.sh flutter build apk --release --target-platform android-arm,android-arm64`。构建及子进程共享 4 GiB 内存、512 MiB swap 上限，3.5 GiB 起回收；直接执行 Gradle（含 Flutter 调用）也会自动进入该分组。配置了 systemd-oomd 时，持续内存压力会提前终止构建分组。此限制不覆盖其他后台服务。

Gradle 堆上限为 2 GiB，Kotlin 为 1 GiB，最多两个 worker，空闲五分钟退出。额度不足时先检查构建峰值，不直接扩大到整机内存。

常规离线回归用 `make check`（含静态检查、Flutter 与 Python 离线测试），双架构 release 构建用 `make build`，Android 原生计时与勿扰测试用 `make test-native`；完整命令见 [从零部署](docs/setup.md)。常规检查不访问数据库；集成测试需要显式启用并连接独立测试库，见部署说明。GitHub Actions 使用示例配置运行离线测试与双架构 release 构建，不上传 APK。

图标源文件为 `dayflow-icon.png`，替换后执行 `dart run flutter_launcher_icons`。通知小图标使用原图白色标记的透明单色版本（`ic_notification.png`），通知大图标沿用应用图标。数据结构源为 `database/schema.sql`，同步维护 skill 的 `references/schema.sql`，升级使用增量迁移。

参与开发见 [CONTRIBUTING.md](CONTRIBUTING.md)，设备适配和产品约定见 [AGENTS.md](AGENTS.md)。

手表截图的生成方法见 [截图自动化说明](docs/screenshots.md)。CI 会生成 `watch-ui-docs` 图片与文档产物。

## 导出公开源码

```bash
python3 scripts/export_source.py --check
python3 scripts/export_source.py
```

生成 `build/dayflow-source.zip`，只包含选定源码目录、文档及构建输入，排除真实配置、PEM、密钥、虚拟环境、缓存和安装包；发现已知本地连接信息被复制进源码或发现私钥标记时拒绝导出。该检查不代替完整敏感信息审查，也不清理 Git 历史。

此工作目录可能保留个人配置及旧构建产物，请使用导出的源码包建立公开仓库，不要把整个工作目录压缩上传。首次发布还需检查实际待提交文件；若其他仓库历史或附件泄露过凭据，应先撤销或更换。CI 会拒绝规则范围之外的已跟踪文件；增加公开文件或目录时同步更新 `scripts/export_source.py` 的清单。

## 许可证

代码、文档和项目原创图标采用 [MIT License](LICENSE)。第三方依赖保留各自许可，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
