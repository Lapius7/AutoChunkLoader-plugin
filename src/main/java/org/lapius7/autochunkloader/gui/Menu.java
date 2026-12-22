package org.lapius7.autochunkloader.gui;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** One chest screen: the items and what a click on each of them does. */
final class Menu implements InventoryHolder {
    private final Inventory inventory;
    private final Map<Integer, Consumer<ClickType>> actions = new HashMap<>();
    /** True once a click has been accepted; further clicks wait for the next screen. */
    boolean busy;

    Menu(int rows, Component title) {
        this.inventory = Bukkit.createInventory(this, rows * 9, title);
    }

    @Override
    public Inventory getInventory() { return inventory; }

    void open(Player p) { p.openInventory(inventory); }

    void set(int slot, Material m, Component name, List<Component> lore, Consumer<ClickType> action) {
        set(slot, item(m, 1, name, lore), action);
    }

    void set(int slot, ItemStack item, Consumer<ClickType> action) {
        inventory.setItem(slot, item);
        if (action != null) actions.put(slot, action);
    }

    Consumer<ClickType> action(int slot) { return actions.get(slot); }

    static ItemStack item(Material m, int amount, Component name, List<Component> lore) {
        ItemStack it = new ItemStack(m, Math.max(1, Math.min(64, amount)));
        ItemMeta meta = it.getItemMeta();
        meta.displayName(plain(name));
        meta.lore(lore.stream().map(Menu::plain).toList());
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        it.setItemMeta(meta);
        return it;
    }

    /** Custom names and lore are italic by default; turn that off. */
    private static Component plain(Component c) {
        return c.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
