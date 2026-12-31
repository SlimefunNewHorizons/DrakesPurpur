#!/usr/bin/env bash
# Banco antes/despues de las piezas opcionales de perf.yml sobre el servidor compilado (docs/RENDIMIENTO_MOTOR.md, seccion 6).
# Uso: EULA=true JAVA=<java 25> run.sh <dir_trabajo> <jar_produccion> <jar_rama> <dir_biblioteca_rust> [repeticiones=5]
# EULA=true significa que aceptas https://aka.ms/MinecraftEULA. Cada arranque usa una carpeta nueva y ninguna se borra.
set -euo pipefail
[ "${EULA:-}" = true ] || { echo "Exporta EULA=true si aceptas https://aka.ms/MinecraftEULA"; exit 1; }
HERE=$(cd "$(dirname "$0")" && pwd); JAVA=${JAVA:-java}
abs() { (cd "$(dirname "$1")" && echo "$(pwd -W 2>/dev/null || pwd)/$(basename "$1")"); }
mkdir -p "$1"; W=$(abs "$1"); PROD=$(abs "$2"); RAMA=$(abs "$3"); LIB=$(abs "$4"); N=${5:-5}
OUT="$W/resultados.tsv"

# Extrae las bibliotecas de los dos jars (sin arrancar el servidor) y compila el plugin contra la rama.
for j in "$PROD" "$RAMA"; do "$JAVA" -DbundlerMainClass= -DbundlerRepoDir="$W/bundle-$(basename "$j" .jar)" -jar "$j" > /dev/null 2>&1 || true; done # sale con error a proposito: no hay clase principal
CP=$(find "$W/bundle-$(basename "$RAMA" .jar)" -name '*.jar' | tr '\n' "$(case "$(uname)" in MINGW*|MSYS*) echo ';';; *) echo ':';; esac)")
BIN=$(dirname "$(command -v "$JAVA")")
"$BIN/javac" -nowarn -d "$W/clases" -cp "$CP" "$HERE/PerfBench.java"
"$BIN/jar" cf "$W/PerfBench.jar" -C "$W/clases" . -C "$HERE" plugin.yml

servidor() { # <variante> <modo> <jar> <piezas: false|true>
  local d; d=$(mktemp -d "$W/srv-XXXXXX"); mkdir -p "$d/plugins/bStats" "$d/drakes-data"
  echo "enabled: false" > "$d/plugins/bStats/config.yml" # sin telemetria
  if [ -d "$W/mundo" ]; then cp -r "$W/mundo" "$d/world"; fi
  cp "$W/PerfBench.jar" "$d/plugins/"; echo "eula=true" > "$d/eula.txt"
  cat > "$d/server.properties" <<P
online-mode=false
server-port=25599
server-ip=127.0.0.1
level-seed=12345
view-distance=8
simulation-distance=5
difficulty=peaceful
spawn-protection=0
allow-nether=false
P
  # Solo cambian las claves opcionales; las demas usan los valores de reserva del codigo.
  cat > "$d/drakes-data/perf.yml" <<P
chunk-reclaimer: {enabled: $4, unload-delay-ticks: 40}
memory-guard: {enabled: $4}
native: {dir: "$LIB", hybrid: {offheap-cache: $4}}
backup: {enabled: false}
P
  (cd "$d" && "$JAVA" -Xms1536M -Xmx1536M -XX:+UseG1GC --enable-native-access=ALL-UNNAMED \
    -DbundlerRepoDir="$W/bundle-$(basename "$3" .jar)" -Dbench.mode="$2" -Dbench.label="$1" -Dbench.out="$OUT" \
    -jar "$3" nogui > "$d/consola.log" 2>&1) || true
  tail -n 1 "$OUT" 2>/dev/null | grep -q "^$1	fin" || { echo "FALLO $1 $2: $d/consola.log"; exit 1; }
  ULTIMO=$d
}

if [ ! -d "$W/mundo" ]; then servidor pregen pregen "$RAMA" false; cp -r "$ULTIMO/world" "$W/mundo"; fi
for i in $(seq "$N"); do
  # Orden rotatorio para repartir el calentamiento de la CPU entre variantes.
  for k in 0 1 2; do case $(( (i + k) % 3 )) in
    0) servidor produccion run "$PROD" false ;;
    1) servidor rama-apagada run "$RAMA" false ;;
    2) servidor rama-encendida run "$RAMA" true ;;
  esac; done
  servidor lod lod "$RAMA" true
done
python "$HERE/resumen.py" "$OUT"
