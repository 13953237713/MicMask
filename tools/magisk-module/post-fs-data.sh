#!/system/bin/sh
# MicMask 模块：开机早期（zygote 之前）建「进程内供音」共享通道 /dev/micmask。
#   pcm         192128 字节（micmask_shm.h 的 MmPcm）：属主 MicMask uid、组 shell、0664
#   stat        4160 字节（MmStat）：0666，目标应用进程里的读取端写自己的消费者槽
#   targets.txt 白名单（App / 注入服务写，service.sh 同步到 /data/adb/micmask 持久化）
#   status      模块状态（文本）
# 只有这几个文件与目录打 micmask_shm 标签（sepolicy.rule）；文件大小变了要同时改 native/micmask_shm.h。
MODDIR=${0%/*}
D=/dev/micmask
PKG=com.taocrypt.micmask
PCM_SIZE=192128
STAT_SIZE=4160
CTX=u:object_r:micmask_shm:s0

AUID=$(awk -v p=$PKG '$1==p {print $2; exit}' /data/system/packages.list 2>/dev/null)
case "$AUID" in ''|*[!0-9]*) AUID=0 ;; esac

mk() { # 文件 大小：已存在且大小对就保留（重刷模块不重启的情况），否则重建为全 0
  if [ ! -f "$1" ] || [ "$(stat -c %s "$1" 2>/dev/null)" != "$2" ]; then
    rm -f "$1"
    dd if=/dev/zero of="$1" bs="$2" count=1 2>/dev/null || truncate -s "$2" "$1"
  fi
}

mkdir -p $D
mk $D/pcm $PCM_SIZE
mk $D/stat $STAT_SIZE
if [ ! -f $D/targets.txt ]; then
  if [ -f /data/adb/micmask/targets.txt ]; then cp -f /data/adb/micmask/targets.txt $D/targets.txt
  elif [ -f $MODDIR/targets.txt ]; then cp -f $MODDIR/targets.txt $D/targets.txt
  else : > $D/targets.txt; fi
fi
MV=$(sed -n 's/^version=//p' $MODDIR/module.prop)
MC=$(sed -n 's/^versionCode=//p' $MODDIR/module.prop)
{ echo "module=$MV"; echo "module_code=$MC"; echo "app_uid=$AUID"; echo "pcm=$PCM_SIZE"; echo "stat=$STAT_SIZE"; echo "boot=$(date +%s)"; } > $D/status

chown 0:0 $D; chmod 0755 $D
chown $AUID:2000 $D/pcm $D/targets.txt $D/status; chmod 0664 $D/pcm $D/targets.txt $D/status
chown $AUID:2000 $D/stat; chmod 0666 $D/stat
chcon $CTX $D $D/pcm $D/stat $D/targets.txt $D/status 2>/dev/null || {
  # 标签打不上（sepolicy.rule 没生效）：记一行，App 会看到 status 里的 selinux=fail 并回退
  echo "selinux=fail" >> $D/status
}
mkdir -p /data/adb/micmask
