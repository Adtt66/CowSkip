#!/system/bin/sh
# 可选 root 开机增强：仅用户主动安装到 service.d 后执行，不是应用恢复的必要条件。
# 继承历史一次性入口，不恢复已于 2026-11-13 取消的常驻循环。
GUARD=/data/adb/service.d/sheepskip_guard.sh
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 90 ]; do
  sleep 2
  i=$((i + 1))
done
[ -f "$GUARD" ] && sh "$GUARD" once
exit 0
