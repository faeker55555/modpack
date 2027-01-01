package dev.faekpack.frost.client;

/**
 * What other renderers read (TexelRT looks these up by reflection, so neither mod needs the other).
 * Column (x, z) is at index (x &amp; 255) | (z &amp; 255) &lt;&lt; 8, valid within 127 blocks of the camera;
 * value = (first air y above the surface + 2048) &lt;&lt; 8 | frost 0..255, or 0 when unknown.
 */
public final class FrostApi {
    private FrostApi() {}

    public static int[] data() { return FrostField.DATA; }
    /** Airship records and columns (appended after the world columns), transforms relative to this camera. */
    public static int[] ships(double camX, double camY, double camZ, float partial) { return FrostShips.data(camX, camY, camZ, partial); }
    public static int version() { return FrostField.version; }
    /** Typical frost around the player, for terrain beyond the window. 0..1 */
    public static float farFrost() { return FrostField.farFrost; }
}
