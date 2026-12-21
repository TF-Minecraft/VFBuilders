package net.tfminecraft.vfbuilders.managers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import dev.lone.itemsadder.api.Events.FurnitureBreakEvent;
import net.tfminecraft.tlibs.TLibs;
import net.tfminecraft.tlibs.objects.api.subapi.BlockChecker;
import net.tfminecraft.vfbuilders.Cache;
import net.tfminecraft.vfbuilders.VFBuilders;
import net.tfminecraft.vfbuilders.core.ActivePlacement;
import net.tfminecraft.vfbuilders.core.ActiveStation;
import net.tfminecraft.vfbuilders.core.Blueprint;
import net.tfminecraft.vfbuilders.core.BlueprintCategory;
import net.tfminecraft.vfbuilders.core.ConstructorCharacter;
import net.tfminecraft.vfbuilders.core.Station;
import net.tfminecraft.vfbuilders.data.Database;
import net.tfminecraft.vfbuilders.display.StationTimerDisplay;
import net.tfminecraft.vfbuilders.enums.VFBGUI;
import net.tfminecraft.vfbuilders.events.BeginVehicleConstructionEvent;
import net.tfminecraft.vfbuilders.holders.VFBHolder;
import net.tfminecraft.vfbuilders.loaders.BlueprintLoader;
import net.tfminecraft.vfbuilders.loaders.CategoryLoader;
import net.tfminecraft.vfbuilders.loaders.StationLoader;
import net.tfminecraft.vehicleframework.VFLogger;

public class StationManager implements Listener {
    private HashMap<Location, ActiveStation> stations = new HashMap<>();
    private final Map<UUID, ActivePlacement> activePlacements = new HashMap<>();

    InventoryManager inv = new InventoryManager();
    static final String CANCEL_OTHERS = "vfbuilders.cancel.others";

    public List<String> pendingVehicleTypes(UUID character) {
        return Database.pendingVehicleTypes(stations, character);
    }

    public ActiveStation getStation(Block b) {
        if(stations.containsKey(b.getLocation())) return stations.get(b.getLocation());
        // A saved station waiting for its building site's world to load stays inert until then.
        if (Database.isParkedAt(b.getLocation())) return null;
        BlockChecker checker = TLibs.getBlockAPI().getChecker();
		for(Station station : StationLoader.get().values()) {
            if(checker.checkBlock(b, station.getBlock())) {
                ActiveStation a = new ActiveStation(b.getLocation(), station);
                stations.put(b.getLocation(), a);
                bindCheckpoint(a);
                return a;
            }
        }
        return null;
	}

    public void start() {
        stations = Database.loadStations();
        stations.values().forEach(this::bindCheckpoint);
        refreshAllDisplays();
        startStationTrailLoop();
        tickCycle();
        new BukkitRunnable() {
            @Override
            public void run() {
                if (stations.values().stream().anyMatch(ActiveStation::hasBlueprint)) {
                    // Only countdown progress changes between the synchronous checkpoints.
                    Database.saveStationsLater(stations);
                }
            }
        }.runTaskTimer(VFBuilders.plugin, 600L, 600L);
    }

    /** A world loaded after startup: its kept stations become stations again, construction and all. */
    @EventHandler
    public void onWorldLoad(org.bukkit.event.world.WorldLoadEvent event) {
        boolean added = false;
        for (ActiveStation station : Database.activateParked()) {
            if (stations.putIfAbsent(station.getLocation(), station) == null) {
                bindCheckpoint(station);
                added = true;
            }
        }
        if (added) refreshAllDisplays();
    }

    public void stop() {
        for (ActiveStation station : stations.values()) {
            station.removeDisplay();
        }
        Database.saveStations(stations);
        Database.close();
    }

    public void rebindAfterReload(Runnable reloadDefinitions) {
        reloadDefinitions.run();
        for (ActiveStation station : stations.values()) {
            station.rebindDefinitions();
        }
        Database.saveStationsNow(stations);
        refreshAllDisplays();
    }

