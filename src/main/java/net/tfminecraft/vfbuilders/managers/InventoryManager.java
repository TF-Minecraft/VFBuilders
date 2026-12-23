package net.tfminecraft.vfbuilders.managers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import net.kyori.adventure.text.Component;
import net.tfminecraft.tlibs.TLibs;
import net.tfminecraft.tlibs.feedback.Arg;
import net.tfminecraft.tlibs.objects.TLibAPI;
import net.tfminecraft.tlibs.objects.api.subapi.ItemCreator;
import net.tfminecraft.tlibs.objects.api.subapi.StringFormatter;
import net.tfminecraft.tlibs.utils.TimeFormatter;
import net.tfminecraft.vfbuilders.Texts;
import net.tfminecraft.vfbuilders.VFBuilders;
import net.tfminecraft.vfbuilders.core.ActiveStation;
import net.tfminecraft.vfbuilders.core.Blueprint;
import net.tfminecraft.vfbuilders.core.BlueprintCategory;
import net.tfminecraft.vfbuilders.enums.VFBGUI;
import net.tfminecraft.vfbuilders.holders.VFBHolder;
import net.tfminecraft.vfbuilders.loaders.CategoryLoader;
import net.tfminecraft.vehicleframework.vehicles.Vehicle;
import net.tfminecraft.vehicleframework.vehicles.component.VehicleComponent;
import net.tfminecraft.vehicleframework.weapons.Weapon;

public class InventoryManager {
    // Keep the existing legacy text representation, formatting, and exact-string comparisons.
    @SuppressWarnings("deprecation")
    public void categoryView(Inventory i, Player p, ActiveStation s, boolean open) {
		if(open) {
			i = VFBuilders.plugin.getServer().createInventory(new VFBHolder(s, VFBGUI.CATEGORY), 27, Texts.title("menu.categories"));
		}
		int x = 0;
		for(BlueprintCategory cat : CategoryLoader.get().values()) {
            if(!cat.getStation().equals(s.getStation())) continue;
			if(cat.hasPermission() && !p.hasPermission(cat.getPermission())) continue;
            i.setItem(x, getCategoryItem(p, cat));
			x++;
		}
		x = 0;
		while(x < i.getSize()) {
			if(i.getItem(x) == null) {
				ItemStack fill = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
				ItemMeta fm = fill.getItemMeta();
				fm.setDisplayName("§8 ");
				fill.setItemMeta(fm);
				i.setItem(x, fill);
			}
			x++;
		}
		if(open) {
			p.openInventory(i);
		}
	} 
	// Keep the existing legacy text representation, formatting, and exact-string comparisons.
	@SuppressWarnings("deprecation")
	public void blueprintView(Inventory i, Player p, BlueprintCategory cat, ActiveStation s, boolean open) {
		if(open) {
			i = VFBuilders.plugin.getServer().createInventory(new VFBHolder(s, VFBGUI.BLUEPRINT), 27, Texts.title("menu.blueprints"));
		}
		int x = 0;
		for(Blueprint b : cat.getBlueprints()) {
			if(!b.hasVehicle()) continue;
			if(b.hasPermission() && !p.hasPermission(b.getPermission())) continue;
            i.setItem(x, getBlueprintItem(b));
			x++;
		}
		x = 0;
		while(x < i.getSize()) {
			if(i.getItem(x) == null) {
				ItemStack fill = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
				ItemMeta fm = fill.getItemMeta();
				fm.setDisplayName("§8 ");
				fill.setItemMeta(fm);
				i.setItem(x, fill);
			}
			x++;
		}
		i.setItem(26, createBackButton());
		if(open) {
			p.openInventory(i);
		}
	} 

	/**
	 * Shows a building station's progress. The cancel button appears only when {@code canCancel}
	 * and the build can still be cancelled; {@code builder} picks where its lore says the materials go.
	 */
	public void progressView(Player p, ActiveStation s, boolean canCancel, boolean builder) {
		Blueprint b = s.getBlueprint();
		Inventory i = VFBuilders.plugin.getServer().createInventory(new VFBHolder(s, VFBGUI.PROGRESS, s.getBuildId()), 27, Texts.title("menu.construction"));
		ItemStack info = b.getItem().clone();
		ItemMeta m = info.getItemMeta();
		m.displayName(Texts.get("menu.vehicle", Texts.name("vehicle", b.getVehicle().getName())).item());
		List<Component> lore = new ArrayList<>();
		if (s.isCancellable()) {
			lore.addAll(Texts.lore("menu.time-left", Arg.text("time", TimeFormatter.formatTime(s.getTimeLeft()))));
			if (s.getFreezeReason() != null) lore.addAll(Texts.lore("menu.paused", Texts.name("reason", s.getFreezeReason())));
			if (!canCancel) lore.addAll(Texts.lore("menu.who-can-cancel"));
		} else {
			lore.addAll(Texts.lore("menu.finished"));
		}
		lore.addAll(Texts.lore("menu.refresh"));
		m.lore(lore);
		info.setItemMeta(m);
		i.setItem(11, info);
		if (canCancel && s.isCancellable()) {
			i.setItem(15, actionButton(Material.RED_CONCRETE, "menu.cancel-build", "cancel", builder));
		}
		fill(i);
		p.openInventory(i);
	}

