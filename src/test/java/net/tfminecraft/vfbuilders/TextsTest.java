package net.tfminecraft.vfbuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Stream;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.title.Title;
import net.tfminecraft.tlibs.feedback.*;
import net.tfminecraft.vehicleframework.VFLogger;
import net.tfminecraft.vfbuilders.display.StationTimerDisplay;
import net.tfminecraft.vfbuilders.managers.CommandManager;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

class TextsTest {
  static final Pattern KEY = Pattern.compile("\"([a-z]+\\.(?!yml\"|others\"|reload\")[a-z-]+)\"");
  static final Set<String> SETTINGS =
      Set.of("text", "subtitle", "type", "theme", "prefix", "channel", "sound");
  static final Set<String> ALWAYS =
      Set.of("build.not-saved", "cancel.returned", "cancel.dropped", "cancel.failed", "station.not-removed");

  @TempDir Path dir;
  final Player player = mock(Player.class);
  VFBuilders plugin;
  SentMessages sent;
  MockedStatic<VFLogger> logger;

  @BeforeEach
  void messages() throws IOException {
    sent = SentMessages.record();
    logger = mockStatic(VFLogger.class);
    plugin = mock(VFBuilders.class);
    VFBuilders.plugin = plugin;
    when(plugin.getName()).thenReturn("VFBuilders");
    when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
    when(plugin.getDataFolder()).thenReturn(dir.toFile());
    when(plugin.getResource(anyString()))
        .thenAnswer(call -> TextsTest.class.getResourceAsStream("/" + call.getArgument(0)));
    load("");
  }

  @AfterEach
  void shippedTexts() throws IOException {
    load("");
    sent.close();
    logger.close();
    VFBuilders.plugin = null;
  }

  void load(String live) throws IOException {
    Files.writeString(dir.resolve("messages.yml"), live);
    Texts.load(plugin);
  }

  static YamlConfiguration shipped() {
    return YamlConfiguration.loadConfiguration(
        new InputStreamReader(
            TextsTest.class.getResourceAsStream("/messages.yml"), StandardCharsets.UTF_8));
  }

  static Set<String> keys() {
    YamlConfiguration yaml = shipped();
    Set<String> keys = new TreeSet<>();
    for (String group : yaml.getKeys(false))
      for (String key : yaml.getConfigurationSection(group).getKeys(false)) keys.add(group + "." + key);
    return keys;
  }

  /** Texts that are part of a menu or the floating timer, and never sent. */
  static boolean isPart(String key) {
    return key.startsWith("menu.") || key.startsWith("timer.");
  }

