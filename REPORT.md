# 墨觉 StarClip 独立电量 App：静态反编译结论

分析日期：2026-12-30。对象：

| APK | 包名 / 版本 | SHA-256 |
|---|---|---|
| `MOJAWA_2.3.204.apk` | `com.mojawa.music` 2.3.204 (36) | `9ee10198e6bde55828d47c0b4ab0324d66f0a4eaf4bf93832dc72275b57cb8e0` |
| `MOJAWAFit_2.2.100.apk` | `com.mojawa.cn` 2.2.100 (196) | `10278d4c674b6b63d31a474b7d7dc7a11f0299e082b219f955e296cb46ebed57` |

## 1. 结论

**可行，且关键部分已经从两份官方 Android 安装包里找齐。** 两个 App 的本地蓝牙层都直接向耳机读写电量和充电仓电量，没有在电量指令上看到登录、云端鉴权或加密。账号登录属于 App 的账号/云业务层，自写一个原生 Android 小工具即可绕开整套业务，只保留 BLE 连接和一条电量查询。

已确认：

- BLE 服务 UUID：`0000ac00-0000-1000-8000-00805f9b34fb`
- 写特征：`0000ac01-0000-1000-8000-00805f9b34fb`
- 通知特征：`0000ac02-0000-1000-8000-00805f9b34fb`
- 电量查询帧及 CRC 算法
- 返回通知中左、右耳和充电仓三个字节的位置及含义
- 两个版本各有一套请求帧写法：Fit 版有完整字节常量和校验值；MOJAWA Music 版在运行时拼帧，下面给出按代码路径还原的帧

**证据边界：** 本机 `adb devices -l` 没有连接手机或耳机，所以这是静态逆向结论。请求帧来自代码常量/代码路径；电量字段位置由两套解析器互相印证；完整响应包、尾校验和分包方式仍需真机抓一次通知确认。

## 2. 反编译证据

### 2.1 MOJAWAFit 2.2.100

关键路径：

- `com.mojawa.cn.constant.Constant`：写死 StarClip 服务、特征、电量查询命令、序列号和 EQ 命令。
- `com.mojawa.cn.ble.send.BluetoothDeviceManager.bindChannelWriteStar()`：给命令加 CRC，注册 AC02/AC01 通知，向 AC01 写入。
- `setFouthSuccessData()`：识别 `4d4a303031...` 通知，按命令字分发，电量响应命令字为 `04`。
- `com.mojawa.cn.home.fragment.BleInfoHomeFragmentStar`：收到电量事件，从响应的十六进制字符串第 26–32 个字符取三个值并更新 UI/本地缓存。

关键原始事实：

```java
// Constant.java
starGenerationServiceUUID          = "0000ac00-0000-1000-8000-00805f9b34fb";
starGenerationCharacteristicUUID_1 = "0000ac01-0000-1000-8000-00805f9b34fb";
starGenerationCharacteristicUUID_2 = "0000ac02-0000-1000-8000-00805f9b34fb";
starQueryElectricity = "4D 4A 30 30 31 01 01 04 00 04 00 00 00";
```

`bindChannelWriteStar()` 的实际流程：先注册通知，约 750 ms 后向 AC01 写 `decodeHex(str + CRC(str))`，约 1050 ms 后再读 AC02。旧 App 在每个命令上都用了这套多段固定延时。

UI 的解析代码等于：

```text
left  = Integer.parseInt(responseHex.substring(26, 28), 16)
right = Integer.parseInt(responseHex.substring(28, 30), 16)
case  = Integer.parseInt(responseHex.substring(30, 32), 16)
```

即从帧首算起的下标 **13、14、15** 三个无符号字节。`StarTextProgress` 把十六进制字节转十进制：1–100 显示百分数，大于 100 显示 100；左右耳为 0 或 `FF` 时显示未知；充电仓为 `FF` 时未知，而旧版对充电仓的 `00` 会显示 0%。因此最终 UI 对 0 的处理最好保留原始字节，并明确标注“未知/0%”。

