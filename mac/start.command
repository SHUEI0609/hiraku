#!/bin/bash
set -eu
cd "$(dirname "$0")"
if ! command -v python3 >/dev/null; then
  echo "Python 3をインストールしてから、もう一度起動してください。"
  exit 1
fi
if [ ! -x .venv/bin/python ]; then python3 -m venv .venv; fi
.venv/bin/python -m pip install -r requirements.txt
for dev in $(/sbin/ifconfig -l); do
  address=$(/usr/sbin/ipconfig getifaddr "$dev" 2>/dev/null || true)
  if [ -n "$address" ]; then echo "接続先候補 ($dev)  $address"; fi
done
exec .venv/bin/python server.py
