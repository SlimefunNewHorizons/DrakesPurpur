#!/usr/bin/env bash
# Compila y prueba las clases de org.purpurmc.purpur.mods sin compilar todo el server.
# Uso: tools/mods-test/run.sh [ruta al .so/.dll de un mod para RustModTest]
set -euo pipefail
MODLIB="${1:-}"
cd "$(dirname "$0")/../.."
JAVA_HOME="${JAVA_HOME:-/c/Program Files/Eclipse Adoptium/jdk-25.0.4.101-hotspot}"
C=~/.gradle/caches/modules-2/files-2.1
SEP=":"; WIN=""; [[ "$(uname -s)" == MINGW* || "$(uname -s)" == MSYS* ]] && SEP=";" && WIN=1
jar() {
  local p; p=$(find "$C/$1" -name "$2" ! -name "*sources*" ! -name "*javadoc*" | sort | tail -1)
  [ -n "$p" ] || { echo "falta $2 en la cache de Gradle" >&2; exit 1; }
  if [ -n "$WIN" ]; then cygpath -w "$p"; else echo "$p"; fi
}
CP=""
for j in "com.google.code.gson gson-2.*.jar" "org.junit.jupiter junit-jupiter-api-6.1.3.jar" "org.junit.jupiter junit-jupiter-engine-6.1.3.jar" \
         "org.junit.platform junit-platform-commons-6.1.3.jar" "org.junit.platform junit-platform-engine-6.1.3.jar" \
         "org.junit.platform junit-platform-launcher-6.1.3.jar" "org.opentest4j opentest4j-1.3.0.jar" "org.apiguardian apiguardian-api-1.1.2.jar"; do
  set -- $j; CP="$CP$(jar "$1" "$2")$SEP"
done
OUT=tools/mods-test/out
rm -rf "$OUT" && mkdir -p "$OUT"
M=purpur-server/src/main/java/org/purpurmc/purpur/mods
T=purpur-server/src/test/java/org/purpurmc/purpur/mods
"$JAVA_HOME/bin/javac" -d "$OUT" -cp "$CP" "$M/ModRegistry.java" "$M/RustMod.java" "$M/ModPack.java" "$T"/*.java tools/mods-test/RunModTests.java
# Chequeo de compilación de las clases que usan Bukkit, contra la API de Paper de la caché de Gradle.
PCP=""
for j in "io.papermc.paper paper-api-26.2.build.*-stable.jar" "net.kyori adventure-api-5.2.0.jar" "net.kyori adventure-key-5.2.0.jar" \
         "net.kyori examination-api-*.jar" "org.joml joml-1.10.8.jar" "com.google.guava guava-33.*.jar" \
         "org.yaml snakeyaml-2.2.jar" "org.jspecify jspecify-1.0.0.jar" "net.md-5 bungeecord-chat-*.jar" \
         "org.jetbrains annotations-26.*.jar"; do
  set -- $j; PCP="$PCP$(jar "$1" "$2")$SEP"
done
"$JAVA_HOME/bin/javac" -proc:none -d "$OUT/bukkit" -cp "$CP$PCP" "$M"/*.java purpur-server/src/main/java/org/purpurmc/purpur/util/MinecraftInternalPlugin.java
echo "compilacion con la API de Paper: OK"

PROPS=()
[ -n "$MODLIB" ] && PROPS=("-Ddrakes.test.mod=$MODLIB")
"$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED "${PROPS[@]}" -cp "$OUT$SEP$CP" RunModTests
