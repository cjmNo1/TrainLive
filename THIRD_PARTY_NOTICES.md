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
