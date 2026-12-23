package net.tfminecraft.vfbuilders;

import java.util.List;

import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.tfminecraft.tlibs.feedback.Arg;
import net.tfminecraft.tlibs.feedback.Message;
import net.tfminecraft.tlibs.feedback.MessageType;
import net.tfminecraft.tlibs.feedback.PluginMessages;
import net.tfminecraft.vehicleframework.VFLogger;

/**
 * Every text VFBuilders shows, from {@code messages.yml}. The file gives each sent text its type, and with it the
 * colour and the place on screen. Until {@link #load} the copy in the jar is used.
 */
public final class Texts {

    private static final LegacyComponentSerializer NAMES = LegacyComponentSerializer.legacySection();
    private static final PluginMessages BUNDLED = PluginMessages.bundled(VFBuilders.class);
    private static PluginMessages messages = BUNDLED;

    private Texts() {
    }

    public static void load(Plugin plugin) {
        messages = PluginMessages.load(plugin);
    }

    /** Reads the server's file again. A file that cannot be read keeps the texts it had. */
    public static void reload() {
        messages.reload();
    }

    /** Everything wrong with the server's file, for staff. */
    public static List<String> problems() {
        return messages.problems();
    }

    public static Message get(String key, Arg... args) {
        return messages.get(key, MessageType.INFO, args);
    }

    /**
     * Sends a text, unless it is empty or only spaces. Never throws: materials change hands and builds are saved
     * around these calls, and a message that fails must not leave that half done.
     */
    public static void send(CommandSender to, String key, Arg... args) {
        send(to, key, false, args);
    }

    /** Sends a text about materials or a failed save. A blank one in the server's file does not silence it. */
    public static void sendAlways(CommandSender to, String key, Arg... args) {
        send(to, key, true, args);
    }

    private static void send(CommandSender to, String key, boolean always, Arg... args) {
        try {
            Message message = get(key, args);
            if (always && message.plain().isBlank()) message = BUNDLED.get(key, MessageType.INFO, args);
            if (!message.plain().isBlank()) message.send(to);
        } catch (RuntimeException failed) {
            VFLogger.log(VFBuilders.plugin, "Could not show message '" + key + "': " + failed);
        }
    }

    /**
     * A name or reason from a config file or another plugin, as the value of a placeholder. Its section colours stay,
     * and anything else in it, such as tags, is shown as it was typed.
     */
    public static Arg name(String placeholder, String name) {
        return Arg.component(placeholder, NAMES.deserialize(String.valueOf(name)));
    }

    /** The text as item lore, or no line at all when it is blank. */
    public static List<Component> lore(String key, Arg... args) {
        Message message = get(key, args);
        return message.plain().isBlank() ? List.of() : message.itemLines();
    }

    /** The text for a menu title, in the colours for light backgrounds. */
    public static Component title(String key) {
        return get(key).onLightBackground().component();
    }

    /** The "Back" button every plugin shares. */
    public static Component back() {
        return messages.button("back").item();
    }
}
