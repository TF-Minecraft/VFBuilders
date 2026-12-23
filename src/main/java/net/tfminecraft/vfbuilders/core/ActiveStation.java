package net.tfminecraft.vfbuilders.core;

import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;

import net.kyori.adventure.text.Component;
import net.tfminecraft.vfbuilders.api.ConstructionFreezes;
import net.tfminecraft.vfbuilders.VFBuilders;
import net.tfminecraft.vfbuilders.display.StationTimerDisplay;
import net.tfminecraft.vfbuilders.events.VehicleConstructEvent;
import net.tfminecraft.vfbuilders.events.VehicleConstructionCancelEvent;
import net.tfminecraft.vfbuilders.loaders.BlueprintLoader;
import net.tfminecraft.vfbuilders.loaders.StationLoader;
import net.tfminecraft.vehicleframework.VFLogger;
import net.tfminecraft.vehicleframework.VehicleFramework;
import net.tfminecraft.vehicleframework.database.VehiclePersistence;
import net.tfminecraft.vehicleframework.enums.VehicleRemoveReason;
import net.tfminecraft.vehicleframework.managers.VehicleManager;
import net.tfminecraft.vehicleframework.vehicles.ActiveVehicle;

public class ActiveStation {
    private UUID id;
    private Station station;

    private int timeLeft;
    private Blueprint blueprint;
    private Location loc;
    private Location spawnLoc;
    private UUID constructorUuid;
    private UUID constructorCharacterId;
    private String outputUuid;
    private String paidType;

    public String paidType() {
        return paidType;
    }

    public void restorePaidType(String type) {
        paidType = type;
    }
    private java.util.Map<String, Integer> paidInputs = java.util.Map.of();

    public java.util.Map<String, Integer> getPaidInputs() {
        return paidInputs;
    }

    public void setPaidInputs(java.util.Map<String, Integer> inputs) {
        paidInputs = java.util.Map.copyOf(inputs);
    }

    // Keep building against the released VF API. A failed receipt write must retry before ownership is assigned.
    private static final java.util.Set<String> REFUNDABLE = java.util.Set.of(
            "wooden_cart", "small_car", "windrider", "scout", "karve");

    public java.util.function.Predicate<String> receiptWriter(Object repository) {
        if (paidInputs.isEmpty()) return uuid -> true;
        if (blueprint.getVehicle() == null) return null;
        String type = blueprint.getVehicle().getId();
        if (!REFUNDABLE.contains(type)) return uuid -> true;
        try {
            var method = repository.getClass().getMethod("recordBuild", String.class, String.class, java.util.Map.class);
            return uuid -> {
                try {
                    method.invoke(repository, uuid, type, paidInputs);
                    return true;
                } catch (ReflectiveOperationException ex) {
                    VFLogger.log("Cannot store construction receipt for " + uuid + ": " + ex);
                    return false;
                }
            };
        } catch (NoSuchMethodException olderFramework) {
            VFLogger.log("Waiting for VehicleFramework construction receipt support at " + loc);
            return null;
        }
    }
    private boolean constructionEventSent;
    private BooleanSupplier checkpoint = () -> true;

    private TextDisplay timerDisplay;
    private String freezeReason;
    private long buildId;

    
    public ActiveStation(Location loc, Station stored) {
        id = UUID.randomUUID();
        this.loc = loc;
        station = stored;
        timeLeft = 0;
    }

    public ActiveStation(Location loc, Station station, String blueprintId, int timeLeft, Location spawnLoc) {
        this(loc, station, blueprintId, timeLeft, spawnLoc, null);
    }

    public ActiveStation(
            Location loc,
            Station station,
            String blueprintId,
            int timeLeft,
            Location spawnLoc,
            UUID constructorUuid) {
        this(loc, station, blueprintId, timeLeft, spawnLoc, constructorUuid, null);
    }

    public ActiveStation(
            Location loc,
            Station station,
            String blueprintId,
            int timeLeft,
            Location spawnLoc,
            UUID constructorUuid,
            UUID constructorCharacterId) {
        this.id = UUID.randomUUID();
        this.loc = loc;
        this.station = station;
        this.timeLeft = timeLeft;
        this.constructorUuid = constructorUuid;
        this.constructorCharacterId = constructorCharacterId;

        if (blueprintId != null) {
            Blueprint blueprint = BlueprintLoader.getByString(blueprintId);
            if (blueprint != null) {
                this.blueprint = blueprint;
                ensureDisplay();
            }
        }

        if (spawnLoc != null) {
            setSpawnLocation(spawnLoc);
        }
    }


    public void selectBlueprint(Blueprint b, UUID constructorUuid) {
        selectBlueprint(b, constructorUuid, null);
    }

