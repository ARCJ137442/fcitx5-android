# Rime 局域网同步与词库投递：进度封存

> 封存于 2026-12-09。提交 `0e2de6d`，分支 `codex/rime-deploy-broadcast`。
> 本文件记录暂停点、未验证项与已知问题，供后续接手。不是变更日志。

## 已完成且已验证

| 项 | 状态 |
|---|---|
| `:lib:sync` 同步层（加密、扫描、规划、diff、投递协议） | 162 项单测通过 |
| 设置页「Rime 同步」入口与文件树、冲突、diff 界面 | 编译通过，lint 无新增 |
| 词库投递：SAF 读 → stamp 校验 → 原子写入 → 部署确认 | 设备实测文件落盘正确、Rime 生效（击键确认） |
| `RIME_DROP_READY` 广播（无权限保护） | 已打入 APK，manifest 无 `permission` 属性 |

设备侧已确认的事实：

- `flypy.txt` 确实被 Rime 读取。`build/flypy.schema.yaml` 里 `dictionary: ""` +
  `db_class: stabledb` + `user_dict: flypy`，librime 以同名 `.txt` 作为用户词典
  导入源。判据是实际击键能打出新增短语，不是日志。
- 部署流程本身的日志（`3 success`、`last_build_time` 前进）**不能**用来判断
  词库是否生效。`flypy` schema 不参与编译，移走 `flypy.txt` 后部署依然报成功。

## 未完成

### 1. 投递回执从未成功写出

`result.json` 与 `status.txt` 在设备上从未生成过。6 次导入留下 6 个备份目录，
0 个回执文件。已修 `DropSafSource.writeText` 的两处缺陷（先试写再
`createDocument`；mime 不再硬编码 `application/json`），但**修复后尚未验证**。

排查过程中已排除的方向：

- MediaStore 索引陈旧 —— 应用用的是 `com.android.externalstorage.documents`
  provider，不是 MediaStore，两者无关
- SAF 读取故障 —— 备份目录里存的是导入时读到的字节，与源文件 sha256 逐字节
  一致，读路径正常

所以问题限定在**写入**这一侧，具体原因未查明。

### 2. 「移除进程启动自动应用」未做强验证

r10 移除了进程启动与打开设置页时的自动导入，只保留广播、选目录、手动按钮三个
显式入口。但验证时投递目录里没有 stamp，所以「装完没有变化」无法区分是修复生效
还是本来就没有可应用的东西。

需要用户授权往 `rime-drop/` 写一份内容与设备一致的 stamp，然后重启进程，观察
三个独立信号：`rime-drop-backup/` 是否新增目录、`last_applied_request` 是否变化、
`applied_watermark` 是否出现。

### 3. 各构建无法靠版本号区分

`build-logic/convention/src/main/kotlin/Versions.kt`：

```kotlin
const val baseVersionCode = 11
fun calculateVersionCode(abi: String): Int = baseVersionCode * 10 + abiId
```

arm64 永远是 `versionCode = 112`，`versionName` 只反映最后一次 git commit。
连续十几次构建的版本号完全相同，只能靠搜 dex 字符串分辨装的是哪一版。

**已修**：同步页底部新增「构建」区块，显示 `BUILD_GIT_HASH` 与 `BUILD_TIME`
（`BuildConfig` 里已存在这两个字段，关于页和日志导出已在用）。代码在 `0e2de6d`
里，但**没有打进 r10 的 APK** —— r10 构建于 19:59，这处改动是之后加的。

**因此：r10 及更早的包都只能靠 APK 的 SHA-256 辨认，不能靠版本号或设置页。**
恢复工作后重新构建的包会带上这个标识，届时验收表可加一条「设置页显示的
`BUILD_GIT_HASH` 是否与预期一致」。

## 本次修掉的三处既有缺陷

1. `RimeDeployer.deployAndConfirm` 原在派发请求后立即断开 Fcitx 连接。
   `FcitxDaemon` 在最后一个客户端断开时会 `stop()` 引擎，而重建是异步的，
   等于掐断了自己触发的重建。界面打开时输入法自身是客户端，掩盖了这个问题。
   现改为持有连接直到确认完成。
2. `SyncServer.stop()` 不等待在途提交，紧接着起新服务端会被 round permit 拒绝。
   现加入 `busyThread.join(5s)`。
3. 预览拉取把 `roundId` 写死成 `"preview"`，服务端必然拒绝，diff 页取不到对端
   内容。现使用真实 roundId。

## 设计上明确不做的事

- **不加常驻 socket 监听**。文件通道天然幂等、跨重启，常驻服务会引入新的攻击面、
  新的鉴权需求和电量开销。「Termux 写共享目录 → 应用经 SAF 自取」就是
  「告诉应用东西在哪，应用自己来取」。
- **不把同步挂在键盘弹出等无关事件上**。同步失败会发生在与编辑无关的时刻，
  且没有上下文可以报告，比不同步更糟。
- **不在进程启动时自动应用投递**。启动进程不说明任何一份等待中的投递仍然最新；
  只有写入方知道，所以必须由写入方显式触发。

## 与 Rime 仓库的边界

`~/AppData/Roaming/Rime`（或设备上的 `~/sys_manage`）是另一侧，由平板那条线维护。
本仓库不写入该目录。两侧共享的是「投递目录」这一约定：

- `stamp.json`：`{requestId, files:{path:{sha256,size}}, writtenAt}`，写入方最后写
- `result.json`：`{requestId, status, files, deploy, message, finishedAt}`，应用写
- `status.txt`：人类可读的每次导入一行

`writtenAt` 参与「拒绝过期投递」的判断：自动路径只接受晚于本机已应用水位的投递。

## 后续接手的第一步

1. 先确认设备上装的是哪个构建（设置 → Android → Rime 同步 → 底部「构建」区块，
   需先应用本文档所述的构建标识改动）
2. 若回执仍未写出，从写入方向查：`createDocument` 是否被调用、
   `DocumentsContract.createDocument` 是否返回了有效 URI
3. 再做第 2 节的强验证实验
