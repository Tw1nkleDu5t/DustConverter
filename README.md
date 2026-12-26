# DustConverter · 尘转音（ChenZhuanYin）

尘转音：纯本地离线 Android 加密音频还原工具，支持 NCM / KWM / XM / MG3D / UC / TM 等格式，零权限、不联网、自动整理标签与封面。

**零权限、不联网、不上传任何文件**——所有解析、解密、标签写入都在设备本机完成。

> **法律提示**：仅限个人合法持有文件的格式还原与备份兼容，与任何音乐平台无关联、无授权。使用前请阅读 [免责声明](DISCLAIMER.md)。

- 包名：`com.stardust.musicconverter`
- 版本：0.8.12（versionCode 6）
- 兼容：Android 8.0+（minSdk 26 / targetSdk 29）
- 权限：**无任何权限**（Manifest 中不含 INTERNET / READ_EXTERNAL_STORAGE 等）

## 支持格式

| 来源 | 扩展名 |
|---|---|
| 网易云 NCM | `.ncm` |
| 酷我 KWM | `.kwm` |
| 酷狗 XM | `.xm` |
| 咪咕 MG3D | `.mg3d` |
| 虾米 UC | `.uc` |
| 天天 TM | `.tm0` / `.tm2` / `.tm3` / `.tm6` |

开启「深度嗅探」后，还会按文件头识别改过扩展名的 `.bin` / `.dat` / `.nc` / `.mflac` / `.mgg` / `.encrypted` / `.bak` / `.tmp`。

## 主要功能

- **四种整理意图**：整理进音乐库（按歌手/专辑归档）、原地还原、按歌手归档、单目录智能命名；也可逐项自定义模板与输出策略。
- **本地智能决策**：无损流优先原样保留，自动识别有损转码场景，写入 ID3 / FLAC 标签与内嵌封面，输出文件名与目录可预览。
- **去重与记录**：按文件大小 + 头部指纹判重，避免重复还原；转换记录持久化，支持改名后识别、按时间淘汰与手动删除记录（不删音频）。
- **记忆目录**：SAF 授权目录自动记住上次选择，重启自动恢复扫描；授权失效可一键重授权，支持清空记忆目录与上次选择。
- **可解释链路**：每首曲目展示 5 步还原链路、耗时与本地决策说明；失败条目可查看具体原因。
- **试听与外放**：内置播放器试听、系统播放器打开、可选 TTS 播报，亮/暗/跟随系统三套外观。

## 构建

需要 JDK 8+、Android SDK（推荐 platform `android-35`、build-tools `36.0.0`，脚本会自动回退到本机已安装的最高版本），在 **Windows Git Bash** 中运行：

```bash
export ANDROID_HOME=/c/Users/<you>/AppData/Local/Android/Sdk   # 或设置 ANDROID_SDK_ROOT
bash build_apk.sh
```

产物：`ChenZhuanYin-0.8.12.apk`。首次构建会自动生成调试签名 `echovault-debug.jks` 并备份到 `keystore/`；**签名密钥不可提交到仓库**，若需与已安装版本覆盖升级，请自行保留同一份 keystore。

## 验证

`test/` 内含 5 套纯 Java 断言程序与官方 `test.ncm` 样本：

```bash
mkdir -p out/verify
S=src/com/stardust/musicconverter
javac -encoding UTF-8 -source 8 -target 8 -d out/verify \
  $S/NcmCore.java $S/TagWriter.java $S/JsonLite.java \
  $S/SmartOrganizer.java $S/IntentPresets.java $S/OtherFormats.java test/*.java
java -cp out/verify com.stardust.musicconverter.VerifyCore test/test.ncm
java -cp out/verify com.stardust.musicconverter.VerifyExtra
java -cp out/verify com.stardust.musicconverter.VerifyFlacBlocks
java -cp out/verify com.stardust.musicconverter.VerifyOther
java -cp out/verify com.stardust.musicconverter.VerifyTagRobust
```

## 隐私

应用不申请网络权限，不含任何统计、上报或第三方 SDK；所有音频与元数据仅在本机处理，输出写入用户通过系统文件选择器授权的目录。

## 免责声明

本工具仅供**个人合法持有文件的格式还原与备份兼容**，不联网、不绕过任何在线鉴权或付费限制，与任何音乐平台无关联、无授权。音频版权归原权利人所有，使用者须自行确保合法权利并遵守当地法律与平台条款；软件按「原样」提供，使用前请备份重要文件。

详见 [DISCLAIMER.md](DISCLAIMER.md)；应用内「设置 → 关于 → 查看完整免责声明」同样提供完整文本。

## 许可证

[MIT](LICENSE)