    public void selectBlueprint(Blueprint b, UUID constructorUuid, UUID constructorCharacterId) {
        blueprint = b;
        buildId++;
        setPaidInputs(b.getInputs());
        paidType = b.getVehicle() == null ? null : b.getVehicle().getId();
        timeLeft = b.getTime();
        this.constructorUuid = constructorUuid;
        this.constructorCharacterId = constructorCharacterId;
        outputUuid = null;
        constructionEventSent = false;
        freezeReason = null;
        ensureDisplay();
    }

    public boolean tick() {
        if (timeLeft <= 0) {
            removeHolograms();
            return true;
        }

        String reason = ConstructionFreezes.reason(
                constructorUuid, constructorCharacterId, blueprint == null ? null : blueprint.getId());
        if (reason != null) {
            freezeReason = reason;
            ensureDisplay();
            return false;
        }
        freezeReason = null;

        timeLeft--;
        ensureDisplay();

        if (timeLeft == 0) {
            removeHolograms();
        }

        return timeLeft == 0;
    }

    public void complete() {
        if (spawnLoc == null || blueprint == null) {
            return;
        }

        // Check if any player is within 96 blocks
        boolean hasNearbyPlayer = spawnLoc.getWorld().getPlayers().stream()
            .anyMatch(p -> p.getLocation().distanceSquared(spawnLoc) <= (96 * 96));

        if (!hasNearbyPlayer) {
            return; // Delay completion until a player is nearby
        }

        VehicleManager manager = VehicleFramework.getVehicleManager();
        VehiclePersistence persistence = VehiclePersistence.current();
        if (persistence == null) {
            VFLogger.log("Cannot complete construction: SQLite is not open at " + loc);
            return;
        }
        if (outputUuid != null && persistence.repository().find(outputUuid).isPresent()) {
            VFLogger.info(VFBuilders.plugin, "Construction output already stored: station=" + loc
                + " vehicle=" + outputUuid);
            clearConstructionDurably();
            return;
        }
        var writer = receiptWriter(persistence.repository());
        if (writer == null) return;
        ActiveVehicle vehicle = outputUuid == null ? null : manager.getByUUID(outputUuid);
        if (vehicle == null) {
            vehicle = manager.spawn(spawnLoc, blueprint.getVehicle());
            if (vehicle != null) {
                outputUuid = vehicle.getUUID();
                constructionEventSent = false;
                if (!checkpoint.getAsBoolean()) {
                    vehicle.remove(VehicleRemoveReason.UNLOAD);
                    outputUuid = null;
                    return;
                }
            }
        }
        if (vehicle == null) {
            VFLogger.log("Failed to spawn vehicle for blueprint " + blueprint.getId() + " at station " + loc);
            return;
        }

        if (!writer.test(outputUuid)) {
            // Do not let an unload or autosave persist an unowned output and bypass the retry.
            vehicle.remove(VehicleRemoveReason.UNLOAD);
            outputUuid = null;
            return;
        }
        Location completedSpawn = spawnLoc.clone();
        if (!constructionEventSent) {
            constructionEventSent = true;
            Bukkit.getPluginManager().callEvent(
                new VehicleConstructEvent(
                    constructorUuid, constructorCharacterId, vehicle, blueprint, completedSpawn, this));
        }
        if (!persistence.saveLive(vehicle)) {
            VFLogger.log("Cannot save constructed vehicle " + outputUuid + " at " + loc);
            return;
        }

        // Visual effects
        Location center = completedSpawn.clone().add(0.5, 1, 0.5);

        center.getWorld().spawnParticle(Particle.EXPLOSION, center, 10, 0.3, 0.3, 0.3, 0.05);
        center.getWorld().spawnParticle(Particle.CLOUD, center, 20, 0.5, 0.5, 0.5, 0.01);
        center.getWorld().spawnParticle(Particle.ENCHANT, center, 40, 0.6, 1, 0.6, 0);

        center.getWorld().playSound(center, Sound.ENTITY_IRON_GOLEM_REPAIR, 1f, 1.2f);
        center.getWorld().playSound(center, Sound.BLOCK_BEACON_ACTIVATE, 0.8f, 1.6f);

        clearConstructionDurably();
    }

    public void cancelConstruction() {
        cancelConstruction(null);
    }

