package moondream.terrain;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import moondream.MoonDreamPlugin;
import moondream.gen.df.DensityFunction;
import moondream.gen.df.DensityParser;
import moondream.gen.df.Evaluator;
import moondream.gen.df.InvertMode;

import org.bukkit.Material;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * 真正的地形:直接解释 the_moon 的 {@code noise_settings} JSON。
 */
public final class NoiseTerrain implements MoonTerrain {

    private final MoonDreamPlugin plugin;
    private final DensityFunction finalDensity;
    private final Material defaultBlock;
    private volatile moondream.world.StructureStamper stamper;
    private final int minY;
    private final int maxY;
    private final double goldVeinChance;
    private final int goldVeinMin;
    private final int goldVeinMax;
    private final double copperTreeChance;
    private final double lunarBaseChance;
    private final double craterSmallChance;
    private final double craterLargeChance;
    private final double craterMegaChance;
    private final Material copperLeaves;
    private final long seed;
    private final String description;

    static final long BASE_SALT = 0x4D4F4F4E42415345L;
    static final long TREE_SALT = 0x4D4F4F4E54524545L;
    static final long VILLAGE_SALT = 0x4D4F4F4E56494C4CL;

    private final boolean wipeForeignBlocks;
    private final int wipeHeight;
    private final int lavaTop;
    private final int endCitySpacing;
    private final int endCitySeparation;
    private final boolean villageEnabled;
    private final int villageSpacing;
    private final int villageSeparation;
    private final boolean stampAtGeneration;

    private final java.util.Map<Long, Integer> craterSurfaceCache =
            new java.util.concurrent.ConcurrentHashMap<Long, Integer>();

    public NoiseTerrain(MoonDreamPlugin plugin, long seed, int minY, int maxY) {
        this.plugin = plugin;
        this.minY = minY;
        this.maxY = maxY;
        this.wipeForeignBlocks = plugin.getConfig().getBoolean("terrain.wipe-foreign-blocks", true);
        this.wipeHeight = Math.max(0, plugin.getConfig().getInt("terrain.wipe-height", 128));
        this.lavaTop = Math.max(this.minY + 1, plugin.getConfig().getInt("terrain.lava-top", -10));
        this.endCitySpacing = Math.max(3, plugin.getConfig().getInt("terrain.end-city-spacing", 23));
        this.endCitySeparation = Math.max(1, plugin.getConfig().getInt("terrain.end-city-separation", 12));
        this.villageEnabled = plugin.getConfig().getBoolean("village.enabled", true);
        this.villageSpacing = Math.max(3, plugin.getConfig().getInt("village.spacing", 34));
        this.villageSeparation = Math.max(1, plugin.getConfig().getInt("village.separation", 8));
        this.stampAtGeneration = plugin.getConfig().getBoolean("village.stamp-at-generation", true);
        this.goldVeinChance = Math.max(0.0D,
                Math.min(1.0D, plugin.getConfig().getDouble("terrain.gold-vein-chance", 0.12D)));
        this.goldVeinMin = Math.max(1, plugin.getConfig().getInt("terrain.gold-vein-min", 1));
        this.goldVeinMax = Math.max(this.goldVeinMin, plugin.getConfig().getInt("terrain.gold-vein-max", 5));
        this.copperTreeChance = Math.max(0.0D,
                Math.min(1.0D, plugin.getConfig().getDouble("terrain.copper-tree-chance", 0.01D)));
        this.lunarBaseChance = Math.max(0.0D,
                Math.min(1.0D, plugin.getConfig().getDouble("terrain.lunar-base-chance", 0.002D)));
        this.craterSmallChance = clampChance(plugin, "terrain.crater-small-chance", 0.25D);
        this.craterLargeChance = clampChance(plugin, "terrain.crater-large-chance", 0.0833D);
        this.craterMegaChance = clampChance(plugin, "terrain.crater-mega-chance", 0.0039D);
        String leafName = plugin.getConfig().getString("terrain.copper-tree-leaves", "OXIDIZED_COPPER");
        Material leafMaterial = leafName == null ? null : Material.matchMaterial(leafName.trim());
        if (leafMaterial == null) {
            plugin.getLogger().warning("terrain.copper-tree-leaves 不是有效方块:" + leafName
                    + ",改用 OXIDIZED_COPPER");
            leafMaterial = Material.OXIDIZED_COPPER;
        }
        this.copperLeaves = leafMaterial;
        this.seed = seed;

        JsonObject root;
        try {
            root = readSettings(plugin);
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("读不到 moon/the_moon_settings.json: " + ex, ex);
        }

        JsonObject settings = root.getAsJsonObject("noise");
        int jsonMinY = settings.get("min_y").getAsInt();
        int height = settings.get("height").getAsInt();
        int sizeHorizontal = settings.get("size_horizontal").getAsInt();
        int sizeVertical = settings.get("size_vertical").getAsInt();

        if (sizeHorizontal != 1 || sizeVertical != 2) {
            throw new IllegalStateException("the_moon_settings.json 的 size_horizontal/size_vertical 是 "
                    + sizeHorizontal + "/" + sizeVertical + ",但 Evaluator 是按 1/2(格宽 4、格高 8)写的。");
        }
        if (jsonMinY != minY || jsonMinY + height != maxY) {
            plugin.getLogger().warning("JSON 的 min_y/height(" + jsonMinY + "/" + height
                    + ")和世界的高度(" + minY + ".." + maxY + ")对不上,按世界的高度算。");
        }

        boolean legacy = root.has("legacy_random_source") && root.get("legacy_random_source").getAsBoolean();
        DensityParser parser = new DensityParser(seed, legacy, invertMode());

        JsonObject router = root.getAsJsonObject("noise_router");
        this.finalDensity = parser.parse(router.get("final_density"));

        String blockName = root.getAsJsonObject("default_block").get("Name").getAsString();
        Material material = Material.matchMaterial(blockName);
        if (material == null) {
            throw new IllegalStateException("default_block 不是有效方块: " + blockName);
        }
        this.defaultBlock = material;

        this.description = "the_moon JSON(min_y=" + jsonMinY + ", height=" + height
                + ", 方块=" + material.name() + ", invert=" + invertMode().name().toLowerCase(java.util.Locale.ROOT)
                + ", legacy_random_source=" + legacy + ")";
        plugin.getLogger().info("月面地形引擎: " + this.description);
    }