### 2.2 MOJAWA Music 2.3.204

关键路径：

- `BleStateQueryManager.queryBatteryLevel()` 调用 `MJBluetoothCentralManager.writeDataWithCommand(MJCommandValue.queryBattery, ...)`。
- `MJGetBlueHelper.getBattery(name, value)` 对设备名 `StarClip` 或 `SC01` 返回 `[left, right, case]`，切片仍是 `[26,28)`、`[28,30)`、`[30,32)`，按十六进制字节转整数。
- `MJCommandValue` 为 `STARR/SC01` 选择服务 `AC00`、写特征 `AC01`、通知特征 `AC02`，头部为 `4d4a303031`，写类型值为 `01`。
- `MJConnecteUiViewModel.setBatteryStar()` 将三个值的 1–100 正常显示，0、`FF`、超过 100 的值显示 `--`。

这说明两个独立 App 对 StarClip 的 GATT 端点和三个电量字节的理解一致。新版代码仍然没有网络登录参与电量解析。

设备名方面，代码里出现了 `SC01`、`MS7369`、`Mojawa StarClip`、`MojawaStarClip`。新版把 `SC01`/`Mojawa StarClip` 当成同一机型。它们是机型识别字符串；实际广播名、经典蓝牙名可能不同，扫描时应记录广播名并与经典蓝牙已配对信息核对，不要只按一个显示名过滤。

## 3. 电量协议

### 3.1 GATT 端点与操作

