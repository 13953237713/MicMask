#!/usr/bin/env python3
"""官网 JSON-LD 注入 softwareVersion（round16）。

用法：python3 tools/site_version.py <版本号或空> <html>...
在每个 html 的 SoftwareApplication JSON-LD 里，紧接 "operatingSystem" 那一行插入（或替换）"softwareVersion"。
版本号由 pages.yml 从 GitHub API 的 releases/latest（正式版，Latest）取，去掉前缀 v；取不到（空串）就不写这个字段，
不再在 site/index.html 里硬编码（以前写死 2.0.0，发新版后一直不对）。
"""
import re
import sys


def main():
    if len(sys.argv) < 3:
        print(__doc__); sys.exit(2)
    ver = sys.argv[1].strip().lstrip('v')
    if not re.fullmatch(r'[0-9A-Za-z.+-]{1,40}', ver or ''):
        print(f'site_version: 版本号无效（{sys.argv[1]!r}），不写 softwareVersion'); return
    for p in sys.argv[2:]:
        s = open(p, encoding='utf-8').read()
        s2 = re.sub(r'\n(\s*)"softwareVersion":\s*"[^"]*",?', '', s)
        s2, n = re.subn(r'(\n(\s*)"operatingSystem":\s*"[^"]*",)', lambda m: f'{m.group(1)}\n{m.group(2)}"softwareVersion": "{ver}",', s2, count=1)
        if n == 0:
            print(f'site_version: {p} 里没找到 "operatingSystem"，跳过'); continue
        open(p, 'w', encoding='utf-8').write(s2)
        print(f'site_version: {p} softwareVersion = {ver}')


if __name__ == '__main__':
    main()
