# Shizuku 安装与授权教程

> **先说重点：Shizuku 是千问大小姐的重要运行依赖。**
> 后台虚拟屏操作（AI 在后台帮你操作 App、不抢主屏）、Shizuku 命令行（ADB Shell）、长按组合键监听等能力，都需要 Shizuku 已启动并授权。
> 不安装 Shizuku 也能正常聊天和使用前台手机操控；但想要完整的后台操作能力，建议按本教程装好并授权。

Shizuku 是独立开源软件（由 RikkaApps 开发），**和千问大小姐没有隶属关系**，只是本应用会调用它提供的系统能力。请只从官方渠道下载。

- [Shizuku 官网](https://shizuku.rikka.app/)
- [Shizuku 官方下载（GitHub Releases）](https://github.com/RikkaApps/Shizuku/releases)
- [Shizuku 官方启动指南](https://shizuku.rikka.app/guide/setup/)

---

## 一、安装 Shizuku

1. 打开上面的官网或 GitHub Releases，下载最新版 Shizuku APK。
2. 安装后打开 Shizuku，按页面提示查看当前状态。

---

## 二、启动 Shizuku（三选一）

### 方法 A：免 Root，无线调试启动（推荐 Android 11 及以上）

1. 打开手机「设置 → 关于手机」，连续点击版本号 7 次，开启开发者选项。
2. 进入「开发者选项」，打开 **USB 调试** 和 **无线调试**。
3. 手机连上 Wi-Fi，打开 Shizuku，点击 **通过无线调试启动**。
4. 按 Shizuku 提示完成配对：可以在开发者选项的「无线调试 → 使用配对码配对设备」里找到配对码，输入到 Shizuku 的配对弹窗中。
5. 配对成功后返回 Shizuku 主页面，点击启动；Android 13 及以上系统可能会弹出“允许通知/允许调试”之类的确认，选择允许即可。
6. 看到 Shizuku 显示“正在运行”即启动成功。

> 无线调试启动在手机重启后通常会失效，需要重新打开 Shizuku 按同样步骤启动一次；无线调试端口可能每次变化，按 Shizuku 页面提示重新配对即可。

### 方法 B：连接电脑启动（适合不方便无线调试的手机）

1. 在开发者选项打开 USB 调试。
2. 用数据线把手机连到电脑。
3. 打开 Shizuku，按页面指引通过 ADB 启动（电脑端需要已安装 adb 工具）。

### 方法 C：Root 用户

1. 手机已经获取 Root 权限（如 Magisk / KernelSU）。
2. 打开 Shizuku，在启动方式里选择 Root 启动并授权即可。
3. 重启手机后仍需要打开 Shizuku 确认服务在运行。

---

## 三、给千问大小姐授权

1. 确认 Shizuku 处于“正在运行”状态。
2. 打开千问大小姐，进入 **设置 → 权限检查**。
3. 找到 **Shizuku 授权**，按提示允许千问大小姐使用 Shizuku。
4. 如果弹出 Shizuku 授权窗口，勾选“始终允许”并确认。
5. 按需到 **助手设置 → 本地工具** 打开：
   - **后台虚拟屏**：让 AI 在后台操作 App，不占用你的主屏。
   - **Shizuku 命令行（ADB Shell）**：让 AI 执行受控的系统命令（默认关闭，高危命令会先确认）。
6. 回到权限检查页，确认「Shizuku 授权」显示正常。

---

## 四、常见问题

**Q：为什么显示“Shizuku 未运行或未授权”？**
先打开 Shizuku 确认服务正在运行；如果刚重启过手机，需要重新启动 Shizuku。然后到千问大小姐的权限检查页重新授权。

**Q：不装 Shizuku 可以用吗？**
可以。普通聊天、内嵌预览、结构化卡片、前台手机操控、提醒等功能不依赖 Shizuku；受影响的主要是后台虚拟屏、Shizuku 命令行等高级能力。组合键监听在 Shizuku 未授权时会尝试用无障碍兜底。

**Q：重启手机后后台操作不能用了？**
正常现象，免 Root 的无线调试启动在重启后会停止，重新打开 Shizuku 启动一次即可。

**Q：手机把 Shizuku 后台杀掉了？**
在系统电池设置里把 Shizuku 和千问大小姐都设为不限制后台/允许自启动，并锁定后台任务。

**Q：安全吗？**
Shizuku 通过官方支持的方式调用系统能力；但授权后应用能执行更强操作，请只给信任的应用授权。千问大小姐执行有副作用的命令前会弹出确认，模型不能自行绕过。

---

## 五、官方资料

- Shizuku 官网：<https://shizuku.rikka.app/>
- 官方启动指南：<https://shizuku.rikka.app/guide/setup/>
- GitHub：<https://github.com/RikkaApps/Shizuku>