| 用途 | UUID | 操作 |
|---|---|---|
| 私有服务 | `0000ac00-0000-1000-8000-00805f9b34fb` | 发现服务 |
| 写特征 | `0000ac01-0000-1000-8000-00805f9b34fb` | 写请求，优先用带响应的 GATT Write |
| 通知特征 | `0000ac02-0000-1000-8000-00805f9b34fb` | 开通知，收电量回复 |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` | 向 AC02 的 CCCD 写 `01 00` 开通知 |

旧版还会注册 AC01 的通知。调试工具可以同时观察 AC02/AC01，但电量解析回调绑定在 AC02 上。

### 3.2 请求帧 A：Fit 2.2.100，代码中完整确认

无空格命令常量为：

```text
4D4A3030310101040004000000
```

`bindChannelWriteStar()` 调用 `CRC16Utils.getCRC(str)`，追加 2 字节后，AC01 实际应写入 **15 字节**：

```text
4D 4A 30 30 31 01 01 04 00 04 00 00 00 83 7C
```

### 3.3 请求帧 B：Music 2.3.204，按代码路径还原

这版不是常量，而是由 `MJCommandValue.bleCommandValue()` 为 `STARR + queryBattery + WRITE` 动态构造：

```text
header "4d4a303031"
+ WRITE 类型 "01"
+ "01"
+ 数据长度 "0500"
+ 命令类型 queryBattery -> "0400"
+ 长度 "0100" + 数据 "00"
+ CRC
```

据此得到的 **16 字节候选帧**：

```text
4D 4A 30 30 31 01 01 05 00 04 00 01 00 00 7C A1
```

两版请求的命令字都是 `04`，但长度/数据布局略有不同。真机探测时建议先写 A，等 1–2 秒看 AC02 通知；无匹配回复再写 B。两条都是只读电量查询。若要在正式 App 中定版，应抓一次官方 App 的 HCI 日志，或分别验证哪条适用于你当前固件。

### 3.4 CRC

两版使用同一算法：初值 0，对每个输入字节异或后做 8 次右移，LSB 为 1 时异或 `0xA001`；最终把低字节放在前、高字节放在后追加。Fit 的源码中 `getCRC(byte[])` 和 Music 的 `MJCRC16.getCRC()` 都可直接核对。对序列号命令 `4D4A3030310101040009000000` 计算得到 `81 D0`，与 Fit 包内写死的完整序列号命令尾字节一致，这是算法与字节序的交叉校验。

现成实现见同目录 `starclip_protocol.py`，已自测：

```text
fit_2.2.100:    4D 4A 30 30 31 01 01 04 00 04 00 00 00 83 7C
music_2.3.204:  4D 4A 30 30 31 01 01 05 00 04 00 01 00 00 7C A1
```

### 3.5 响应

Fit 的分发代码要求十六进制前 12 个字符等于 `4d4a30303102`，并从第 18–20 个字符读命令字。因此电量通知的已知布局为：

```text
字节下标:  0  1  2  3  4  5  6  7  8  9 10 11 12 13 14 15 ...
示例字段: 4D 4A 30 30 31 02 ?? ?? ?? 04 ?? ?? ?? LL RR CC ...
```

| 字节 | 含义 |
|---|---|
| 0–5 | `4D 4A 30 30 31 02`，ASCII `MJ001` + 响应标志 `02` |
| 9 | `04` = 电量响应 |
| 13 | 左耳电量，原始无符号十六进制字节 |
| 14 | 右耳电量 |
| 15 | 充电仓电量 |

例：若字节 13–15 为 `5A 5A 46`，就是左 90%、右 90%、仓 70%。`00` 在两版里通常作为未知，`FF` 也是未知哨兵，超过 100 的值官方 UI 会截到 100；原始字节仍应保留。

响应总长度、末尾校验字节及是否需要跨通知重组的结论尚未由抓包确认。静态代码显示官方解析器没有校验响应 CRC，并且只读取到字节 15；探测 App 应先打印完整原始通知，不要先假定帧尾。

## 4. 为什么“耳机一直连着”仍可能显示连不上

这里有两个不同链路：

1. 手机系统与耳机之间的经典蓝牙音频链路（A2DP/HFP）：听歌、通话一直正常，只能证明这条链路在。
2. 厂商 App 额外建立的低功耗 BLE GATT 链路（服务 `AC00`）：电量指令必须经这条链路走。它可能只在特定状态广播或接受连接，也可能被官方 App 占用、被扫描/重连策略拖慢。

所以“音频已连接”不等于“`AC00` GATT 已连接”。自写 App 能去掉登录、云请求、无关命令和重复扫描，在 GATT 可用时做到打开即连、约 1–2 秒内出数；但如果耳机固件在音频连接后根本不接受第二条 BLE 连接，纯手机端软件也拿不到自定义电量。

官方代码确实做了远多于看电量的工作：Fit 版每 10 秒轮询电量，每个命令内部又串行安排约 0.75–1 秒的通知/写入/读取延时，还会查询 EQ、固件、序列号；Music 版连接后 `queryAllStates` 依次查询电量、EQ、序列号、固件、语言、灯效等。把逻辑缩减到“一条电量查询”有明确的提速空间。具体卡顿是否还来自固件不接受 GATT 连接，需要真机确认。

## 5. 真机验证步骤（下一步的关键）

用手机上的 **nRF Connect for Mobile**，先关闭两个官方 App，保持耳机和手机音频连接并播放音乐：

1. 扫描 `SC01` / `Mojawa StarClip` / 已知 MAC。若普通扫描没有，查 nRF Connect 的 bonded 设备或 Android 蓝牙设置里该耳机信息；也测试断开音频后是否才出现。
2. 连接后看是否有服务 `AC00`、特征 `AC01` 和 `AC02`。
3. 给 `AC02` 写 CCCD `01 00` 开通知；在 `AC01` 上选带响应写（Write），依次试帧 A 和帧 B。
4. 保存每次 `AC02`（及 `AC01`）原始通知。看到 `4D 4A 30 30 31 02 ... 04 ...` 后核对字节 13–15 是否随左右耳/仓变化。
5. 记录广播名、MAC/地址类型、连接建立耗时，以及“音频播放中能否同时保持 GATT”。也可用官方 App 做一次 HCI snoop 抓包来定版请求帧（新 Android 的日志可能脱敏或受权限限制）。

这次抓包是唯一必须由真机补上的环节；它决定用帧 A 还是 B，以及是否要处理响应分包。

## 6. 最小独立 App 的实现方案

原生 Android（Kotlin 或 Java）单 Activity 即可，不需要第三方 BLE 框架，也不需要申请 `INTERNET` 权限：

- UI：左耳、右耳、充电仓三个大数字；下面显示“蓝牙未开 / 扫描中 / 连接 GATT 中 / 等待通知 / 已更新 + 时间 / 设备未响应”；再留一个可折叠的原始日志区。无需注册、登录、隐私弹窗或服务器。
- 权限：Android 12+ 申请 `BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT`；旧版本按系统要求补定位及旧蓝牙权限。只在前台看电量时无需后台定位。
- 连接状态机：扫描（记录所有设备的广播名、MAC、服务 UUID）→ 选定 StarClip → GATT 连接 → 发现服务 → 开 AC02 通知 → 写 AC01 → 等匹配通知 → 解析并展示。所有 GATT 操作排队串行，避免官方代码那种定时并发/重叠。
- 提速：首次扫描后保存设备地址；以后直接 `getRemoteDevice(address).connectGatt(...)`，避免每次扫描。页面恢复/点击立即查询，页面可见时每 15–30 秒刷新；若验证到耳机主动上报，则改为通知驱动。写入后超时重试 2 次并退避，不无限重发。
- 调试模式：同时显示帧 A、帧 B 的发送日志、每条 AC01/AC02 原始通知和 RTT。固件更新后若电量布局改变，可以立即看出。
- 后台限制：前台页面可靠刷新很容易；要像系统电量小组件那样长期后台驻留，需要前台服务/厂商保活适配，复杂度明显更高，建议先完成前台 PoC 再决定。

工作量上，协议已经明确，真机确认后一个极小的 PoC 主要是 BLE 状态机和权限处理。最大技术风险不是 App 体积或登录，而是耳机在音频播放中是否稳定提供第二个可连接的 `AC00` GATT 链路；建议先花几分钟用 nRF Connect 验证这一点。

## 7. 关键源码定位

- Fit 服务/命令常量：`out/fit/sources/com/mojawa/cn/constant/Constant.java:228-248`
- Fit 写帧、注册通知、延时：`out/fit/sources/com/mojawa/cn/ble/send/BluetoothDeviceManager.java:388-455`
- Fit CRC：`out/fit/sources/com/mojawa/cn/ble/util/CRC16Utils.java:74-104`
- Fit 通知分发：`out/fit/sources/com/mojawa/cn/ble/send/BluetoothDeviceManager.java:757-808`
- Fit 电量解析和轮询：`out/fit/sources/com/mojawa/cn/home/fragment/BleInfoHomeFragmentStar.java:121-127,548-588,624-636`
- Fit 电量值显示规则：`out/fit/sources/com/mojawa/cn/home/util/StarTextProgress.java:15-52`
- Music 电量查询入口：`out/music/sources/com/mojawa/music/home/connected/fragment/newconnect/manager/BleStateQueryManager.java:1317-1352`
- Music 电量三字节解析：`out/music/sources/com/mojawa/music/util/MJGetBlueHelper.java:466-599`
- Music 拼命令及 CRC 调用：`out/music/sources/com/mojawa/mjbluetoothlib/MJCommandValue.java:833-939,1146-1313`
- Music 电量 UI 语义：`out/music/sources/com/mojawa/music/home/connected/viewmodel/MJConnecteUiViewModel.java:697-749`
- Music 特征选择：`out/music/sources/com/mojawa/mjbluetoothlib/MJCommandValue.java:941-1033`

`starclip_protocol.py` 包含帧构造、解析及自测，可直接用 `--parse-hex` 解析以后抓到的通知。
