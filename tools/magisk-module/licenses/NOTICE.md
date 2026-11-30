# MicMask 模块第三方声明

| 组件 | 用途 | 许可 |
| --- | --- | --- |
| [GlassMic](https://github.com/lm060719/glassmic-module)（c33b2d2） | 进程内供音的结构参考与部分代码改写：Zygisk loader 结构、AudioRecord / AAudio / OpenSL 录音 hook、按流读取器与重采样（`native/backend.cpp`、`native/opensl.cpp`、`native/reader.h`、`native/loader.cpp`） | GPL-3.0（`glassmic-GPL-3.0.txt`） |
| [ShadowHook](https://github.com/bytedance/android-inline-hook) v2.0.1 | inline hook（静态链进 `libmicmask_zyg.so`；`libshadowhook_nothing.so`） | MIT（`shadowhook-MIT.txt`） |
| [zygisk-module-sample](https://github.com/topjohnwu/zygisk-module-sample) `zygisk.hpp`（7bb941ac） | Zygisk API 头文件 | ISC（`zygisk-ISC.txt`） |

MicMask 本身为 GPL-3.0-or-later，源码见 https://github.com/Taocrypt/MicMask （模块原生源码在 zip 的 `native/` 目录，依赖由 `native/prepare_deps.py` 按 `deps.lock.json` 固定 sha256 下载）。
