# DualStackLab · 双栈 Lab

DualStackLab 是一款 Android 双窗口文件管理器。左右两窗可以分别打开目录或压缩包。例如，在左窗打开下载的 ZIP，在右窗打开相册目录，就能把选中的照片直接解压到相册。

支持 Android 8.0 及以上系统。日常文件管理无需 Root，本地操作可离线使用。

## 常用操作

| 想做什么 | 怎么操作 |
| --- | --- |
| 在两窗之间传文件 | 在一侧打开目标目录，在另一侧长按文件，选择「复制」或「移动」 |
| 选择多个文件 | 侧滑一行即可选中或取消选中。要选一整段，先选中第一项，点底栏「连选」，再点最后一项 |
| 在当前目录快速找文件 | 长按底栏「同步」，输入关键词。点「取消」恢复之前的列表位置 |
| 打开最近目录和书签 | 从底栏向上滑。点选的目录会在当前窗口打开 |
| 跳转或复制路径 | 点顶部路径输入地址，长按复制完整路径 |
| 核对文件是否一致 | 长按文件，打开「属性 → 校验」，粘贴 SHA-256、CRC32、MD5 或 SHA-1 进行比对 |

**过滤示例**　在下载目录输入 `/\.mp4$` 只看 MP4 文件，输入 `!临时` 排除名称中含“临时”的项目。要查找子目录里的文件或搜索文本内容，使用右上角的「搜索」。

## 主要功能

- **文件管理**　批量处理文件，比较两窗目录，查找重复文件，按占用空间排列目录。传输遇到重名时可覆盖、另存或跳过。
- **压缩包**　在当前窗口浏览 ZIP，直接编辑包内文本或把文件复制到另一窗。支持 ZIP、7z 分卷压缩和批量解压。RAR 支持浏览与解压。
- **网络存储**　支持 SFTP、SMB、HTTPS WebDAV 和 FTP。通过 SSH 连接服务器时，选择「SSH（SFTP）」，可用账号密码或私钥登录。
- **应用与安装包**　查看已安装应用，提取 APK，安装 APKS 分包，检查签名，浏览和编辑 APK 资源、DEX 与 Smali。
- **文本与终端**　支持语法高亮、编码切换、正则查找替换和大文件分段编辑。内置终端可运行 Shell 脚本和兼容的 Android ELF 程序。
- **图片与视频**　在目录或压缩包中左右滑动切换图片。视频支持全屏、倍速和长按加速，最高 3 倍速。
- **界面外观**　可切换浅色、深色和跟随系统，选择渐变或雾面玻璃主题。浅色模式下还可以自定义背景图片和模糊程度。

## 使用提示

首次打开时，按提示授予所需的存储权限。访问受限目录时，可按设备情况使用系统目录授权、Shizuku 或 Root。

- **删除会永久移除文件。** 处理重要文件前请先备份。编辑 ZIP 还需要为重建压缩包预留空间。
- 远程文件请先复制，核对后再删除来源。操作失败时，在「更多 → 传输日志」查看原因。导出的日志可能包含文件名和路径。

## 从源码构建

准备 JDK 17 和 Android SDK Platform 37，配置 `ANDROID_HOME` 或在 Android Studio 中打开项目根目录。仓库自带 Gradle Wrapper，首次构建需要联网下载依赖。

| 环境 | 在项目根目录执行 |
| --- | --- |
| Windows PowerShell | `.\gradlew.bat :app:assembleDebug` |
| macOS / Linux | `./gradlew :app:assembleDebug` |

安装包生成在 `app/build/outputs/apk/debug/app-debug.apk`。正式构建请参阅[签名配置](docs/SIGNING.md)。

<details>
<summary>运行测试和静态检查</summary>

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug
./gradlew :app:connectedDebugAndroidTest
```

Windows 下将 `./gradlew` 换成 `.\gradlew.bat`。第二条命令会创建测试文件并操作应用界面，请使用模拟器或专用测试设备。

</details>

## 许可与项目记录

项目采用 [GNU GPL v3.0](LICENSE)。另见[第三方组件与许可](docs/THIRD_PARTY.md)、[历史发布说明](docs/releases/)和[提交记录](https://github.com/llf24123/DualStackLab/commits/main/)。
