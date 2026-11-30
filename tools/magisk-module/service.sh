#!/system/bin/sh
# MicMask 模块：开机完成后每 3 s 把白名单从 /dev/micmask 同步到 /data/adb/micmask（重启后由 post-fs-data 还原）
# 与模块目录（Zygisk loader 在 /dev 读不到时的回退副本）。
MODDIR=${0%/*}
D=/dev/micmask
P=/data/adb/micmask
mkdir -p $P
(
  while true; do
    if [ -f $D/targets.txt ] && ! cmp -s $D/targets.txt $P/targets.txt 2>/dev/null; then
      cp -f $D/targets.txt $P/targets.txt.tmp && mv -f $P/targets.txt.tmp $P/targets.txt
      cp -f $D/targets.txt $MODDIR/targets.txt
      chmod 0644 $MODDIR/targets.txt
    fi
    sleep 3
  done
) &
