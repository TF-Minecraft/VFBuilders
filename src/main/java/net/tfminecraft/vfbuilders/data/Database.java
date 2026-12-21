package net.tfminecraft.vfbuilders.data;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.bukkit.Bukkit;
import org.bukkit.Location;

import net.tfminecraft.vfbuilders.VFBuilders;
import net.tfminecraft.vfbuilders.core.ActiveStation;
import net.tfminecraft.vfbuilders.core.Station;
import net.tfminecraft.vfbuilders.loaders.StationLoader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class Database {

    private static final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    /** Held while a snapshot file is written; package-visible so tests can hold the writer. */
    static final Object WRITE_LOCK = new Object();
    private static final AtomicLong snapshots = new AtomicLong();
    // Guarded by WRITE_LOCK: the newest snapshot that has started writing.
    private static long newestWrite;
    private static ExecutorService writer;
    /**
     * Saved stations whose world (or building site's world) is not loaded on this server: a stations
     * file copied from another server, or a world that is not loaded yet. Their JSON is kept exactly
     * as read and written back with every save, and they become stations again when their worlds
     * load. Turning them into stations without a world made every save fail, cancelling every build.
     */
    private static List<JsonObject> parked = new ArrayList<>();

    /** The stations file, under the plugin's current data folder. */
    static Path path() {
        return file().toPath();
    }

    private static File file() {
        return new File(VFBuilders.plugin.getDataFolder(), "data/stations.json");
    }

    public static void saveStations(Map<Location, ActiveStation> stations) {
        saveStationsNow(stations);
    }

    /**
     * Writes the stations durably before returning. Callers that must know the state is on disk
     * (construction start, completion, cancellation, station removal, disable) use this.
     */
    public static boolean saveStationsNow(Map<Location, ActiveStation> stations) {
        try {
            return write(snapshot(stations));
        } catch (RuntimeException e) {
            e.printStackTrace();
            return false;
        }
    }

    /**
     * Snapshots the stations on the calling thread and writes them durably on the station writer
     * thread. A snapshot taken earlier than one already written is dropped, so a later synchronous
     * save is never overwritten by an older queued one.
     */
    public static CompletableFuture<Boolean> saveStationsLater(Map<Location, ActiveStation> stations) {
        Snapshot snapshot;
        try {
            snapshot = snapshot(stations);
        } catch (RuntimeException e) {
            e.printStackTrace();
            return CompletableFuture.completedFuture(false);
        }
        return CompletableFuture.supplyAsync(() -> write(snapshot), writer());
    }

    /** Finishes queued writes and stops the writer thread; the next background save starts a new one. */
    public static void close() {
        close(Duration.ofSeconds(30));
    }

    static void close(Duration timeout) {
        ExecutorService current;
        synchronized (Database.class) {
            current = writer;
            writer = null;
        }
        if (current == null) return;
        current.shutdown();
        try {
            if (!current.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                VFBuilders.plugin.getLogger().warning(
                    "Station writer still busy after " + timeout.toSeconds() + "s; the last synchronous save stands.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static synchronized ExecutorService writer() {
        if (writer == null) {
            writer = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "VFBuilders station writer");
                thread.setDaemon(true);
                return thread;
            });
        }
        return writer;
    }

    /** Include stations in unloaded worlds, whose records are parked until their world is available. */
    public static List<String> pendingVehicleTypes(Map<Location, ActiveStation> stations, UUID character) {
        List<String> types = new ArrayList<>();
        for (var station : stations.values()) {
            if (station.hasBlueprint() && character.equals(station.getConstructorCharacterId())
                    && station.getBlueprint().getVehicle() != null) {
                types.add(station.getBlueprint().getVehicle().getId());
            }
        }
        for (JsonObject raw : parked) {
            StationData data = gson.fromJson(raw, StationData.class);
            if (character.toString().equals(data.constructorCharacterId)) {
                if (data.paidType != null) {
                    types.add(data.paidType);
                    continue;
                }
                var blueprint = net.tfminecraft.vfbuilders.loaders.BlueprintLoader.getByString(data.blueprintId);
                if (blueprint != null && blueprint.getVehicle() != null) {
                    types.add(blueprint.getVehicle().getId());
                }
            }
        }
        return types;
    }

    private static Snapshot snapshot(Map<Location, ActiveStation> stations) {
        List<StationData> dataList = new ArrayList<>();

        for (ActiveStation station : stations.values()) {
            StationData data = new StationData();
            data.location = toSerializableLoc(station.getLocation());
            data.stationId = station.getStation().getId(); // Save station identifier
            data.spawnLocation = station.hasSpawnLocation() ? toSerializableLoc(station.getSpawnLocation()) : null;
            data.blueprintId = station.hasBlueprint() ? station.getBlueprint().getId() : null;
            data.timeLeft = station.getTimeLeft();
            data.outputUuid = station.getOutputUuid();
            if (station.hasBlueprint()) {
                data.paidInputs = station.getPaidInputs();
                data.paidType = station.paidType();
                data.constructorUuid = toText(station.getConstructorUuid());
                data.constructorCharacterId = toText(station.getConstructorCharacterId());
            }

            dataList.add(data);
        }
        JsonArray records = new JsonArray();
        for (StationData data : dataList) {
            records.add(gson.toJsonTree(data));
        }
        for (JsonObject raw : parked) {
            records.add(raw.deepCopy());
        }
        return new Snapshot(snapshots.incrementAndGet(), file(), records);
    }

    private static boolean write(Snapshot snapshot) {
        synchronized (WRITE_LOCK) {
            if (snapshot.sequence() < newestWrite) return true; // A newer snapshot already wrote.
            newestWrite = snapshot.sequence();
            // Older versions rewrite stations.json without receipt fields. Preserve evidence
            // independently before accepting a new paid build, even across a downgrade.
            JsonArray paid = new JsonArray();
            for (var entry : snapshot.stations()) {
                var row = entry.getAsJsonObject();
                if (row.has("paidInputs") && row.getAsJsonObject("paidInputs").size() > 0) paid.add(row);
            }
            File ledger = ledger(snapshot.target());
            if ((!paid.isEmpty() || ledger.exists()) && !writeFile(ledger, paid)) return false;
            return writeFile(snapshot.target(), snapshot.stations());
        }
    }

    private static File ledger(File stations) {
        return new File(stations.getParentFile(), "station-receipts.json");
    }

    // Old builds lack a durable unique job ID. Never pay an earlier job's materials automatically.
    private static void protectStrippedReceipt(JsonObject raw, JsonArray receipts) {
        if (raw.has("paidInputs") || !raw.has("blueprintId")) return;
        for (var entry : receipts) {
            var paid = entry.getAsJsonObject();
            if (Objects.equals(raw.get("location"), paid.get("location"))) {
                raw.add("paidInputs", paid.get("paidInputs"));
                raw.add("paidType", paid.get("paidType"));
                raw.add("previousBuild", java.util.Objects.requireNonNullElse(paid.get("previousBuild"), paid));
                raw.addProperty("needsReview", true);
                return;
            }
        }
    }

    private static boolean writeFile(File file, JsonArray records) {
        try {
            var directory = file.toPath().getParent();
            Files.createDirectories(directory);
            var temporary = Files.createTempFile(directory, "stations-", ".tmp");
            boolean replaced = false;
            try {
                try (FileOutputStream output = new FileOutputStream(temporary.toFile())) {
                    output.write(gson.toJson(records).getBytes(StandardCharsets.UTF_8));
                    output.getFD().sync();
                }
                Files.move(temporary, file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                replaced = true;
            } finally {
                if (!replaced) Files.deleteIfExists(temporary);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            e.printStackTrace();
            return false;
        }
    }

    // The target is resolved on the calling thread, so the writer thread never reads plugin state.
    private record Snapshot(long sequence, File target, JsonArray stations) {}

    public static HashMap<Location, ActiveStation> loadStations() {
        HashMap<Location, ActiveStation> loaded = new HashMap<>();
        parked = new ArrayList<>();

        File file = file();
        if (!file.exists()) return loaded;

        try (Reader reader = new FileReader(file)) {
            var receipts = ledger(file).exists()
                    ? JsonParser.parseString(Files.readString(ledger(file).toPath())).getAsJsonArray() : new JsonArray();
            JsonElement root = JsonParser.parseReader(reader);
            Set<String> unloadedWorlds = new TreeSet<>();
            for (JsonElement element : root.isJsonArray() ? root.getAsJsonArray() : new JsonArray()) {
                if (!element.isJsonObject()) continue;
                JsonObject raw = element.getAsJsonObject();
                protectStrippedReceipt(raw, receipts);
                StationData data = gson.fromJson(raw, StationData.class);
                String missing = missingWorld(data);
                if (missing != null) {
                    parked.add(raw);
                    unloadedWorlds.add(missing);
                    continue;
                }
                ActiveStation station = toStation(data);
                if (station != null) loaded.put(station.getLocation(), station);
            }
            if (!parked.isEmpty()) {
                VFBuilders.plugin.getLogger().warning("Kept " + parked.size()
                    + " saved station(s) awaiting their world, definition or receipt review (" + String.join(", ", unloadedWorlds)
                    + "); inspect data/stations.json before releasing any held build.");
            }
        } catch (IOException e) {
            e.printStackTrace();
        }

        return loaded;
    }

    /**
     * Kept stations whose worlds are loaded now (a world loaded after startup), as stations; they
     * leave the kept list. Unknown station types are dropped, as on a normal load.
     */
    public static List<ActiveStation> activateParked() {
        List<ActiveStation> activated = new ArrayList<>();
        Iterator<JsonObject> kept = parked.iterator();
        while (kept.hasNext()) {
            StationData data = gson.fromJson(kept.next(), StationData.class);
            if (missingWorld(data) != null) continue;
            kept.remove();
            ActiveStation station = toStation(data);
            if (station != null) activated.add(station);
        }
        return activated;
    }

    /**
     * Whether a kept record sits at this block. Such a block must not become a new, empty station:
     * when the record comes back, its saved construction would lose to the new station.
     */
    public static boolean isParkedAt(Location loc) {
        if (loc == null || loc.getWorld() == null) return false;
        for (JsonObject raw : parked) {
            SerializableLoc at = gson.fromJson(raw, StationData.class).location;
            if (at != null && loc.getWorld().getName().equals(at.world)
                    && loc.getBlockX() == at.x && loc.getBlockY() == at.y && loc.getBlockZ() == at.z) {
                return true;
            }
        }
        return false;
    }

    /** The world a saved station needs that is not loaded (its own, then its site's), or null. */
    private static String missingWorld(StationData data) {
        if (data.needsReview) return "receipt review required";
        if (data.paidType != null) {
            var definition = net.tfminecraft.vfbuilders.loaders.BlueprintLoader.getByString(data.blueprintId);
            if (definition == null || definition.getVehicle() == null
                    || !data.paidType.equals(definition.getVehicle().getId())) return "changed blueprint";
        }
        if (data.location == null) return "no location";
        if (Bukkit.getWorld(String.valueOf(data.location.world)) == null) return String.valueOf(data.location.world);
        if (data.spawnLocation != null && Bukkit.getWorld(String.valueOf(data.spawnLocation.world)) == null) {
            return String.valueOf(data.spawnLocation.world);
        }
        return null;
    }

    private static ActiveStation toStation(StationData data) {
        Station baseStation = StationLoader.getByString(data.stationId);
        if (baseStation == null) return null;
        ActiveStation station = new ActiveStation(
            toBukkitLoc(data.location),
            baseStation,
            data.blueprintId,
            data.timeLeft,
            data.spawnLocation != null ? toBukkitLoc(data.spawnLocation) : null,
            toUuid(data.constructorUuid),
            // Stations saved before 2.2.0 have no character; SimpleFactions resolves the heir.
            toUuid(data.constructorCharacterId)
        );
        station.setOutputUuid(data.outputUuid);
        station.setPaidInputs(data.paidInputs);
        station.restorePaidType(data.paidType);
        return station;
    }

    // === Serializable Helpers ===
    private static String toText(UUID id) {
        return id != null ? id.toString() : null;
    }

    private static UUID toUuid(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static SerializableLoc toSerializableLoc(Location loc) {
        return new SerializableLoc(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
    }

    private static Location toBukkitLoc(SerializableLoc loc) {
        return new Location(Bukkit.getWorld(loc.world), loc.x, loc.y, loc.z);
    }

    private static class SerializableLoc {
        String world;
        int x, y, z;

        public SerializableLoc(String world, int x, int y, int z) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private static class StationData {
        SerializableLoc location;
        SerializableLoc spawnLocation;
        String stationId;
        String blueprintId;
        int timeLeft;
        String constructorUuid;
        String constructorCharacterId;
        String outputUuid;
        String paidType;
        boolean needsReview;
        Map<String, Integer> paidInputs = Map.of();
    }
}