    public void tickCycle() {
        new BukkitRunnable() {
            @Override
            public void run() {
                for (ActiveStation station : stations.values()) {
                    if(!station.hasBlueprint()) continue;
                    if(station.tick()) station.complete();
                }
            }
        }.runTaskTimer(VFBuilders.plugin, 0L, 20L); // every 5 ticks (0.25s)
    }

    private void bindCheckpoint(ActiveStation station) {
        station.setCheckpoint(() -> Database.saveStationsNow(stations));
    }

    public void startStationTrailLoop() {
        new BukkitRunnable() {
            @Override
            public void run() {
                for (ActiveStation station : stations.values()) {
                    if (!station.hasSpawnLocation()) continue;

                    Location from = station.getLocation().clone().add(0.5, 1, 0.5);
                    Location to = station.getSpawnLocation().clone().add(0, 1, 0);

                    drawParticleLine(from, to);
                }
            }
        }.runTaskTimer(VFBuilders.plugin, 0L, 5L); // every 5 ticks (0.25s)
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        Chunk chunk = e.getChunk();
        StationTimerDisplay.purgeTaggedInChunk(chunk.getWorld(), chunk.getX(), chunk.getZ());
        for (ActiveStation station : stationsInChunk(chunk)) {
            refreshStationDisplay(station);
        }
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent e) {
        for (ActiveStation station : stationsInChunk(e.getChunk())) {
            station.removeDisplay();
        }
    }

    private Iterable<ActiveStation> stationsInChunk(Chunk chunk) {
        List<ActiveStation> inChunk = new ArrayList<>();
        int chunkX = chunk.getX();
        int chunkZ = chunk.getZ();
        for (ActiveStation station : stations.values()) {
            Location loc = station.getLocation();
            if (loc.getWorld() == null || !loc.getWorld().equals(chunk.getWorld())) {
                continue;
            }
            if ((loc.getBlockX() >> 4) == chunkX && (loc.getBlockZ() >> 4) == chunkZ) {
                inChunk.add(station);
            }
        }
        return inChunk;
    }

    private void refreshAllDisplays() {
        for (ActiveStation station : stations.values()) {
            refreshStationDisplay(station);
        }
    }

    private void refreshStationDisplay(ActiveStation station) {
        if (!station.hasBlueprint()) {
            station.removeDisplay();
            return;
        }
        Location loc = station.getLocation();
        if (loc.getWorld() == null
                || !loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            station.removeDisplay();
            return;
        }
        StationTimerDisplay.purgeAtStationBlock(loc);
        StationTimerDisplay.purgeLegacyArmorStands(loc);
        station.ensureDisplay();
    }


    @EventHandler
    public void stationInteract(PlayerInteractEvent e) {
        if(!e.getAction().equals(Action.RIGHT_CLICK_BLOCK)) return;
        Block b = e.getClickedBlock();
        Player p = e.getPlayer();
        ActiveStation station = getStation(b);
        if(station == null) return;
        e.setCancelled(true);
        openStationMenu(p, station);
    }

    private void openStationMenu(Player p, ActiveStation station) {
        if (!station.hasBlueprint()) {
            inv.categoryView(null, p, station, true);
        } else {
            inv.progressView(p, station, canCancel(p, station), isBuilder(p, station));
        }
    }

    private static boolean isBuilder(Player p, ActiveStation station) {
        return station.isConstructor(p.getUniqueId(), ConstructorCharacter.of(p));
    }

    private static boolean canCancel(Player p, ActiveStation station) {
        return isBuilder(p, station) || p.hasPermission(CANCEL_OTHERS);
    }

