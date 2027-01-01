#version 150

#moj_import <minecraft:light.glsl>
#moj_import <minecraft:fog.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;
in vec3 Normal;

uniform sampler2D Sampler2;
uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform vec3 ChunkOffset;
uniform int FogShape;

out vec3 localPos;
out vec3 faceNormal;
out float shade;
out float frost;
flat out float iceFlag;
flat out float wallTop;
out float vertexDistance;
out vec4 light;

void main() {
    vec3 pos = Position + ChunkOffset;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    localPos = Position;
    faceNormal = Normal;
    shade = Color.r;
    frost = Color.a;
    iceFlag = Color.g;
    wallTop = UV0.x;
    vertexDistance = fog_distance(pos, FogShape);
    light = minecraft_sample_lightmap(Sampler2, UV2);
}
