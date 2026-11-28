#!/bin/bash
# MANUU WiFi Auto-Login & Keepalive for macOS (Zero dependencies, uses macOS Keychain)
# Author: Hayat

SERVICE_NAME="MANUU_WIFI_LOGIN"
PORTAL_BASE="http://10.140.0.100:1000"
KEEPALIVE_URL=""
INTERVAL_SECONDS=7200

echo "========================================"
echo "       MANUU WIFI LOGIN (macOS)"
echo "========================================"

SAVED_USER=$(security find-generic-password -s "$SERVICE_NAME" 2>/dev/null | awk -F'"' '/"acct"<blob>=/{print $4}')
SAVED_PASS=""
if [ -n "$SAVED_USER" ]; then
  SAVED_PASS=$(security find-generic-password -s "$SERVICE_NAME" -a "$SAVED_USER" -w 2>/dev/null)
fi

if [ -z "$SAVED_USER" ] || [ -z "$SAVED_PASS" ]; then
  read -r -p "Enter MANUU Username: " SAVED_USER
  read -r -s -p "Enter MANUU Password: " SAVED_PASS
  echo ""
  security add-generic-password -U -s "$SERVICE_NAME" -a "$SAVED_USER" -w "$SAVED_PASS" >/dev/null 2>&1
  echo "Credentials saved securely in macOS Keychain."
fi

login_if_needed() {
  if [ -n "$KEEPALIVE_URL" ]; then
    RESP=$(curl -sS -i --max-time 4 "$KEEPALIVE_URL" 2>/dev/null)
    if echo "$RESP" | grep -qiE "keepalive|Time Remaining|logout"; then
      echo "[$(date +%H:%M:%S)] Connected (keepalive refreshed)"
      return 0
    fi
  fi

  PROBE=$(curl -sS -i --max-time 4 "http://1.1.1.1/" 2>/dev/null)
  if echo "$PROBE" | grep -qi "^Location: https://1\.1\.1\.1"; then
    echo "[$(date +%H:%M:%S)] Connected"
    return 0
  fi

  FGT_URL=$(echo "$PROBE" | grep -i "^Location:" | awk '{print $2}' | tr -d '\r')
  if [ -z "$FGT_URL" ]; then
    FGT_URL=$(echo "$PROBE" | grep -Eo 'https?://[^"'\''<>[:space:]]+/fgtauth\?[0-9a-fA-F]+' | head -n1)
  fi
  if [ -z "$FGT_URL" ]; then
    FGT_URL="$PORTAL_BASE/"
  fi

  HTML=$(curl -sS --max-time 4 "$FGT_URL" 2>/dev/null)
  MAGIC=$(echo "$FGT_URL" | grep -Eo '\?[0-9a-fA-F]+' | tr -d '?')
  if [ -z "$MAGIC" ]; then
    MAGIC=$(echo "$HTML" | grep -Eo 'name="magic"[^>]*value="[^"]+"' | sed -E 's/.*value="([^"]+)".*/\1/' | head -n1)
  fi

  POST_RESP=$(curl -sS -i --max-time 5 -e "$FGT_URL" \
    --data-urlencode "4Tredir=http://connectivitycheck.gstatic.com/generate_204" \
    --data-urlencode "magic=$MAGIC" \
    --data-urlencode "username=$SAVED_USER" \
    --data-urlencode "password=$SAVED_PASS" \
    "$PORTAL_BASE/" 2>/dev/null)

  NEW_KEEP=$(echo "$POST_RESP" | grep -Eo 'https?://[^"'\''<>[:space:]]+/keepalive\?[0-9a-fA-F]+' | head -n1)
  if [ -n "$NEW_KEEP" ]; then
    KEEPALIVE_URL="$NEW_KEEP"
    echo "[$(date +%H:%M:%S)] Connected (keepalive captured)"
  else
    echo "[$(date +%H:%M:%S)] Portal check finished; will retry automatically."
  fi
}

echo "Auto-login & 2-hour keepalive active. Press Ctrl+C to stop."
while true; do
  login_if_needed
  sleep 60
  ELAPSED=$((ELAPSED + 60))
  if [ "$ELAPSED" -ge "$INTERVAL_SECONDS" ]; then
    ELAPSED=0
  fi
done
