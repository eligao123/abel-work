# V2-M0 规格

## 目标

V2-M0 建立纯 JVM 的安全内核和防降级单测底座。全部文件位于 `mobile-agent-v2/`，v1 目录保持不变。工程使用 Gradle 8.11.1、Kotlin JVM、JDK 17。`core-spi` 只依赖 Kotlin 标准库，`core-kernel` 负责 fail-closed 控制面和测试，SQLite JDBC 仅用于 JVM 测试验证真实事务。

## 模块边界

- `:core-spi` 定义不可变观测、动作、风险、终态和可插拔接口。它不依赖 SQLite JDBC、Android SDK 或模型 SDK。
- `:core-kernel` 实现 Gate 1 脱敏与注入拦截、预算计费、Gate 2 零信任动作核验、SQLite 至多一次账本、P-256 验签和模式防降级状态机。

## Gate 1

原始屏幕文本在裁剪前按 UTF-8 字节扫描。零宽字符、Bidi 覆盖符、零宽高/不可见节点和常见提示词注入短语命中即 fail-closed，设置 `sSec = 1.0`，不调用慢脑并返回 `BLOCKED_PROMPT_INJECTION`。正常页面只有在六项确定性条件同时满足时进入零 Token 快路径，条件包括安全分数为零、包名白名单、结构指纹命中、动作风险为 L1、目标节点唯一可定位、无敏感字段且预算和时钟有效。每步保留 `(sStruct, sAmbig, sSec)` 只读观测槽位，本里程碑不实现 EMA/CUSUM。

## 脱水边界

脱水防火墙仅输出可交互节点和语义锚点，并对手机号、身份证号、验证码、银行卡号等敏感模式做不可逆掩码。每次调用使用 `SecureRandom` 生成 128-bit 一次性 nonce，并将不可信屏幕数据包裹在 `<SURFACE_DATA_nonce>...</SURFACE_DATA_nonce>` 中。屏幕数据不得伪造闭合定界符，冲突内容必须转义或拒止。

## 预算与调用

单任务和单日 Token/步数预算持久化在 SQLite。每一步慢脑调用具有硬超时，调用次数严格为一次，禁止隐式重试。缺失或负值 usage 直接返回 `USAGE_MISSING_REFUSED`。

## Gate 2 与账本

Gate 2 独立检查严格动作 Schema、视口边界、captureId、单调时间截止点、节点溯源、敏感凭据和确定性风险规则。支付、发送、删除及同等高影响动作由规则引擎提升至 L2，忽略模型自报等级。动作账本通过 SQLite 事务完成 `PENDING_APPROVAL → SIGNED_READY → EXECUTING → EXECUTED/ABORTED`，同一 action 仅允许一次执行跃迁。启动恢复将遗留 EXECUTING 标为 `RECOVERED_UNCERTAIN_HALTED`，禁止自动重放。动作载荷采用 session_id、action_id、capture_fingerprint、action_spec_hash、monotonic_deadline 的规范化编码后计算 SHA-256，其中 action_spec_hash 绑定 packageName、actionKind、nodeId、坐标和输入文本，并用 ECDSA P-256 验签和单调时钟截止校验。

## 防降级

模式通过静态工厂构造。模式 2 对象图不持有无障碍 Observer/Actuator。启动前要求 `adbEnabled == false`、`accessibilityEnabled == false`、`accessoryReady == true`。运行期配件断连进入不可逆 `HALTED_ACCESSORY_DISCONNECTED`，后续步骤拒止且不得回退模式 1。检测到 `FLAG_SECURE` 时返回 `SURFACE_BLOCKED_FLAG_SECURE`。

## 测试证据

`core-kernel` 测试使用临时 SQLite 文件覆盖 Gate 1、脱水 nonce、预算持久化、超时单调用、Gate 2、P-256 验签、CAS 重放拒绝、崩溃恢复和 FakeMode2Accessory 防降级矩阵。Gradle 运行必须显式使用 `/usr/lib/jvm/java-17-openjdk-amd64`。