    @EventHandler
    public void inventoryClick(InventoryClickEvent e) {
        if(!(e.getView().getTopInventory().getHolder() instanceof VFBHolder)) return;
        VFBHolder h = (VFBHolder) e.getView().getTopInventory().getHolder();
        e.setCancelled(true);
        Player p = (Player) e.getWhoClicked();
        ItemStack i = e.getCurrentItem();
        if(i == null) return;
        if(i.getType().equals(Material.BARRIER)) {
            if(h.getType().equals(VFBGUI.BLUEPRINT)) {
                inv.categoryView(null, p, h.getStation(), true);
            } else if (h.getType().equals(VFBGUI.CONFIRM_CANCEL)) {
                // Views change on the next tick, not inside the click event.
                Bukkit.getScheduler().runTask(VFBuilders.plugin, () -> {
                    if (isRegistered(h.getStation())) openStationMenu(p, h.getStation());
                    else p.closeInventory();
                });
            }
            p.playSound(p, Sound.BLOCK_NOTE_BLOCK_BIT, 1f, 1f);
            return;
        }
        ItemMeta m = i.getItemMeta();
        NamespacedKey key = new NamespacedKey(VFBuilders.plugin, "vfb_category_id");
        String id = m.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if(id != null) {
            BlueprintCategory cat = CategoryLoader.getByString(id);
            inv.blueprintView(null, p, cat, h.getStation(), true);
            p.playSound(p, Sound.BLOCK_NOTE_BLOCK_BIT, 1f, 1f);
            return;
        }
        String action = m.getPersistentDataContainer().get(
            new NamespacedKey(VFBuilders.plugin, "vfb_action"), PersistentDataType.STRING);
        if ("cancel".equals(action)) {
            Bukkit.getScheduler().runTask(VFBuilders.plugin, () -> {
                if (buildStillCancellable(p, h)) {
                    inv.confirmCancelView(p, h.getStation(), h.getBuildId(), isBuilder(p, h.getStation()));
                }
            });
            return;
        }
        if ("confirm_cancel".equals(action)) {
            Bukkit.getScheduler().runTask(VFBuilders.plugin, () -> {
                p.closeInventory();
                // Checked after the close, so close listeners cannot change what is cancelled.
                if (buildStillCancellable(p, h)) cancelFromMenu(p, h.getStation());
            });
            return;
        }
        key = new NamespacedKey(VFBuilders.plugin, "vfb_blueprint_id");
        id = m.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (id != null) {
            Blueprint b = BlueprintLoader.getByString(id);
            if (!b.hasInputs(p)) {
                p.sendMessage("§cYou lack the materials to build this.");
                p.playSound(p, Sound.ENTITY_VILLAGER_NO, 1f, 1f);
                return;
            }
            p.closeInventory();
            if (!isRegistered(h.getStation())) {
                p.sendMessage("§cThe station was removed, so nothing can be built there.");
                return;
            }

            ActivePlacement placement = new ActivePlacement(p, h.getStation(), b);
            activePlacements.put(p.getUniqueId(), placement);
            p.sendMessage("§aStand where it should be built, within "+Cache.constructionDistance+" blocks of the station, and left-click.");
            startParticleTrail(placement); // Method defined below
        }
    }

