# PhoneCam

把闲置 Android 手机变成 RTSP / ONVIF 网络摄像机。

## 功能

- RTSP 推流（H.264，自动码率），支持前置/后置摄像头、分辨率与帧率选择
- ONVIF 设备发现与控制（WS-Discovery + ONVIF 服务）
- 麦克风音频推流（AAC/G.711，按需）
- HTTP 快照 `/snapshot.jpg`
- 叠加层 OSD：时间水印、文字水印（位置、字号可调）
- 输出方向旋转、前置镜像（OpenGL 管线）
- 用户名/密码 访问鉴权
- 前台服务常亮推流，熄屏自动暂停/恢复

## 使用

1. 安装 APK 并授予相机（推流音频时还需麦克风）权限
2. 打开「推流开关」
3. 在客户端使用界面显示的地址：
   - RTSP：`rtsp://<手机IP>:8554/stream1`
   - ONVIF：`http://<手机IP>:8080/onvif/device_service`
   - 快照：`http://<手机IP>:8080/snapshot.jpg`
4. 可在「设置」中配置分辨率、帧率、OSD、鉴权、旋转等

> 端口以应用内实际显示为准。

## 构建

要求 JDK 17+、Android SDK（compileSdk 36）。

```bash
./gradlew assembleRelease
```

产物位于 `app/build/outputs/apk/release/`。发布签名通过项目根目录下未入库的 `keystore.properties` 提供：

```properties
storeFile=/abs/path/phonecam-release.jks
storePassword=***
keyAlias=phonecam
keyPassword=***
```

没有该文件时生成的 release APK 未签名，仅可用于本地调试构建（`assembleDebug`）。

推送 `v*` 标签会触发 GitHub Actions 签名构建并发布 Release（使用仓库 Secrets：`KEYSTORE`（base64）、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`）。

## 许可

[MIT](LICENSE)
