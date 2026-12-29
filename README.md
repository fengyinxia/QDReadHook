# 起点轻读 · QDReadHook

[![Android](https://img.shields.io/badge/Android-7.0%2B-brightgreen)](https://www.android.com)
[![Release](https://img.shields.io/github/v/release/fengyinxia/QDReadHook)](../../releases)
[![Download](https://img.shields.io/github/downloads/fengyinxia/QDReadHook/total)](../../releases)

起点阅读 Xposed / LSPosed 增强模块：签到与奖励辅助、界面定制、内容净化，内置 Material You 设置页，全部功能按需开关。

> ⚠️ 当前适配起点 **7.9.490 / 2046**（部分逻辑兼容 7.9.428 / 1706）。宿主版本更新后需重新核对混淆类与方法签名，部分功能可能失效。

![截图](Screenshots/1.jpg)

## ✨ 功能

- **自动操作** — 自动签到、免广告领取奖励辅助（DexKit 定位，带失败回退；开启「免广告领取奖励」时自动附带福利页版本回退，宿主 ≥ 1917 生效）
- **页面定制** — 「我」Tab 菜单、底部导航、主页/书架选项（含书架-猜你喜欢）、搜索选项（含 AI 找书、搜索栏猜你想搜），自由隐藏不需要的入口
- **阅读体验** — 章评原图入口、图片地址弹框、音频导出 / 复制地址、评论复制、章末组件动态发现与隐藏、会员卡背景展示调整
- **内容净化** — 小红点去除、11 项广告拦截、15 项拦截选项
- **高级设置** — 拦截选项按需勾选（宿主包名已固定为 `com.qidian.QDReader`）

模块已声明 `xposedscope`（推荐应用包含起点读书）。所有新增功能默认关闭，需在设置页手动开启。

## 📦 安装与使用

1. 在 [Releases](../../releases) 下载最新 APK 并安装。
2. 在 LSPosed 中启用模块，并将起点阅读加入作用域。
3. 打开「起点轻读」设置页，按需开启功能。
4. 「我」Tab 与底部导航：先由起点上报菜单目录，再在子页勾选隐藏项（导航目录需开启自定义底部导航并重启起点）。
5. 在起点翻到章节末尾，模块会自动记录遇到的章末组件。回到「章末」开启自定义，勾选要隐藏的项目。
6. 在多选页点击「保存」，再手动重启起点使设置生效。

> **注意：GDT 广告拦截会停用广点通初始化，可能影响原生视频奖励回退，默认不勾选。**

## 🛠️ 构建

| 项目 | 版本 |
| --- | --- |
| JDK | 21 |
| Gradle / AGP / Kotlin / KSP | 8.7 / 8.5.2 / 1.9.22 / 1.9.22-1.0.17 |
| compileSdk / targetSdk / minSdk | 33 / 32 / 24 |

主要依赖：YukiHookAPI 1.0.92、DexKit 2.0.3、Material Components、AndroidX Preference。

```powershell
.\gradlew.bat :app:assembleDebug --no-daemon --console=plain --max-workers=4
```

产物位于 `app/build/outputs/apk/debug/app-debug.apk`。SDK 路径在 `local.properties`，私有签名配置在 `keystore.properties`（不存在时使用标准 Debug 签名）。

正式发布时，按根 `build.gradle` 中的 `appVersionName` 创建并推送同名的 `v*` 标签，例如 `v1.0.3`。`.github/workflows/release.yml` 会在 JDK 21 下使用 Secrets 中的正式签名执行 `:app:assembleRelease`，自动汇总上一标签以来的提交，并将 APK 与更新日志发布到对应的 GitHub Release。

## 📁 项目结构

```
app/src/main/java/cn/xihan/qdds/
├── HookEntry.kt            # 模块入口与初始化
├── MainActivity.kt         # MD3 设置主页
├── OptionEditor.kt         # 多选项目编辑
├── SettingsViews.kt        # 设置界面组件
├── MeTabCatalogProvider.kt # 受限菜单目录上报
└── hooks/                  # 按功能划分的 Hook 实现
    ├── AdBlockHook.kt          # 广告拦截
    ├── AdditionalFeatureHooks.kt # 界面与净化类 Hook 汇总安装
    ├── AutoSignHook.kt         # 自动签到
    ├── ChapterCommentHook.kt   # 章评增强
    ├── ChapterEndHook.kt       # 章末组件动态发现与隐藏
    ├── CatalogReporter.kt      # 后台同步新增的菜单和章末组件
    ├── HomeSearchHook.kt       # 主页 / 书架 / 搜索定制（含书架-猜你喜欢）
    ├── InterceptHook.kt        # 通用拦截
    ├── NavigationHook.kt       # 小红点与底部导航
    ├── MeTabHook.kt            # 我 Tab 自定义
    ├── MemberBackgroundHook.kt # 会员卡背景
    ├── RewardAdHook.kt         # 免广告领取奖励辅助
    ├── WelfareLegacyHook.kt    # 福利中心 jssdk.versionCode 临时回退
    ├── OptionHookScope.kt      # Hook 作用域与定位/安装封装
    ├── HookStartup.kt          # 启动期安装（后台 DexKit，防 ANR）
    ├── HookMethodCache.kt      # 方法定位缓存
    └── HookSupport.kt          # 安全日志与工具
```

## ⚙️ 实现说明

- 界面 Hook 仅安装在宿主主进程；子进程直接跳过。
- 启动时先安装明确目标与缓存目标，未缓存的定位任务在首帧后由单一后台线程补查，主线程不等待 DexKit，避免启动 ANR。
- 方法缓存存于宿主私有目录，校验宿主版本、APK 身份与规则版本，失效后自动后台补查。
- 菜单隐藏仅交换菜单标题，不触碰账户信息与未读计数；宿主无法改写设置与隐藏名单。
- 章评音频导出至 `Music/QDReader`（Android 10+ 走 MediaStore）。
- 「免广告领取奖励」会 Hook 旧 `showRewardVideo` 奖励回调并关闭相关广告 Activity；回调分发成功仅说明前端收到回调，不代表服务端已发奖到账。`GDT` 广告拦截可能影响原生视频奖励流程。
- 「WelfareLegacyHook」跟随「免广告领取奖励」开关、仅在宿主版本码 ≥ 1917 时安装：同时 Hook `QDBrowserFragment` 与 `QDBrowserProxyFragment` 的 `onPageFinished(String)`，仅在当前页面匹配 `/new/welfareCenter` 路由或标题为「福利中心」时把 `window.jssdk.versionCode` 改为 `'1706'`，不改 UA、`clientVersion` 或能力表；页面销毁或跳走后不影响其他 H5。多段连看广告（`showRewardMultiVideo`）与阅读页原生福利任务不走该单次广告链，不在覆盖范围内。

## ❓ 常见问题

**功能开了没效果？**
确认模块已在 LSPosed 启用、起点在作用域内，且修改设置后重启了起点。宿主版本不在适配范围内时，部分 Hook 会静默失效。

**免广告开启后某些任务仍弹出真实广告？**
福利页多段连看广告（`showRewardMultiVideo`）是独立的阶梯解锁组件，不走 `showRewardVideo` 单次广告入口，免广告版本回退不覆盖它。

**首次启动后部分拦截没生效？**
首次无缓存时，启动期拦截可能赶不上本次调用，属预期行为；后台定位完成后重启即可。

**Android 13 单色主题？**
图标已适配单色层，但未做对应系统的真机验证。

## 📄 其他

本项目仅供学习交流使用，请于下载后 24 小时内删除。
