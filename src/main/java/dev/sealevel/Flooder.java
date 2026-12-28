package dev.sealevel;

import org.bukkit.ChatColor;
import org.bukkit.Chunk;
import org.bukkit.HeightMap;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Leaves;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Floods chunks a little at a time.
 *
 * Water starts in every column open to the sky and spreads sideways, down and up
 * (never above the target height) through open space. Anything sealed off by
 * walls and a roof is never reached, so it stays dry.
 *
 * Only loaded chunks are touched, and nothing here ever loads or generates one.
 * Everything else is handled when the game loads it.
 */
final class Flooder implements Listener {
    private record Key(UUID world, int x, int z) {}

    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private final SealevelPlugin plugin;
    private final long nanosPerTick;
    private final int changesPerTick;
    private final NamespacedKey levelKey;   // on the world: the target height
    private final NamespacedKey recordKey;  // on a chunk: what we flooded
    private final NamespacedKey epochKey;   // on the world: counts height changes
    private final NamespacedKey doneKey;    // on a chunk: the epoch it was last fully flooded in

    private final Set<Key> queue = new LinkedHashSet<>();
    private final Map<Key, Set<Integer>> incoming = new HashMap<>(); // water arriving from a neighbour
    private final Map<Key, ChunkRecord> records = new HashMap<>();
    private final Set<CommandSender> toNotify = new HashSet<>();

    private Job job;
    private long deadline;
    private int changesLeft;
    private int operations;

    Flooder(SealevelPlugin plugin, int millisPerTick, int changesPerTick) {
        this.plugin = plugin;
        this.nanosPerTick = millisPerTick * 1_000_000L;
        this.changesPerTick = changesPerTick;
        levelKey = new NamespacedKey(plugin, "level");
        recordKey = new NamespacedKey(plugin, "record");
        epochKey = new NamespacedKey(plugin, "epoch");
        doneKey = new NamespacedKey(plugin, "done");
    }

    Integer level(World world) {
        return world.getPersistentDataContainer().get(levelKey, PersistentDataType.INTEGER);
    }

    private long epoch(World world) {
        return world.getPersistentDataContainer().getOrDefault(epochKey, PersistentDataType.LONG, 0L);
    }

    int remaining() {
        return queue.size() + (job == null ? 0 : 1);
    }

    /** null restores the default. */
    void setLevel(World world, Integer level, CommandSender sender) {
        PersistentDataContainer data = world.getPersistentDataContainer();
        if (level == null) data.remove(levelKey);
        else data.set(levelKey, PersistentDataType.INTEGER, level);

        data.set(epochKey, PersistentDataType.LONG, epoch(world) + 1);

        // Drop old work for this world; it was aimed at the old height.
        if (job != null && job.world.equals(world)) job = null;
        queue.removeIf(key -> key.world.equals(world.getUID()));
        incoming.keySet().removeIf(key -> key.world.equals(world.getUID()));
        enqueueLoaded(world);
        toNotify.add(sender);
    }

    /** Queues loaded chunks, nearest to a player first. */
    void enqueueLoaded(World world) {
        List<Player> players = world.getPlayers();
        List<int[]> centres = players.stream()
                .map(p -> new int[]{p.getLocation().getBlockX() >> 4, p.getLocation().getBlockZ() >> 4})
                .toList();
        List<Chunk> chunks = new ArrayList<>(List.of(world.getLoadedChunks()));
        chunks.sort(Comparator.comparingLong(chunk -> centres.stream()
                .mapToLong(c -> square(chunk.getX() - c[0]) + square(chunk.getZ() - c[1]))
                .min().orElse(0)));
        chunks.forEach(this::enqueueIfNeeded);
    }

    private static long square(long n) {
        return n * n;
    }

    private void enqueueIfNeeded(Chunk chunk) {
        World world = chunk.getWorld();
        if (level(world) != null || chunk.getPersistentDataContainer().has(recordKey, PersistentDataType.BYTE_ARRAY)) {
            queue.add(new Key(world.getUID(), chunk.getX(), chunk.getZ()));
        }
    }

