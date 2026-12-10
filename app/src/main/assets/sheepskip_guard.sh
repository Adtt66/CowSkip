#!/system/bin/sh
# 可选 root 一次性恢复；只处理牛跳跳组件，绝不替换其它无障碍服务。
# 新主服务已经是 SelectToSpeakService，不再补回退役的 SkipService/旧附加服务。
PKG=com.sheepskip.app
MAIN=$PKG/com.google.android.accessibility.selecttospeak.SelectToSpeakService
LEGACY=$PKG/$PKG.SkipService
PREFS=/data/user/0/$PKG/shared_prefs/a11y_recovery_ledger.xml

[ "$1" = "once" ] || exit 0
# 凭据存储在首次解锁前不可读；有限等候解锁，而不是开机立即退出。
i=0
while [ ! -r "$PREFS" ] && [ "$i" -lt 90 ]; do
  sleep 2
  i=$((i + 1))
done
[ -r "$PREFS" ] || exit 0
# 尊重应用内明确关闭，未曾授权过也不主动开启。
grep -q 'name="explicit_off" value="true"' "$PREFS" && exit 0
grep -q 'name="last_known_on" value="true"' "$PREFS" || exit 0
# Only the owner user is supported by this root bootstrap.
pm grant --user 0 "$PKG" android.permission.WRITE_SECURE_SETTINGS || exit 0
cmd deviceidle whitelist +"$PKG" >/dev/null 2>&1

# 复用历史 settings 就绪等待，最多 60 秒，随后退出而非常驻。
i=0
while [ "$i" -lt 60 ]; do
  out=$(settings get secure accessibility_enabled 2>&1)
  case "$out" in
    0|1|null) break ;;
    *) sleep 1; i=$((i + 1)) ;;
  esac
done
[ "$i" -lt 60 ] || exit 0

current=$(settings get secure enabled_accessibility_services 2>/dev/null) || exit 0
others=""
old_ifs=$IFS
IFS=:
for entry in $current; do
  case "$entry" in
    ""|null|"$MAIN"|"$LEGACY"|"$PKG/.SkipService") ;;
    *) others="${others:+$others:}$entry" ;;
  esac
done
IFS=$old_ifs
# 历史强制重绑：摘除本组件再补回，其他服务名单保持不变。
settings put secure enabled_accessibility_services "$others" || exit 0
sleep 1
# 重读台账，避免等待期间用户明确关闭后又被开启。
if grep -q 'name="explicit_off" value="true"' "$PREFS"; then exit 0; fi
# 重读列表，保留这一秒内其它服务的变更。
latest=$(settings get secure enabled_accessibility_services 2>/dev/null) || exit 0
case "$latest" in null) latest="" ;; esac
case ":$latest:" in
  *":$MAIN:"*) ;;
  *) settings put secure enabled_accessibility_services "${latest:+$latest:}$MAIN" || exit 0 ;;
esac
settings put secure accessibility_enabled 1
# Main application reconnects the authenticated event-driven privileged guard.
am start-foreground-service --user 0 -n "$PKG/.KeepAliveService" >/dev/null 2>&1

# 仅补自己的厂商豁免项；非 ColorOS 不创建该键。
exempt=$(settings get secure accessibility_turn_off_skip_package 2>/dev/null)
case "$exempt" in
  null) ;;
  *) case ":$exempt:" in
       *":$PKG:"*) ;;
       *) settings put secure accessibility_turn_off_skip_package "${exempt:+$exempt:}$PKG" ;;
     esac ;;
esac
exit 0
