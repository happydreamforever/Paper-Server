package net.solecraft.networkcompression.baseline;

/** The area named by the arguments of the pre-generation command. */
public final class PregenerationArea {
    /** The farthest block coordinate of a Minecraft world. */
    private static final int WORLD_EDGE = 30_000_000;

    private PregenerationArea() {}

    /**
     * {@code <radius> [x z]} (a square around x z, or around spawn) or {@code area <x1> <z1> <x2> <z2>}, in
     * blocks.
     *
     * @return the chunks to cover as {minX, minZ, maxX, maxZ}, or null when the arguments have another form
     * @throws IllegalArgumentException when a number is not one, or lies outside the world
     */
    public static int[] chunks(String[] args, int spawnX, int spawnZ) {
        int[] blocks;
        if (args.length > 0 && args[0].equalsIgnoreCase("area")) {
            if (args.length != 5) return null;
            blocks = new int[] {coordinate(args[1]), coordinate(args[2]), coordinate(args[3]), coordinate(args[4])};
        } else if (args.length == 1 || args.length == 3) {
            int radius = coordinate(args[0]);
            if (radius < 1) throw new IllegalArgumentException("the radius must be at least 1 block");
            int x = args.length == 3 ? coordinate(args[1]) : spawnX, z = args.length == 3 ? coordinate(args[2]) : spawnZ;
            blocks = new int[] {x - radius, z - radius, x + radius, z + radius};
        } else return null;
        return new int[] {Math.min(blocks[0], blocks[2]) >> 4, Math.min(blocks[1], blocks[3]) >> 4,
            Math.max(blocks[0], blocks[2]) >> 4, Math.max(blocks[1], blocks[3]) >> 4};
    }

    private static int coordinate(String text) {
        int value;
        try { value = Integer.parseInt(text); }
        catch (NumberFormatException notANumber) { throw new IllegalArgumentException(text + " is not a whole number"); }
        if (Math.abs((long) value) > WORLD_EDGE) throw new IllegalArgumentException(text + " is outside the world");
        return value;
    }
}
