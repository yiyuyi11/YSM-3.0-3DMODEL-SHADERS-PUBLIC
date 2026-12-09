# 佩丽卡模型导入验证
使用本分支发布的 YSM jar、jar 内 META-INF/native/ysm.dll、对应版本的 Minecraft 客户端库和 Java 21 编译运行 ImportCheck.java。运行类为 com.elfmcys.ysm.format.parser.ImportCheck，参数依次为解出的 DLL 和 pelica.vrm 的绝对路径。模型旁保留原有配置和动画。该验证调用人形模型导入器，检查主体网格、颜色和高光图集、动画以及 NPR 包。

2026-12-05 的 Windows 离线结果：进程退出码 0，动画字符串长度 5,214,490，NPR 包 7,281,491 字节。本次检查未启动游戏画面。

同次使用 Gradle 离线构建了 FitBox、Guard 和 TestBots，三者与原发布文件的 SHA-256 一致。
