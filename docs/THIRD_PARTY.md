# 第三方组件与许可

[返回项目首页](../README.md) · [依赖配置](../app/build.gradle) · [随应用分发的许可和声明](../app/src/main/assets/licenses/)

## 终端、编辑器与应用工具

| 组件 | 许可或声明 |
| --- | --- |
| AndroidX Activity、ViewPager、ExifInterface | Apache-2.0 |
| Termux terminal-view / terminal-emulator | [上游许可](../third_party/termux/UPSTREAM-LICENSE.md) · [Apache-2.0](../third_party/termux/Apache-2.0.txt) · [GPL-3.0](../third_party/termux/GPL-3.0.txt) |
| Sora Editor 与语言模块 | LGPL-2.1 |
| juniversalchardet | MPL-1.1 / GPL / LGPL |
| RE2/J、MTSX 高亮正则 | [RE2/J 许可](../app/src/main/assets/licenses/RE2J-LICENSE.txt) · [正则库许可](../app/src/main/assets/licenses/REGEX-LICENSE.txt) |
| ARSCLib、apksig | Apache-2.0 |
| smali / baksmali | BSD-3-Clause |
| desugar_jdk_libs | GPL-2.0 with Classpath Exception |
| Shizuku API | [MIT](../app/src/main/assets/licenses/Shizuku-API-MIT.txt) |
| APKS 分包匹配 | [来源说明](../app/src/main/assets/licenses/APKS-targeting-NOTICE.txt) · [bundletool 许可](../app/src/main/assets/licenses/bundletool-Apache-2.0.txt) |
| OAID 协议参考 | [来源说明](../app/src/main/assets/licenses/OAID-NOTICE.txt) · [MulanPSL-2.0](../app/src/main/assets/licenses/Android_CN_OAID-MulanPSL2.txt) |

终端模块基于 Termux 提交 `8629e632fcb95da272221be327db653fb24befe9`。两个模块的 Java 源码在本地编译，修改涉及文本选择、PTY 文件描述符管理和进程退出前的输出处理。原生库沿用上游版本。上游源码、AAR 和[修改说明](../third_party/termux/NOTICE.md)保存在 [third_party/termux](../third_party/termux/)。

## 归档与压缩

- ZIP 使用 zip4j（Apache-2.0）。
- 7z 使用 Apache Commons Compress 和 XZ。项目调整了 LZMA2 解码器的字典内存限制。参见[上游源码包](https://repo.maven.apache.org/maven2/org/apache/commons/commons-compress/1.28.0/commons-compress-1.28.0-sources.jar)、[构建脚本](../gradle/commons-compress.gradle)、[许可](../app/src/main/assets/licenses/COMMONS-COMPRESS-LICENSE.txt)和[声明](../app/src/main/assets/licenses/COMMONS-COMPRESS-NOTICE.txt)。
- RAR 读取使用 Junrar。项目保留了 [UnRAR 许可条款](../third_party/licenses/JUNRAR-LICENSE.txt)、[分卷读取修改说明](../third_party/junrar/README.md)和[测试样例来源](../app/src/androidTest/assets/rar-fixtures/README.md)。
- Zstandard 相关许可见 [Zstd JNI](../app/src/main/assets/licenses/ZSTD-JNI-LICENSE.txt) 和 [Zstd](../app/src/main/assets/licenses/ZSTD-LICENSE.txt)。

## 网络存储

FTP 使用 [Apache Commons Net 的 FTP 客户端](../gradle/ftp.gradle)，SSH/SFTP 使用 JSch，SMB 使用 jcifs-ng，HTTPS WebDAV 使用 OkHttp 和系统证书信任库。
