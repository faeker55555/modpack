#!/usr/bin/env bash
# Headless end-to-end test of the TexelRT stack WITHOUT Minecraft/Gradle:
#   shaders (glslc) + Rust helper (cargo) + pure-Java vk/geom packages (javac) + synthetic scene on the GPU.
# usage: ./harness.sh [width height frames outDir]           (Harness: synthetic GPU sanity checks)
#        HARNESS_MAIN=CaptureBench ./harness.sh [width height outDir capture.rtcap]   (benchmark on a captured scene)
#        HARNESS_MAIN=SceneBench   ./harness.sh [width height outDir presets]        (synthetic scene profiler)
#        HARNESS_MAIN=SequenceBench ./harness.sh outDir capture.rtseq   (benchmark on a temporal capture)
set -euo pipefail
cd "$(dirname "$0")"
LWJGL=3.3.3
M=https://repo1.maven.org/maven2/org/lwjgl
# need a full JDK (javac); fall back to the JDK Gradle's toolchain downloaded
if ! command -v javac >/dev/null 2>&1; then
  JC=$(ls -d "$HOME"/.gradle/jdks/*/bin/javac 2>/dev/null | head -1 || true)
  [ -n "$JC" ] && export PATH="$(dirname "$JC"):$PATH"
fi
mkdir -p libs build_h/classes build_h/res/texelrt/shaders
fetch() { [ -f "libs/$2" ] || curl -fsSL -o "libs/$2" "$M/$1/$LWJGL/$2"; }
fetch lwjgl lwjgl-$LWJGL.jar
fetch lwjgl lwjgl-$LWJGL-natives-linux.jar
fetch lwjgl-vulkan lwjgl-vulkan-$LWJGL.jar
for p in primary compact trace cells recon reconnet reconlat sky fog resolve upscale translist; do
  glslc --target-env=vulkan1.2 -O ${GLSLC_FLAGS:-} -I shaders -I ../frost/src/main/resources/assets/faek_frost/shaders/include "shaders/pass_$p.comp" -o "build_h/res/texelrt/shaders/pass_$p.spv"
done
glslc --target-env=vulkan1.2 -O ${GLSLC_FLAGS:-} -DTRANSL_PASS -I shaders -I ../frost/src/main/resources/assets/faek_frost/shaders/include shaders/pass_resolve.comp -o build_h/res/texelrt/shaders/pass_transl.spv
(cd rust && cargo build --release -q)
CP="libs/lwjgl-$LWJGL.jar:libs/lwjgl-vulkan-$LWJGL.jar:libs/lwjgl-$LWJGL-natives-linux.jar"
rm -rf build_h/classes && mkdir -p build_h/classes
javac -Xlint:-options -d build_h/classes -cp "$CP" \
  $(find src/main/java/dev/texelrt/vk src/main/java/dev/texelrt/geom src/main/java/dev/texelrt/scene src/main/java/dev/texelrt/harness -name '*.java')
exec java ${JAVA_OPTS:-} -Djava.awt.headless=true -Dtexelrt.geom="$PWD/rust/target/release/texelrt-geom" \
  -cp "build_h/classes:build_h/res:$CP" dev.texelrt.harness.${HARNESS_MAIN:-Harness} "$@"
