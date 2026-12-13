# TrainLive · 行程实况

> 给 Flyme 补回被砍掉的火车 / 航班实况通知。
> 精确闹钟唤醒 + 三源融合（日历 · 识屏 · 通知），自动生成带状态变色的实况胶囊。
> 零 API Key、零 root、无广告，没有行程时完全不运行。

![version](https://img.shields.io/badge/version-1.9.3-16181C)
![platform](https://img.shields.io/badge/Android-8.0%2B-3DDC84)
![license](https://img.shields.io/badge/license-MIT-blue)

<p align="center">
  <img src="docs/shots/01-cover.png" width="100%" alt="TrainLive · 行程实况">
</p>

---

## 效果

<p align="center">
  <img src="docs/shots/02-lockscreen-light.png" width="46%">
  &nbsp;&nbsp;
  <img src="docs/shots/03-lockscreen-dark.png" width="46%">
  <br>
  <sub>锁屏实况胶囊 · 浅色 / 深色自动适配</sub>
</p>

<p align="center">
  <img src="docs/shots/04-notif-train.png" width="46%">
  &nbsp;&nbsp;
  <img src="docs/shots/05-notif-flight.png" width="46%">
  <br>
  <sub>通知栏展开卡片 · 实心状态胶囊 + 行程轨道，火车 / 航班图标自动切换</sub>
</p>

<p align="center">
  <img src="docs/shots/06-states.png" width="46%">
  &nbsp;&nbsp;
  <img src="docs/shots/08-how.png" width="46%">
  <br>
  <sub>状态自动流转：胶囊底色 = 当前状态，轨道长度 = 走了多远 · 三路取数融合成一个状态</sub>
</p>

<p align="center">
  <img src="docs/shots/10-blessing.png" width="78%">
  <br>
  <sub>锁屏正文：几点到达 + 一句旅途寄语，每推进一段换一句</sub>
</p>

<p align="center">
  <img src="docs/shots/07-app.png" width="46%">
  &nbsp;&nbsp;
  <img src="docs/shots/09-privacy.png" width="46%">
  <br>
  <sub>App 主界面（场景可单独开关） · 权限与隐私</sub>
</p>

---

## 为什么做这个

Flyme 新版把火车 / 高铁实况从系统里移除了。出行时状态栏没有车次、没有检票口、没有倒计时，只能反复切 App 看。

TrainLive 用系统公开能力把这套体验补回来：读你的行程 → 在合适的时间唤醒 → 生成实况胶囊 → 随状态变色 → 到站自动消失。

## 特性

- **火车 + 航班**：车次 `G/D/C/Z/T/S/K` 与航班号自动识别，卡片图标自动切换
- **三源融合**：系统日历 / 无障碍识屏 / 通知监听，不用手动录入行程
- **信息完整**：车次、座位号、检票口（登机口）、起终站、发到时刻、当前状态
- **状态一眼可见**：实心状态胶囊（候车蓝 / 检票绿 / 途中墨灰 / 晚点红）+ 行程轨道，不用读文字也知道到哪一步了
- **状态自动流转**：候车 → 检票 → 发车 → 到站；晚点、停运、登机、落地都有对应状态色
- **不依赖打开 App**：发车前 20 分钟按时间自动推进到「正在检票」，不靠你切到 12306
- **只在关键节点提醒**：内容不变就不重复推送，不做周期性打扰
- **锁屏一句话**：正文是「几点到达 · 一句短话」，候车 / 途中 / 将到三组轮换，不额外亮屏
- **省电**：AlarmManager 精确闹钟驱动，窗口外不跑服务、不持 WakeLock
- **可关闭**：火车 / 航班两个开关独立控制

## 支持的订票 App

| App | 包名 |
|---|---|
| 智行火车票 | `com.yipiao` |
| 航旅纵横 | `com.umetrip.android.msky.app` |
| 铁路 12306 | `com.MobileTicket` |
| 高铁管家 / 携程 / 去哪儿 | `com.gtgj` / `ctrip.android.view` / `com.Qunar` |

以上均已加入无障碍 `packageNames` 白名单与通知监听白名单。

## 安装

从 [Releases](../../releases) 下载最新 APK 直接安装。

> 系统要求：Android 8.0+。Flyme 实况需 Flyme 11（AIOS）及以上；其他机型自动降级为普通常驻通知。

## 使用

1. 打开 App，选择要提醒的场景（火车 / 航班）
2. 按顺序授权：精确闹钟 → 日历 → 无障碍读屏 → 通知使用权
3. 在系统设置里打开「通知和状态栏 → 实况通知」中本应用的开关
4. 智行 / 12306 / 航旅纵横 里「添加到日历」，或直接打开订单页让它抓拍一次
5. 点「启用行程提醒（设置闹钟）」
6. 发车前 2 小时进入窗口，锁屏出现实况胶囊；到站后自动消失

## 工作原理

```
购票 → 日历 / 识屏抓拍拿到行程
        ↓
   为每趟车设置 2 个 AlarmManager 精确闹钟
     ① 发车前 2 小时   → 唤醒服务进入刷新窗口
     ② 到站 + 30 分钟  → 唤醒服务做最后一次扫描
        ↓
   窗口内每 10 秒检测一次状态（检测不等于推送）
        ↓
   状态 / 座位 / 检票口变化 → 才 notify 一次
        ↓
   连续 1 分钟无活跃行程 → stopSelf() + 释放 WakeLock
```

没有行程时，App 不跑服务、不持 WakeLock、不轮询。

### 三源融合

| 数据源 | 抓什么 | 触发时机 |
|---|---|---|
| 系统日历 / 识屏抓拍 | 车次、发到时间、座位（静态底子） | 写入日历 或 打开订单页 |
| 无障碍读屏 | 检票口、晚点、检票状态、座位 | 打开订票 App 页面时 |
| 通知监听 | 「开始检票」「晚点 XX 分」推送 | App 后台推送时 |
| 12306 时刻表（联网） | **计划到达时刻**（日历只写了 1 小时占位时） | 行程缺少到达时间时自动查一次 |

三路数据按车次号汇入 `TripStore`，动态状态 10 分钟内覆盖静态值，过期自动回落。
融合时会比较状态进度：**时间推断比旧动态状态更靠后时以时间为准**，避免状态卡住不动；晚点单独处理，不会被时间推断抢跑。

### 实况卡片

展开卡片通过 `notification.live.capsule.content.remote.view` 传入自定义 RemoteViews：

```
[▣] G2483      窗外风景正好   ( 运行中 )
    03车06B号              还有 35 分钟
北京北 13:02            包头 17:03
██████████████████████████░░░░░
```

左右两组同构：站名在前、时刻在后，字号一致，只有到达时刻加粗 —— 目的地的
「几点到」是全程唯一一直想看的数字。右上角是真实剩余时长：一小时以上 15 分钟
一档，一小时内 5 分钟一档，不会出现「还剩 31 分钟」却写「还有半小时」的情况；
最后 5 分钟交给状态里的「即将到站」。进度条按「已用时间 ÷ 全程」实时推算，
到点填满、到站直接 100 —— 不设任何写死的中间档位；状态文案变成「运行中 · 17:03 到达」。

标题行右侧的小字是**旅途寄语**（「一路顺风」「窗外风景正好」「准备下车啦」），
画在 RemoteViews 里而不是只写在通知正文 —— 锁屏上 Flyme 渲染的就是这张卡片，
`setContentText` 在那里是看不到的。同一趟车同一阶段固定一句，进度每推进 10% 才换，
不额外亮屏。

**到达的三个阶段**（到达时刻先经 12306 计划表核对，晚点则按「计划 + 晚点分钟数」顺延）：

| 时间 | 状态 | 颜色 | 轨道 |
|---|---|---|---|
| 到点前 5 分钟 ~ 到点 | 即将到站 · 请提前整理行李 | 红 `#E5484D` | 96~99，随时间爬 |
| 到点 ~ 到点后 5 分钟 | 已到站 · 辛苦了 | 浅灰 | 100 |
| 到点后 15 分钟 | 撤下实况、释放 WakeLock、停止服务 | — | — |

以前「即将到站」只改文字不改颜色（沿用运行中的墨灰），进度还写死 92%，
于是 17:07 到了轨道仍差一截、17:14 还挂在「即将到站」—— 现在三段各有明确的
颜色、文案与退出时刻。

<p align="center">
  <img src="docs/shots/09-card.png" width="360">
  <br>
  <sub>一张卡片六块信息：色块与车次、状态胶囊与寄语、座位与剩余、站名与时刻、行程轨道</sub>
</p>

这里有个绕不开的坑：**Flyme 渲染展开卡片时会覆盖对单个 TextView 的 `setTextColor`**，
无论设成什么颜色，状态文字都会被抹成同一个色。

所以状态胶囊（圆角底 + 文字）、标题行图标色块、行程轨道全部**预先绘制成 Bitmap**
再交给 `ImageView` 显示 —— 颜色由像素承载，系统改不动。这也是为什么状态色能稳定生效。

## 权限说明

| 权限 | 用途 |
|---|---|
| `READ_CALENDAR` | 读取订票 App 写入的行程 |
| `SCHEDULE_EXACT_ALARM` | 精确闹钟准时唤醒（Android 12+ 需手动授权） |
| `POST_NOTIFICATIONS` | Android 13+ 发送通知 |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | 通知使用权，抓交通动态推送 |
| `flyme.permission.READ_NOTIFICATION_LIVE_STATE` | 检测 Flyme 实况开关 |
| `RECEIVE_BOOT_COMPLETED` | 开机重排闹钟 |
| `WAKE_LOCK` / `FOREGROUND_SERVICE` | 行程窗口内保活，结束立即释放 |
| `INTERNET` | 仅用于查询 12306 公开时刻表，补全到达时刻 |

数据以本地处理为主：日历、识屏、通知内容都不出设备。

唯一的联网请求是「查一下这趟车几点到」：把**车次号 + 日期**发给 12306 的公开接口
（`search.12306.cn` 车次检索 + `kyfw.12306.cn` 时刻表），拿回沿途各站到发时刻，取目的站那一站。
不带账号、不带 Cookie、不上传任何本地数据；查到的结果在本机缓存 12 小时。
离线或接口失败时自动回落：显示「—」，或使用你在 App 里手动补的到达时间。

## 技术参考

这一节写给想改代码的人：实况通知的 Bundle 约定、卡片为什么这么画、到达时刻从哪来、
以及哪些坑是踩过才知道的。

### 1. Flyme 实况的 Bundle 约定

实况不是独立 API，而是往**普通通知**里塞一组 `notification.live.*` 的 extras，
由系统识别后渲染成胶囊 / 锁屏卡片。同一个 `notificationId` 反复 `notify()` 即刷新，
`cancel()` 即消失。

| 键 | 类型 | 取值 | 说明 |
|---|---|---|---|
| `is_live` | Boolean | `true` | 标记为实况 |
| `notification.live.operation` | Int | `0` 创建/更新 | |
| `notification.live.type` | Int | `10` | 行程类 |
| `notification.live.capsule` | Bundle | 见下 | 胶囊与展开卡片 |

`notification.live.capsule` 内部：

| 子键 | 类型 | 说明 |
|---|---|---|
| `capsuleStatus` | Int | `1` 进行中，`2` 结束 |
| `capsuleType` | Int | `1` |
| `capsuleContent` / `capsuleTitle` | String | 状态栏胶囊的滚动文字 |
| `capsuleIcon` | `Icon` | 胶囊小图标 |
| `capsuleBgColor` / `capsuleContentColor` | Int | ARGB |
| `content.remote.view` | `RemoteViews` | **展开卡片本体**，样式完全自绘 |

```kotlin
val capsule = Bundle().apply {
    putInt("notification.live.capsuleStatus", 1)
    putString("notification.live.capsuleContent", "G2483 17:03 到")
    putParcelable("notification.live.capsule.content.remote.view", big)
}
val extras = Bundle().apply {
    putBoolean("is_live", true)
    putInt("notification.live.operation", 0)
    putInt("notification.live.type", 10)
    putBundle("notification.live.capsule", capsule)
}
builder.addExtras(extras)
```

### 2. 为什么颜色要画在位图上

Flyme 渲染展开卡片时，会把卡片里**单个 TextView 的文字颜色统一覆盖**——
`setTextColor()` 写了也没用，状态色永远出不来。但两件事它不改：**字号**和**图片**。

所以卡片里三样东西是提前画好的 Bitmap：

| 元素 | 做法 | 原因 |
|---|---|---|
| 状态胶囊 | 圆角矩形 + 白字，整张位图 | 颜色由像素承载，系统改不动 |
| 标题图标块 | 状态色圆角方块 + 白色图标 | 同上 |
| 行程轨道 | 灰底 + 状态色填充条 | 同上 |

主次关系只能靠**字号与字重**表达（到达时刻 17sp 粗体、发车时刻 14sp 常规），
不能靠颜色，否则会被系统抹平。

### 3. 通知刷新策略：什么时候响，什么时候静默

两个签名分工：

```kotlin
// 全量签名：内容只要变了就刷新（含剩余时长、进度）
fun signature() = "$trainNo|$route|$seat|$gate|$statusLabel|$statusShort|" +
    "$timeText|$statusColor|$fromStation|$toStation|$arriveTimeText|$trailing|${progress / 10}"

// 关键签名：不含剩余时长与进度
fun keySignature() = "$trainNo|$route|$seat|$gate|$statusLabel|$statusShort|$timeText|$arriveTimeText"
```

| 变化 | 行为 |
|---|---|
| 状态推进（候车 → 检票 → 运行 → 即将到站 → 到站）、座位、检票口、到达时刻 | 正常提醒 |
| 只有剩余时长 / 轨道进度变化 | `setSilent(true)` 静默刷新：内容照常更新，不响铃、不震动 |
| 签名完全相同 | 跳过 `notify()`，连刷新都不做 |

两条不能碰的红线：

- **不能 `setOnlyAlertOnce(true)`**：Flyme 靠通知持续处于「活跃提醒」态来识别实况，
  置位后系统直接不再渲染胶囊（1.7 踩过，实况整块消失）
- **不能 `setCustomHeadsUpContentView()`**：每次刷新都会弹横幅

### 4. 到达时刻从哪来

优先级：**手动补 > 12306 时刻表 > 日历标题/描述里的文字 > 日历 DTEND**

12306 两个公开接口（无需登录、不带 Cookie）：

```bash
# 1) 车次 → 内部 train_no
curl 'https://search.12306.cn/search/v1/train/search?keyword=G2483&date=20261213'
# {"data":[{"station_train_code":"G2483","train_no":"24000G248306",
#           "from_station":"北京北","to_station":"包头"}]}

# 2) train_no → 沿途到发时刻
curl 'https://kyfw.12306.cn/otn/czxx/queryByTrainNo?train_no=24000G248306&from_station_telecode=&to_station_telecode=&depart_date=2026-12-13'
# 北京北 13:02 → 怀来 13:41 → … → 包头 arrive 17:03
```

几个必须注意的点：

- `keyword` 是**模糊匹配**（查 `G1` 会带出 `G10`、`G11`），必须精确比对 `station_train_code`
- 返回的是**计划时刻**，不是实时位置；晚点时它仍是 17:03，与车票一致
- 站名比较忽略「站」后缀与空格；目的站匹配不到时回落到终点站
- 结果按 `车次|yyyymmdd` 缓存 12 小时，避免每轮轮询都打网络
- 日历里的「1 小时占位」：`DTEND - DTSTART` 落在 55~65 分钟之间视为不可信，不拿来当到达时间

还有一条容易忽略：**12306 会动态改写日历事件**，列车晚点时把结束时间改成「预计到达」
（比如 17:03 被改成 17:10）。所以不能「日历里有到达时间就不查」——
只要这趟车还没核对过时刻表，就查一次并用计划时刻覆盖。

### 5. 三路数据怎么融合

| 来源 | 读取方式 | 提供什么 |
|---|---|---|
| 系统日历 | `CalendarContract` | 车次、发到时刻、座位、路线 |
| 无障碍识屏 | `AccessibilityService` 读订单页文字 | 检票口、座位、晚点、状态 |
| 通知监听 | `NotificationListenerService` | 「开始检票」「晚点 XX 分」推送 |

融合规则：

- 同一车次的多份数据**合并成一份**，日历为主，抓拍只补空缺字段
  （以前「谁先命中用谁」，到站后两份数据窗口错开，实况会中途消失半小时）
- 座位取「更完整」的那个：`03车06B号` 不会被识屏抓到的 `06B` 冲掉
- 动态状态 10 分钟内有效，过期自动回落到时间推断
- 票面到达时间**不判「已到站」**：晚点是常态，只信识屏/通知确认

### 6. 后台存活与闹钟

- `AlarmManager.setExactAndAllowWhileIdle` 在行程窗口开始前拉起服务
- 前台服务 + `PARTIAL_WAKE_LOCK`（10 分钟一租，每轮续期），避免深度睡眠被冻结
- **覆盖安装后系统会清空本应用的全部闹钟**（`MY_PACKAGE_REPLACED`），
  所以 `onResume` 里必须重排一次
- 到站后保留 20 分钟收尾，窗口末端为「到达 + 90 分钟」，之后自停并释放 WakeLock

### 7. 构建环境

| 项 | 值 |
|---|---|
| JDK | 17+（CI 与本机用 Zulu 20） |
| Gradle | 8.7 |
| AGP / Kotlin | 8.5.2 / 1.9.24 |
| compileSdk / targetSdk | 35 |
| minSdk | 26（Android 8.0） |

### 8. 已知边界

- 12306 接口没有公开文档，字段随时可能变；任何一步失败都回落到日历值，不阻塞主流程
- 航班没有稳定的公开时刻源（FR24、飞常准都要 AppKey），到达时刻只能靠日历或手动补
- 实况胶囊只有 Flyme 11+ 有；其它 ROM 走普通常驻通知（低优先级，不响不弹）

## 自行构建

```bash
# JDK 17+、Android SDK 35
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 已知限制

- **精确闹钟**：Android 12+ 未开启「闹钟和提醒」时降级为宽松闹钟，可能不准时
- **检票时间是推断值**：按发车前 20 分钟推进（高铁多为 15~20 分钟），个别车站会有几分钟偏差
- **到达时刻**：以 12306 计划时刻表为准（与车票一致）。列车真的晚点时，卡片仍显示计划到达，
  同时靠识屏 / 通知里的「晚点 XX 分」提示；平台没有开放实时位置接口
- **座位号**：以日历 / 订单页 / 出票通知中出现的为准，都没有则显示「座位待确认」
- **Flyme 实况**：走公开 Bundle 机制 + 自定义 RemoteViews

## 版本历史

| 版本 | 内容 |
|---|---|
| 1.9.3 | **到站判定与进度条**：「即将到站」改用红色胶囊（以前只有文字变、颜色仍是墨灰）；进度条去掉写死的 92%，按时间线性推到 99、到站 100；到点 5 分钟转「已到站」，15 分钟后撤下实况（原来要挂到 +90 分钟，17:03 到站 17:14 还在）。锁屏那句旅途寄语改画进卡片 —— Flyme 锁屏渲染的是 RemoteViews，`setContentText` 看不到；清理源码里残留的「不联网」注释 |
| 1.9.2 | **到达时刻以 12306 计划为准**：12306 会动态改写日历事件，把 17:03 改成「预计 17:10」，旧逻辑看到日历有值就不核对，于是显示 17:10 —— 现在只要没核对过时刻表就查一次并覆盖；剩余时长与进度的刷新改走静默通道（`setSilent`），只有状态推进才提醒；README 新增「技术参考」章节 |
| 1.9.1 | **剩余时长按实际报**：不足一小时改为「还有 35 分钟」这类真实分钟数（一小时内 5 分钟一档、一小时以上 15 分钟一档），不再统称「还有半小时」；30 分钟内也不再把这一栏清空 —— 以前清空的那一刻正好触发一次刷新，弹了通知却看不到还剩多久 |
| 1.9.0 | **包名更换**：去掉原有的公司前缀，改为 `com.xiaoyu.trainlive`；换包名等于全新应用，旧版需手动卸载、权限需重新授予 |
| 1.8.1 | 卡片「站名 + 时刻」左右同构：站名在前、时刻在后，两侧同字号，只让到达时刻加粗；锁屏通知正文改为「几点到达 · 一句旅途寄语」，按行程阶段稳定随机，不额外打扰 |
| 1.8.0 | **联网补全到达时刻**：直连 12306 时刻表接口取沿途到发；上车后到达优先 —— 状态显示「运行中 · 17:03 到达」，胶囊显示「17:03 到」 |
| 1.7.0 | **UI 升级**：实心状态胶囊 + 行程进度轨道 + 状态色图标块；状态色改用更鲜明的品牌色板；全新 App 图标（蓝渐变 · 白轨 · 自适应图标） |
| 1.6.0 | 卡片改官方三区块布局（车次 / 座位检票口 / 起终站大字）；按时间自动推进检票与发车状态；火车 / 飞机图标 |
| 1.5.2 | 修复卡片高度不足被裁；新增场景图标 |
| 1.5.1 | 消除双层圆角；压缩行数确保座位号可见 |
| 1.5.0 | 卡片按 Flyme AIOS 2 重做；修复发车时间 UTC 时区 bug（13:02 显示成 05:02） |
| 1.4.0 | 移除会议 / 快递，聚焦火车与航班；座位号多路抓取 |
| 1.3.0 | 新增会议、快递场景与独立开关 |
| 1.2.0 | 支持机票与航旅纵横 |
| 1.1.0 | 轮询改为 AlarmManager 精确闹钟 |
| 1.0.0 | 首版：日历驱动 + Flyme 实况胶囊 |

## License

MIT
