#!/usr/bin/env bash
# s-0534: reconstruction benchmark (harness/ReconBench). Private build dir, so it can run next to harness.sh.
# usage: ./recon.sh W H outDir "forest@0;caves@2" ["base;cells;cells+recon"]    env JAVA_OPTS (e.g. -Drecon.png=true), SKIP_BUILD=1, MAIN=ReconBench
set -euo pipefail
cd "$(dirname "$0")"
B=build_s0534; L=libs
command -v javac >/dev/null 2>&1 || export PATH="$(dirname "$(ls -d "$HOME"/.gradle/jdks/*/bin/javac | head -1)"):$PATH"
CP="$L/lwjgl-3.3.3.jar:$L/lwjgl-vulkan-3.3.3.jar:$L/lwjgl-3.3.3-natives-linux.jar"
if [ -z "${SKIP_BUILD:-}" ]; then
  rm -rf $B; mkdir -p $B/classes $B/res/texelrt/shaders
  for p in primary compact trace cells recon reconnet reconlat sky fog resolve upscale; do glslc --target-env=vulkan1.2 -O ${GLSLC_FLAGS:-} -I shaders -I ../frost/src/main/resources/assets/faek_frost/shaders/include "shaders/pass_$p.comp" -o "$B/res/texelrt/shaders/pass_$p.spv"; done
  javac -Xlint:-options -d $B/classes -cp "$CP" $(find src/main/java/dev/texelrt/vk src/main/java/dev/texelrt/geom src/main/java/dev/texelrt/scene src/main/java/dev/texelrt/harness -name '*.java')
fi
exec java -Xmx2g -XX:MaxDirectMemorySize=3g ${JAVA_OPTS:-} -Djava.awt.headless=true -Dtexelrt.geom="$PWD/rust/target/release/texelrt-geom" -cp "$B/classes:$B/res:$CP" dev.texelrt.harness.${MAIN:-ReconBench} "$@"
