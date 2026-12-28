package dev.sealevel;

import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.stream.Stream;

public final class SealevelPlugin extends JavaPlugin {
    private Flooder flooder;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        int millis = Math.clamp(getConfig().getInt("max-millis-per-tick", 20), 1, 40);
        int changes = Math.max(100, getConfig().getInt("max-block-changes-per-tick", 8000));
        flooder = new Flooder(this, millis, changes);
        getServer().getPluginManager().registerEvents(flooder, this);
        getServer().getScheduler().runTaskTimer(this, flooder::tick, 1L, 1L);
        // Picks up where we left off after a restart or reload.
        getServer().getWorlds().forEach(flooder::enqueueLoaded);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length < 1 || args.length > 2) return false;

        World world = args.length == 2 ? getServer().getWorld(args[1])
                : sender instanceof Player player ? player.getWorld()
                : getServer().getWorlds().get(0);
        if (world == null) {
            say(sender, ChatColor.RED, "No world named '" + args[1] + "'.");
            return true;
        }

        if (args[0].equalsIgnoreCase("status")) {
            Integer level = flooder.level(world);
            say(sender, ChatColor.AQUA, world.getName() + ": "
                    + (level == null ? "default sea level" : "sea level raised to y=" + level)
                    + ", " + flooder.remaining() + " chunk(s) left to process.");
        } else if (args[0].equalsIgnoreCase("default")) {
            flooder.setLevel(world, null, sender);
            say(sender, ChatColor.GREEN, "Restoring the default sea level in " + world.getName()
                    + ". Unloaded areas are restored when they next load.");
        } else {
            int min = world.getSeaLevel() - 1; // the highest natural ocean block
            int max = world.getMaxHeight() - 1;
            int level;
            try {
                level = Integer.parseInt(args[0]);
            } catch (NumberFormatException e) {
                return false;
            }
            if (level < min || level > max) {
                say(sender, ChatColor.RED, "Choose a height from " + min + " to " + max + ".");
                return true;
            }
            flooder.setLevel(world, level, sender);
            say(sender, ChatColor.GREEN, "Raising the sea to y=" + level + " in " + world.getName()
                    + " (" + flooder.remaining() + " loaded chunks; more flood as they load).");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return Stream.of("default", "status", "80", "100")
                    .filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2) {
            return getServer().getWorlds().stream().map(World::getName)
                    .filter(s -> s.startsWith(args[1])).toList();
        }
        return List.of();
    }

    static void say(CommandSender to, ChatColor color, String message) {
        to.sendMessage(color + "[Sealevel] " + message);
    }
}
