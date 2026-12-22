#!/bin/sh
# Offline test of CameraLane.kt: the Kotlin compiler from Gradle's cache + a plain JVM. ~10 s, no Gradle, no Portal.
cd "$(dirname "$0")/../.." || exit 1
C="$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin"
V=${KOTLIN_V:-$(ls "$C/kotlin-compiler-embeddable" | sort -V | tail -1)}
j() { find "$C/$1/$2" "$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains.intellij.deps/$1" "$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlinx/$1" -name "$1*.jar" ! -name '*sources*' 2>/dev/null | sort -V | tail -1; }
w() { cygpath -w "$1" 2>/dev/null || echo "$1"; }
CP=""; for a in kotlin-compiler-embeddable kotlin-stdlib kotlin-script-runtime kotlin-reflect kotlin-daemon-embeddable trove4j annotations kotlinx-coroutines-core-jvm; do
  p=$(j $a "$V"); [ -n "$p" ] && CP="$CP;$(w "$p")"; done
CP="$CP;$(w "$(find "$HOME/.gradle/caches/modules-2/files-2.1/org.jetbrains/annotations" -name 'annotations-*.jar' ! -name '*sources*' | sort -V | tail -1)")"
O=$(mktemp -d); trap 'rm -rf "$O"' EXIT
STD=$(w "$(j kotlin-stdlib "$V")")
java -Xmx512m -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn -cp "$STD" -d "$(w "$O")" \
  app/src/main/java/com/aeonos/portalha/CameraLane.kt tests/camera-lane/CameraLaneTest.kt || exit 1
java -cp "$(w "$O");$STD" CameraLaneTestKt