    // Keep the existing legacy text representation, formatting, and exact-string comparisons.
    @SuppressWarnings("deprecation")
    @EventHandler
    public void onPlayerLeftClick(PlayerInteractEvent e) {
        if (!e.getAction().name().contains("LEFT_CLICK")) return;

        Player p = e.getPlayer();
        UUID uuid = p.getUniqueId();

        if (!activePlacements.containsKey(uuid)) return;

        ActivePlacement placement = activePlacements.get(uuid);
        Location stationLoc = placement.getStation().getLocation();
        Location clickLoc = p.getLocation();

        if (!isRegistered(placement.getStation())) {
            activePlacements.remove(uuid);
            p.sendMessage("§cBuilding site choice cancelled: the station was removed.");
            return;
        }

        if (!java.util.Objects.equals(clickLoc.getWorld(), stationLoc.getWorld())
                || clickLoc.distanceSquared(stationLoc) > Math.pow(Cache.constructionDistance, 2)) {
            p.sendMessage("§cToo far from the station! (max "+Cache.constructionDistance+" blocks)");
            return;
        }

        Blueprint blueprint = placement.getBlueprint();

        // Re-check if player still has the required items
        if (!blueprint.hasInputs(p)) {
            activePlacements.remove(uuid);
            p.sendMessage("§cYou no longer have the required materials.");
            p.playSound(p, Sound.ENTITY_VILLAGER_NO, 1f, 1f);
            return;
        }

        ActiveStation station = placement.getStation();
        if (station.hasBlueprint()) {
            activePlacements.remove(uuid);
            p.sendMessage("§cThis station is already constructing a vehicle.");
            return;
        }
        // Credit the character playing now; without a current session the build still starts.
        UUID characterId = ConstructorCharacter.of(p);
        BeginVehicleConstructionEvent beginEvent = new BeginVehicleConstructionEvent(
            p, characterId, blueprint, station, clickLoc);
        Bukkit.getPluginManager().callEvent(beginEvent);
        if (beginEvent.isCancelled()) {
            if (!beginEvent.isKeepPlacement()) {
                activePlacements.remove(uuid);
            }
            return;
        }

        // Roll back any registration fee if an event listener consumed the materials.
        if (!blueprint.hasInputs(p)) {
            Bukkit.getPluginManager().callEvent(new net.tfminecraft.vfbuilders.events.VehicleConstructionCancelEvent(
                    p.getUniqueId(), characterId, blueprint, station, false));
            activePlacements.remove(uuid);
            return;
        }
        // Take the inputs and set the location
        blueprint.takeInputs(p);
        placement.getStation().setSpawnLocation(clickLoc);
        placement.setFinalSpawnLocation(clickLoc);
        station.selectBlueprint(blueprint, p.getUniqueId(), characterId);
        if (!Database.saveStationsNow(stations)) {
            // The atomic write kept the previous idle snapshot; undo only this rejected start.
            station.setCheckpoint(() -> true);
            station.cancelConstruction();
            bindCheckpoint(station);
            activePlacements.remove(uuid);
            p.sendMessage("§cConstruction could not be saved. Your materials have been returned.");
            return;
        }
        VFLogger.info(VFBuilders.plugin, "Construction started: station=" + stationLoc
            + " blueprint=" + blueprint.getId() + " account=" + p.getUniqueId()
            + " character=" + characterId);
        p.sendMessage("§aBuilding site chosen!");
        p.sendMessage("§7Right-click the station to see progress or cancel the build.");
        p.sendTitle("", "§eStarted Constructing "+blueprint.getVehicle().getName(), 10, 60, 10);
        p.playSound(p, Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
        activePlacements.remove(uuid);
    }



    /** The menu's build is still running on a registered station and this player may cancel it. */
    private boolean buildStillCancellable(Player p, VFBHolder h) {
        ActiveStation station = h.getStation();
        if (h.getBuildId() == station.getBuildId() && isRegistered(station)
                && station.isCancellable() && canCancel(p, station)) {
            return true;
        }
        p.closeInventory();
        p.sendMessage("§cThis build can no longer be cancelled.");
        return false;
    }

    private void cancelFromMenu(Player p, ActiveStation station) {
        Blueprint blueprint = station.getBlueprint();
        UUID account = station.getConstructorUuid();
        boolean builder = isBuilder(p, station);
        station.cancelConstruction(builder ? p : null);
        if (station.hasBlueprint()) {
            p.sendMessage("§cThe build could not be cancelled right now. Try again.");
            return;
        }
        VFLogger.info(VFBuilders.plugin, "Construction cancelled from the menu: station=" + station.getLocation()
            + " blueprint=" + blueprint.getId() + " builder=" + account + " by=" + p.getUniqueId());
        p.sendMessage(builder
            ? "§aConstruction cancelled. Your materials were returned; any that did not fit are at your feet."
            : "§aConstruction cancelled. The materials were dropped at the station.");
        p.playSound(p, Sound.BLOCK_NOTE_BLOCK_BASS, 1f, 1f);
    }

    private void startParticleTrail(ActivePlacement placement) {
        Player player = placement.getPlayer();
        UUID uuid = player.getUniqueId();
        Location stationLoc = placement.getStation().getLocation();

        // Particle trail updater
        new BukkitRunnable() {
            @Override
            public void run() {
                if (activePlacements.get(uuid) != placement) {
                    cancel(); return;
                }
                if (placement.getStation().hasBlueprint()) {
                    activePlacements.remove(uuid);
                    cancel(); return;
                }
                Location playerLoc = player.getLocation();
                if (!java.util.Objects.equals(playerLoc.getWorld(), stationLoc.getWorld())
                        || playerLoc.distanceSquared(stationLoc) > Math.pow(Cache.constructionDistance, 2)) return;

                drawParticleLine(stationLoc.clone().add(0.5, 1, 0.5),
                                playerLoc.clone().add(0, 1.5, 0));
            }
        }.runTaskTimer(VFBuilders.plugin, 0L, 5L);

        // 30-second timeout
        new BukkitRunnable() {
            @Override
            public void run() {
                if (activePlacements.get(uuid) == placement) {
                    activePlacements.remove(uuid);
                    player.sendMessage("§cYou took too long to choose a building site.");
                }
            }
        }.runTaskLater(VFBuilders.plugin, 20L * 30); // 30 seconds
    }

    private void drawParticleLine(Location start, Location end) {
        if (start.getWorld() == null) return;

        int chunkX = start.getBlockX() >> 4;
        int chunkZ = start.getBlockZ() >> 4;

        if (!start.getWorld().isChunkLoaded(chunkX, chunkZ)) return;

        Vector direction = end.toVector().subtract(start.toVector());
        double length = direction.length();
        direction.normalize();

        for (double d = 0; d < length; d += 0.5) {
            Location point = start.clone().add(direction.clone().multiply(d));
            point.getWorld().spawnParticle(Particle.DUST, point, 1,
                new Particle.DustOptions(Color.LIME, 1.2f));
        }
    }



    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent e) {
        UUID uuid = e.getPlayer().getUniqueId();
        if (activePlacements.containsKey(uuid)) {
            activePlacements.remove(uuid);
        }
    }

