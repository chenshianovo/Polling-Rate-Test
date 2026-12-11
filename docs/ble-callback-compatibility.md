# 系统连接参数回调兼容说明（未发布）

本改动以 Android 8.0 及以上手机为兼容范围，不以品牌或 Root 为前提。系统没有返回参数时仍可正常记录回报率、原始 payload 和报告计数。“应用可以继续使用”不等于“所有手机都会提供全部蓝牙参数”。用户授权后于 2026-11-06 完成本地编译、单元测试和 Lint；测试包 `GamepadRate-1.5.0-ble-compat-debug.apk` 等待用户安装验证，未推送或发布到 GitHub。已发布的 1.5.0 Release APK 不包含此改动。

## 为什么原来的 CSV 是空值

先沿导出链路检查 `PacketCsvWriter` → `ConnectionMetadata` → `BleGattClient.connectionMetadata()`。导出器会写入快照里的所有字段，原采集端却直接把连接间隔、外设延迟和监督超时写成空字符串。因此问题在采集能力，改列名或 CSV 写入逻辑无法产生真实数值。

SDK 35 的 `android.jar` 没有公开 `onConnectionUpdated`，但部分 AOSP 系统实现已有同签名的非 SDK 回调，并会从系统蓝牙服务转发。现在在原 `BluetoothGattCallback` 子类声明该方法，不加 `@Override`，不反射调用隐藏接口，也不调用隐藏的父类方法。Java 的 `@Override` 只是编译期检查；能否收到回调取决于手机运行时是否有对应转发。方法缺失或系统未转发时，它只是没有被调用，字段保持未知。没有根据 SDK 版本号、手机品牌或回报率猜测支持情况。

代码路径为 `onConnectionUpdated()` → `BleConnectionParameters.onCallback()` → `connectionMetadata()` → `PacketRateSession` 快照 → `PacketCsvWriter`。所有观测仍在原 GATT 工作线程处理，先校验来源是当前连接且仍连接中，旧连接回调不会污染新设备。新连接会清空旧观测。构建配置另有保留规则，避免启用 release 混淆后删除或重命名兼容回调入口；本次未开启混淆。

## 采纳规则与字段

仅采纳状态码为 `0` 且处于以下范围的系统回调。单位按 Android 接口定义转换，保留小数；绝不从数据包间隔、ATT MTU 或设备偏好参数推算。

| 参数 | 回调范围与单位 | CSV 参数名 |
| --- | --- | --- |
| interval | 6–3200，每单位 1.25 毫秒 | 蓝牙连接间隔_毫秒 |
| latency | 0–499，连接事件数 | 外设延迟_连接事件数 |
| supervisionTimeout | 10–3200，每单位 10 毫秒 | 链路监督超时_毫秒 |
| 最后成功回调来源 | 成功后为 `onConnectionUpdated`，此前为空 | 连接参数确认来源 |
| 最后成功观测时间 | `elapsedRealtimeNanos`，无成功观测则为空 | 连接参数确认时间戳_elapsedRealtime_纳秒 |
| 最近回调结果 | 原始整数状态码；成功但值越界时仍为 0，获取状态标记“回调值无效” | 连接参数最近回调状态码 |
| 最近任意回调时间 | 包含失败回调，使用相同单调时钟 | 连接参数最近回调时间戳_elapsedRealtime_纳秒 |

“连接参数获取状态”区分“未获取（系统尚未回调）”“回调确认”“回调值无效”和带状态码的“回调失败”。无回调不等于系统确定不支持，也可能是尚未发生参数更新。失败不会擦掉最近确认的数值或伪造新的确认时间；界面会提示保留最近确认值。CSV 中分析旧值时应同时查看状态与两个时间字段。

每次参数或状态变化都沿用原不可变快照机制，接收行仍引用当时的“蓝牙连接快照编号”。导出后的快照、旧采样和原始 payload 不随新回调变化。文件头是键值表，新增参数无需改变采样列结构，CSV 格式仍为 2。

## LL 长度与 Root

LL 发送/接收最大长度仍留空，状态为“系统GATT回调未提供”。ATT MTU 不是 LL 包长。Root 授权本身不会给 `BluetoothGattCallback` 增加 LL 数据长度回调；读取 HCI 日志、注入系统蓝牙进程或修改系统均不属于本次“只读取系统回调”的实现。没有为获取这些字段新增 Root 请求或修改系统设置。

## 验证范围

新增测试覆盖：未回调、成功、数值边界与单位换算、小数不受手机区域格式影响、失败保留最后成功值、重连重置、快照冻结，以及中文 CSV 中状态/来源/时间与原始接收行编号的关联。已执行 `assembleDebug testDebugUnitTest lintDebug`：62 项测试通过，0 失败、0 错误、0 跳过；Lint 0 错误、5 条既有警告。测试 APK 的包名、版本及签名已核对，版本仍为 1.5.0 / code 6，可通过手机文件管理器打开后覆盖同签名旧版；App 内 OTA 会拒绝相同 versionCode，不能用它安装此测试包。

后续真机需要分别验证能回调和不回调的系统、断开重连/切换设备、记录期间参数变化、失败后保留值、CSV 快照对应关系。不回调的手机应保持“未获取”并能正常开始、暂停、导出。不能把某个品牌一次成功视为全部型号的兼容保证。

## 官方依据

- [Android BluetoothGattCallback](https://developer.android.com/reference/android/bluetooth/BluetoothGattCallback)：当前文档列出 `onConnectionUpdated`，但更高版本文档不会使现有 SDK 35 或旧手机自动具备公开接口。
- [AOSP BluetoothGattCallback](https://android.googlesource.com/platform/frameworks/base/+/a890d7b328dc436999d7de4f8a1dc3337b5c7944/core/java/android/bluetooth/BluetoothGattCallback.java) 与 [BluetoothGatt 转发实现](https://android.googlesource.com/platform/prebuilts/fullsdk/sources/android-31/+/refs/heads/main/android/bluetooth/BluetoothGatt.java)：旧系统存在非 SDK 回调的实现依据，不代表所有厂商系统都相同。
- [非 SDK 接口限制](https://developer.android.com/guide/app-compatibility/restrictions-non-sdk-interfaces)：非 SDK 接口不是稳定兼容契约，因此仅实际成功回调才能作为采集成功的依据。
