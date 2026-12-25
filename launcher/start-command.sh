#!/bin/sh
# ============================================================
#  Green-bundle one-click launcher (macOS) - Task 45
#  Java detection order:
#    1) jre/ next to the bundle (portable JRE)
#    2) $JAVA_HOME/bin/java
#    3) Homebrew openjdk@17 (/opt/homebrew, /usr/local)
#    4) /usr/libexec/java_home -v 17 (system JDK fallback)
#  Working directory = bundle root (parent of launcher/).
# ============================================================
cd "$(dirname "$0")/.." || exit 1

JAR="equipment-parts-transfer.jar"
JAVA_EXE=""

if [ -x "jre/bin/java" ]; then
  JAVA_EXE="jre/bin/java"
fi
if [ -z "$JAVA_EXE" ] && [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/java" ]; then
  JAVA_EXE="$JAVA_HOME/bin/java"
fi
if [ -z "$JAVA_EXE" ] && [ -x "/opt/homebrew/opt/openjdk@17/bin/java" ]; then
  JAVA_EXE="/opt/homebrew/opt/openjdk@17/bin/java"
fi
if [ -z "$JAVA_EXE" ] && [ -x "/usr/local/opt/openjdk@17/bin/java" ]; then
  JAVA_EXE="/usr/local/opt/openjdk@17/bin/java"
fi
if [ -z "$JAVA_EXE" ] && command -v /usr/libexec/java_home >/dev/null 2>&1; then
  JH=$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home 2>/dev/null)
  if [ -n "$JH" ] && [ -x "$JH/bin/java" ]; then
    JAVA_EXE="$JH/bin/java"
  fi
fi

if [ -z "$JAVA_EXE" ]; then
  echo "[launcher] Java 17+ not found." >&2
  echo "[launcher] Put a portable JRE into the jre/ folder, install openjdk@17," >&2
  echo "[launcher] or set JAVA_HOME, then run this script again." >&2
  exit 1
fi
if [ ! -f "$JAR" ]; then
  echo "[launcher] $JAR not found in the bundle root." >&2
  exit 1
fi

echo "[launcher] Using $JAVA_EXE"
echo "[launcher] Workbench: http://127.0.0.1:8765/  (Ctrl+C to stop)"
exec "$JAVA_EXE" -jar "$JAR" "$@"