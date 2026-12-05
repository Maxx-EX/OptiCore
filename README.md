# OptiCore（光学核心）

Android 专业相机。Kotlin 管界面与会话，C++ 管像素，OpenGL ES 3.1 管显示。

不是滤镜壳子——RAW 解马赛克、线性 DNG 封装、多帧堆栈、3D LUT 都在 native 层自己实现。

## 现状

| 模块 | 状态 |
|---|---|
| OC-Bayer | 黑电平、双通道插值去马赛克（自研，未用 AMaZE/VNG） |
| OC-Fuse | 时域平均堆栈（3/5 帧，无运动对齐，仅静止场景） |
| OC-Color | 相机矩阵链、ACES 近似色调曲线、3D LUT（内置 8 组 + .cube 导入） |
| OC-Detail | 亮度域 USM，边缘保护 |
| OC-IO | DNG 1.4 LinearRaw 写入；JPEG 走系统编码器 |

未接入：HEIF 容器与 10-bit 输出。原因是硬件编码现实——绝大多数 SoC 只有 HEVC Main10 解码，没有 Main10 编码，软编 12MP 要 2–5 秒，体验上不成立。这一步等有明确需求再补 ISOBMFF 写入器。

## 三种拍摄模式

- **标准** — 全自动曝光与对焦，只留取景、滤镜、变焦、快门与相册入口。滑杆与参数芯片隐藏，避免误触。
- **专业** — 展开 EV / ISO / 快门 / WB / 对焦五条手动轴。手动曝光走 `CONTROL_MODE_OFF`，此时 AE 与 AWB 必须同时置 OFF，否则 camera3 会抛 `IllegalArgumentException`。
- **录像** — 1080p30 H.264，MediaRecorder 直连摄像机 Surface，预览不经过 GL 调色；停止后写入 `Movies/OptiCore`。录音权限可选，拒绝则录无声视频。

## 交互

- 底部托盘整块深色底，控制区分三行：变焦/定时 → 模式 → 相册·快门·切换。信息不再压在画面上。
- 变焦：1×/2×/3× 档位、双指捏合、双击在 1× 与 2× 间切换。预览与出片同步裁剪。
- 闪光灯：关 / 自动 / 强制 / 手电筒四态，作用在 `CONTROL_AE_MODE` 与 `FLASH_MODE`。
- 切换镜头：快门右侧独立按钮，前摄自动镜像预览。
- 录像：快门变录制键，托盘上方独立计时行。停止后落 `Movies/OptiCore`。
- 横竖屏：解锁方向，横屏自动压缩托盘、收起直方图与变焦行；出片方向按 `sensorOrientation - displayRotation` 归正。若个别 ROM 的预览变换提示不一致，可在设置里用「方向 +90」逐级补偿。

## 三条采集路径

运行时探测 `CameraCharacteristics` 后自动选择：

1. **RAW16** — 设备同时满足 `LEVEL_3`、`RAW_SENSOR`、`MANUAL_SENSOR`。走完整 Bayer 域管线，可直出 DNG。
2. **YUV_420_888** — 大多数机器的实际路径。解码到线性光后进同一条尾段处理，DNG 输出为 3 通道 LinearRaw（不伪造 CFA）。
3. **GPU / NEON 回退** — 显示侧调色全部在片元着色器完成，直方图靠 160×90 离屏 FBO 回读，不额外开流。

## 已放弃的部分

按项目铁律，不做 V4L2 直采与 I2C 寄存器强读。这两条路在商用 SoC 上（ISP 前端由厂商私有驱动配置）基本走不通，写进去只会变成永远跑不起来的死代码。RAW 能力靠 `Camera2` 合规极值 + 完整 Metadata 解析拿到。

## 性能预算

- 预览/视频单帧：1080p60 ≤10 ms，4K30 ≤22 ms，只做空间域处理，不做时域堆栈。
- 静态照片：12MP 3 帧堆栈，预算 400–800 ms。
- 天玑 700 这类中端 SoC：预览锁 1080p，静态走 12MP，堆栈默认 3 帧。

## 构建

```bash
export JAVA_HOME=/path/to/jdk17
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleDebug
```