	/** Asks for confirmation before cancelling; the barrier goes back to the progress view. */
	public void confirmCancelView(Player p, ActiveStation s, long buildId, boolean builder) {
		Inventory i = VFBuilders.plugin.getServer().createInventory(new VFBHolder(s, VFBGUI.CONFIRM_CANCEL, buildId), 27, Texts.title("menu.confirm"));
		i.setItem(11, actionButton(Material.RED_WOOL, "menu.confirm-cancel", "confirm_cancel", builder));
		ItemStack back = createBackButton();
		ItemMeta m = back.getItemMeta();
		m.displayName(Texts.get("menu.keep-building").item());
		back.setItemMeta(m);
		i.setItem(15, back);
		fill(i);
		p.openInventory(i);
	}

	private ItemStack actionButton(Material type, String name, String action, boolean builder) {
		ItemStack i = new ItemStack(type);
		ItemMeta m = i.getItemMeta();
		m.displayName(Texts.get(name).item());
		m.getPersistentDataContainer().set(new NamespacedKey(VFBuilders.plugin, "vfb_action"), PersistentDataType.STRING, action);
		m.lore(Texts.lore(builder ? "menu.cancel-builder" : "menu.cancel-staff"));
		i.setItemMeta(m);
		return i;
	}

	// Keep the existing legacy text representation, formatting, and exact-string comparisons.
	@SuppressWarnings("deprecation")
	private void fill(Inventory i) {
		for (int x = 0; x < i.getSize(); x++) {
			if (i.getItem(x) != null) continue;
			ItemStack fill = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
			ItemMeta fm = fill.getItemMeta();
			fm.setDisplayName("§8 ");
			fill.setItemMeta(fm);
			i.setItem(x, fill);
		}
	}

	private ItemStack createBackButton() {
		ItemStack i = new ItemStack(Material.BARRIER, 1);
		ItemMeta m = i.getItemMeta();
		m.displayName(Texts.back());
		i.setItemMeta(m);
		return i;
	}

    private ItemStack getCategoryItem(Player p, BlueprintCategory cat) {
		ItemStack i = new ItemStack(cat.getItem());
		ItemMeta m = i.getItemMeta();
		NamespacedKey key = new NamespacedKey(VFBuilders.plugin, "vfb_category_id");
		m.getPersistentDataContainer().set(key, PersistentDataType.STRING, cat.getId());
		List<Component> lore = m.hasLore() ? new ArrayList<>(m.lore()) : new ArrayList<>();
		lore.add(Component.text(" "));
		lore.addAll(Texts.lore("menu.category-size", Arg.text("count", getBlueprintCount(p, cat))));
		m.lore(lore);
		i.setItemMeta(m);
		return i;
	}

	// Keep the existing legacy text representation, formatting, and exact-string comparisons.
	@SuppressWarnings("deprecation")
	private ItemStack getBlueprintItem(Blueprint b) {
		ItemCreator creator = TLibs.getItemAPI().getCreator();
		ItemStack i = new ItemStack(b.getItem());
		ItemMeta m = i.getItemMeta();
		Vehicle v = b.getVehicle();
		m.setDisplayName(v.getName());
		NamespacedKey key = new NamespacedKey(VFBuilders.plugin, "vfb_blueprint_id");
		m.getPersistentDataContainer().set(key, PersistentDataType.STRING, b.getId());
		List<Component> lore = m.hasLore() ? new ArrayList<>(m.lore()) : new ArrayList<>();
		lore.add(Component.text(" "));
		lore.addAll(Texts.lore("menu.seats", Arg.text("seats", v.getSeatHandler().getSeats().size())));
		if(v.getWeapons().size() > 0) lore.addAll(Texts.lore("menu.weapons", Arg.text("weapons", v.getWeapons().size())));
		lore.add(Component.text(" "));
		lore.addAll(Texts.lore("menu.components"));
		for(VehicleComponent c : v.getComponentHandler().getComponents()) {
			lore.addAll(component(c.getAlias(), c.getHealthData().getHealth()));
		}
		for(Weapon w : v.getWeapons()) {
			lore.addAll(component(w.getName(), w.getHealthData().getHealth()));
		}
		lore.add(Component.text(" "));
		lore.addAll(Texts.lore("menu.time", Arg.text("time", TimeFormatter.formatTime(b.getTime()))));
		lore.addAll(Texts.lore("menu.inputs"));
		for(Map.Entry<String, Integer> entry : b.getInputs().entrySet()) {
			ItemStack input = creator.getItemFromPath(entry.getKey());
			String name = StringFormatter.getVanillaName(input.getType());
			if(input.getItemMeta().hasDisplayName()) name = input.getItemMeta().getDisplayName();
			lore.addAll(Texts.lore("menu.input", configName("material", name), Arg.text("amount", entry.getValue())));
		}
		m.lore(lore);
		i.setItemMeta(m);
		return i;
	}

	private static List<Component> component(String name, Object health) {
		return Texts.lore("menu.component", configName("component", name), Arg.text("health", health));
	}

	/** A name that may hold & and #hex codes from its config. */
	private static Arg configName(String placeholder, String name) {
		return Texts.name(placeholder, StringFormatter.formatHex(name));
	}

	private int getBlueprintCount(Player p, BlueprintCategory cat) {
		int count = 0;
		for(Blueprint b : cat.getBlueprints()) {
			if(b.hasPermission()) {
				if(p.hasPermission(b.getPermission())) count++;
			} else {
				count++;
			}
		}

		return count;
	}
}