    void tick() {
        deadline = System.nanoTime() + nanosPerTick;
        changesLeft = changesPerTick;
        while (changesLeft > 0 && System.nanoTime() < deadline) {
            if (job == null && (job = nextJob()) == null) {
                toNotify.forEach(s -> SealevelPlugin.say(s, ChatColor.GREEN, "Done with all loaded chunks."));
                toNotify.clear();
                return;
            }
            try {
                if (!job.run()) return; // out of budget, continue next tick
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.SEVERE, "Skipping chunk " + job.key, e);
            }
            job = null;
        }
    }

    private Job nextJob() {
        while (!queue.isEmpty()) {
            var iterator = queue.iterator();
            Key key = iterator.next();
            iterator.remove();
            World world = plugin.getServer().getWorld(key.world);
            if (world != null && world.isChunkLoaded(key.x, key.z)) {
                return new Job(key, world, world.getChunkAt(key.x, key.z));
            }
            incoming.remove(key);
        }
        return null;
    }

    private boolean outOfBudget() {
        return changesLeft <= 0 || (++operations & 63) == 0 && System.nanoTime() >= deadline;
    }

    // ---- what counts as open space ----

    /** Blocks that water replaces (or, for tree leaves, soaks). */
    private static boolean fillable(Block block) {
        Material type = block.getType();
        if (type.isAir()) return true;
        if (type == Material.WATER || type == Material.LAVA || type == Material.LIGHT
                || type == Material.STRUCTURE_VOID) return false;
        if (Tag.LEAVES.isTagged(type)) {
            // Player-placed leaves count as a wall or roof; natural tree leaves do not.
            Leaves leaves = (Leaves) block.getBlockData();
            return !leaves.isPersistent() && !leaves.isWaterlogged();
        }
        return Tag.REPLACEABLE.isTagged(type) || Tag.SAPLINGS.isTagged(type)
                || Tag.CROPS.isTagged(type) || Tag.SMALL_FLOWERS.isTagged(type);
    }

    /** Space that water travels through: fillable, or already wet. Everything else is a barrier. */
    private static boolean open(Block block) {
        if (fillable(block)) return true;
        return switch (block.getType()) {
            case WATER, KELP, KELP_PLANT, SEAGRASS, TALL_SEAGRASS, BUBBLE_COLUMN -> true;
            default -> Tag.LEAVES.isTagged(block.getType())
                    && !((Leaves) block.getBlockData()).isPersistent();
        };
    }

    // ---- records ----

    private ChunkRecord record(Chunk chunk) {
        World world = chunk.getWorld();
        Key key = new Key(world.getUID(), chunk.getX(), chunk.getZ());
        ChunkRecord record = records.get(key);
        if (record == null) {
            int height = world.getMaxHeight() - world.getMinHeight();
            byte[] saved = chunk.getPersistentDataContainer().get(recordKey, PersistentDataType.BYTE_ARRAY);
            record = saved == null ? new ChunkRecord(height) : ChunkRecord.fromBytes(saved, height);
            records.put(key, record);
        }
        return record;
    }

    private void save(Chunk chunk, ChunkRecord record) {
        PersistentDataContainer data = chunk.getPersistentDataContainer();
        if (record.isEmpty()) data.remove(recordKey);
        else data.set(recordKey, PersistentDataType.BYTE_ARRAY, record.toBytes());
    }

    // ---- one chunk of work ----

    private enum Phase { RESTORE, SEED_NEIGHBOURS, SEED_SKY, SPREAD, FILL }

    private final class Job {
        final Key key;
        final World world;
        private final Chunk chunk;
        private final ChunkRecord record;
        private final Integer target;
        private final long epoch;
        private final int minY;
        private final int height;

        private final BitSet visited = new BitSet();
        private final int[] frontier; // each cell enters at most once
        private int head, tail;
        private final BitSet toFill = new BitSet();
        private Phase phase = Phase.RESTORE;
        private int cursor;

        Job(Key key, World world, Chunk chunk) {
            this.key = key;
            this.world = world;
            this.chunk = chunk;
            this.record = record(chunk);
            this.target = level(world);
            this.epoch = epoch(world);
            this.minY = world.getMinHeight();
            this.height = world.getMaxHeight() - minY;
            this.frontier = new int[height * 256];
        }

        private Block block(int cell) {
            return chunk.getBlock(cell & 15, (cell >> 8) + minY, (cell >> 4) & 15);
        }

        private void visit(int cell) {
            if (!visited.get(cell)) {
                visited.set(cell);
                frontier[tail++] = cell;
            }
        }

        /** Returns false when this tick's budget is used up. */
        boolean run() {
            if (phase == Phase.RESTORE) {
                if (!restore()) return false;
                if (target == null) return true;
                phase = Phase.SEED_NEIGHBOURS;
            }
            if (phase == Phase.SEED_NEIGHBOURS) {
                seedFromNeighbours();
                Long done = chunk.getPersistentDataContainer().get(doneKey, PersistentDataType.LONG);
                // Already flooded from the sky: only new water from neighbours matters.
                cursor = done != null && done == epoch ? 256 : 0;
                phase = Phase.SEED_SKY;
            }
            if (phase == Phase.SEED_SKY) {
                while (cursor < 256) {
                    if (System.nanoTime() >= deadline) return false;
                    seedColumn(cursor & 15, cursor >> 4);
                    cursor++;
                }
                phase = Phase.SPREAD;
            }
            if (phase == Phase.SPREAD) {
                if (!spread()) return false;
                for (int cell = toFill.nextSetBit(0); cell >= 0; cell = toFill.nextSetBit(cell + 1)) {
                    Block block = block(cell);
                    // Nearly every cell is plain air; skip building its description each time.
                    record.remember(cell, block.getType() == Material.AIR
                            ? "minecraft:air" : block.getBlockData().getAsString());
                }
                save(chunk, record); // saved before changing anything, so it can always be undone
                cursor = 0;
                phase = Phase.FILL;
            }
            for (int cell = toFill.nextSetBit(cursor); cell >= 0; cell = toFill.nextSetBit(cell + 1)) {
                if (outOfBudget()) {
                    cursor = cell;
                    return false;
                }
                flood(block(cell));
            }
            chunk.getPersistentDataContainer().set(doneKey, PersistentDataType.LONG, epoch);
            return true;
        }

        private void flood(Block block) {
            if (!fillable(block)) return; // a player changed it since we looked
            BlockData data = block.getBlockData();
            if (Tag.LEAVES.isTagged(block.getType())) {
                ((Waterlogged) data).setWaterlogged(true);
            } else {
                data = Material.WATER.createBlockData();
            }
            block.setBlockData(data, false); // no physics: no cascading updates
            changesLeft--;
        }

        /** Undoes flooding above the target (or all of it when restoring the default). */
        private boolean restore() {
            int from = target == null ? 0 : target - minY + 1;
            if (cursor == 0) cursor = from * 256;
            if (record.isEmpty()) {
                chunk.getPersistentDataContainer().remove(recordKey);
                cursor = 0;
                return true;
            }
            boolean changed = false;
            for (; cursor < height * 256; cursor++) {
                if (outOfBudget()) return false;
                String original = record.original(cursor);
                if (original == null) continue;
                unflood(block(cursor), original);
                record.forget(cursor);
                changed = true;
            }
            if (changed) save(chunk, record);
            cursor = 0;
            return true;
        }

        /** Leaves alone anything players have since built in the water. */
        private void unflood(Block block, String original) {
            BlockData before = plugin.getServer().createBlockData(original);
            BlockData now = block.getBlockData();
            if (now.getMaterial() == Material.WATER) {
                block.setBlockData(before, false);
            } else if (now instanceof Waterlogged wet && wet.isWaterlogged()) {
                wet.setWaterlogged(false);
                block.setBlockData(wet, false);
            } else {
                return;
            }
            changesLeft--;
        }

        private void seedColumn(int x, int z) {
            int top = world.getHighestBlockYAt(chunk.getX() * 16 + x, chunk.getZ() * 16 + z, HeightMap.WORLD_SURFACE);
            // Walk down from the sky to the first barrier.
            int y = Math.min(top, world.getMaxHeight() - 1);
            while (y >= minY && open(chunk.getBlock(x, y, z))) y--;
            for (int seed = target; seed > y; seed--) {
                visit((seed - minY) * 256 + z * 16 + x);
            }
        }

        private void seedFromNeighbours() {
            Set<Integer> arrived = incoming.remove(key);
            if (arrived != null) {
                for (int cell : arrived) {
                    if ((cell >> 8) + minY <= target && open(block(cell))) visit(cell);
                }
            }
            for (int[] side : SIDES) {
                int nx = key.x + side[0], nz = key.z + side[1];
                if (!world.isChunkLoaded(nx, nz)) continue;
                ChunkRecord other = record(world.getChunkAt(nx, nz));
                if (other.isEmpty()) continue;
                for (int y = 0; y <= target - minY; y++) {
                    for (int i = 0; i < 16; i++) {
                        int x = side[0] == 0 ? i : side[0] > 0 ? 15 : 0;
                        int z = side[1] == 0 ? i : side[1] > 0 ? 15 : 0;
                        int theirs = y * 256 + ((z + side[1]) & 15) * 16 + ((x + side[0]) & 15);
                        int ours = y * 256 + z * 16 + x;
                        if (other.original(theirs) != null && open(block(ours))) visit(ours);
                    }
                }
            }
        }

        private boolean spread() {
            int ceiling = target - minY;
            while (head < tail) {
                if (outOfBudget()) return false;
                int cell = frontier[head++];
                if (fillable(block(cell))) toFill.set(cell);

                int x = cell & 15, z = (cell >> 4) & 15, y = cell >> 8;
                if (y > 0) step(x, y - 1, z);
                if (y < ceiling) step(x, y + 1, z);
                for (int[] side : SIDES) step(x + side[0], y, z + side[1]);
            }
            return true;
        }

        private void step(int x, int y, int z) {
            if (x >= 0 && x < 16 && z >= 0 && z < 16) {
                int cell = y * 256 + z * 16 + x;
                if (!visited.get(cell) && open(chunk.getBlock(x, y + minY, z))) visit(cell);
                return;
            }
            // Crossing into a neighbouring chunk: hand the water over to it.
            int nx = key.x + (x >> 4), nz = key.z + (z >> 4);
            if (!world.isChunkLoaded(nx, nz)) return; // it will look back at us when it loads
            Block there = world.getBlockAt(nx * 16 + (x & 15), y + minY, nz * 16 + (z & 15));
            if (!fillable(there)) return;
            Key next = new Key(key.world, nx, nz);
            incoming.computeIfAbsent(next, k -> new HashSet<>()).add(y * 256 + (z & 15) * 16 + (x & 15));
            queue.add(next);
        }
    }

    // ---- events ----

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        enqueueIfNeeded(event.getChunk());
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        Key key = new Key(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        if (job != null && job.key.equals(key)) job = null; // redone when it loads again
        queue.remove(key);
        incoming.remove(key);
        records.remove(key);
    }

    private boolean flooded(Block block) {
        Chunk chunk = block.getChunk();
        ChunkRecord record = record(chunk);
        int minY = block.getWorld().getMinHeight();
        if (record.isEmpty() || block.getY() < minY || block.getY() >= block.getWorld().getMaxHeight()) return false;
        return record.original((block.getY() - minY) * 256 + (block.getZ() & 15) * 16 + (block.getX() & 15)) != null;
    }

    /** Flood water stays still: it cannot pour into buildings or leave a mess behind. */
    @EventHandler(ignoreCancelled = true)
    public void onFlow(BlockFromToEvent event) {
        if (flooded(event.getBlock())) event.setCancelled(true);
    }

    /** No freezing over in cold biomes, which the restore could not undo. */
    @EventHandler(ignoreCancelled = true)
    public void onForm(BlockFormEvent event) {
        if (flooded(event.getBlock())) event.setCancelled(true);
    }
}
