package dev.texelrt.vk;

public final class VkUtil {
    private VkUtil() {}

    public static void check(int result, String what) {
        if (result != 0) throw new IllegalStateException(what + " failed with VkResult " + result);
    }

    public static long align(long v, long a) {
        return (v + a - 1) / a * a;
    }
}
