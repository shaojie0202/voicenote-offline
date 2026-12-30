# 声笺 VoiceNote

离线中英双语语音输入 Android App，基于 [TinyASR](https://github.com/dkaraush/tinyasr) 端侧语音识别引擎。所有识别在本机完成，不联网、不上传音频、不收集个人数据。

## 功能

- **实时语音输入**：按住开始说话，边说边出字，结束一键复制；支持普通话 / English 切换。
- **导入音频识别**：从手机选择 mp3 / m4a / wav / ogg 等音频，按句自动判别普通话 / English 并路由到对应模型，边处理边显示，带进度与取消。
- **英文按词分词**、**段落输出**、**结果自动滚动**、**一键复制 / 清空**。
- 完全离线：5 个模型内置于 `app/src/main/assets/`（未压缩）。

## 技术栈

- Android 原生 View / Activity，`minSdk 24`，`compileSdk / targetSdk 36`
- JNI + CMake 链接 `native/arm64-v8a/libtinyasr.a`（Rust 交叉编译，arm64-v8a）
- 音频解码：`MediaExtractor` + `MediaCodec`，重采样为 16 kHz 单声道 float PCM
- 语言检测：`tinylid.bin`，段落模型：`tinypar.tpar`，VAD：`silero_vad.onnx`
- 原生库已满足 Google Play 16 KB 页面对齐要求

## 构建

```bash
export JAVA_HOME=<JDK 17>
export ANDROID_HOME=<Android SDK，含 platform 36 / build-tools 36.0.0 / NDK 27.2.12479018>
./gradlew assembleDebug      # 调试 APK
./gradlew assembleRelease    # 正式签名 APK（需自行配置 keystore）
```

## 下载安装

直接下载已正式签名的 [百度网盘分享包](https://pan.baidu.com/s/1bfxj24Bn6n9mo9923F5xgw?pwd=vcw2)（提取码 `vcw2`，含 VoiceNote-v2.3.apk、中文安装说明与商店素材；arm64-v8a，Android 7.0+），或用上方命令自行构建。

> 安装包内含 5 个离线模型（约 82 MB），首次启动会解压到应用私有目录，请预留约 200 MB 存储空间。

正式签名密钥与密码不包含在本仓库中，请自行生成并妥善保管；丢失后无法向同一包名发布更新。

## 主要源码

| 文件 | 说明 |
|---|---|
| `app/src/main/java/com/voicenote/offline/MainActivity.java` | 主界面、权限、录音、导入、复制 |
| `app/src/main/java/com/voicenote/offline/AutoTranscriber.java` | 导入音频切句、语言路由、边处理边显示 |
| `app/src/main/java/com/voicenote/offline/AudioDecoder.java` | 解码与 16 kHz 重采样 |
| `app/src/main/java/com/voicenote/offline/TinyAsrEngine.java` | JNI 接口封装 |
| `app/src/main/cpp/tinyasr_jni.cpp` | TinyASR / tinylid C API 接入 |
| `app/src/main/cpp/CMakeLists.txt` | NDK 构建与 16 KB 对齐链接参数 |

## 致谢

本 App 的离线语音识别能力来自 **TinyASR**，由 **Telegram** 工程师团队开源并维护，在此致以特别感谢：

- 引擎源码：<https://github.com/dkaraush/tinyasr>
- 模型与权重：<https://huggingface.co/TelegramMessenger/TinyASR>
- 配套组件：`tinylid`（语种识别）、`tinypar`（长文本分段）、`Silero VAD`（语音活动检测）

声笺 VoiceNote 是独立的第三方应用，**与 Telegram 无隶属、背书或合作关系**；「Telegram」及「TinyASR」相关名称与商标归其各自权利人所有。

## 许可证

TinyASR 引擎与模型文件采用 Apache-2.0 许可证，版权归 Telegram 及上游贡献者所有，详见上游仓库的 LICENSE 与模型卡；本仓库的应用代码与资源按仓库所列许可证使用，并保留上述上游版权与致谢声明。
