# TrainLive · 行程实况

> 给 Flyme 补回被砍掉的火车 / 航班实况通知。
> 精确闹钟唤醒 + 三源融合（日历 · 识屏 · 通知），自动生成带状态变色的实况胶囊。
> 零 API Key、零 root、无广告，没有行程时完全不运行。

![version](https://img.shields.io/badge/version-1.8.0-16181C)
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
[▣] G2483                    ( 运行中 )
    03车06B号              还有 2 小时
北京北 13:02          17:03 包头
████████████░░░░░░░░░░░░░░░░░░
```

上车之后（已发车 / 已起飞）到达时刻会自动放大、发车时刻缩小，进度条按
「已用时间 ÷ 全程」实时推算，状态文案变成「运行中 · 17:03 到达」。

<p align="center">
  <img src="docs/shots/09-card.png" width="360">
  <br>
  <sub>候车 → 运行中 → 即将到站；到达时刻始终是右侧那一组的主角</sub>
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

## 自行构建

```bash
# JDK 17+、Android SDK 35
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 已知限制

- **精确闹钟**：Android 12+ 未开启「闹钟和提醒」时降级为宽松闹钟，可能不准时
- **检票时间是推断值**：按发车前 20 分钟推进（高铁多为 15~20 分钟），个别车站会有几分钟偏差
- **晚点**：平台不开放实时接口，靠抓界面 / 通知里的「晚点 XX 分」；抓不到时按票面时间推断
- **座位号**：以日历 / 订单页 / 出票通知中出现的为准，都没有则显示「座位待确认」
- **Flyme 实况**：走公开 Bundle 机制 + 自定义 RemoteViews

## 版本历史

| 版本 | 内容 |
|---|---|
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
