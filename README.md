# AllowAllRotations

一个 Xposed / LSPosed 模块：让声明为固定竖屏（PORTRAIT / NOSENSOR）的应用（典型如 Bilibili、系统桌面 Launcher）也能在自动旋转时直接切到 **180° 倒置竖屏**，并且方向锁锁定在 180° 时保持 180°，不再需要“先用浏览器转 180° 再锁定”的繁琐操作。

## 原理

Android 默认只在平板等大屏设备上接受传感器给出的 180° 旋转（config_allowAllRotations），而固定竖屏应用（PORTRAIT）在方向锁定时会被强制回到 0°。本模块通过三层协同解决：

1. **强制允许 180°**：替换 Resources.getBoolean，让 config_allowAllRotations 一律返回 true。
2. **方向请求改写**：拦截 AMS / ActivityRecord / WindowContainer 等各层的 setOrientation，把 PORTRAIT / SENSOR_PORTRAIT（以及桌面容器的 NOSENSOR）改写成 USER_PORTRAIT，让框架“愿意”在两个竖屏方向之间跟随传感器。
3. **出口兜底**：在 DisplayRotation.rotationForOrientation 的出口处，根据自动旋转或方向锁把固定竖屏的结果修正为 0°/180°，覆盖 OEM（如 MIUI）在方向请求链路上的私有改动。

## 支持范围

- Android 9（API 28）及以上，已在小米 6（MIUI 10）验证。
- 依赖 Xposed / LSPosed 框架，作用域为 android（system_server）进程。

## 安装

1. 安装 LSPosed（或兼容的 Xposed 框架）。
2. 安装本模块 APK。
3. 在 LSPosed 管理器中启用本模块，并确保作用域勾选了 **系统框架（android / system_server）**。
4. 重启手机。

## 使用方法

- **自动旋转**：打开系统自动旋转，把手机倒置，固定竖屏应用会直接切到 180°。
- **方向锁定**：把屏幕锁定在 180°，固定竖屏应用会保持 180°。

## 调试

模块会向 logcat 输出带 AllowAllRotations: 前缀的日志，可用以下命令过滤：

    adb logcat | findstr AllowAllRotations   # Windows
    adb logcat | grep AllowAllRotations      # Linux / macOS

关键日志：

- rewrite ...：方向请求被改写；
- fallback ...：出口兜底把结果修正为 180° 或用户锁定角度；
- rotation-in / rotation-out：方向决策的输入输出与系统状态。

日志已做节流（同一类日志 1.5 秒内只打印一次），不会刷屏。如需更安静，可调大 Main.java 中的 LOG_INTERVAL_MS。

## 项目结构

    app/src/main/java/com/example/allowallrotations/Main.java  # 模块入口与全部 Hook 逻辑
    app/src/main/AndroidManifest.xml                           # Xposed 模块声明（作用域 android）

## 免责声明

本模块需要解锁 Bootloader 并刷入第三方框架（LSPosed / Xposed），可能导致系统不稳定或失去保修。请自行评估风险后使用。

