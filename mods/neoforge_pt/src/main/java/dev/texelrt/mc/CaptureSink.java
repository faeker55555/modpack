package dev.texelrt.mc;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.RenderType;

/** What {@link FlywheelCapture} needs from {@link EntityCapture}; contains no Flywheel types so EntityCapture loads without Flywheel. */
public interface CaptureSink {
    /** Capturing vertex consumer of a render type (the block atlas or an entity texture). */
    VertexConsumer buffer(RenderType rt);

    /** Starts an object: model-space tag, optional sub-level pose, anchor added to the (float) vertex coordinates. */
    void begin(int tag, SableBridge.Xf xf, double ax, double ay, double az);

    void end();

    /** World (or sub-level plot) position of an object: false = skip it (too far / sub-level without pose); out[0] = sub-level pose or null. */
    boolean resolve(double x, double y, double z, SableBridge.Xf[] out);

    /** Reserves triangles of the capture budget; false = full. */
    boolean reserve(int tris);
}
