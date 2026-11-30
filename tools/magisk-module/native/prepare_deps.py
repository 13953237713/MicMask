#!/usr/bin/env python3
"""下载模块原生部分的固定依赖到 third_party/（sha256 不符直接失败）。不在运行时下载任何东西。
  zygisk.hpp   topjohnwu/zygisk-module-sample（ISC）
  ShadowHook   bytedance/android-inline-hook（MIT）
思路参照 GlassMic（lm060719/glassmic-module，GPL-3.0）scripts/prepare_deps.py。"""
import hashlib, io, json, pathlib, sys, tarfile, urllib.request

HERE = pathlib.Path(__file__).resolve().parent
DEST = HERE / 'third_party'


def get(url):
    req = urllib.request.Request(url, headers={'User-Agent': 'MicMask-build'})
    return urllib.request.urlopen(req, timeout=120).read()


def main():
    lock = json.loads((HERE / 'deps.lock.json').read_text(encoding='utf-8'))
    tag = lock['shadowhook_tag']
    urls = {
        'zygisk.hpp': f"https://raw.githubusercontent.com/topjohnwu/zygisk-module-sample/{lock['zygisk_commit']}/module/jni/zygisk.hpp",
        'shadowhook.tar.gz': f'https://codeload.github.com/bytedance/android-inline-hook/tar.gz/refs/tags/{tag}',
    }
    DEST.mkdir(exist_ok=True)
    for name, url in urls.items():
        cached = DEST / (f'shadowhook-{tag}.tar.gz' if name == 'shadowhook.tar.gz' else name)
        data = cached.read_bytes() if cached.exists() else get(url)
        digest = hashlib.sha256(data).hexdigest()
        if digest != lock['sha256'][name]:
            sys.exit(f'sha256 不符：{name} {digest}')
        cached.write_bytes(data)
        if name == 'shadowhook.tar.gz':
            prefix = f"android-inline-hook-{tag.lstrip('v')}/"
            with tarfile.open(fileobj=io.BytesIO(data)) as ar:
                for m in ar.getmembers():
                    rel = m.name[len(prefix):] if m.name.startswith(prefix) else None
                    if not rel or not m.isfile() or not (rel.startswith('shadowhook/src/main/cpp/') or rel == 'LICENSE'):
                        continue
                    t = (DEST / f'shadowhook-{tag}' / rel).resolve()
                    if not str(t).startswith(str(DEST.resolve())):
                        sys.exit('不安全的压缩包路径')
                    t.parent.mkdir(parents=True, exist_ok=True)
                    t.write_bytes(ar.extractfile(m).read())
    print('依赖已校验：', ', '.join(urls))


if __name__ == '__main__':
    main()
