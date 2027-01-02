#version 150

#moj_import <minecraft:fog.glsl>
#moj_import <faek_frost:frost_pattern.glsl>

uniform ivec3 ChunkOrigin;
uniform vec4 ColorModulator;
uniform float FogStart;
uniform float FogEnd;
uniform vec4 FogColor;

in vec3 localPos;
in vec3 faceNormal;
in float shade;
in float frost;
flat in float iceFlag;
flat in float wallTop;
in float vertexDistance;
in vec4 light;

out vec4 fragColor;

void main() {
    vec3 n = floor(faceNormal + 0.5);
    ivec3 texel = ChunkOrigin * 16 + ivec3(floor((localPos - n * 0.01) * 16.0));
    vec4 c = iceFlag > 0.25 && iceFlag < 0.75 ? faekLeaf(texel, frost)          // leaves
        : faekFrost(texel, n, frost, int(wallTop) * 16 - 1 - texel.y, iceFlag > 0.75);
    if (c.a <= 0.0) discard;
    c.rgb *= light.rgb * shade;
    fragColor = linear_fog(c * ColorModulator, vertexDistance, FogStart, FogEnd, FogColor);
}
