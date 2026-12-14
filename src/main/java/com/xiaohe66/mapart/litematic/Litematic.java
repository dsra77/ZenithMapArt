package com.xiaohe66.mapart.litematic;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Very small reader for Litematica `.litematic` schematics.
 *
 * <p>Only what a carpet map-art build needs: the block palette, the packed block state
 * array and the region offsets. Everything is normalised so that the returned entries
 * are relative to the schematic's minimum corner (0,0,0).</p>
 */
public final class Litematic {

    /** One non-air block of the schematic, relative to the schematic's min corner. */
    public record Entry(int x, int y, int z, String block) {
    }

    private final List<Entry> entries;
    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final String name;

    private Litematic(List<Entry> entries, int sizeX, int sizeY, int sizeZ, String name) {
        this.entries = entries;
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.name = name;
    }

    public List<Entry> entries() {
        return entries;
    }

    public int sizeX() {
        return sizeX;
    }

    public int sizeY() {
        return sizeY;
    }

    public int sizeZ() {
        return sizeZ;
    }

    public String name() {
        return name;
    }

    public static Litematic load(Path file) throws IOException {
        Map<String, Object> root = Nbt.read(file);
        Map<String, Object> regions = Nbt.compound(root.get("Regions"));
        if (regions == null || regions.isEmpty()) {
            throw new IOException("schematic has no regions");
        }

        List<RawRegion> raw = new ArrayList<>();
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        for (Map.Entry<String, Object> e : regions.entrySet()) {
            Map<String, Object> region = Nbt.compound(e.getValue());
            if (region == null) {
                continue;
            }
            int[] pos = vec3(region.get("Position"));
            int[] size = vec3(region.get("Size"));
            if (pos == null || size == null || pos.length < 3 || size.length < 3) {
                continue;
            }
            RawRegion r = decodeRegion(pos, size, region);
            if (r == null || r.entries.isEmpty()) {
                continue;
            }
            raw.add(r);
            minX = Math.min(minX, r.minX);
            minY = Math.min(minY, r.minY);
            minZ = Math.min(minZ, r.minZ);
            maxX = Math.max(maxX, r.maxX);
            maxY = Math.max(maxY, r.maxY);
            maxZ = Math.max(maxZ, r.maxZ);
        }

        if (raw.isEmpty()) {
            throw new IOException("schematic contains no blocks");
        }

        List<Entry> out = new ArrayList<>();
        for (RawRegion r : raw) {
            for (Entry en : r.entries) {
                out.add(new Entry(
                    en.x() - minX,
                    en.y() - minY,
                    en.z() - minZ,
                    en.block()
                ));
            }
        }
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return new Litematic(out, maxX - minX + 1, maxY - minY + 1, maxZ - minZ + 1, name);
    }

    private record RawRegion(List<Entry> entries, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    }

    /**
     * Litematica writes {@code Position}/{@code Size} either as an int array or - in newer /
     * tool generated files - as a compound {@code {x,y,z}}. Support both.
     */
    private static int[] vec3(Object value) {
        int[] ints = Nbt.ints(value);
        if (ints != null && ints.length >= 3) {
            return new int[]{ints[0], ints[1], ints[2]};
        }
        Map<String, Object> map = Nbt.compound(value);
        if (map != null && map.containsKey("x")) {
            return new int[]{
                Nbt.intValue(map.get("x"), 0),
                Nbt.intValue(map.get("y"), 0),
                Nbt.intValue(map.get("z"), 0)
            };
        }
        return null;
    }

    private static RawRegion decodeRegion(int[] pos, int[] size, Map<String, Object> region) {
        List<Object> paletteRaw = Nbt.list(region.get("BlockStatePalette"));
        long[] states = Nbt.longs(region.get("BlockStates"));
        if (paletteRaw == null || paletteRaw.isEmpty()) {
            return null;
        }

        // palette entry -> block name
        String[] palette = new String[paletteRaw.size()];
        for (int i = 0; i < palette.length; i++) {
            Map<String, Object> p = Nbt.compound(paletteRaw.get(i));
            palette[i] = p == null ? "minecraft:air" : Nbt.string(p.get("Name"));
            if (palette[i] == null) {
                palette[i] = "minecraft:air";
            }
        }

        int sx = Math.abs(size[0]);
        int sy = Math.abs(size[1]);
        int sz = Math.abs(size[2]);
        if (sx == 0 || sy == 0 || sz == 0) {
            return null;
        }
        int dx = size[0] < 0 ? -1 : 1;
        int dy = size[1] < 0 ? -1 : 1;
        int dz = size[2] < 0 ? -1 : 1;

        int total = sx * sy * sz;
        int bits = Math.max(2, 32 - Integer.numberOfLeadingZeros(palette.length - 1));

        List<Entry> entries = new ArrayList<>();
        // the schematic origin is defined by the region geometry, NOT by the bounding box of the
        // placed blocks - map art relies on the air margin to stay aligned with the map region
        int minX = size[0] < 0 ? pos[0] - (sx - 1) : pos[0];
        int minY = size[1] < 0 ? pos[1] - (sy - 1) : pos[1];
        int minZ = size[2] < 0 ? pos[2] - (sz - 1) : pos[2];
        int maxX = minX + sx - 1;
        int maxY = minY + sy - 1;
        int maxZ = minZ + sz - 1;

        for (int y = 0; y < sy; y++) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    int index = (y * sz + z) * sx + x;
                    if (index >= total) {
                        break;
                    }
                    int paletteIndex = getPacked(states, bits, index);
                    if (paletteIndex < 0 || paletteIndex >= palette.length) {
                        continue;
                    }
                    String block = palette[paletteIndex];
                    if (block == null || isAir(block)) {
                        continue;
                    }
                    int bx = pos[0] + dx * x;
                    int by = pos[1] + dy * y;
                    int bz = pos[2] + dz * z;
                    entries.add(new Entry(bx, by, bz, block));
                }
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        return new RawRegion(entries, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static boolean isAir(String block) {
        return "minecraft:air".equals(block)
            || "minecraft:cave_air".equals(block)
            || "minecraft:void_air".equals(block)
            || "minecraft:structure_void".equals(block);
    }

    /** Extracts a {@code bits}-wide unsigned value starting at bit {@code index*bits} (MSB first). */
    private static int getPacked(long[] data, int bits, int index) {
        if (data == null || data.length == 0) {
            return 0;
        }
        long bitIndex = (long) index * bits;
        int startLong = (int) (bitIndex >> 6);
        int startOffset = (int) (bitIndex & 0x3F);
        if (startLong >= data.length) {
            return 0;
        }
        long l = data[startLong] >>> startOffset;
        int remaining = startOffset + bits - 64;
        if (remaining > 0) {
            if (startLong + 1 >= data.length) {
                return (int) (l & mask(bits));
            }
            l |= data[startLong + 1] << (bits - remaining);
        }
        return (int) (l & mask(bits));
    }

    private static long mask(int bits) {
        return bits >= 64 ? -1L : (1L << bits) - 1;
    }
}
