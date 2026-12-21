package net.tfminecraft.vfbuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.util.*;
import net.tfminecraft.vfbuilders.core.*;
import net.tfminecraft.vfbuilders.data.Database;
import net.tfminecraft.vfbuilders.loaders.*;
import org.bukkit.*;
import org.junit.jupiter.api.*;
import org.mockbukkit.mockbukkit.*;

class DatabaseTest {
  @Test
  void temporaryCreationAndSerializationFailuresKeepTheLastSnapshot() throws Exception {
    Path temp = DatabaseFixture.folder();
    VFBuilders.plugin = mock(VFBuilders.class);
    when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
    var directory = Files.createDirectories(temp.resolve("data"));
    var file = directory.resolve("stations.json");
    Files.writeString(file, "[]");
    try {
      try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
        files
            .when(() -> Files.createTempFile(eq(directory), eq("stations-"), eq(".tmp")))
            .thenThrow(new java.io.IOException("simulated temporary creation failure"));
        assertFalse(Database.saveStationsNow(Map.of()));
      }
      assertEquals("[]", Files.readString(file));
      var detached = mock(ActiveStation.class);
      when(detached.getLocation()).thenReturn(new Location(null, 1, 2, 3));
      assertFalse(Database.saveStationsNow(Map.of(new Location(null, 1, 2, 3), detached)));
      assertEquals("[]", Files.readString(file));
    } finally {
      VFBuilders.plugin = null;
      Files.deleteIfExists(file);
    }
  }

  @Test
  void failedAtomicReplacementPreservesTheLastSnapshotAndCleansTemporaryFiles() throws Exception {
    Path temp = DatabaseFixture.folder();
    VFBuilders.plugin = mock(VFBuilders.class);
    when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
    var directory = Files.createDirectories(temp.resolve("data"));
    var file = directory.resolve("stations.json");
    Files.writeString(file, "[]");
    try {
      try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
        files
            .when(() -> Files.move(any(Path.class), eq(file), any(CopyOption[].class)))
            .thenThrow(new java.io.IOException("simulated replacement failure"));
        assertFalse(Database.saveStationsNow(Map.of()));
      }
      assertEquals("[]", Files.readString(file));
      try (var paths = Files.list(directory)) {
        assertEquals(List.of(file), paths.toList());
      }
      assertTrue(Database.saveStationsNow(Map.of()));
      assertEquals("[]", Files.readString(file));
    } finally {
      VFBuilders.plugin = null;
      Files.deleteIfExists(file);
    }
  }

  @Test
  void checkpointDoesNotRemoveConstructionDisplays() throws Exception {
    Path temp = DatabaseFixture.folder();
    VFBuilders.plugin = mock(VFBuilders.class);
    when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
    Files.createDirectories(temp.resolve("data"));
    var world = mock(World.class);
    when(world.getName()).thenReturn("build-world");
    var loc = new Location(world, 3, 64, 5);
    var definition = mock(Station.class);
    when(definition.getId()).thenReturn("dock");
    var station = mock(ActiveStation.class);
    when(station.getLocation()).thenReturn(loc);
    when(station.getStation()).thenReturn(definition);
    try {
      Database.saveStations(Map.of(loc, station));
      verify(station, never()).removeHolograms();
    } finally {
      VFBuilders.plugin = null;
      Files.deleteIfExists(temp.resolve("data/stations.json"));
    }
  }

  @Test
  void savesRestoresLegacyAndOwnedProjectsAndHandlesIoFailures() throws Exception {
    var server = MockBukkit.mock();
    Path temp = DatabaseFixture.folder();
    try {
      VFBuilders.plugin = mock(VFBuilders.class);
      when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
      Files.createDirectories(temp.resolve("data"));
      var file = temp.resolve("data/stations.json");
      var world = server.addSimpleWorld("build-world");
      var loc = new Location(world, 3, 64, 5);
      var definition = mock(Station.class);
      when(definition.getId()).thenReturn("dock");
      StationLoader.get().clear();
      BlueprintLoader.get().clear();
      StationLoader.get().put("dock", definition);
      new Database();
      assertTrue(Database.loadStations().isEmpty());
      var empty = new ActiveStation(loc, definition);
      Database.saveStations(Map.of(loc, empty));
      var loaded = Database.loadStations();
      assertEquals(1, loaded.size());
      assertNull(loaded.get(loc).getConstructorUuid());
      assertFalse(loaded.get(loc).hasBlueprint());
      var blueprint = mock(Blueprint.class);
      when(blueprint.getId()).thenReturn("boat");
      when(blueprint.getTime()).thenReturn(40);
      BlueprintLoader.get().put("boat", blueprint);
      try (var display = mockStatic(net.tfminecraft.vfbuilders.display.StationTimerDisplay.class)) {
        world.unloadChunk(0, 0);
        empty.selectBlueprint(blueprint, null);
        empty.setSpawnLocation(loc.clone().add(2, 0, 0));
        Database.saveStations(Map.of(loc, empty));
        assertTrue(Database.loadStations().get(loc).hasBlueprint());
        var uuid = UUID.randomUUID();
        empty.setConstructorUuid(uuid);
        empty.setTimeLeft(12);
        Database.saveStations(Map.of(loc, empty));
        var restored = Database.loadStations().get(loc);
        assertEquals(uuid, restored.getConstructorUuid());
        assertEquals(12, restored.getTimeLeft());
        assertEquals(empty.getSpawnLocation(), restored.getSpawnLocation());
        String valid = Files.readString(file);
        Files.writeString(file, valid.replace(uuid.toString(), "invalid"));
        assertNull(Database.loadStations().get(loc).getConstructorUuid());
        Files.writeString(file, valid.replace(uuid.toString(), ""));
        assertNull(Database.loadStations().get(loc).getConstructorUuid());
        StationLoader.get().clear();
        assertTrue(Database.loadStations().isEmpty());
      }
      Files.delete(file);
      Files.createDirectory(file);
      assertTrue(Database.loadStations().isEmpty());
      assertDoesNotThrow(() -> Database.saveStations(Map.of()));
    } finally {
      VFBuilders.plugin = null;
      MockBukkit.unmock();
      try (var paths = Files.walk(temp)) {
        for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }

  @Test
  void stationsInWorldsNotLoadedHereAreKeptAndDoNotBreakSaves() throws Exception {
    var server = MockBukkit.mock();
    Path temp = DatabaseFixture.folder();
    try {
      VFBuilders.plugin = mock(VFBuilders.class);
      var logger = mock(java.util.logging.Logger.class);
      when(VFBuilders.plugin.getLogger()).thenReturn(logger);
      when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
      Files.createDirectories(temp.resolve("data"));
      var file = temp.resolve("data/stations.json");
      var world = server.addSimpleWorld("build-world");
      var loc = new Location(world, 3, 64, 5);
      var definition = mock(Station.class);
      when(definition.getId()).thenReturn("dock");
      StationLoader.get().clear();
      BlueprintLoader.get().clear();
      StationLoader.get().put("dock", definition);
      // A file copied from a server with another world, plus an entry without a location.
      Files.writeString(
          file,
          """
          [{"location": {"world": "other-map", "x": 408, "y": 281, "z": 1780}, "stationId": "dock", "timeLeft": 7,
            "newerField": {"kept": true}},
           {"stationId": "dock", "timeLeft": 0},
           {"location": {"world": "build-world", "x": 9, "y": 64, "z": 9}, "stationId": "dock",
            "spawnLocation": {"world": "site-world", "x": 0, "y": 64, "z": 0}},
           17,
           {"location": {"world": "build-world", "x": 3, "y": 64, "z": 5}, "stationId": "dock", "timeLeft": 0}]
          """);
      var loaded = Database.loadStations();
      assertEquals(Set.of(loc), loaded.keySet());
      // a station whose building site is in a missing world is kept too; a stray number is skipped
      verify(logger).warning(contains("Kept 3 saved station(s) awaiting their world, definition or receipt review (no location, other-map, site-world)"));
      // Saving works (it used to throw on the world-less station) and keeps the other server's entries.
      assertTrue(Database.saveStationsNow(loaded));
      String saved = Files.readString(file);
      assertTrue(saved.contains("other-map"));
      assertTrue(saved.contains("\"timeLeft\": 7"));
      assertTrue(saved.contains("newerField")); // fields this version does not know survive
      assertEquals(Set.of(loc), Database.loadStations().keySet());
      // The block of a kept station (its world loaded, its site's not) is known; other blocks are not.
      assertTrue(Database.isParkedAt(new Location(world, 9, 64, 9)));
      assertFalse(Database.isParkedAt(new Location(world, 9, 65, 9)));
      assertFalse(Database.isParkedAt(new Location(world, 9, 64, 8)));
      assertFalse(Database.isParkedAt(new Location(world, 8, 64, 9)));
      assertFalse(Database.isParkedAt(new Location(server.addSimpleWorld("third"), 9, 64, 9)));
      assertFalse(Database.isParkedAt(new Location(null, 9, 64, 9)));
      assertFalse(Database.isParkedAt(null));
      // Worlds that load later bring their stations back; the rest stay kept.
      assertTrue(Database.activateParked().isEmpty());
      server.addSimpleWorld("site-world");
      server.addSimpleWorld("other-map");
      var back = Database.activateParked();
      assertEquals(2, back.size()); // the location-less entry stays kept
      assertTrue(back.stream().anyMatch(s -> s.getLocation().getWorld().getName().equals("other-map") && s.getTimeLeft() == 7));
      assertTrue(Database.activateParked().isEmpty());
      // A kept station of a type this server no longer has is dropped when its world loads, as on load.
      Files.writeString(file, "[{\"location\": {\"world\": \"late-world\", \"x\": 1, \"y\": 2, \"z\": 3}, \"stationId\": \"gone\"}]");
      assertTrue(Database.loadStations().isEmpty());
      server.addSimpleWorld("late-world");
      assertTrue(Database.activateParked().isEmpty());
      assertTrue(Database.activateParked().isEmpty());
      // A file that is not a list loads nothing.
      Files.writeString(file, "{}");
      assertTrue(Database.loadStations().isEmpty());
      // A file without such entries logs nothing more.
      Database.saveStationsNow(Map.of(loc, new ActiveStation(loc, definition)));
      clearInvocations(logger);
      Files.writeString(file, "[{\"location\": {\"world\": \"build-world\", \"x\": 3, \"y\": 64, \"z\": 5}, \"stationId\": \"dock\"}]");
      assertEquals(Set.of(loc), Database.loadStations().keySet());
      verifyNoInteractions(logger);
    } finally {
      VFBuilders.plugin = null;
      MockBukkit.unmock();
      try (var paths = Files.walk(temp)) {
        for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }

  @Test
  void constructorCharacterRoundTripsAndOlderSavesLoadWithoutOne() throws Exception {
    var server = MockBukkit.mock();
    Path temp = DatabaseFixture.folder();
    try {
      VFBuilders.plugin = mock(VFBuilders.class);
      when(VFBuilders.plugin.getDataFolder()).thenReturn(temp.toFile());
      Files.createDirectories(temp.resolve("data"));
      var file = temp.resolve("data/stations.json");
      var world = server.addSimpleWorld("build-world");
      var loc = new Location(world, 3, 64, 5);
      var definition = mock(Station.class);
      when(definition.getId()).thenReturn("dock");
      StationLoader.get().clear();
      BlueprintLoader.get().clear();
      StationLoader.get().put("dock", definition);
      var blueprint = mock(Blueprint.class);
      when(blueprint.getId()).thenReturn("boat");
      when(blueprint.getTime()).thenReturn(40);
      BlueprintLoader.get().put("boat", blueprint);
      var account = UUID.randomUUID();
      var character = UUID.randomUUID();
      try (var display = mockStatic(net.tfminecraft.vfbuilders.display.StationTimerDisplay.class)) {
        world.unloadChunk(0, 0);
        var station = new ActiveStation(loc, definition);
        station.selectBlueprint(blueprint, account, character);
        station.setPaidInputs(Map.of("v.oak_log", 16));
        station.setOutputUuid("constructed-output");
        var blocked = Files.createDirectory(file.resolveSibling("station-receipts.json"));
        try {
          assertFalse(Database.saveStationsNow(Map.of(loc, station)));
          assertFalse(Files.exists(file));
        } finally {
          Files.delete(blocked);
        }
        Database.saveStations(Map.of(loc, station));
        var restored = Database.loadStations().get(loc);
        assertEquals(account, restored.getConstructorUuid());
        assertEquals(character, restored.getConstructorCharacterId());
        assertEquals("constructed-output", restored.getOutputUuid());
        assertEquals(Map.of("v.oak_log", 16), restored.getPaidInputs());
        var vehicle = mock(net.tfminecraft.vehicleframework.vehicles.Vehicle.class);
        when(vehicle.getId()).thenReturn("karve");
        when(blueprint.getVehicle()).thenReturn(vehicle);
        assertEquals(java.util.List.of("karve"), Database.pendingVehicleTypes(Map.of(loc, restored), character));
        assertTrue(Database.pendingVehicleTypes(Map.of(loc, restored), account).isEmpty());
        assertTrue(Database.pendingVehicleTypes(Map.of(loc, new ActiveStation(loc, definition)), account).isEmpty());
        when(VFBuilders.plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        var snapshot = Files.readString(file);
        Files.writeString(file, snapshot.replace("build-world", "parked-world"));
        Database.loadStations();
        assertTrue(Database.pendingVehicleTypes(Map.of(), account).isEmpty());
        assertEquals(java.util.List.of("karve"), Database.pendingVehicleTypes(Map.of(), character));
        when(blueprint.getVehicle()).thenReturn(null);
        assertTrue(Database.pendingVehicleTypes(Map.of(loc, restored), character).isEmpty());
        assertNull(restored.receiptWriter(new Object()));
        assertTrue(Database.pendingVehicleTypes(Map.of(), character).isEmpty());
        BlueprintLoader.get().remove("boat");
        assertTrue(Database.pendingVehicleTypes(Map.of(), character).isEmpty());
        BlueprintLoader.get().put("boat", blueprint);
        when(blueprint.getVehicle()).thenReturn(vehicle);
        Files.writeString(file, snapshot);
        Database.loadStations();

        station.selectBlueprint(blueprint, account, character);
        station.setPaidInputs(Map.of("v.oak_log", 16));
        Database.saveStations(Map.of(loc, station));
        String current = Files.readString(file);
        assertEquals("karve", Database.loadStations().get(loc).paidType());
        when(vehicle.getId()).thenReturn("scout");
        assertTrue(Database.loadStations().isEmpty());
        assertEquals(java.util.List.of("karve"), Database.pendingVehicleTypes(Map.of(), character));
        when(blueprint.getVehicle()).thenReturn(null);
        assertTrue(Database.loadStations().isEmpty());
        BlueprintLoader.get().clear();
        assertTrue(Database.loadStations().isEmpty());
        BlueprintLoader.get().put("boat", blueprint);
        when(blueprint.getVehicle()).thenReturn(vehicle);
        when(vehicle.getId()).thenReturn("karve");
        var stripped = com.google.gson.JsonParser.parseString(current).getAsJsonArray();
        var row = stripped.get(0).getAsJsonObject();
        row.remove("paidInputs");
        row.remove("paidType");
        Files.writeString(file, stripped.toString().replace("build-world", "other-location"));
        Database.loadStations();
        Files.writeString(file, stripped.toString());
        assertTrue(Database.loadStations().isEmpty());
        assertTrue(Database.isParkedAt(loc));
        assertTrue(Database.activateParked().isEmpty());
        Database.saveStations(Map.of());
        assertTrue(Files.readString(file).contains("previousBuild"));
        Files.writeString(file, current);
        Database.loadStations();

        station.selectBlueprint(blueprint, account, null);
        Database.saveStations(Map.of(loc, station));
        assertFalse(Files.readString(file).contains("constructorCharacterId"));
        assertFalse(Files.readString(file).contains("outputUuid"));
        restored = Database.loadStations().get(loc);
        assertEquals(account, restored.getConstructorUuid());
        assertNull(restored.getConstructorCharacterId());

        // A save written before the character was recorded.
        Files.writeString(
            file,
            """
            [{"location": {"world": "build-world", "x": 3, "y": 64, "z": 5},
              "stationId": "dock", "blueprintId": "boat", "timeLeft": 7,
              "constructorUuid": "%s"}]
            """
                .formatted(account));
        restored = Database.loadStations().get(loc);
        assertTrue(restored.hasBlueprint());
        assertEquals(7, restored.getTimeLeft());
        assertEquals(account, restored.getConstructorUuid());
        assertNull(restored.getConstructorCharacterId());

        Files.writeString(
            file,
            Files.readString(file)
                .replace("\"timeLeft\"", "\"constructorCharacterId\": \"invalid\", \"timeLeft\""));
        restored = Database.loadStations().get(loc);
        assertEquals(account, restored.getConstructorUuid());
        assertNull(restored.getConstructorCharacterId());
      }
    } finally {
      VFBuilders.plugin = null;
      MockBukkit.unmock();
      try (var paths = Files.walk(temp)) {
        for (var p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
      }
    }
  }
}