需要 SDK 33、NDK 25.2、CMake 3.22。产物 `app/build/outputs/apk/debug/app-debug.apk`，ABI 为 arm64-v8a 与 armeabi-v7a。

## 已知问题

- 多帧堆栈没有做帧间对齐。手持移动会产生重影，只适合静止场景或依靠机身防抖。金字塔 LK 光流在计划内但未实现。
- DNG 的 `ColorMatrix1` 由 `COLOR_CORRECTION_TRANSFORM` 经 sRGB→XYZ 复合后反推，与原厂固件写入的矩阵存在偏差，极端色域下可见色偏。
- LSC / DPC 表未从 `/vendor/etc/camera/` 提取，RAW 在第三方软件中的边角亮度与坏点校正弱于原厂。
- 峰值对焦与斑马纹在片元着色器里做，基于外部纹理采样，边缘精度受预览分辨率限制。
- 录像不叠滤镜：MediaRecorder 拿的是摄像机原始 Surface，绕过了 GL 管线。要带滤镜需要改成 `MediaCodec` + 双 Surface 的 EGL 共享上下文，工作量另算。
- 崩溃日志写在外部私有目录 `last_crash.txt`，下次启动会在左上角提示，长按可查看栈。

## 1.3.0 变更

- 取景比例改为按 SurfaceTexture 实际变换矩阵判定旋转，90° 变换不再被当成 16:9，画面不再横向拉伸。
- 拍照方向：后摄 `(sensor - deviceRotation)`、前摄 `(sensor + deviceRotation)` 并镜像出片；设置面板新增"照片方向"手工补偿 0/90/180/270。
- 闪光灯：手动曝光（AE 关闭）下强制闪光改为直接下发 `FLASH_MODE_SINGLE`，手电筒态在专业模式同样常亮，可用于"一直开着灯拍照"。
- 场景自适应引擎（原创）：取景回读按 YCbCr 双阈值统计肤色占比，慢速 EMA 平滑后分两档——人像降饱和/降对比/轻暖保肤色，物体升饱和/加对比并叠加亮度高频局部对比（边缘感知，色度不动，不出彩边）。成片沿用同一组参数。
- 录像：GL 侧 tee 直通 MediaRecorder 输入面，滤镜、变焦、曝光全部进片；计时行改为 `● REC mm:ss`。
- 回放：内置播放器（倍速 0.5×/1×/1.5×/2×、暂停、按比例居中不拉伸），点缩略图即播。
- 触摸：托盘提到最上层、取景覆盖层不参与触摸、控件按下有缩放反馈，修掉"按钮点不动"。
- 横屏：顶部信息坞收紧内边距，隐藏变焦行与直方图，快门缩到 64dp。

## 1.3.1 变更

- 取景定格：旋转 / 切后台后窗口面会重建，旧 `SurfaceTexture` 和相机会话还挂在废弃的面上，画面就停在最后一帧。现在重建前先释放旧纹理与 Surface，并把新面接回会话（`attachPreview` 换面即重建会话）。
- 看门狗：2 秒收不到新帧就自动重建一次预览会话，宁可闪一下不定格。
- 横屏布局：设置面板独立成层——竖屏从底部升起（最多半屏、可滚动），横屏从右侧滑出（330dp 窄栏、整屏高），不再把托盘顶到全屏、把取景框挤没。
- 横屏拉伸：比例按 `(hint 旋转) XOR (补偿角)` 判定，横竖屏都按实际纹理方向取宽高比。
- 滑杆脱离托盘，浮在托盘上方，调参数不再压掉取景高度。

## 官网

- 仓库内 `docs/` 即官网源码（纯静态，无依赖），GitHub Pages 已指向该目录
- 自定义域名：`wuding.us.ci`（`docs/CNAME`）
- 即时预览：https://maxx-ex.github.io/opticore-site/

DNS 需在域名面板加一条记录：

| 类型 | 主机记录 | 记录值 |
| --- | --- | --- |
| CNAME | wuding | maxx-ex.github.io |

生效后到仓库 Settings → Pages 勾选 Enforce HTTPS。

## 许可

Apache-2.0。作者：无定工作室（Null Sector）。