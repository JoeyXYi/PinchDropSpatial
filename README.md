# PinchDrop Spatial

**原作与素材**　本项目基于希彼赫（XBH，GitHub 用户 xibihe）为 Apple Vision Pro 创作的 PinchDrop。「从照片里捏起颜色，张手展开场景」的交互构想，以及四组摄影作品、配套高斯模型和道具，均来自原作。[原项目 xibihe/PinchDrop](https://github.com/xibihe/PinchDrop)

原作代码与文档采用 PolyForm Noncommercial 1.0.0 许可。随附照片、模型和道具可与 PinchDrop 一起用于非商业体验，单独复用素材或商业使用请联系原作者。[使用声明](./NOTICE) · [许可证](./LICENSE)

在 PICO 头显里，捏住一张照片，它的颜色会从画面里飞出来，跟着你的手在掌心流动。张开手，颜色从指间倾泻，照片里的地方在眼前展开。PICO 版使用 Kotlin 和 PICO Android Spatial SDK 6.2.8 原生实现，已在 PICO OS 6.2.0 上验证。四个场景随应用打包，安装后可离线体验。

## 从源码构建 APK

1. 克隆本仓库，或在 GitHub 选择 **Code → Download ZIP** 并解压。用 Android Studio 打开含有 `gradlew` 的项目根目录。
2. 准备 JDK 17 或 21，在 Android Studio 的 SDK Manager 安装 **Android SDK Platform 36** 和 **Android SDK Platform-Tools**。首次构建需要联网以下载 Gradle 和项目依赖。也可以在命令行通过 `ANDROID_HOME` 指定 Android SDK。
3. 在项目根目录运行下面的命令。仓库已包含 Gradle Wrapper、照片和场景模型。

   **macOS / Linux**

   ```sh
   ./gradlew :app:assembleDemo
   ```

   **Windows PowerShell**

   ```powershell
   .\gradlew.bat :app:assembleDemo
   ```

构建产物为 `app/build/outputs/apk/demo/app-demo.apk`。这是使用本机 Android 开发密钥签名的侧载体验包。要安装到头显，开启开发者模式，通过 USB 连接电脑，在头显中允许 USB 调试，然后运行以下命令。安装后在头显应用库中打开 **PinchDrop**。

```sh
adb install -r app/build/outputs/apk/demo/app-demo.apk
```

## 第一次体验

- **直接看场景**　选择一个场景，点 **预览展开**。这是最快的入口，手边无需准备手机。
- **亲手捏取**　点 **虚拟照片**，按提示允许手部追踪。在照片上方先张开手，再用拇指和食指捏住。听到收齐提示音后，保持捏合并移动手掌，观察颜色如何跟手流动，再张手把它们倒出去。
- **换个角度看**　展开后可转头观察，或点 **调整位置** 改变场景的距离和高度。点 **重置** 可以再玩一次。

## 从手机里的照片捏取

iPhone 和 Android 手机都可以，系统相册就够了。头显用三个角定位手机上的照片，全程无需安装手机应用或蓝牙配对。

1. 在头显选择一个场景，把下方同名原图存到手机，用系统相册完整显示四边。也可以在电脑上打开源码里的扫码页，用手机相机扫码取得原图。[手机扫码页源码](./phone/open-on-phone.html)
2. 放稳手机，在头显点 **对准手机**。张开手掌，用食指尖依次轻贴照片的 **左下角 → 右下角 → 右上角**。每个角停约一秒，听到提示音或看到步骤切换后再移动。如果照片有黑边，取照片与黑边相接的角。
3. 三点完成后，移开食指，检查头显里的四个角标是否贴合照片。在照片上方张手、捏住，听到收齐提示音后张手即可展开场景。移动手机后需重新对准。

| 头显中的场景 | 手机上打开的照片 |
| --- | --- |
| 北京 · 银杏 | [银杏原图](./phone/photos/00-autumn.jpg) |
| 塞里雅兰瀑布 | [瀑布原图](./phone/photos/02-waterfall.jpg) |
| 伊尔库茨克 · 粉色雪夜 | [雪夜原图](./phone/photos/10-snow.jpg) |
| 伊尔库茨克 · 湖畔 | [湖畔原图](./phone/photos/11-lake.jpg) |

## 开发验证

在项目根目录运行单元测试和 Android lint。测试覆盖三点对准、捏取和松手判定，以及掌心粒子到倾泻效果的衔接。

```sh
./gradlew :app:testDebugUnitTest :app:lintDemo
```
