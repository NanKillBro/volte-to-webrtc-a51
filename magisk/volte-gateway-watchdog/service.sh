#!/system/bin/sh
# Optional thin Magisk watchdog for wall-mounted Galaxy A51 (:app-gateway).
PKG="dev.voltewebrtc.gateway"
SVC="$PKG/.service.GatewayForegroundService"
ACT="$PKG.ACTION_START"

until [ "$(getprop sys.boot_completed)" = "1" ]; do
  sleep 2
done

# Give Android Telecom and network stack time to settle after boot.
sleep 20

# Keep gateway out of Doze / App Standby on wall-mounted A51.
dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true
cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true

# Grant SMS permissions & bypass dead-screen short-code confirmation popups for SMS relay.
pm grant "$PKG" android.permission.RECEIVE_SMS >/dev/null 2>&1 || true
pm grant "$PKG" android.permission.SEND_SMS >/dev/null 2>&1 || true
pm grant "$PKG" android.permission.READ_SMS >/dev/null 2>&1 || true
settings put global sms_short_code_confirmation 2 >/dev/null 2>&1 || true

while true; do
  if pm path "$PKG" >/dev/null 2>&1; then
    if ! dumpsys activity services "$SVC" 2>/dev/null | grep -q "ServiceRecord{.*$PKG"; then
      am start-foreground-service -n "$SVC" -a "$ACT" >/dev/null 2>&1 || true
    fi
  fi
  sleep 60
done
