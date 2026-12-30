package dev.texelrt.mc;

import com.simibubi.create.content.contraptions.actors.ActorInstance;
import com.simibubi.create.content.fluids.FluidInstance;
import com.simibubi.create.content.kinetics.base.RotatingInstance;
import com.simibubi.create.content.processing.burner.ScrollInstance;
import com.simibubi.create.content.processing.burner.ScrollTransformedInstance;
import dev.engine_room.flywheel.api.instance.Instance;
import org.joml.Matrix4f;

/**
 * The instance types that Create adds to Flywheel, with the maths of their vertex shaders ({@code assets/create/flywheel/instance/*.vert}).
 * Only loaded when Create is present. {@link #prep} returns -1 for instances that are not Create's, otherwise the vertex mode used by
 * {@link FlywheelCapture}: 0 = skip, 1 = plain, 2 = uv scroll (x[0], x[1] = uv offset), 3 = fluid (x = progress, vScale, v0).
 */
final class FlywheelCreate {
    private FlywheelCreate() {}

    private static float fract(float f) { return f - (float) Math.floor(f); }

    static int prep(Instance in, Matrix4f m, float seconds, float ticks, float[] x) {
        if (in instanceof RotatingInstance r) {
            // rotating.vert: rotate about the block centre by the instance rotation, then by the kinetic angle about the axis
            m.translate(r.x + 0.5f, r.y + 0.5f, r.z + 0.5f);
            float ax = r.rotationAxisX / 127f, ay = r.rotationAxisY / 127f, az = r.rotationAxisZ / 127f;
            float len = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            if (len > 1e-4f) {
                float deg = r.rotationOffset + seconds * r.rotationalSpeed;
                m.rotate((float) Math.toRadians(deg), ax / len, ay / len, az / len);
            }
            m.rotate(r.rotation).translate(-0.5f, -0.5f, -0.5f);
            return 1;
        }
        if (in instanceof ScrollInstance s) {          // scrolling.vert
            m.translate(s.x + 0.5f, s.y + 0.5f, s.z + 0.5f).rotate(s.rotation).translate(-0.5f, -0.5f, -0.5f);
            x[0] = s.diffU + fract(s.speedU * ticks + s.offsetU) * s.scaleU;
            x[1] = s.diffV + fract(s.speedV * ticks + s.offsetV) * s.scaleV;
            return 2;
        }
        if (in instanceof ScrollTransformedInstance s) {       // scrolling_transformed.vert
            m.mul(s.pose);
            x[0] = s.diffU + fract(s.speedU * ticks + s.offsetU) * s.scaleU;
            x[1] = s.diffV + fract(s.speedV * ticks + s.offsetV) * s.scaleV;
            return 2;
        }
        if (in instanceof FluidInstance f) {            // fluid.vert
            m.mul(f.pose);
            x[0] = f.progress;
            x[1] = f.vScale;
            x[2] = f.v0;
            return 3;
        }
        if (in instanceof ActorInstance) return 0;       // legacy actor type: has no registered InstanceType in Create 6
        return -1;
    }
}
