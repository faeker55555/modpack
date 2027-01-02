package dev.texelrt.vk;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * s-0578: greedy merging of identical full-block faces inside one section, done on the vertex list just before upload.
 *
 * <p>Only plain opaque faces are touched (no cutout, water, glass, light emitters, entities, terrain LOD, animated sprites). Faces merge when they lie in
 * one plane, face the same way and have the same sprite, tint, flags and UV orientation (vanilla rotates / mirrors stone, sand, ...). A merged quad keeps
 * UVs that run past its sprite; {@code INFO_TILED} plus the sprite rectangle in {@code pad} let the shader wrap them (tileUv in common.glsl), so every texel
 * looks exactly as before. Merged quads are widened by {@link #GROW} blocks to close the cracks a ray could slip through
 * at T-junctions (more shows up as stray pixels at block edges).
 */
final class QuadMerger {
    static final int INFO_TILED = 0x80;
    private static final int V = 32, TRI = 3 * V, QUAD = 2 * TRI;
    private static final float GROW = 1f / 50000f;
    /** flags that keep a face as it is: light level, INFO_TILED itself, every class bit from cutout (0x100) to terrain LOD (0x8000) */
    private static final int KEEP = 0x000F | INFO_TILED | 0xFF00;

    private static final class Face {
        int at;                       // byte offset of the quad
        int ax, plane, facing, c1, c2;
        int tint, info, loX, loY, size;
        int ux, uy, vx, vy, u0, v0;   // corner (a1,a2) = (0,0) is at sprite bit (u0,v0); d(sprite bit)/d(a1,a2)
    }

    private record Group(int ax, int plane, int facing, int tint, int info, long sprite, int orient) {}

    /**
     * @param verts   triangle list, the first {@code nOpaque} triangles opaque
     * @param atlasW  logical block atlas size in texels (without the appended animation frames)
     * @return the new opaque triangles (own buffer, position 0), or null when nothing merged
     */
    static ByteBuffer merge(ByteBuffer verts, int nOpaque, int atlasW, int atlasH) {
        if (nOpaque < 4 || atlasW <= 0 || atlasH <= 0) return null;
        ByteBuffer b = verts.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        Map<Group, Face[]> groups = new HashMap<>();
        float[] p = new float[30];                  // scratch: 6 vertices x (x y z u v)
        ByteBuffer out = ByteBuffer.allocateDirect(nOpaque * TRI).order(ByteOrder.LITTLE_ENDIAN);
        int candidates = 0;
        for (int t = 0; t < nOpaque; ) {
            Face f = t + 1 < nOpaque ? face(b, t * TRI, atlasW, atlasH, p) : null;
            if (f == null) {
                copy(b, t * TRI, TRI, out);
                t++;
                continue;
            }
            Group g = new Group(f.ax, f.plane, f.facing, f.tint, f.info, (long) f.loX << 40 | (long) f.loY << 16 | f.size,
                (f.ux + 1) | (f.uy + 1) << 2 | (f.vx + 1) << 4 | (f.vy + 1) << 6 | f.u0 << 8 | f.v0 << 9);
            Face[] cells = groups.computeIfAbsent(g, k -> new Face[256]);
            if (cells[f.c2 * 16 + f.c1] != null) copy(b, f.at, QUAD, out);
            else {
                cells[f.c2 * 16 + f.c1] = f;
                candidates++;
            }
            t += 2;
        }
        boolean merged = false;
        for (Face[] cells : groups.values()) {
            for (int k = 0; k < 256; k++) {
                Face f = cells[k];
                if (f == null) continue;
                int w = 1, h = 1;
                while (f.c1 + w < 16 && cells[k + w] != null) w++;
                grow:
                for (; f.c2 + h < 16; h++) for (int i = 0; i < w; i++) if (cells[k + i + h * 16] == null) break grow;
                if (w * h == 1) copy(b, f.at, QUAD, out);
                else {
                    emit(b, f, w, h, atlasW, atlasH, out);
                    merged = true;
                }
                for (int j = 0; j < h; j++) for (int i = 0; i < w; i++) cells[k + i + j * 16] = null;
            }
        }
        if (!merged || candidates < 2) return null;
        out.flip();
        return out;
    }

    private static void copy(ByteBuffer src, int from, int bytes, ByteBuffer out) {
        for (int i = 0; i < bytes; i += 4) out.putInt(src.getInt(from + i));
    }

    /** The quad (two triangles) at {@code at} as a mergeable unit block face, or null. */
    private static Face face(ByteBuffer b, int at, int atlasW, int atlasH, float[] p) {
        int tint = b.getInt(at + 20), info = b.getInt(at + 24);
        if ((info & KEEP) != 0 || (info >>> 16 & ~(dev.texelrt.geom.GeometryService.INFO_ICEBLOCK >>> 16)) != 0) return null;
        float x0 = Float.MAX_VALUE, y0 = x0, z0 = x0, s0 = x0, t0 = x0, x1 = -x0, y1 = -x0, z1 = -x0, s1 = -x0, t1 = -x0;
        for (int k = 0; k < 6; k++) {
            int o = at + k * V;
            if (b.getInt(o + 20) != tint || b.getInt(o + 24) != info || b.getInt(o + 28) != 0) return null;
            float x = b.getFloat(o), y = b.getFloat(o + 4), z = b.getFloat(o + 8), u = b.getFloat(o + 12), v = b.getFloat(o + 16);
            p[k * 5] = x; p[k * 5 + 1] = y; p[k * 5 + 2] = z; p[k * 5 + 3] = u; p[k * 5 + 4] = v;
            x0 = Math.min(x0, x); y0 = Math.min(y0, y); z0 = Math.min(z0, z); s0 = Math.min(s0, u); t0 = Math.min(t0, v);
            x1 = Math.max(x1, x); y1 = Math.max(y1, y); z1 = Math.max(z1, z); s1 = Math.max(s1, u); t1 = Math.max(t1, v);
        }
        // two triangles (0 1 2) (0 2 3) of one quad
        for (int a = 0; a < 5; a++) if (p[15 + a] != p[a] || p[20 + a] != p[10 + a]) return null;
        float[] mn = {x0, y0, z0, s0, t0}, mx = {x1, y1, z1, s1, t1};
        int ax = -1;
        for (int a = 0; a < 3; a++) if (mx[a] - mn[a] < 1e-4f) ax = a;
        if (ax < 0) return null;
        int a1 = (ax + 1) % 3, a2 = (ax + 2) % 3;
        for (int a = 0; a < 3; a++) if (Math.abs(mn[a] - Math.round(mn[a])) > 1e-4f) return null;
        if (Math.abs(mx[a1] - mn[a1] - 1) > 1e-4f || Math.abs(mx[a2] - mn[a2] - 1) > 1e-4f) return null;
        int c1 = Math.round(mn[a1]), c2 = Math.round(mn[a2]);
        if (c1 < 0 || c1 > 15 || c2 < 0 || c2 > 15) return null;
        // sprite rectangle in texels: a power of two, vanilla pulls the corners inwards by a hair
        float wu = (mx[3] - mn[3]) * atlasW, wv = (mx[4] - mn[4]) * atlasH;
        int size = Integer.highestOneBit(Math.max(1, Math.round(wu)));
        if (size < 2 || size > 4096 || Math.abs(wu - size) > 0.3f || Math.abs(wv - size) > 0.3f) return null;
        int loX = Math.round((mn[3] + mx[3]) * 0.5f * atlasW - size * 0.5f), loY = Math.round((mn[4] + mx[4]) * 0.5f * atlasH - size * 0.5f);
        if (loX < 0 || loY < 0 || loX > 0xFFFF || loY > 0xFFFF) return null;
        int[][] su = new int[2][2], sv = new int[2][2];
        int seen = 0;
        for (int k : new int[]{0, 1, 2, 5}) {
            int i = p[k * 5 + a1] - mn[a1] > 0.5f ? 1 : 0, j = p[k * 5 + a2] - mn[a2] > 0.5f ? 1 : 0;
            su[i][j] = p[k * 5 + 3] > (mn[3] + mx[3]) * 0.5f ? 1 : 0;
            sv[i][j] = p[k * 5 + 4] > (mn[4] + mx[4]) * 0.5f ? 1 : 0;
            seen |= 1 << (i + 2 * j);
        }
        if (seen != 15) return null;
        Face f = new Face();
        f.u0 = su[0][0]; f.v0 = sv[0][0];
        f.ux = su[1][0] - f.u0; f.uy = su[0][1] - f.u0; f.vx = sv[1][0] - f.v0; f.vy = sv[0][1] - f.v0;
        // affine and a rotation / mirror of the sprite: u follows one axis, v the other
        if (su[1][1] != f.u0 + f.ux + f.uy || sv[1][1] != f.v0 + f.vx + f.vy) return null;
        if (Math.abs(f.ux) + Math.abs(f.uy) != 1 || Math.abs(f.vx) + Math.abs(f.vy) != 1 || Math.abs(f.ux * f.vy - f.uy * f.vx) != 1) return null;
        float n = (p[5 + a1] - p[a1]) * (p[10 + a2] - p[a2]) - (p[5 + a2] - p[a2]) * (p[10 + a1] - p[a1]);
        f.facing = n > 0 ? 1 : -1;
        f.at = at; f.ax = ax; f.plane = Math.round(mn[ax]); f.c1 = c1; f.c2 = c2;
        f.tint = tint; f.info = info; f.loX = loX; f.loY = loY; f.size = size;
        return f;
    }

    private static void emit(ByteBuffer b, Face f, int w, int h, int atlasW, int atlasH, ByteBuffer out) {
        int a1 = (f.ax + 1) % 3, a2 = (f.ax + 2) % 3;
        int info = f.info | INFO_TILED | Integer.numberOfTrailingZeros(f.size) << 16;
        for (int k = 0; k < 6; k++) {
            int o = f.at + k * V;
            boolean far1 = b.getFloat(o + a1 * 4) - f.c1 > 0.5f, far2 = b.getFloat(o + a2 * 4) - f.c2 > 0.5f;
            float d1 = far1 ? w + GROW : -GROW, d2 = far2 ? h + GROW : -GROW;     // blocks from the first face's (0,0) corner
            float[] pos = new float[3];
            pos[f.ax] = b.getFloat(o + f.ax * 4);
            pos[a1] = f.c1 + d1;
            pos[a2] = f.c2 + d2;
            float u = (f.loX + f.size * (f.u0 + f.ux * d1 + f.uy * d2)) / atlasW;
            float v = (f.loY + f.size * (f.v0 + f.vx * d1 + f.vy * d2)) / atlasH;
            out.putFloat(pos[0]).putFloat(pos[1]).putFloat(pos[2]).putFloat(u).putFloat(v).putInt(f.tint).putInt(info).putInt(f.loX | f.loY << 16);
        }
    }
}
