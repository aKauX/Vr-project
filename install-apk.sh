#!/usr/bin/env bash
set -Eeuo pipefail
ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"

[[ -s "$APK" ]] || {
  echo "APK não encontrado. Execute primeiro: ./build-arch.sh" >&2
  exit 1
}
command -v adb >/dev/null 2>&1 || {
  echo "ADB não encontrado. Instale com: sudo pacman -S android-tools" >&2
  exit 1
}
adb start-server
adb devices
echo
echo "Confirme que o dispositivo aparece como 'device' acima."
read -r -p "Pressione Enter para instalar o VR Hands (Ctrl+C para cancelar)..."
adb install -r "$APK"
echo "Instalação concluída."
