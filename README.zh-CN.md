# Calendar File Sync（中文说明）

一个把 Android 手机日历镜像到文件夹的 App：**每个日历一个目录，每个事件一个 `.ics` 文件**（`<日历目录>/<uid>.ics`），再配合 [Syncthing](https://syncthing.net/) 在多台设备间双向同步日历。

本项目 fork 自 [kapiteinroodbaard/calanderfilesync](https://github.com/kapiteinroodbaard/calanderfilesync)，本仓库（`Marvin-J/calanderfilesync`）在其基础上做了大量面向真实手机使用场景的改进，**重点是修复文件夹选择闪退、避免重复事件、避免误发企业微信会议通知，以及提升同步可靠性与自动化程度**。

> 要求：Android 16+（`minSdk = 36`）。英文原版说明见 [README.md](README.md)。

---

## Fork 之后的改进（重点）

### 1. 修复“选择文件夹一闪而过 / 无法选择”
部分 ROM（实测小米 HyperOS / Android 16）上系统 SAF 文件夹选择器（`ACTION_OPEN_DOCUMENT_TREE`）会闪退或直接返回，导致无法重新选择文件夹。Fork 版改为：

- 新增 **`MANAGE_EXTERNAL_STORAGE`（所有文件访问权限）**，在引导页与设置页提供授权入口与状态提示
- 新增 **应用内文件夹浏览器**（[FolderPicker.kt](app/src/main/java/org/jw/calendarfilesync/ui/folder/FolderPicker.kt)）：从 `/storage/emulated/0` 逐层进入目录并点击“Select this folder”，不再依赖系统选择器
- 文件夹读写支持 **`file://` 直接路径模式**（`File` 直接 IO），并向后兼容旧的 SAF `content://` tree URI（[FolderRepository.kt](app/src/main/java/org/jw/calendarfilesync/data/files/FolderRepository.kt)）
- 这类直接路径模式在持久化访问、大文件/大量文件场景下也更稳定

### 2. 默认同步频率改为 15 分钟
- `DEFAULT_INTERVAL_MINUTES` 由 60 分钟改为 **15 分钟**（WorkManager 允许的最小周期），仍可在设置里改回 30 分钟 / 1 小时 / … / 仅手动

### 3. 准实时同步（不再只靠定时轮询）
- 新增 **日历变化监听**（[CalendarChangeObserver.kt](app/src/main/java/org/jw/calendarfilesync/sync/CalendarChangeObserver.kt)）：监听系统 `Events` / `Reminders` / `Attendees` 变化，1.5 秒防抖后调度一次同步
- 用 `SyncEngine.isRunning` 防止同步自身写日历造成的自激循环
- 新增独立立即同步任务 `IMMEDIATE_WORK`（KEEP 策略，不打断正在运行的同步）
- App 回到前台时，若距上次同步超过 60 秒会自动补一次同步（[MainActivity.kt](app/src/main/java/org/jw/calendarfilesync/ui/MainActivity.kt)）

### 4. 防重复事件 + 自动修复历史重复
原因：重装 / 清数据后本地 Room 映射丢失，导入文件时会直接插入新事件而没有复用设备上已有事件；另外部分 provider（如企业微信 Exchange）会丢弃 `UID_2445` 写入，导致重新生成 UID、旧文件再次被导入。Fork 版做了三层防护：

- **按 UID 复用已有事件**：导入前先按 `UID_2445` 查找目标日历里已有事件，找到就更新而不是新建（[SyncEngine.kt](app/src/main/java/org/jw/calendarfilesync/sync/SyncEngine.kt)、[CalendarRepository.kt](app/src/main/java/org/jw/calendarfilesync/data/calendar/CalendarRepository.kt)）
- **UID 丢失时按内容匹配**：匹配“标题 + 开始时间 + 全天标志”，且只匹配 UID 为空或相同的事件，避免覆盖其他事件
- **新扫描无 UID 事件时继承文件夹中同内容 ics 的 UID**，不再生成新 UID 制造重复文件
- **自动清理历史重复副本**：仅针对同一 `@calendarfilesync` UID、**无参会人**、非 Exchange 日历的重复行，保留映射行或最早一条；有参会人的事件不自动删除，避免触发通知

### 5. 企业微信 / Exchange 日历保护（按事件区分，而不是整本只读）
企业微信同步到系统日历的日历是 `com.android.exchange` 类型。对 Exchange 日历来说，任何来自第三方 App 的写入（写 `UID_2445`、更新事件、删除事件）都会同步到服务器，从而导致**所有参会人反复收到会议更新/取消**。Fork 版按事件保护：

- **带参会人或 organizer 的会议事件**：
  - 仅导出为 `.ics`；文件夹里的改动会被忽略（记录一条 INFO 日志）
  - 不写 `UID_2445`，删除 ics 也不会删除设备端会议
  - 避免触发企业微信给参会人推送会议更新
- **个人事件（无 `ATTENDEE`、无 `ORGANIZER`）**：
  - **即使在 Exchange 日历里也支持双向同步**：可从 ics 新建、修改、删除，都只影响自己，不会通知任何人
- 设置页日历列表会标注 `personal events only (meetings read-only)`
- 说明：企业微信内部日历如果本身没有同步进系统日历库，App 看不到也无法导出；只有系统 CalendarProvider 暴露的日历会被同步

### 6. 同步时间窗口（可配置过去 / 未来范围）
- 设置页新增 **Time range**：过去 7/30/90/365/1825 天或 Unlimited；未来 7/30/90/365/730 天或 Unlimited；**默认 Unlimited**（保持原有全量镜像行为）
- 窗口外的事件不会导出/导入，也不会参与删除传播：它们会被“停泊”（`EventMapping.outOfWindow`），而不是被当成删除；`parkOutOfWindow` 还会回查 provider 区分“真的删了”和“只是不在窗口内”
- 重复事件主行（RRULE）与 exception 行始终保留，避免取消实例被对端重新生成

### 7. 数据安全与健壮性修复
- **冲突解决不再丢数据**：`resolveConflict` 只在文件成功解析并写入设备后才删除冲突文件；解析失败或写入失败时保留冲突文件
- **过期 docId 回退**：写入时 `existingDocId` 仅作提示，失效时先重新查找再新建，不会永久写失败
- **瞬时失败自动重试**：`SyncResult.retryable` + `SyncWorker` 返回 `Result.retry()`，文件夹暂时不可用或权限抖动时按退避重试
- 文件模式删除目录改为递归删除
- `resolveConflict` 导入时同样复用已有事件（UID/内容匹配），避免冲突解决制造重复

### 8. 同步签名算法修正
- 旧实现用哈希求和做快速判断，存在“内容互换但总和不变”的碰撞漏洞
- 新实现对排序后的逐条事件/文件元数据做 **SHA-256**，并把时间窗口边界纳入指纹；修改范围必然触发一次完整同步

### 9. GitHub Actions 自动构建
- [.github/workflows/build.yml](.github/workflows/build.yml)：push / PR / 手动触发时运行 JVM 单元测试并构建 debug APK，上传 artifact（保留 30 天）
- 处理了无 `gradlew`（未提交 wrapper jar）的问题：使用 `gradle/actions/setup-gradle` 安装 Gradle 8.13；SDK 36 由 AGP 自动补全

---

## 功能概览

- **一日历一目录，一事件一文件**：`<日历目录>/<uid>.ics`，保留标题、时间、全天、地点、描述、重复规则（RRULE/RDATE/EXDATE）、提醒（VALARM）、参会人、时区、重复事件例外
- **选择要同步的日历**：设置页多选；只导出/导入被勾选的日历
- **双向同步**：设备改动写入文件；文件夹变化写回设备；删除可双向传播（带安全保护）
- **冲突处理**：Syncthing 生成的 `*.sync-conflict-*.ics` 会出现在 Conflicts 页面，由你选择保留设备版本或文件版本
- **定时后台同步**：WorkManager，默认 15 分钟，开机自动恢复
- **现代 UI**：Jetpack Compose + Material 3（支持 Material You 动态取色）
- **Android 16+**

## 文件名与身份机制

每个事件都有稳定的 iCalendar UID，保存在 `CalendarContract.Events.UID_2445`（其他 App 留空时由本 App 生成；部分 OEM provider 丢弃写入时，用 Room 映射做兜底）。**文件名始终是 `<uid>.ics`，不随内容变化**。

原因：Syncthing 负责冲突检测，两个设备修改同一事件时必须写同一个路径，Syncthing 才会生成 `<uid>.sync-conflict-*.ics`。如果文件名带内容哈希，每次编辑都是新路径，Syncthing 永远不会发现冲突。

跨设备日历按**目录名**（清理后的日历显示名）匹配。同步文件夹里出现本机没有的日历目录时，会显示在 **设置 → 同步文件夹中可用**，点“导入”创建离线日历（或复用同名日历）后再同步；App 不会偷偷创建日历。

## 首次使用

1. 授予 **日历读写权限**
2. 允许通知
3. 授予 **所有文件访问权限（All files access）**（用于应用内文件夹选择器与直接文件读写）
4. 选择同步文件夹（应用内浏览目录，如 `/storage/emulated/0/Documents/calendar`）
5. 可按需允许忽略电池优化
6. 打开 **设置 → Calendars to sync**，勾选要同步的日历

之后每次同步会把勾选的日历写成目录和 `.ics` 文件；Syncthing 同步到其他设备后，在对方设备的 **设置 → Available in the sync folder** 里导入即可。

## 用 AI / 脚本通过文件夹创建与读取日程

同步文件夹本身就是最直接的接口：

- **读取日程**：直接读取 `<日历目录>/<uid>.ics`，或让 AI 汇总成 Markdown 报告
- **创建设备日程**：在对应日历目录新建 `<uid>.ics`，下次同步（最多 15 分钟，或点 “Sync now”，或日历变化触发）就会导入设备
- **修改/删除**：改文件内容或删文件即可（会按同步规则传播）
- **要点**：
  - 文件名必须是 `<uid>.ics`，且内容里的 `UID` 与文件名一致
  - 时间使用标准 iCalendar 格式，例如 UTC：`DTSTART:20270105T020000Z` / `DTEND:20270105T030000Z`
  - 往企业微信同步日历（Exchange）添加个人日程时，**不要写 `ATTENDEE` / `ORGANIZER`**，这样它属于“个人事件”，可以双向同步且不会通知任何人
  - 带参会人的会议事件在该日历中为只读导出，不会被文件改动覆盖

示例（个人日程）：

```ics
BEGIN:VCALENDAR
VERSION:2.0
PRODID:-//jw//calendarfilesync//EN
CALSCALE:GREGORIAN
BEGIN:VEVENT
UID:11111111-1111-4111-8111-111111111111@calendarfilesync
DTSTAMP:19700101T000000Z
SUMMARY:个人日程示例
DTSTART:20270105T020000Z
DTEND:20270105T030000Z
END:VEVENT
END:VCALENDAR
```

## Syncthing 设置

1. 在本机和其他设备安装 Syncthing
2. 共享你在 App 里选择的同步文件夹
3. 在其他 Android 设备也安装本 App，各自把本地日历与共享文件夹保持同步

建议该文件夹只用于存放这些日历文件，方便识别冲突文件。

## 构建

标准 Gradle Android 工程（API 36）：

```bash
export JAVA_HOME=<JDK 17 路径>
export ANDROID_HOME=<Android SDK 路径>
export PATH="$JAVA_HOME/bin:$PATH"

gradle :app:assembleDebug --no-daemon        # 构建 APK
gradle :app:testDebugUnitTest --no-daemon    # JVM 单元测试
```

> 仓库未提交二进制 `gradle/wrapper/gradle-wrapper.jar`。可用系统 Gradle 执行一次 `gradle wrapper --gradle-version 8.13`，或直接用 Android Studio 打开生成，或者查看 GitHub Actions 构建方式。

## 目录结构

```
ui/            Jetpack Compose 页面（引导、首页、设置、冲突、历史）
ui/folder/     应用内文件夹选择器与所有文件访问辅助
data/
  db/          Room：EventMapping、CalendarMapping、SyncEvent、ConflictEntry
  prefs/       DataStore 设置 + SyncWindow
  calendar/    CalendarContract 读写、UID 标记、变更检测、Exchange 保护
  files/       文件夹 I/O（file:// 直接路径 + SAF content:// 兼容）
  ical/        手写确定性 iCalendar 编解码与内容哈希
sync/          SyncEngine（双向算法）、SyncWorker、SyncScheduler、CalendarChangeObserver、BootReceiver
```

`EventMapping` 表是判断“上次同步后什么变了”的唯一依据；`lastContentHash` 用于打破导出↔导入的回环，避免本 App 刚写入的改动下一轮又被处理。

## 已知限制

- 跨设备按日历显示名匹配目录，重命名日历会看起来像“删除 + 新建”
- iCalendar 时区仅通过 `TZID` 名称引用，不内嵌 `VTIMEZONE` 块；跨时区重复事件请自行验证
- Syncthing 冲突文件需要手动处理，不会自动合并
- 企业微信内部日历若未同步进系统 CalendarProvider，App 无法读取/导出
- 企业微信 / Exchange 日历中带参会人的会议按设计保持只读，避免误发会议更新通知
- 旧版本产生的带参会人的重复会议不会自动删除，请在企微或系统日历中手动清理（自动删除会向参会人发取消通知）