    /**
     * Cancels the build. The materials go to {@code refundTo} when set (any that do not fit drop at
     * their feet), otherwise they drop at the station.
     */
    public void cancelConstruction(Player refundTo) {
        if (outputUuid != null) {
            VehiclePersistence persistence = VehiclePersistence.current();
            if (persistence != null && persistence.repository().find(outputUuid).isPresent()) {
                if (clearConstructionDurably()) {
                    removeHolograms();
                    freezeReason = null;
                    timeLeft = 0;
                }
            }
            return;
        }
        Blueprint cancelled = blueprint;
        UUID account = constructorUuid;
        UUID character = constructorCharacterId;
        if (!clearConstructionDurably()) return;
        if (cancelled != null) {
            if (refundTo != null) cancelled.give(refundTo);
            else cancelled.drop(loc.clone().add(0.5, 1, 0.5));
            Bukkit.getPluginManager().callEvent(
                new VehicleConstructionCancelEvent(
                    account, character, cancelled, this));
        }
        removeHolograms();
        freezeReason = null;
        timeLeft = 0;
    }

    private boolean clearConstructionDurably() {
        Blueprint previousBlueprint = blueprint;
        Location previousSpawn = spawnLoc;
        UUID previousAccount = constructorUuid;
        UUID previousCharacter = constructorCharacterId;
        String previousOutput = outputUuid;
        blueprint = null;
        spawnLoc = null;
        constructorUuid = null;
        constructorCharacterId = null;
        outputUuid = null;
        if (checkpoint.getAsBoolean()) return true;
        blueprint = previousBlueprint;
        spawnLoc = previousSpawn;
        constructorUuid = previousAccount;
        constructorCharacterId = previousCharacter;
        outputUuid = previousOutput;
        return false;
    }

    public void setCheckpoint(BooleanSupplier checkpoint) {
        this.checkpoint = checkpoint;
    }

    public String getOutputUuid() {
        return outputUuid;
    }

    public void setOutputUuid(String outputUuid) {
        this.outputUuid = outputUuid;
    }

    public UUID getUuid() {
        return id;
    }

    public Location getLocation() {
        return loc;
    }

    public Station getStation() {
        return station;
    }

    public boolean hasBlueprint() {
        return blueprint != null;
    }

    public Blueprint getBlueprint() {
        return blueprint;
    }

    public void setTimeLeft(int i) {
        timeLeft = i;
    }

    public int getTimeLeft() {
        return timeLeft;
    }

    public boolean hasSpawnLocation() {
        return spawnLoc != null;
    }

    public Location getSpawnLocation() {
        return spawnLoc;
    }

    public void setSpawnLocation(Location loc) {
        spawnLoc = loc;
    }

    public UUID getConstructorUuid() {
        return constructorUuid;
    }

    /** Null when the constructor had no current character session, or for older saved projects. */
    public UUID getConstructorCharacterId() {
        return constructorCharacterId;
    }

    public void rebindDefinitions() {
        if (station != null) {
            Station updatedStation = StationLoader.getByString(station.getId());
            if (updatedStation != null) {
                station = updatedStation;
            }
        }
        if (blueprint == null) {
            return;
        }
        Blueprint updatedBlueprint = BlueprintLoader.getByString(blueprint.getId());
        if (updatedBlueprint != null) {
            // Keep the original in-memory definition when the same blueprint ID is repurposed.
            if (paidType != null && (updatedBlueprint.getVehicle() == null
                    || !paidType.equals(updatedBlueprint.getVehicle().getId()))) return;
            blueprint = updatedBlueprint;
            return;
        }
        cancelConstruction();
    }

    /** True while cancelling still refunds: time is left and no vehicle has been spawned. */
    public boolean isCancellable() {
        return blueprint != null && outputUuid == null && timeLeft > 0;
    }

    /**
     * True for the account that started the build, playing the character it was started as
     * (any character of that account when none was recorded).
     */
    public boolean isConstructor(UUID account, UUID character) {
        return constructorUuid != null && constructorUuid.equals(account)
            && (constructorCharacterId == null || constructorCharacterId.equals(character));
    }

    /** Changes with every build started here, so a menu can tell its build from a later one. */
    public long getBuildId() {
        return buildId;
    }

    public String getFreezeReason() {
        return freezeReason;
    }

    public void setConstructorUuid(UUID constructorUuid) {
        this.constructorUuid = constructorUuid;
    }

    public void ensureDisplay() {
        if (!hasBlueprint()) {
            removeDisplay();
            return;
        }
        if (loc.getWorld() == null || !loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            removeDisplay();
            return;
        }

        StationTimerDisplay.purgeAtStationBlock(loc);
        StationTimerDisplay.purgeLegacyArmorStands(loc);

        Component text = StationTimerDisplay.formatText(blueprint.getVehicle().getName(), timeLeft, freezeReason);
        if (timerDisplay == null || timerDisplay.isDead()) {
            timerDisplay = StationTimerDisplay.spawn(loc.getWorld(), loc, text);
        } else {
            StationTimerDisplay.update(timerDisplay, loc, text);
        }
    }

    public void removeDisplay() {
        StationTimerDisplay.remove(timerDisplay);
        timerDisplay = null;
    }

    public void removeHolograms() {
        removeDisplay();
    }

}