    private static JsonObject readSettings(MoonDreamPlugin plugin) throws Exception {
        try (java.io.InputStream in = plugin.getResource("moon/the_moon_settings.json")) {
            if (in == null) {
                throw new IllegalStateException("插件 jar 里没有 moon/the_moon_settings.json");
            }
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            }
        }
    }

    private static InvertMode invertMode() {
        return InvertMode.fromSystemProperty();
    }

    @Override
    public String describe() {
        return this.description;
    }

    @Override
    public double sampleDensity(int x, int y, int z) {
        final Evaluator evaluator = new Evaluator(x & ~15, z & ~15, this.minY, this.maxY);
        return this.finalDensity.compute(evaluator, x, y, z);
    }

    /**
     * 【已修复】原版 getFirstFreeHeight(x, z, WORLD_SURFACE_WG)
     * 必须和 generate 方法保持完全一致的高度计算（含插值+环形山挖空）
     */
    public int firstFreeHeight(int x, int z) {
        // 必须调用 groundY 来计算真实的地表高度（包含环形山的挖空）
        return groundY(x, z) + 1;
    }

    @Override
    public void generate(int chunkX, int chunkZ, BlockSink sink) {
        final int baseX = chunkX << 4;
        final int baseZ = chunkZ << 4;
        final Evaluator eval = new Evaluator(baseX, baseZ, this.minY, this.maxY);
        final DensityFunction density = this.finalDensity;

        final java.util.List<Craters.Crater> craters = Craters.collect(chunkX, chunkZ, this.seed,
                density, this.minY, this.maxY,
                this.craterSmallChance, this.craterLargeChance, this.craterMegaChance,
                this.craterSurfaceCache);

        final int[] surface = new int[256];
        final int[] naturalTop = new int[256];
        final boolean[] carved = new boolean[256];
        java.util.Arrays.fill(surface, Integer.MIN_VALUE);
        java.util.Arrays.fill(naturalTop, Integer.MIN_VALUE);

        final moondream.world.StructureStamper.ChunkStamp stamp = stampFor(chunkX, chunkZ);

        final java.util.List<Craters.Crater> columnCraters = new java.util.ArrayList<Craters.Crater>();

        for (int lx = 0; lx < 16; lx++) {
            for (int lz = 0; lz < 16; lz++) {
                final double x = baseX + lx;
                final double z = baseZ + lz;
                final int columnIndex = lx * 16 + lz;
                final int blockX = (int) x;
                final int blockZ = (int) z;

                columnCraters.clear();
                for (Craters.Crater crater : craters) {
                    if (crater.intersectsColumn(blockX, blockZ)) {
                        columnCraters.add(crater);
                    }
                }

                int top = Integer.MIN_VALUE;
                for (int y = this.maxY - 1; y >= this.minY; y -= 8) {
                    if (density.compute(eval, x, y, z) > 0.0D) {
                        top = y;
                        break;
                    }
                }
                if (top != Integer.MIN_VALUE) {
                    for (int y = Math.min(this.maxY - 1, top + 7); y > top; y--) {
                        if (density.compute(eval, x, y, z) > 0.0D) {
                            top = y;
                            break;
                        }
                    }
                }

                sink.fill(lx, this.minY, this.minY, lz, Material.BEDROCK);
                sink.fill(lx, this.minY + 1, Math.min(this.lavaTop, this.maxY - 1), lz, Material.LAVA);
                final int firstTerrainY = this.lavaTop + 1;

                if (top >= firstTerrainY) {
                    int runStart = -1;
                    for (int y = firstTerrainY; y <= top; y++) {
                        final boolean densitySolid = density.compute(eval, x, y, z) > 0.0D;
                        final boolean structureVoid = inCarve(stamp, columnIndex, y);
                        final boolean solid = densitySolid && !structureVoid;
                        boolean removed = false;
                        if (solid) {
                            for (int i = 0; i < columnCraters.size(); i++) {
                                if (columnCraters.get(i).contains(blockX, y, blockZ)) {
                                    removed = true;
                                    break;
                                }
                            }
                        }
                        if (solid && !removed) {
                            if (runStart < 0) {
                                runStart = y;
                            }
                            surface[columnIndex] = y;
                            naturalTop[columnIndex] = y;
                            continue;
                        }
                        if (runStart >= 0) {
                            sink.fill(lx, runStart, y - 1, lz, this.defaultBlock);
                            runStart = -1;
                        }
                        if (removed) {
                            carved[columnIndex] = true;
                        } else if (this.wipeForeignBlocks && !sink.isAir(lx, y, lz)) {
                            sink.set(lx, y, lz, Material.AIR);
                        }
                    }
                    if (runStart >= 0) {
                        sink.fill(lx, runStart, top, lz, this.defaultBlock);
                    }
                }

                if (this.wipeForeignBlocks) {
                    final int from = top == Integer.MIN_VALUE ? this.minY : top + 1;
                    final int to = Math.min(this.maxY - 1, from + this.wipeHeight);
                    for (int y = from; y <= to; y++) {
                        if (!sink.isAir(lx, y, lz)) {
                            sink.set(lx, y, lz, Material.AIR);
                        }
                    }
                }
            }
        }

        final long chunkSeed = this.seed ^ (chunkX * 341873128712L) ^ (chunkZ * 132897987541L);
        final Random random = new Random(chunkSeed);
        placeGoldVeins(surface, random, sink);

        if (this.stampAtGeneration && stamp != null && !stamp.empty()) {
            stamper().place(stamp, chunkX, chunkZ, sink);
        }

        // 【已修复】独立进行结构入队，不再被基地/铜树抢占
        boolean placedBaseOrTree = false;
        if (placeLunarBase(surface, naturalTop, carved, new Random(chunkSeed ^ BASE_SALT), sink)) {
            placedBaseOrTree = true;
        } else if (placeCopperTree(surface, naturalTop, carved, new Random(chunkSeed ^ TREE_SALT), sink)) {
            placedBaseOrTree = true;
        }

        if (this.stampAtGeneration) {
            enqueueVillage(chunkX, chunkZ, sink);
        } else {
            if (!enqueueVillage(chunkX, chunkZ, sink)) {
                enqueueEndCity(chunkX, chunkZ, sink);
            }
        }
    }

    private void enqueueEndCity(int chunkX, int chunkZ, BlockSink sink) {
        final int[] site = endCitySite(chunkX, chunkZ);
        if (site != null) {
            sink.endCity(site[0], site[1], site[2]);
        }
    }

    private static long endCitySeed(long seed, int cellX, int cellZ) {
        long h = seed ^ ((long) cellX * 0x9E3779B97F4A7C15L) ^ ((long) cellZ * 0xC2B2AE3D27D4EB4FL) ^ 0x2545F4914F6CDD1DL;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return h;
    }

    private int[] villageOrigin(int cellX, int cellZ) {
        final Random siteRandom = new Random(villageSeed(this.seed, cellX, cellZ));
        final int range = Math.max(1, this.villageSpacing - this.villageSeparation);
        return new int[]{
                cellX * this.villageSpacing + this.villageSeparation + siteRandom.nextInt(range),
                cellZ * this.villageSpacing + this.villageSeparation + siteRandom.nextInt(range)};
    }

    private static long villageSeed(long seed, int cellX, int cellZ) {
        long h = seed ^ ((long) cellX * 0x9E3779B97F4A7C15L) ^ ((long) cellZ * 0xC2B2AE3D27D4EB4FL) ^ VILLAGE_SALT;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return h;
    }

    private boolean villageWithin(int chunkX, int chunkZ, int radius) {
        if (!this.villageEnabled || this.villageSeparation >= this.villageSpacing) {
            return false;
        }
        final int fromX = Math.floorDiv(chunkX - radius, this.villageSpacing);
        final int toX = Math.floorDiv(chunkX + radius, this.villageSpacing);
        final int fromZ = Math.floorDiv(chunkZ - radius, this.villageSpacing);
        final int toZ = Math.floorDiv(chunkZ + radius, this.villageSpacing);
        for (int cellX = fromX; cellX <= toX; cellX++) {
            for (int cellZ = fromZ; cellZ <= toZ; cellZ++) {
                final int[] origin = villageOrigin(cellX, cellZ);
                if (Math.abs(origin[0] - chunkX) <= radius && Math.abs(origin[1] - chunkZ) <= radius) {
                    return true;
                }
            }
        }
        return false;
    }

    private int[] endCityOrigin(int cellX, int cellZ) {
        final Random siteRandom = new Random(endCitySeed(this.seed, cellX, cellZ));
        final int range = Math.max(1, this.endCitySpacing - this.endCitySeparation);
        return new int[]{
                cellX * this.endCitySpacing + this.endCitySeparation + siteRandom.nextInt(range),
                cellZ * this.endCitySpacing + this.endCitySeparation + siteRandom.nextInt(range)};
    }

    private boolean endCityWithin(int chunkX, int chunkZ, int radius) {
        if (this.endCitySpacing < 3 || this.endCitySeparation < 1
                || this.endCitySeparation >= this.endCitySpacing) {
            return false;
        }
        final int fromX = Math.floorDiv(chunkX - radius, this.endCitySpacing);
        final int toX = Math.floorDiv(chunkX + radius, this.endCitySpacing);
        final int fromZ = Math.floorDiv(chunkZ - radius, this.endCitySpacing);
        final int toZ = Math.floorDiv(chunkZ + radius, this.endCitySpacing);
        for (int cellX = fromX; cellX <= toX; cellX++) {
            for (int cellZ = fromZ; cellZ <= toZ; cellZ++) {
                final int[] origin = endCityOrigin(cellX, cellZ);
                if (Math.abs(origin[0] - chunkX) <= radius && Math.abs(origin[1] - chunkZ) <= radius) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean enqueueVillage(int chunkX, int chunkZ, BlockSink sink) {
        final int[] site = villageSite(chunkX, chunkZ);
        if (site == null) {
            return false;
        }
        sink.village(site[0], site[1], site[2]);
        return true;
    }

    private static final int[] NO_SITE = new int[0];
    private final java.util.Map<Long, int[]> villageSites = new java.util.concurrent.ConcurrentHashMap<Long, int[]>();
    private final java.util.Map<Long, int[]> endCitySites = new java.util.concurrent.ConcurrentHashMap<Long, int[]>();
    private final java.util.Map<Long, Integer> columnTops = new java.util.concurrent.ConcurrentHashMap<Long, Integer>();
    private final java.util.Map<Long, java.util.List<Craters.Crater>> craterCache = new java.util.concurrent.ConcurrentHashMap<Long, java.util.List<Craters.Crater>>();

    private static long siteKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
    }

    public int[] villageSite(int chunkX, int chunkZ) {
        final long key = siteKey(chunkX, chunkZ);
        final int[] cached = this.villageSites.get(key);
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        final int[] site = computeVillageSite(chunkX, chunkZ);
        if (this.villageSites.size() > 16384) {
            this.villageSites.clear();
        }
        this.villageSites.put(key, site == null ? NO_SITE : site);
        return site;
    }

    public int[] endCitySite(int chunkX, int chunkZ) {
        final long key = siteKey(chunkX, chunkZ);
        final int[] cached = this.endCitySites.get(key);
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        final int[] site = computeEndCitySite(chunkX, chunkZ);
        if (this.endCitySites.size() > 16384) {
            this.endCitySites.clear();
        }
        this.endCitySites.put(key, site == null ? NO_SITE : site);
        return site;
    }

    public java.util.List<int[]> candidateSites(String kind, int chunkX, int chunkZ, int radius) {
        final java.util.List<int[]> out = new java.util.ArrayList<int[]>();
        final boolean village = !"endcity".equals(kind);
        final int spacing = village ? this.villageSpacing : this.endCitySpacing;
        final int separation = village ? this.villageSeparation : this.endCitySeparation;
        if (spacing < 3 || separation < 1 || separation >= spacing
                || (village && !this.villageEnabled)) {
            return out;
        }
        final int reach = Math.max(0, radius) + 6;
        final int fromX = Math.floorDiv(chunkX - reach, spacing);
        final int toX = Math.floorDiv(chunkX + reach, spacing);
        final int fromZ = Math.floorDiv(chunkZ - reach, spacing);
        final int toZ = Math.floorDiv(chunkZ + reach, spacing);
        for (int cellX = fromX; cellX <= toX; cellX++) {
            for (int cellZ = fromZ; cellZ <= toZ; cellZ++) {
                final int[] origin = village ? villageOrigin(cellX, cellZ) : endCityOrigin(cellX, cellZ);
                if (Math.abs(origin[0] - chunkX) <= reach && Math.abs(origin[1] - chunkZ) <= reach) {
                    out.add(origin);
                }
            }
        }
        return out;
    }

    private int[] computeVillageSite(int chunkX, int chunkZ) {
        if (!this.villageEnabled || this.villageSeparation >= this.villageSpacing) {
            return null;
        }
        final int[] origin = villageOrigin(Math.floorDiv(chunkX, this.villageSpacing),
                Math.floorDiv(chunkZ, this.villageSpacing));
        if (origin[0] != chunkX || origin[1] != chunkZ) {
            return null;
        }
        if (endCityWithin(chunkX, chunkZ, 6)) {
            return null;
        }
        if (locate("base", chunkX, chunkZ) != null || locate("tree", chunkX, chunkZ) != null) {
            return null;
        }

        final int baseX = chunkX << 4;
        final int baseZ = chunkZ << 4;
        // 注意：此处用 columnTop (基础地形) 判定平面度即可，不用 groundY，因为坑的边缘会陡降被 max-min > 10 拒绝
        final int ground = columnTop(baseX + 7, baseZ + 7);
        if (ground <= this.lavaTop + 4 || ground <= this.minY + 24 || ground >= this.maxY - 48) {
            return null;
        }
        if (carvedAt(baseX + 7, baseZ + 7)) {
            return null;
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                final int wx = baseX + x;
                final int wz = baseZ + z;
                if (carvedAt(wx, wz)) {
                    return null;
                }
                final int height = columnTop(wx, wz);
                if (height <= this.lavaTop + 4) {
                    return null;
                }
                if (height < min) {
                    min = height;
                }
                if (height > max) {
                    max = height;
                }
            }
        }
        if (max - min > 10) {
            return null;
        }
        return new int[]{(chunkX << 4) + 8, ground + 1, (chunkZ << 4) + 8};
    }

    private int[] computeEndCitySite(int chunkX, int chunkZ) {
        if (this.endCitySpacing < 3 || this.endCitySeparation < 1
                || this.endCitySeparation >= this.endCitySpacing) {
            return null;
        }
        final int[] origin = endCityOrigin(Math.floorDiv(chunkX, this.endCitySpacing),
                Math.floorDiv(chunkZ, this.endCitySpacing));
        if (origin[0] != chunkX || origin[1] != chunkZ) {
            return null;
        }
        if (villageWithin(chunkX, chunkZ, 6)) {
            return null;
        }
        if (locate("base", chunkX, chunkZ) != null || locate("tree", chunkX, chunkZ) != null) {
            return null;
        }

        final int x = (chunkX << 4) + 8;
        final int z = (chunkZ << 4) + 8;
        final int ground = columnTop(x, z);
        if (ground <= this.lavaTop + 4 || ground <= this.minY + 32 || ground >= this.maxY - 32) {
            return null;
        }
        if (carvedAt(x, z)) {
            return null;
        }
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                if (Math.abs(columnTop(x + dx, z + dz) - ground) > 3) {
                    return null;
                }
            }
        }
        return new int[]{x, ground + 1, z};
    }

    /**
     * 【已修复】该列地表方块 y（带环形山修正，和生成时写下去的地形一致）。
     * 给结构拼装/盖章用 —— 拼装必须和真实地形同源，否则房子会悬空或埋进去。
     */
    public int groundY(int x, int z) {
        int top = columnTop(x, z);
        for (Craters.Crater crater : cratersFor(x >> 4, z >> 4)) {
            if (!crater.intersectsColumn(x, z)) {
                continue;
            }
            int y = top;
            while (y >= crater.lowestY() && crater.contains(x, y, z)) {
                y--;
            }
            top = y;
        }
        return top;
    }

    public long worldSeed() {
        return this.seed;
    }

    private moondream.world.StructureStamper.ChunkStamp stampFor(int chunkX, int chunkZ) {
        if (!this.stampAtGeneration) {
            return null;
        }
        try {
            return stamper().chunk(chunkX, chunkZ);
        } catch (Throwable t) {
            this.plugin.getLogger().warning("算结构盖章失败(区块 " + chunkX + "," + chunkZ + "):" + t);
            return null;
        }
    }

    private moondream.world.StructureStamper stamper() {
        moondream.world.StructureStamper current = this.stamper;
        if (current == null) {
            synchronized (this) {
                if (this.stamper == null) {
                    this.stamper = new moondream.world.StructureStamper(this.plugin, this);
                }
                current = this.stamper;
            }
        }
        return current;
    }

    private static boolean inCarve(moondream.world.StructureStamper.ChunkStamp stamp,
                                   int columnIndex, int y) {
        if (stamp == null) {
            return false;
        }
        final int floor = stamp.carve[columnIndex * 2];
        if (floor == 0) {
            return false;
        }
        return y >= floor && y <= stamp.carve[columnIndex * 2 + 1];
    }

    private int columnTop(int x, int z) {
        final long key = ((long) x << 32) ^ (z & 0xFFFFFFFFL);
        final Integer cached = this.columnTops.get(key);
        if (cached != null) {
            return cached.intValue();
        }
        final int top = surfaceAt(x, z);
        if (this.columnTops.size() > 40000) {
            this.columnTops.clear();
        }
        this.columnTops.put(key, Integer.valueOf(top));
        return top;
    }

    private boolean carvedAt(int x, int z) {
        final int top = columnTop(x, z);
        if (top == Integer.MIN_VALUE) {
            return false;
        }
        for (Craters.Crater crater : cratersFor(x >> 4, z >> 4)) {
            if (crater.intersectsColumn(x, z) && crater.contains(x, top, z)) {
                return true;
            }
        }
        return false;
    }

    private java.util.List<Craters.Crater> cratersFor(int chunkX, int chunkZ) {
        final long key = siteKey(chunkX, chunkZ);
        java.util.List<Craters.Crater> craters = this.craterCache.get(key);
        if (craters == null) {
            craters = Craters.collect(chunkX, chunkZ, this.seed, this.finalDensity,
                    this.minY, this.maxY,
                    this.craterSmallChance, this.craterLargeChance, this.craterMegaChance,
                    this.craterSurfaceCache);
            if (this.craterCache.size() > 4096) {
                this.craterCache.clear();
            }
            this.craterCache.put(key, craters);
        }
        return craters;
    }

    private void placeGoldVeins(int[] surface, Random random, BlockSink sink) {
        if (this.goldVeinChance <= 0.0D || random.nextDouble() >= this.goldVeinChance) {
            return;
        }
        final int size = this.goldVeinMin + random.nextInt(this.goldVeinMax - this.goldVeinMin + 1);
        int lx = random.nextInt(16);
        int lz = random.nextInt(16);
        int y = this.minY + random.nextInt(115);

        for (int block = 0; block < size; block++) {
            if (lx >= 0 && lx < 16 && lz >= 0 && lz < 16
                    && y > this.lavaTop && y < this.maxY
                    && y <= surface[lx * 16 + lz]) {
                sink.set(lx, y, lz, Material.GOLD_BLOCK);
            }
            lx += random.nextInt(3) - 1;
            lz += random.nextInt(3) - 1;
            y += random.nextInt(3) - 1;
            if (lx < 0 || lx > 15 || lz < 0 || lz > 15) {
                break;
            }
        }
    }

    private boolean placeCopperTree(int[] surface, int[] naturalTop, boolean[] carved, Random random, BlockSink sink) {
        if (this.copperTreeChance <= 0.0D || random.nextDouble() >= this.copperTreeChance) {
            return false;
        }
        final int lx = 3 + random.nextInt(10);
        final int lz = 3 + random.nextInt(10);
        final int ground = surface[lx * 16 + lz];
        if (carved[lx * 16 + lz] || ground <= this.minY + 8 || ground >= this.maxY - 16
                || naturalTop[lx * 16 + lz] <= this.lavaTop + 4) {
            return false;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (Math.abs(surface[(lx + dx) * 16 + (lz + dz)] - ground) > 3) {
                    return false;
                }
            }
        }

        CopperTree.build(sink, lx, ground, lz, random, this.copperLeaves, this.minY, this.maxY);
        return true;
    }

    private boolean placeLunarBase(int[] surface, int[] naturalTop, boolean[] carved, Random random, BlockSink sink) {
        if (this.lunarBaseChance <= 0.0D || random.nextDouble() >= this.lunarBaseChance) {
            return false;
        }
        final int lx = 7;
        final int lz = 7;
        final int ground = surface[lx * 16 + lz];
        if (carved[lx * 16 + lz] || ground <= this.minY + 10 || ground >= this.maxY - 24
                || naturalTop[lx * 16 + lz] <= this.lavaTop + 4) {
            return false;
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (Math.abs(surface[(lx + dx) * 16 + (lz + dz)] - ground) > 3) {
                    return false;
                }
            }
        }
        LunarPad.place(sink, lx, ground, lz);
        return true;
    }

    private static double clampChance(MoonDreamPlugin plugin, String key, double fallback) {
        double value = plugin.getConfig().getDouble(key, fallback);
        if (value < 0.0D) {
            return 0.0D;
        }
        return Math.min(1.0D, value);
    }

    public int[] locate(String kind, int chunkX, int chunkZ) {
        if ("endcity".equals(kind)) {
            return endCitySite(chunkX, chunkZ);
        }
        if ("village".equals(kind)) {
            return villageSite(chunkX, chunkZ);
        }
        final boolean base = "base".equals(kind);
        if (!base && !"tree".equals(kind)) {
            return null;
        }
        final long chunkSeed = this.seed ^ (chunkX * 341873128712L) ^ (chunkZ * 132897987541L);
        final java.util.Random random = new java.util.Random(chunkSeed ^ (base ? BASE_SALT : TREE_SALT));
        final double chance = base ? this.lunarBaseChance : this.copperTreeChance;
        if (chance <= 0.0D || random.nextDouble() >= chance) {
            return null;
        }
        final int lx = base ? 7 : 3 + random.nextInt(10);
        final int lz = base ? 7 : 3 + random.nextInt(10);
        final int x = (chunkX << 4) + lx;
        final int z = (chunkZ << 4) + lz;
        final int ground = surfaceAt(x, z);
        if (ground <= this.lavaTop + 4 || ground <= this.minY + 10 || ground >= this.maxY - 24) {
            return null;
        }
        final int radius = base ? 2 : 1;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (Math.abs(surfaceAt(x + dx, z + dz) - ground) > 3) {
                    return null;
                }
            }
        }
        return new int[]{x, ground + 1, z};
    }

    private int surfaceAt(int x, int z) {
        final Evaluator evaluator = new Evaluator(x & ~15, z & ~15, this.minY, this.maxY);
        evaluator.directSampling = true;
        for (int y = this.maxY - 1; y > this.lavaTop; y--) {
            if (this.finalDensity.compute(evaluator, x, y, z) > 0.0D) {
                return y;
            }
        }
        return this.lavaTop;
    }

    public static DensityFunction parseRouter(JsonObject root, long seed, boolean legacy,
                                              InvertMode mode, String key) {
        DensityParser parser = new DensityParser(seed, legacy, mode);
        return parser.parse(root.getAsJsonObject("noise_router").get(key));
    }
}