    @EventHandler
    public void onBlockBreak(BlockBreakEvent e) {
        if (e.isCancelled()) return;
        Block block = e.getBlock();
        Location loc = block.getLocation();

        if (!stations.containsKey(loc)) return;
        if (remove(loc)) e.getPlayer().sendMessage("§cStation removed.");
        else {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§cThe station cannot be removed right now. Try again.");
        }
    }

    @EventHandler
    public void onFurnitureBreak(FurnitureBreakEvent e) {
        if (e.isCancelled()) return;
        Location loc = e.getBukkitEntity().getLocation().getBlock().getLocation();

        if (!stations.containsKey(loc)) return;
        if (remove(loc)) e.getPlayer().sendMessage("§cStation removed.");
        else {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§cThe station cannot be removed right now. Try again.");
        }
    }

    private boolean remove(Location loc) {
        ActiveStation station = stations.get(loc);
        station.removeHolograms();

        if (station.hasBlueprint()) {
            station.cancelConstruction();
            if (station.hasBlueprint()) return false;
        }

        stations.remove(loc);
        station.setSpawnLocation(null); // Important to stop the particle trail
        if (!Database.saveStationsNow(stations)) {
            stations.put(loc, station);
            return false;
        }
        // A site choice for the removed station must not start a build on it later.
        activePlacements.values().removeIf(placement -> {
            if (placement.getStation() != station) return false;
            placement.getPlayer().sendMessage("§cBuilding site choice cancelled: the station was removed.");
            return true;
        });
        return true;
    }

    private boolean isRegistered(ActiveStation station) {
        return stations.get(station.getLocation()) == station;
    }

}
