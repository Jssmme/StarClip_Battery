# StarClip 电量（Android 测试版 0.1.1）

独立的 StarClip 电量查看器：无账号、无登录、无广告、无厂商 SDK、无云端请求；Android 清单中没有申请 `INTERNET` 权限。应用只扫描并连接耳机的本地 BLE GATT 服务 `AC00`，读取左耳、右耳、充电仓三个电量字节。

## 安装包

```text
dist\StarClipBattery-0.1.1-test.apk
```

- 应用名：`StarClip 电量`
- 包名：`com.yg.starclipbattery`
- 版本：`0.1.1`（versionCode 2）
- 系统要求：Android 9 及以上（minSdk 28），targetSdk 35
- APK 大小：33,245 字节
- SHA-256：`742b349811f33fa8f89d8960676ebb8e1a063fa0b6d5d92376370db3a2b18e43`
- 签名：本地自签名测试证书（v3 校验通过）；后续覆盖安装需继续使用同一测试密钥。

安装方式：

1. 把 APK 发到手机，在文件管理器里点开，按系统提示允许当前文件来源安装未知应用。
2. 或者手机开启 USB 调试并连接电脑后执行：

```powershell
adb install -r .\dist\StarClipBattery-0.1.1-test.apk
```

## 使用

1. 先在系统里强行停止 `MOJAWA` 和 `MOJAWAFit`，避免两个 App 抢占耳机的 BLE GATT 连接。手机系统与耳机的音频连接可以继续保留，不需要取消配对。
2. 打开“StarClip 电量”，允许“附近的设备”权限；若蓝牙关闭，按提示打开。
3. 应用扫描 9 秒。名称含 `SC01`、`MS7369`、`StarClip`，或广播 `AC00` 服务的设备会被自动连接；页面不再显示附近设备列表。
4. 首次查询会自动先发 Fit 帧 A，再发 Music 帧 B；收到有效电量通知后显示三个百分比，并记住有效的帧。后续每 10 秒自动刷新，也可随时点“刷新电量”。
5. 界面只显示连接状态、三个电量值、原始字节与往返耗时。调试记录不再显示在页面上，而是输出到 Logcat，标签为 `StarClipBattery`；点“复制调试日志”可复制内存中保留的最近 400 行。

首次使用时，如果 BLE 管理通道尚未建立，等待数秒或点“重新扫描”。Android 的音频连接和厂商 BLE GATT 连接是两条不同链路，音频正常不代表 `AC00` 已经可连。

## 界面与状态说明

- `90%` 等：该字节为十进制 1–100。
- `--`：原始字节为 `00`、`FF` 或大于 100；官方新版也把这些值按未知处理。卡片下方保留十六进制原始值与十进制解释。
- “已更新 HH:mm:ss”：查询成功，并显示当前用的是帧 A 还是帧 B。
- “已连接，未收到电量回复”：AC01 写入链路已建立，但 1.5 秒内没收到可解析的 AC02 通知；应用自动把两帧各试一次仍无结果。这时复制日志最有价值。
- “缺少 AC00 服务”：连上了一台 BLE 设备，但它没有 StarClip 的自定义电量服务；通常连接到了不符合自动匹配条件的设备，或该系统上的 GATT 服务尚未就绪。
- “连接中断，正在重试”：GATT 状态码、重试次数都会进日志；最多直接重试两次，随后自动重新扫描。

## 真机测试建议

1. 保持耳机播放音乐，打开 App 看是否能读到数；记录大约多久出现第一次百分比。
2. 打开充电仓/取出或放回一只耳机，点“刷新电量”，核对三个值是否变化；与系统或官方 App 显示交叉比较。
3. 关闭再打开手机蓝牙，回到 App 看能否自动恢复。
4. 若读取失败，先把日志复制出来。日志中应包含 `TX 帧 A`、`TX 帧 B`、`AC01 写入完成 status=…`、`RX AC02 (…B): …`。有了原始 RX 行即可确认当前固件的回复、尾部校验和是否需要重组。

连接电脑后也可以直接看 Logcat：

```powershell
adb logcat -s StarClipBattery:I
```

## 协议实现

源码位于 `app\src\main\java\com\yg\starclipbattery\Protocol.java`：

```text
服务 AC00
写   AC01
通知 AC02（CCCD 2902 写 01 00）

Fit 2.2.100 帧 A（15 字节）：
4D 4A 30 30 31 01 01 04 00 04 00 00 00 83 7C

Music 2.3.204 帧 B（16 字节，由拼帧代码还原）：
4D 4A 30 30 31 01 01 05 00 04 00 01 00 00 7C A1

电量通知：前 6 字节 4D 4A 30 30 31 02；字节 9 为 04；
字节 13、14、15 分别为左耳、右耳、充电仓电量。
```

完整推导、官方 App 代码定位和风险说明见上一级目录的 `REPORT.md`。

## 目录与重建

```text
app\src\main\               应用源码、清单和资源
app\src\test\               协议 CRC/解析 JVM 自测
keystore\debug.keystore     测试签名密钥（别名 starclip，口令 android）
dist\                        已签名 APK
build.ps1                    无 Gradle 构建脚本：aapt2 → javac → d8 → zipalign → apksigner
```

本机没有安装 Gradle；测试版直接使用 Android SDK build-tools 35.0.0 构建。需要重建时，在本目录运行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

脚本默认读取 `..\android-sdk`，也可用 `-SdkRoot` 指定其他 SDK 路径。
