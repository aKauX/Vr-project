#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

GRADLE_VERSION="8.7"
GRADLE_HOME="$ROOT/tools/gradle-$GRADLE_VERSION"
GRADLE_BIN="$GRADLE_HOME/bin/gradle"
MODEL="$ROOT/app/src/main/assets/hand_landmarker.task"
MODEL_URL="https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"

say() { printf '\n[VR Hands] %s\n' "$*"; }
die() { printf '\n[ERRO] %s\n' "$*" >&2; exit 1; }

command -v java >/dev/null 2>&1 || die "Java não encontrado. Instale JDK 17: sudo pacman -S jdk17-openjdk"
JAVA_MAJOR="$(java -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')"
[[ -n "$JAVA_MAJOR" && "$JAVA_MAJOR" -ge 17 ]] || die "É necessário Java 17 ou superior."

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" ]]; then
  for candidate in "$HOME/Android/Sdk" "$HOME/Android/sdk" /opt/android-sdk /usr/lib/android-sdk; do
    if [[ -d "$candidate" ]]; then SDK="$candidate"; break; fi
  done
fi
[[ -n "$SDK" && -d "$SDK" ]] || die "Android SDK não encontrado. Instale o Android Studio ou o Android SDK e defina ANDROID_HOME."
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"

if [[ ! -d "$SDK/platforms/android-34" || ! -d "$SDK/build-tools/34.0.0" ]]; then
  SDKMANAGER=""
  for candidate in "$SDK/cmdline-tools/latest/bin/sdkmanager" "$SDK/tools/bin/sdkmanager"; do
    [[ -x "$candidate" ]] && SDKMANAGER="$candidate" && break
  done
  if [[ -n "$SDKMANAGER" ]]; then
    say "Instalando componentes do Android SDK necessários (API 34)..."
    yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null || true
    "$SDKMANAGER" --sdk_root="$SDK" "platforms;android-34" "build-tools;34.0.0"
  else
    die "Faltam Android SDK Platform 34 e Build-Tools 34.0.0. Abra o SDK Manager do Android Studio e instale ambos."
  fi
fi

if [[ ! -x "$GRADLE_BIN" ]]; then
  say "Baixando Gradle $GRADLE_VERSION para a pasta visível tools/..."
  mkdir -p "$ROOT/tools"
  TMP="$ROOT/tools/gradle-$GRADLE_VERSION-bin.zip"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" -o "$TMP"
  elif command -v wget >/dev/null 2>&1; then
    wget -O "$TMP" "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
  else
    die "Instale curl ou wget para baixar o Gradle."
  fi
  command -v unzip >/dev/null 2>&1 || die "Instale unzip: sudo pacman -S unzip"
  unzip -q "$TMP" -d "$ROOT/tools"
  rm -f "$TMP"
fi

if [[ ! -s "$MODEL" ]]; then
  say "Baixando o modelo de reconhecimento de mãos do MediaPipe..."
  mkdir -p "$(dirname "$MODEL")"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 "$MODEL_URL" -o "$MODEL"
  elif command -v wget >/dev/null 2>&1; then
    wget -O "$MODEL" "$MODEL_URL"
  else
    die "Instale curl ou wget para baixar o modelo MediaPipe."
  fi
fi

say "Compilando APK debug..."
"$GRADLE_BIN" --no-daemon --stacktrace assembleDebug

APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
[[ -s "$APK" ]] || die "A compilação terminou, mas o APK não foi encontrado."
say "APK gerado com sucesso:"
printf '  %s\n' "$APK"
