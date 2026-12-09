# PICO 照片窗口与眼手交互

本页以 PICO Spatial SDK 6.3.4 和 PICO Developer Center 1.5.1 为准，2026 年 12 月 10 日核对了官方文档、示例与本机安装版本。已有设备测试另见[验证记录](verification.md)。

## 照片库的窗口和控件

PICO 的官方示例展示了共享空间的默认窗口配置，SDK 提供 `SpatialLaunchActivity` 和可挂载到 Activity 的 `SpatialActivityDelegate`。拾景的启动入口是继承 AndroidX `ComponentActivity` 的 `MainActivity`。应用启动时，`PortalApp.onCreate()` 在 PICO 上调用 `PhotoLibraryWindow.register()`。支持空间窗口的系统通过 `Application.launch` 注册 `DefaultWindowContainer`，在 `PicoTheme` 中显示照片面板。打开应用时，`MainActivity` 在自己的窗口调用 `SpatialActivityDelegate.Companion.newInstance(this).setSpatialContent()`。旧版 PICO 在同一 Activity 内显示兼容照片面板，普通 Android 手机则进入照片发送页。[应用与窗口注册](../android/app/src/main/kotlin/io/github/boulea7/photoportal/PhotoLibraryWindow.kt) · [启动分流](../android/app/src/main/java/io/github/boulea7/photoportal/MainActivity.java) · [PICO 空间内容委托 API](https://developer.picoxr.com/spatial-api/6.3.4/spatialui/platform/com.pico.spatial.ui.platform.stub.delegate/-spatial-activity-delegate/set-spatial-content.html) · [官方示例清单](https://github.com/Pico-Developer/PICO-Spatial-SDK-Sample-SpatialUI/blob/38b48fce94d0a8ddcedf1a98ee8aa4ef27fb4742/app/src/main/AndroidManifest.xml)

首页标题右侧是「图库」和「更多」，下方横贯整行的是「拾取眼前照片」。默认宽度下，左侧「从手机发送原图」提供「连接手机」，发现设备后可在「选择手机」下直接点名称。右侧显示当前照片缩略图。收到手机照片后，左侧的「对齐并拾取」进入标定。窗口变窄时，手机投送区排在前面，已收缩略图和操作显示在同一列。[首页布局](../android/app/src/main/kotlin/io/github/boulea7/photoportal/PhotoLibraryPanel.kt) · [设备列表与收件操作](../android/app/src/main/kotlin/io/github/boulea7/photoportal/PhoneConnectionPanel.kt)

点「拾取眼前照片」后，有 OpenXR 相机接口的设备在沉浸空间显示「屏幕取景」。接口缺失时，应用回到共享空间的「窗口取景」，由用户点「两秒后取景」、检查裁片并确认。[两种取景的操作与权限](demo.md#拾取眼前照片)

| 部位 | PICO 提供 | 拾景负责 |
| --- | --- | --- |
| 照片库窗口 | PICO OS 在共享空间打开可移动的平面窗口并绘制底层材质。 | `MainActivity` 的清单指定默认窗口 660 × 468 dp、`style=1` 和 `materialbackground=1`。应用负责浅色衬底、照片、文字和选中标记。进入沉浸空间时另开 `PortalXrActivity`。[拾景清单](../android/app/src/main/AndroidManifest.xml) · [默认窗口 API](https://developer.picoxr.com/spatial-api/6.3.4/spatialui/foundation/com.pico.spatial.ui.foundation.dsl/-default-window-container.html) |
| 连接、二维码与高级 IP | Spatial UI 提供 `Sheet`、`AlertDialog`、按钮和输入框。系统合成底窗和浮层的材质。权限弹窗与文件选择器由系统绘制。 | 配对码、中继列表、手动地址和错误提示共用浅色主题。输入框接受系统键盘，取消和返回都应能收起当前浮层。[PICO 主题与材质](https://developer.picoxr.com/document/spatial-ui/theme/) · [Sheet API](https://developer.picoxr.com/spatial-api/6.3.4/spatialui/design/com.pico.spatial.ui.design.windows/-sheet.html) |
| 视线、捏合与键盘焦点 | 系统在应用进程外绘制 `spatialHoverEffect`。佩戴者看向控件时可见高光，捏合才触发点击。设计指南给出的交互热区为 56 × 56 dp。 | 自定义照片项可按官方示例使用 `clip(shape).spatialHoverEffect().clickable { … }`。点击后更新选择，实体键盘焦点单独显示。浏览照片和填写 IP 无需读取原始眼动数据。沉浸场景访问原始视线时另需用户授权。[悬停 API](https://developer.picoxr.com/spatial-api/6.3.4/spatialui/foundation/com.pico.spatial.ui.foundation.hover/spatial-hover-effect.html) · [照片项示例](https://github.com/Pico-Developer/PICO-Spatial-SDK-Sample-SpatialUI/blob/38b48fce94d0a8ddcedf1a98ee8aa4ef27fb4742/app/src/main/java/com/pico/spatialui/sample/pages/FeedsPage.kt#L102) · [热区尺寸](https://developer.picoxr.com/document/spatial-design/unit/) · [视线追踪权限](https://developer.picoxr.com/zh/document/spatial-sdk/eye-tracking/) |

## 在 Developer Center 运行并检查悬停

1. 在仓库根目录运行 `./android/gradlew -p android :app:assembleDebug`。给 PICO Space Pro 开启开发者模式和 USB 调试，连接电脑并在头显允许调试。在设备开发者选项中确认拾景启用了高清 UI 渲染，空间界面特效依赖该模式。[构建环境](../CONTRIBUTING.md) · [PDC 连接指南](https://developer-cn.picoxr.com/document/pico-unity-quickstart/pdc-basic-info/) · [高清 UI 渲染](https://developer.picoxr.com/zh/document/spatial-sdk/enable-high-resolution-ui-rendering/)
2. 在 PDC 选中目标头显，打开「应用管理 → 安装本地应用」，选择 `android/app/build/outputs/apk/debug/app-debug.apk`。在头显应用库打开「拾景」，或在 PDC「自定义命令」运行 `shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p io.github.boulea7.photoportal`。先确认照片窗口和系统桌面可以同时看见。[PDC 自定义命令](https://developer-cn.picoxr.com/document/unreal/create-and-debug-adb-commands/)
3. 头显与电脑在同一局域网时，在 PDC「快捷工具 → 投屏」建立投屏，在头显允许。打开首页右上的「图库」，放下手柄，用视线在两张照片间来回移动，观察上一项高光消退、下一项亮起。捏合一张，检查回到首页时是否显示所选照片。投屏看不到的高光由佩戴者在镜片内确认。[PDC 截屏、录屏与投屏](https://developer-cn.picoxr.com/document/unity/quick-tools/)
4. 从首页「连接手机」打开设备列表，再回首页，从「更多 → 其他连接方式」展开「配对码与二维码」或「输入中继地址」。检查标题、确认按钮、关闭与返回，分别在明亮和较暗背景旁观察窗沿与文字。有实体键盘时，另测 Tab 切换焦点、输入地址和 Enter 确认。注明头显系统、APK、输入方式和佩戴者实际所见。