  @Test
  void everyKeyInCodeExistsAndEveryKeyInTheFileIsUsed() throws IOException {
    Set<String> used = new TreeSet<>();
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
        String code = Files.readString(file);
        if (!code.contains("Texts.")) continue;
        Matcher key = KEY.matcher(code);
        while (key.find()) used.add(key.group(1));
      }
    }
    assertEquals(keys(), used);
    YamlConfiguration yaml = shipped();
    for (String key : keys()) assertEquals(!isPart(key), yaml.isSet(key + ".type"), key + " type");
    assertEquals(List.of(), Texts.problems());
  }

  @Test
  void noTextIsNamedLikeASetting() {
    YamlConfiguration yaml = shipped();
    for (String key : yaml.getKeys(true)) {
      ConfigurationSection section = yaml.getConfigurationSection(key);
      if (section != null && !section.isSet("text"))
        assertTrue(Collections.disjoint(SETTINGS, section.getKeys(false)), key);
    }
  }

  @Test
  void channelsAndSoundsFollowTheTypeAndNoTextNamesThePlugin() {
    YamlConfiguration yaml = shipped();
    for (String key : keys()) {
      if (isPart(key)) continue;
      Message message = Texts.get(key);
      Channel expected =
          key.equals("build.started") ? Channel.SUBTITLE
              : key.equals("site.too-far") ? Channel.ACTION_BAR : Channel.CHAT;
      assertEquals(Set.of(expected), message.channels(), key);
      // No text had a sound of its own; the plugin plays them.
      if (message.type() == MessageType.ERROR) assertEquals("none", yaml.getString(key + ".sound"), key);
      // Only staff texts get the plugin name in front.
      assertEquals(key.startsWith("reload."), message.type() == MessageType.STAFF, key);
      assertFalse(message.plain().contains("VFBuilders"), key);
    }
  }

  @Test
  void blankTextsAreNotShownUnlessMaterialsOrASaveAreAtStake() throws IOException {
    for (String blank : List.of("", " ")) {
      YamlConfiguration live = new YamlConfiguration();
      for (String key : keys()) live.set(key, blank);
      load(live.saveToString());
      sent.clear();
      for (String key : keys()) Texts.send(player, key);
      sent.assertNothingSent();
      assertEquals(List.of(), Texts.lore("menu.seats"));
      assertEquals(Component.empty(), StationTimerDisplay.formatText("Karve", 5, "war"));
      for (String key : ALWAYS) Texts.sendAlways(player, key);
      assertEquals(ALWAYS.size(), sent.all().size());
      sent.assertSent(
          player,
          MessageType.ERROR,
          "Construction could not be saved. Your materials were dropped at the station.");
    }
    load("cancel: {failed: 'Ask a helper.'}");
    Texts.sendAlways(player, "cancel.failed");
    sent.assertSent(player, MessageType.ERROR, "Ask a helper.");
  }

  @Test
  void theStartOfABuildIsASubtitleNamingTheVehicle() {
    sent.close(); // So it reaches the player.
    when(player.getUniqueId()).thenReturn(UUID.randomUUID());
    Texts.send(player, "build.started", Texts.name("vehicle", "§eKarve"));
    verify(player)
        .showTitle(
            argThat(
                (Title title) ->
                    title.title().equals(Component.empty())
                        && CancelMenuTest.plain(title.subtitle()).equals("Started constructing Karve")));
  }

  @Test
  void aMessageThatFailsDoesNotStopWhatCameWithIt() {
    sent.close(); // So the messages reach the player, who cannot take them.
    doThrow(new IllegalStateException("gone")).when(player).sendMessage(any(Component.class));
    when(player.getUniqueId()).thenReturn(UUID.randomUUID());
    assertDoesNotThrow(() -> Texts.sendAlways(player, "cancel.returned"));
    verify(player).sendMessage(any(Component.class));
  }

  @Test
  void aTimerTextThatFailsStillShowsTheTime() {
    try (var texts = mockStatic(Texts.class)) {
      texts.when(() -> Texts.get(anyString(), any(Arg[].class))).thenThrow(new IllegalStateException("broken"));
      assertEquals(Component.text("1m 30s"), StationTimerDisplay.formatText("Karve", 90, null));
    }
  }

  @Test
  void namesKeepTheColoursTheyWereGivenAndNothingElse() {
    String typed = "<red>&cAsh<click:run_command:/x>#ff0000";
    String coloured = Texts.get("menu.vehicle", Texts.name("vehicle", "§6" + typed)).legacy();
    assertTrue(coloured.endsWith("§6" + typed), coloured);
    String hex = Texts.get("menu.vehicle", Texts.name("vehicle", "§x§8§c§7§2§6§aAsh")).legacy();
    assertTrue(hex.endsWith("§x§8§c§7§2§6§aAsh"), hex);
    assertDoesNotThrow(() -> Texts.name("vehicle", null)); // Made outside the guarded send.
  }

  @Test
  void menuTitlesUseTheDarkPalette() {
    var hex = LegacyComponentSerializer.builder().hexColors().useUnusualXRepeatedCharacterHexFormat().build();
    for (String key : List.of("menu.categories", "menu.blueprints", "menu.construction", "menu.confirm"))
      assertTrue(hex.serialize(Texts.title(key)).startsWith("§x§4§0§4§0§4§0"), key);
  }

  @Test
  void aReloadTellsStaffWhatIsWrongWithTheFile() throws IOException {
    load("nothing: {here: 'x'}");
    var console = mock(ConsoleCommandSender.class);
    new CommandManager().onCommand(console, mock(Command.class), "vfbuilders", new String[] {"reload"});
    sent.assertSent(console, MessageType.STAFF, "Reload complete.");
    sent.assertSent(console, MessageType.STAFF, "messages.yml has 1 problem(s):");
    sent.assertSent(console, MessageType.STAFF, "nothing.here: the plugin has no such text");
  }
}
