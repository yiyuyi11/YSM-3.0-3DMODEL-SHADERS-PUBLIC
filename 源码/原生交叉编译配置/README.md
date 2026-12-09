# 原生库编译（在 Linux 上编 Windows 的 ysm.dll 和 Linux 的 libysm.so）

`源码/YSM原生分支源码` 是 native-merge 仓库 pelica 分支 `b9fbe4a5`，组成如下：
- 官方 YesSteveModel-Native `e284742`；
- v18 的原生改动：弹簧物理、形态键；
- 本项目的原生改动：弹簧修正、防穿模、LOD。

native ABI 是 `0.1.3-unstable`，导出符号 `YSM_ABI_0_1_3_unstable`，必须和同一版 YSM jar 配对。

## 工具链

v19.14 起，两个原生库都用开发组的参考工具链编译：`hermetic-toolchain-linux-x64`，包含 TomatoPuddin clang 23.1.6、cmake、
conan、ninja、nasm，以及带 libc++ 的 sysroot。

这套工具链只限开发组内部使用（见它的 NOTICE），本包不附带，需要的话向开发组要。

解压时只需要以下部分，约 1 GB：
- `cmake/`、`conan/`；
- `tool/`；
- `sysroot/x86_64-linux-gnu`、`sysroot/x86_64-windows-msvc`。

v19.13 及以前用的是 LLVM 21 的 clang-cl 加 xwin 的 Windows SDK，为它做的两处改动已经撤回，源码与官方一致：
- 给 proxy 打的补丁；
- 存储模块建库时的 `noreplace` 改写。

## 命令

在 `YesSteveModel-Native` 源码目录里执行：

```bash
TC=<解压后的 hermetic-toolchain-linux-x64>
CACHE=<conan 缓存目录>          # 内存小的机器在 $CACHE/global.conf 里写 tools.build:jobs=3
bash ./bootstrap.sh setup --toolchain "$TC" --cache "$CACHE"
bash ./bootstrap.sh build win-x64 --toolchain "$TC" --cache "$CACHE"
bash ./bootstrap.sh build linux-x64 --toolchain "$TC" --cache "$CACHE"
```

第一次要把 33 个依赖库一起编，8 核机器上每个平台约 11～16 分钟。

产物：
- `build/win-x64-release/modules/lib-jni/ysm.dll`：只依赖系统 DLL，CRT 和 libc++ 都是静态链接；
- `build/linux-x64-release/modules/lib-jni/libysm.so`：需要 glibc 2.18 或更新。

两个文件都放进 YSM 分支源码的 `src/main/resources/META-INF/native/`，再编 jar。编 jar 时用 `YSM_NATIVE_PATH` 指向这个
`libysm.so`，因为编译时要用它生成内置模型索引。
