# 第三方致谢与出处声明

本文件记录 TrainLive 中参考/借鉴了外部开源项目的功能，明确标注出处与许可，
以尊重原作者劳动成果、避免后续版权争议。

---

## FlymeStatusBarSizer

- **项目**：FlymeStatusBarSizer（应用名 FlymeBarSizer）
- **作者**：shenymo
- **仓库**：https://github.com/shenymo/FlymeStatusBarSizer
- **许可**：MIT License
  ```
  MIT License

  Copyright (c) 2026 shenymo

  Permission is hereby granted, free of charge, to any person obtaining a copy
  of this software and associated documentation files (the "Software"), to deal
  in the Software without restriction, including without limitation the rights
  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
  copies of the Software, and to permit persons to whom the Software is
  furnished to do so, subject to the following conditions:

  The above copyright notice and this permission notice shall be included in all
  copies or substantial portions of the Software.

  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
  SOFTWARE.
  ```

### 借鉴内容与范围

TrainLive 在 v2.3.5 中参考了该项目的**设计思路**，用 Kotlin **独立重写**了以下功能，
未复制其源代码：

| TrainLive 文件 | 借鉴点 | 对应原项目模块 |
|---|---|---|
| `archive/NotificationArchive.kt` | 通知归档架构：队列缓冲 + 单线程批量写库 + 内容去重 + 过期裁剪 + 按 App/日期/关键词筛选 + 导出 | `feature/notification/archive/NotificationArchive*` |
| `archive/ArchiveActivity.kt` | 归档浏览交互：筛选 + 详情 + 导出 | `ui/NotificationArchive*PageController` |
| `backup/ConfigBackup.kt` | 配置备份思路：按 prefs 文件分组导出/导入 JSON | `config/ConfigBackup.java` |
| `backup/BackupActivity.kt` | 备份页交互：勾选分组 + 导出/恢复 | 原项目备份页 |
| `net/UpdateChecker.kt` | 从 APK 产物文件名推断版本（`findApkVersion` 思路） | `util/ReleaseUpdateChecker.java` |

每个借鉴文件的源码头部也都注明了出处与 MIT 版权声明。

### 重要说明

- 该项目是 **LSPosed / Xposed 模块，需要 Root + LSPosed**；TrainLive 是**免 Root 的普通应用**，
  只借鉴了其中**纯应用层、无需 Root** 的设计思想（通知监听 + 本地存储 + 文件导出），
  没有使用、依赖或引入该项目的任何 Hook / Root / LSPosed 代码。
- TrainLive 本身采用 MIT License 开源。

---

## 桌面时钟插件（原创声明）

v2.3.6 新增的两款 4×2 桌面插件（时钟天气 / 农历时钟）为本项目**原创实现**：

- **图标素材**：天气图标、气球插画（`wx_*.xml`、`wx_balloons.xml`）均为本项目用 Android VectorDrawable **原创绘制**，未复制任何第三方主题、壁纸或图标包的图片素材。
- **字体**：全部使用系统默认字体，未内置任何第三方字体文件。
- **商标与名称**：插件及本项目未使用「小米 / MIUI / HyperOS / 红米」等任何第三方商标、商品名称或 Logo，也不以第三方官方产品名义发布。
- **数据来源**：天气为 Open-Meteo 公开接口（免费、无需 key）实时数据，农历由 Android 系统 ICU `ChineseCalendar` 计算。
- **布局**：日期条 / 卡片排列为时钟天气类插件的通用功能性布局，无受保护的独创性美术表达被复制。

上述声明用于说明素材与实现来源；如后续收到任何权利通知，将按"原始创作证据 > 登记证书 > 合同链"顺序核验并处置。

---

## 插件库 tab（原创声明）

「插件」页（底部第四个页签）为本项目实现：分类、组件清单、卡片说明与添加引导均为本项目编写；图标 `ic_widgets.xml` 为原创矢量绘制。四张卡片预览图（`preview_*.png`，位于 `drawable-nodpi`）为本项目按真实插件版式**原创绘制**的简易设计图：车次 / 站名 / 日期 / 天气等文字为通用示意内容，天气图标、气球等图形为原创手绘，文字使用系统内置中文字体（Hiragino Sans GB / 华文黑体，由绘制环境调用，不打包进 APK）。预览图不复制任何第三方插件、主题或宣传截图，未使用第三方商标、图片或字体文件。

底部悬浮胶囊导航栏为**通用 UI 范式**的实现（FrameLayout 叠加悬浮 + 大圆角半透明容器 + 选中态圆形高亮 + 图标文字联动着色），该交互形式属于界面设计的通用思想 / 布局惯例，不构成对任何特定产品界面的复制。四个页签图标（`ic_train_card.xml`、`ic_bell.xml`、`ic_widgets.xml`、`ic_info.xml`）及选中态高亮底（`tab_icon_bg.xml`）均为本项目原创矢量绘制，未使用任何第三方地图 / 导航 App 的图标、商标、品牌色或界面截图。

---

## 每日一句插件（合规说明）

4×2「每日一句」插件（`widget/DailyQuotes.kt`）为本项目实现；v2.3.7 起五款风格全部保留，点按卡片即可循环切换：

- **文案内容**：摆烂人生 / 励志人生 / 每日一句英语 / 极简日常 / 赛博霓虹五款风格的短句，均为本项目撰写或整理的通用表达，不引用、不改写任何已发表作品（歌曲歌词、电影台词、名人名言等）的独创性表达，也不从任何平台抓取内容。英文款为本项目编写的简单句与对应中文释义，非名人名言摘抄。v2.3.6 旧池中一行疑似知名歌词译文及摇滚歌词化表达已删除，不再使用。
- **「每日一换」**：按当天日期对当前风格池确定性取模（`epochDay mod 池长度`），同一天固定、跨天自动切换，不使用随机数。
- **点按切换**：只在本地五款风格间循环（设置存于 SharedPreferences），不跳转任何第三方 App、不联网、不与第三方平台建立内容或流量关联。
- **视觉素材**：五款背景（`quote_slack_bg.xml`、`quote_moti_bg.xml`、`quote_en_bg.xml`、`quote_mini_bg.xml`、`quote_neon_bg.xml`）均为本项目用 Android ShapeDrawable 原创绘制；文字用系统字体（serif / sans-serif），未内置第三方字体文件；无第三方图片、商标或平台 Logo。早期版本的黑胶唱片、歌词字样、音乐平台跳转均已移除。
- **授权边界**：上述内容为通用表达与原创绘制，不涉及第三方作品授权。若后续改为展示真实歌词、电影台词、名人名言或第三方素材，须先核验授权或合理使用边界（桌面每日重现式展示一般不当然构成《著作权法》第 24 条的「适当引用」），不得直接引用。

此声明用于固定素材与文案来源，便于后续复核。
