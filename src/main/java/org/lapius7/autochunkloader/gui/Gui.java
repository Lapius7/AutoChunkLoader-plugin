package org.lapius7.autochunkloader.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.inventory.MenuType;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.lapius7.autochunkloader.AutoChunkLoaderPlugin;
import org.lapius7.autochunkloader.command.AclCommand;
import org.lapius7.autochunkloader.inspector.Inspector;
import org.lapius7.autochunkloader.lang.Messages;
import org.lapius7.autochunkloader.loader.GroupManager;
import org.lapius7.autochunkloader.model.ChunkGroup;
import org.lapius7.autochunkloader.randomtick.RandomTickService;
import org.lapius7.autochunkloader.spawn.SpawnService;
import org.lapius7.autochunkloader.undo.UndoService;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

import static org.lapius7.autochunkloader.lang.Messages.c;
import static org.lapius7.autochunkloader.lang.Messages.p;

/**
 * The chest GUI. Every change to groups goes through the /acl command itself, so permissions, ownership,
 * limits and undo history are exactly the same as when typing it. Only the config settings screen
 * (admin only) writes directly.
 */
public final class Gui implements Listener {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final int PAGE = 45;
    private static final int MAX_PICKER_RADIUS = 8;
    private static final String[] COLORS = {"#ffa200", "#ff1f6d", "#ff3030", "#ffee32", "#4ade80", "#22d3ee", "#3b82f6", "#a855f7", "#ffffff"};

    /** The add screen's choices, kept while the player moves around the GUI. */
    private static final class Draft {
        String world;
        int x, z;
        boolean follow = true; // centre follows the player's chunk
        String name;           // null = automatic
    }

    /** An anvil waiting for a name. */
    private record Input(AnvilView view, Consumer<String> then) { }

    private final AutoChunkLoaderPlugin plugin;
    private final GroupManager mgr;
    private final Inspector inspector;
    private final SpawnService spawner;
    private final RandomTickService randomTicks;
    private final UndoService undo;
    private final AclCommand command;
    private final Map<UUID, Draft> drafts = new HashMap<>();
    private final Map<UUID, Input> inputs = new HashMap<>();
    /** Set while a GUI click runs a command, to catch its error message. */
    private UUID running;
    private Component error;

    public Gui(AutoChunkLoaderPlugin plugin, GroupManager mgr, Inspector inspector, SpawnService spawner,
               RandomTickService randomTicks, UndoService undo, AclCommand command) {
        this.plugin = plugin;
        this.mgr = mgr;
        this.inspector = inspector;
        this.spawner = spawner;
        this.randomTicks = randomTicks;
        this.undo = undo;
        this.command = command;
    }

    public void open(Player p) {
        cancelInput(p);
        main(p);
    }

    public void forget(UUID u) {
        drafts.remove(u);
        inputs.remove(u);
    }

    public void closeAll() {
        // listeners no longer run while disabling, so empty the anvils here or their item is handed to the player
        for (Player p : Bukkit.getOnlinePlayers()) {
            Input in = inputs.remove(p.getUniqueId());
            if (in != null) {
                in.view.getTopInventory().clear();
                p.closeInventory();
            }
        }
        for (Player p : Bukkit.getOnlinePlayers())
            if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof Menu) p.closeInventory();
    }

    /** Called by the command when it refuses something. */
    public void failed(Player p, Component msg) {
        if (p.getUniqueId().equals(running)) error = msg;
    }

    // =================================================================== events
    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent e) {
        Input in = inputs.get(e.getWhoClicked().getUniqueId());
        if (in != null && e.getView().getTopInventory().equals(in.view.getTopInventory())) {
            e.setCancelled(true);
            if (e.getWhoClicked() instanceof Player pl && e.getRawSlot() == 2
                    && (e.getClick().isLeftClick() || e.getClick().isRightClick())) submit(pl, in);
            return;
        }
        if (!(e.getView().getTopInventory().getHolder(false) instanceof Menu menu)) return;
        e.setCancelled(true); // nothing ever moves while one of our screens is open
        if (!(e.getWhoClicked() instanceof Player pl)) return;
        ClickType t = e.getClick();
        if (t != ClickType.LEFT && t != ClickType.RIGHT && t != ClickType.SHIFT_LEFT && t != ClickType.SHIFT_RIGHT) return;
        int slot = e.getRawSlot();
        if (slot < 0 || slot >= menu.getInventory().getSize()) return;
        Consumer<ClickType> action = menu.action(slot);
        if (action == null || menu.busy) return;
        menu.busy = true;
        // never open or close inventories inside the click event itself
        Bukkit.getScheduler().runTask(plugin, () -> {
            menu.busy = false;
            if (!pl.isOnline() || pl.getOpenInventory().getTopInventory().getHolder(false) != menu) return;
            pl.playSound(pl.getLocation(), Sound.UI_BUTTON_CLICK, 0.4f, 1f);
            action.accept(t);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent e) {
        Input in = inputs.get(e.getWhoClicked().getUniqueId());
        if (in != null && e.getView().getTopInventory().equals(in.view.getTopInventory())) e.setCancelled(true);
        if (e.getView().getTopInventory().getHolder(false) instanceof Menu) e.setCancelled(true);
    }

    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent e) {
        AnvilView view = e.getView();
        Input in = inputs.get(view.getPlayer().getUniqueId());
        if (in == null || !view.getTopInventory().equals(in.view.getTopInventory())) return;
        String text = view.getRenameText();
        view.setRepairCost(0);
        e.setResult(text == null || text.isBlank() ? null
                : Menu.item(Material.NAME_TAG, 1, Component.text(text.trim()), lore("input.confirm")));
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        UUID u = e.getPlayer().getUniqueId();
        Input in = inputs.get(u);
        if (in == null || !e.getInventory().equals(in.view.getTopInventory())) return;
        e.getInventory().clear(); // before the anvil gives its items back
        inputs.remove(u);
    }

    /** Open an anvil; the text typed there is the answer. Nothing goes through chat. */
    private void ask(Player p, String initial, Consumer<String> then) {
        cancelInput(p);
        AnvilView view = MenuType.ANVIL.builder().title(t("title.input")).checkReachable(false).build(p);
        view.getTopInventory().setItem(0, Menu.item(Material.PAPER, 1, Component.text(initial), lore("input.hint")));
        p.openInventory(view);
        inputs.put(p.getUniqueId(), new Input(view, then));
    }

    private void submit(Player p, Input in) {
        String text = in.view.getRenameText();
        if (text == null || text.isBlank()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || !inputs.remove(p.getUniqueId(), in)) return;
            in.view.getTopInventory().clear();
            in.then.accept(text.trim());
        });
    }

    private void cancelInput(Player p) {
        Input in = inputs.remove(p.getUniqueId());
        if (in == null) return;
        in.view.getTopInventory().clear();
        p.closeInventory();
    }

    // =================================================================== helpers
    private Messages m() { return plugin.messages(); }
    private Component t(String key, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... r) { return m().text("gui." + key, r); }

    /** Lore lines from a message; "\n" splits lines. */
    private List<Component> lore(String key, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... r) {
        List<Component> out = new ArrayList<>();
        for (String line : m().raw("gui." + key).split("\n"))
            out.add(net.kyori.adventure.text.minimessage.MiniMessage.miniMessage().deserialize(line,
                    net.kyori.adventure.text.minimessage.tag.resolver.TagResolver.resolver(r)));
        return out;
    }

    private void button(Menu menu, int slot, Material icon, String key, Consumer<ClickType> action,
                        net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... r) {
        menu.set(slot, icon, t(key + ".name", r), lore(key + ".lore", r), action);
    }

    /** A button the player may not use: gray, says why, does nothing. */
    private void guarded(Menu menu, boolean may, int slot, Material icon, String key, Consumer<ClickType> action,
                         net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... r) {
        if (may) button(menu, slot, icon, key, action, r);
        else menu.set(slot, Material.GRAY_DYE, t(key + ".name", r), lore("denied"), null);
    }

    private void back(Menu menu, int slot, Runnable to) {
        button(menu, slot, Material.ARROW, "back", c -> to.run());
    }

    private void closeButton(Menu menu, int slot, Player p) {
        button(menu, slot, Material.BARRIER, "close", c -> p.closeInventory());
    }

    /** Run "/acl ..." as the player. Returns the refusal message, or null when it went through. */
    private Component acl(Player p, String args) {
        running = p.getUniqueId();
        error = null;
        try {
            p.performCommand("autochunkloader:acl " + args);
        } finally {
            running = null;
        }
        return error;
    }

    /** Run a command, then redraw. A refusal is also shown in the screen itself, the chat being hidden behind it. */
    private void run(Player p, String args, Runnable redraw) {
        Component err = acl(p, args);
        redraw.run();
        if (err != null) showError(p, err);
    }

    private void showError(Player p, Component err) {
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BASS, 0.6f, 0.7f);
        if (p.getOpenInventory().getTopInventory().getHolder(false) instanceof Menu menu) {
            int slot = menu.getInventory().getSize() - 5;
            menu.set(slot, Material.REDSTONE_BLOCK, t("error"), List.of(err), null);
        }
    }

    private static int cx(Player p) { return Math.floorDiv(p.getLocation().getBlockX(), 16); }
    private static int cz(Player p) { return Math.floorDiv(p.getLocation().getBlockZ(), 16); }

    private static Material worldIcon(String world) {
        World w = Bukkit.getWorld(world);
        if (w == null) return Material.STRUCTURE_VOID;
        return switch (w.getEnvironment()) {
            case NETHER -> Material.NETHERRACK;
            case THE_END -> Material.END_STONE;
            default -> Material.GRASS_BLOCK;
        };
    }

    private List<Component> groupLore(ChunkGroup g) {
        return lore("group.lore", p("world", g.world()), p("x", g.centerX()), p("z", g.centerZ()),
                p("chunks", g.chunkCount()), p("owner", command.ownerName(g)),
                p("spawn", g.spawn() ? "ON" : "OFF"), p("tick", g.randomTick() ? "ON" : "OFF"));
    }

    // =================================================================== main
    private void main(Player p) {
        Menu menu = new Menu(5, t("title.main"));
        World w = p.getWorld();
        int x = cx(p), z = cz(p);
        List<ChunkGroup> here = mgr.groupsAt(w.getName(), x, z);
        Chunk ch = w.isChunkLoaded(x, z) ? w.getChunkAt(x, z, false) : null;
        String level = m().raw("level." + (ch == null ? "unloaded" : ch.getLoadLevel().name().toLowerCase(Locale.ROOT)));
        List<Component> hereLore = new ArrayList<>(lore("here.lore", p("world", w.getName()), p("x", x), p("z", z), p("level", level),
                p("bx1", x * 16), p("bx2", x * 16 + 15), p("bz1", z * 16), p("bz2", z * 16 + 15),
                p("groups", here.isEmpty() ? m().raw("gui.here.none") : String.join(", ", here.stream().map(ChunkGroup::name).toList()))));
        if (ch != null) hereLore.add(t("here.tickets", p("tickets", ch.getPluginChunkTickets().isEmpty() ? m().raw("here.no-tickets")
                : String.join(", ", ch.getPluginChunkTickets().stream().map(pl -> pl.getName()).toList()))));
        if (!here.isEmpty()) hereLore.add(t("here.click"));
        menu.set(4, Material.COMPASS, t("here.name"), hereLore, here.isEmpty() ? null : c -> {
            if (here.size() == 1) detail(p, here.getFirst().name());
            else list(p, 0, here.stream().map(ChunkGroup::name).toList());
        });

        boolean manage = command.allowed(p, "manage");
        guarded(menu, manage, 10, Material.EMERALD_BLOCK, "add", c -> add(p));
        button(menu, 12, Material.CHEST, "list", c -> list(p, 0, null), p("count", mgr.all().size()), p("chunks", mgr.totalChunks()));
        guarded(menu, manage, 14, Material.FILLED_MAP, "remove-here", c -> {
            List<ChunkGroup> now = mgr.groupsAt(p.getWorld().getName(), cx(p), cz(p));
            if (now.size() == 1) confirmDelete(p, now.getFirst().name(), () -> main(p));
            else if (now.isEmpty()) run(p, "remove", () -> main(p));
            else list(p, 0, now.stream().map(ChunkGroup::name).toList());
        });
        guarded(menu, command.allowed(p, "spawn"), 19, Material.ZOMBIE_HEAD, "spawn-all", c -> toggles(p, "spawn", 0));
        guarded(menu, command.allowed(p, "randomtick"), 21, Material.WHEAT, "tick-all", c -> toggles(p, "randomtick", 0));
        boolean mine = inspector.enabled(p);
        button(menu, 23, mine ? Material.ENDER_EYE : Material.ENDER_PEARL, "inspector", c -> run(p, "inspector", () -> main(p)),
                p("state", mine ? "ON" : "OFF"));
        guarded(menu, command.allowed(p, "inspectorall"), 25, Material.BEACON, "inspectorall",
                c -> run(p, "inspectorall", () -> main(p)), p("state", inspector.forceAll() ? "ON" : "OFF"));

        UUID u = p.getUniqueId();
        button(menu, 29, Material.SPECTRAL_ARROW, "undo", c -> run(p, "undo", () -> main(p)), p("n", undo.undoSize(u)));
        button(menu, 30, Material.TIPPED_ARROW, "redo", c -> run(p, "redo", () -> main(p)), p("n", undo.redoSize(u)));
        button(menu, 32, Material.BOOK, "help", c -> {
            p.closeInventory();
            acl(p, "help");
        });
        boolean admin = command.allowed(p, "admin");
        guarded(menu, admin, 33, Material.COMPARATOR, "settings", c -> settings(p));
        guarded(menu, admin, 34, Material.CLOCK, "reload", c -> run(p, "reload", () -> main(p)));
        closeButton(menu, 44, p);
        menu.open(p);
    }

    // =================================================================== add
    private void add(Player p) {
        Draft d = drafts.computeIfAbsent(p.getUniqueId(), k -> new Draft());
        if (d.follow || Bukkit.getWorld(d.world) == null) {
            d.world = p.getWorld().getName();
            d.x = cx(p);
            d.z = cz(p);
        }
        Menu menu = new Menu(6, t("title.add"));
        menu.set(4, Material.COMPASS, t("center.name"), lore("center.lore", p("world", d.world), p("x", d.x), p("z", d.z),
                p("name", d.name == null ? m().raw("gui.name.auto") : d.name)), null);

        // radius buttons: what one click registers
        int max = plugin.getConfig().getInt("limits.max-radius", 4);
        if (command.allowed(p, "admin")) max = Math.max(max, MAX_PICKER_RADIUS);
        max = Math.max(0, Math.min(MAX_PICKER_RADIUS, max));
        for (int r = 0; r <= max; r++) {
            int radius = r, side = r * 2 + 1;
            menu.set(9 + r, Menu.item(r == 0 ? Material.GRASS_BLOCK : Material.MAP, side, t("radius.name", p("size", side + "×" + side)),
                    lore("radius.lore", p("r", r), p("chunks", side * side))), c -> addArea(p, d, radius));
        }

        // move the centre (shift = 16 chunks)
        move(menu, 19, p, d, "west", -1, 0);
        move(menu, 20, p, d, "north", 0, -1);
        move(menu, 21, p, d, "south", 0, 1);
        move(menu, 22, p, d, "east", 1, 0);
        button(menu, 23, Material.RECOVERY_COMPASS, "follow", c -> {
            d.follow = true;
            add(p);
        });
        button(menu, 24, Material.ENDER_PEARL, "world", c -> {
            List<World> ws = Bukkit.getWorlds();
            int i = 0;
            while (i < ws.size() && !ws.get(i).getName().equals(d.world)) i++;
            d.world = ws.get((i + 1) % ws.size()).getName();
            d.follow = false;
            d.x = cx(p);
            d.z = cz(p);
            add(p);
        }, p("world", d.world));
        button(menu, 25, Material.NAME_TAG, "name", c -> {
            if (c.isRightClick()) {
                d.name = null;
                add(p);
            } else ask(p, d.name == null ? "base" : d.name, text -> {
                Component bad = command.nameError(text);
                if (bad == null) d.name = text;
                add(p);
                if (bad != null) {
                    p.sendMessage(bad);
                    showError(p, bad);
                }
            });
        }, p("name", d.name == null ? m().raw("gui.name.auto") : d.name));

        // two-point selection (current chunk)
        int[] a = command.selection(p, true), b = command.selection(p, false);
        button(menu, 29, Material.RED_BANNER, "pos1", c -> run(p, "pos1", () -> add(p)), p("pos", pos(a)));
        button(menu, 30, Material.BLUE_BANNER, "pos2", c -> run(p, "pos2", () -> add(p)), p("pos", pos(b)));
        button(menu, 32, Material.GOLDEN_AXE, "add-sel", c -> {
            String args = d.name == null ? "add sel" : "add " + d.name + " sel";
            finishAdd(p, d, args);
        });
        button(menu, 33, Material.HOPPER, "add-to", c -> list(p, 0, null));
        back(menu, 45, () -> main(p));
        closeButton(menu, 53, p);
        menu.open(p);
    }

    private String pos(int[] v) { return v == null ? m().raw("gui.unset") : v[0] + ", " + v[1]; }

    private void move(Menu menu, int slot, Player p, Draft d, String dir, int dx, int dz) {
        button(menu, slot, Material.SPECTRAL_ARROW, "move-" + dir, c -> {
            int step = c.isShiftClick() ? 16 : 1;
            d.follow = false;
            d.x += dx * step;
            d.z += dz * step;
            add(p);
        });
    }

    private void addArea(Player p, Draft d, int r) {
        String world = d.follow ? p.getWorld().getName() : d.world;
        int x = d.follow ? cx(p) : d.x, z = d.follow ? cz(p) : d.z;
        String name = d.name != null ? d.name : command.autoName(x - r, z - r, x + r, z + r);
        finishAdd(p, d, "add " + name + " " + x + " " + z + " " + r + " " + world);
    }

    private void finishAdd(Player p, Draft d, String args) {
        Set<String> before = new HashSet<>(mgr.all().stream().map(ChunkGroup::name).toList());
        Component err = acl(p, args);
        if (err != null) {
            add(p);
            showError(p, err);
            return;
        }
        d.name = null;
        d.follow = true;
        for (ChunkGroup g : mgr.all())
            if (!before.contains(g.name())) {
                detail(p, g.name());
                return;
            }
        add(p);
    }

    // =================================================================== list
    /** All groups, or only the given ones. */
    private void list(Player p, int page, List<String> only) {
        List<ChunkGroup> all = new ArrayList<>(mgr.all());
        if (only != null) all.removeIf(g -> !only.contains(g.name()));
        int pages = Math.max(1, (all.size() + PAGE - 1) / PAGE);
        int at = Math.max(0, Math.min(page, pages - 1));
        Menu menu = new Menu(6, t("title.list", p("page", at + 1), p("pages", pages)));
        for (int i = at * PAGE; i < Math.min(all.size(), (at + 1) * PAGE); i++) {
            ChunkGroup g = all.get(i);
            String name = g.name();
            menu.set(i - at * PAGE, worldIcon(g.world()), t("group.name", p("name", name)), groupLore(g), c -> detail(p, name));
        }
        if (all.isEmpty()) button(menu, 22, Material.COBWEB, "empty", null);
        back(menu, 45, () -> main(p));
        if (at > 0) button(menu, 48, Material.ARROW, "prev", c -> list(p, at - 1, only));
        if (at < pages - 1) button(menu, 50, Material.ARROW, "next", c -> list(p, at + 1, only));
        closeButton(menu, 53, p);
        menu.open(p);
    }

    // =================================================================== detail
    private void detail(Player p, String name) {
        ChunkGroup g = mgr.get(name);
        if (g == null) {
            list(p, 0, null);
            showError(p, m().err("err.no-such-group", p("name", name)));
            return;
        }
        String n = g.name();
        Runnable again = () -> detail(p, n);
        Menu menu = new Menu(5, t("title.detail", p("name", n)));

        List<Component> info = new ArrayList<>(groupLore(g));
        info.addAll(lore("info.lore", p("x1", g.minX()), p("z1", g.minZ()), p("x2", g.maxX()), p("z2", g.maxZ()),
                p("w", g.width()), p("d", g.depth()), p("regions", g.regions()), p("created", DATE.format(g.created())),
                p("bx1", g.minX() * 16), p("bx2", g.maxX() * 16 + 15), p("bz1", g.minZ() * 16), p("bz2", g.maxZ() * 16 + 15)));
        World w = Bukkit.getWorld(g.world());
        if (w != null && g.active()) {
            EnumMap<Chunk.LoadLevel, Integer> count = new EnumMap<>(Chunk.LoadLevel.class);
            for (long k : g.chunks()) {
                int x = GroupManager.unpackX(k), z = GroupManager.unpackZ(k);
                count.merge(w.isChunkLoaded(x, z) ? w.getChunkAt(x, z, false).getLoadLevel() : Chunk.LoadLevel.UNLOADED, 1, Integer::sum);
            }
            count.forEach((lv, num) -> info.add(t("info.level", p("level", m().raw("level." + lv.name().toLowerCase(Locale.ROOT))),
                    p("n", num), p("total", g.chunkCount()))));
        } else info.add(m().text("info.inactive"));
        menu.set(4, worldIcon(g.world()), t("group.name", p("name", n)), info, null);

        boolean may = command.canManage(p, g);
        guarded(menu, may, 10, Material.LIME_DYE, "grow", c -> run(p, "resize " + n + " +" + (c.isShiftClick() ? 2 : 1), again));
        guarded(menu, may, 11, Material.ORANGE_DYE, "shrink", c -> run(p, "resize " + n + " -" + (c.isShiftClick() ? 2 : 1), again));
        guarded(menu, may, 12, Material.PISTON, "expand", c -> run(p, "expand " + n, again));
        guarded(menu, may, 14, Material.SLIME_BALL, "chunk-add", c -> run(p, "add chunk " + n, again));
        guarded(menu, may, 15, Material.SHEARS, "chunk-remove", c -> {
            ChunkGroup now = mgr.get(n);
            // taking the last chunk deletes the group, so ask first
            if (now != null && now.chunkCount() == 1 && now.contains(p.getWorld().getName(), cx(p), cz(p))) confirmDelete(p, n, again);
            else run(p, "remove chunk " + n, again);
        });
        guarded(menu, may, 16, Material.FILLED_MAP, "map", c -> map(p, n, g.centerX(), g.centerZ()));

        boolean spawnOn = g.spawn(), tickOn = g.randomTick();
        if (!spawner.enabled()) menu.set(20, Material.GRAY_DYE, t("spawn.name", p("state", "OFF")), lore("spawn.disabled"), null);
        else guarded(menu, command.canSwitch(p, g, "spawn"), 20, spawnOn ? Material.ZOMBIE_HEAD : Material.SKELETON_SKULL, "spawn",
                c -> run(p, "spawn " + n + (spawnOn ? " off" : " on"), again), p("state", spawnOn ? "ON" : "OFF"));
        if (!randomTicks.enabled()) menu.set(22, Material.GRAY_DYE, t("tick.name", p("state", "-")), lore("tick.disabled"), null);
        else guarded(menu, command.canSwitch(p, g, "randomtick"), 22, tickOn ? Material.WHEAT : Material.DEAD_BUSH, "tick",
                c -> run(p, "randomtick " + n + (tickOn ? " off" : " on"), again), p("state", tickOn ? "ON" : "OFF"));
        button(menu, 24, inspector.enabled(p) ? Material.ENDER_EYE : Material.ENDER_PEARL, "inspector",
                c -> run(p, "inspector", again), p("state", inspector.enabled(p) ? "ON" : "OFF"));

        guarded(menu, may, 30, Material.NAME_TAG, "rename", c -> ask(p, n, text -> {
            if (text.matches("\\S+")) {
                Component err = acl(p, "rename " + n + " " + text);
                detail(p, err == null ? text : n);
                if (err != null) showError(p, err);
            } else {
                p.sendMessage(m().err("err.bad-name"));
                detail(p, n);
            }
        }));
        guarded(menu, may, 32, Material.TNT, "delete", c -> confirmDelete(p, n, again));

        back(menu, 36, () -> list(p, 0, null));
        button(menu, 38, Material.SPECTRAL_ARROW, "undo", c -> run(p, "undo", again), p("n", undo.undoSize(p.getUniqueId())));
        closeButton(menu, 44, p);
        menu.open(p);
    }

    private void confirmDelete(Player p, String name, Runnable cancel) {
        ChunkGroup g = mgr.get(name);
        if (g == null) {
            list(p, 0, null);
            return;
        }
        Menu menu = new Menu(3, t("title.confirm", p("name", g.name())));
        menu.set(13, worldIcon(g.world()), t("group.name", p("name", g.name())), groupLore(g), null);
        button(menu, 11, Material.LIME_CONCRETE, "cancel", c -> cancel.run());
        button(menu, 15, Material.RED_CONCRETE, "confirm", c -> {
            Component err = acl(p, "remove " + name + " confirm");
            list(p, 0, null);
            if (err != null) showError(p, err);
        });
        menu.open(p);
    }

    // =================================================================== chunk map
    /** 9 x 5 chunks around (mx, mz) in the group's world; click to add to or take out of the group. */
    private void map(Player p, String name, int mx, int mz) {
        ChunkGroup g = mgr.get(name);
        if (g == null) {
            list(p, 0, null);
            return;
        }
        String n = g.name();
        Menu menu = new Menu(6, t("title.map", p("name", n)));
        boolean sameWorld = p.getWorld().getName().equals(g.world());
        for (int row = 0; row < 5; row++)
            for (int col = 0; col < 9; col++) {
                int x = mx + col - 4, z = mz + row - 2;
                boolean in = g.contains(g.world(), x, z), player = sameWorld && x == cx(p) && z == cz(p);
                List<String> others = mgr.groupsAt(g.world(), x, z).stream().map(ChunkGroup::name).filter(o -> !o.equals(n)).toList();
                Material icon = in ? Material.LIME_STAINED_GLASS_PANE : others.isEmpty() ? Material.LIGHT_GRAY_STAINED_GLASS_PANE
                        : Material.YELLOW_STAINED_GLASS_PANE;
                if (player) icon = in ? Material.EMERALD_BLOCK : Material.IRON_BLOCK;
                List<Component> lore = new ArrayList<>(lore(in ? "cell.in" : "cell.out"));
                if (!others.isEmpty()) lore.add(t("cell.others", p("groups", String.join(", ", others))));
                if (player) lore.add(t("cell.you"));
                menu.set(row * 9 + col, icon, t("cell.name", p("x", x), p("z", z)), lore, c -> {
                    ChunkGroup now = mgr.get(n);
                    if (now == null) {
                        list(p, 0, null);
                        return;
                    }
                    boolean has = now.contains(now.world(), x, z);
                    if (has && now.chunkCount() == 1) confirmDelete(p, n, () -> map(p, n, mx, mz));
                    else run(p, (has ? "remove chunk " : "add chunk ") + n + " " + x + " " + z, () -> map(p, n, mx, mz));
                });
            }
        back(menu, 45, () -> detail(p, n));
        button(menu, 47, Material.SPECTRAL_ARROW, "move-west", c -> map(p, n, mx - (c.isShiftClick() ? 9 : 1), mz));
        button(menu, 48, Material.SPECTRAL_ARROW, "move-north", c -> map(p, n, mx, mz - (c.isShiftClick() ? 5 : 1)));
        button(menu, 50, Material.SPECTRAL_ARROW, "move-south", c -> map(p, n, mx, mz + (c.isShiftClick() ? 5 : 1)));
        button(menu, 51, Material.SPECTRAL_ARROW, "move-east", c -> map(p, n, mx + (c.isShiftClick() ? 9 : 1), mz));
        closeButton(menu, 53, p);
        menu.open(p);
    }

    // =================================================================== spawn / randomtick for all groups
    private void toggles(Player p, String flag, int page) {
        boolean spawn = flag.equals("spawn");
        List<ChunkGroup> all = new ArrayList<>(mgr.all());
        all.sort(Comparator.comparing(g -> g.name().toLowerCase(Locale.ROOT)));
        int pages = Math.max(1, (all.size() + PAGE - 1) / PAGE);
        int at = Math.max(0, Math.min(page, pages - 1));
        Menu menu = new Menu(6, t("title." + flag, p("page", at + 1), p("pages", pages)));
        Runnable again = () -> toggles(p, flag, at);
        for (int i = at * PAGE; i < Math.min(all.size(), (at + 1) * PAGE); i++) {
            ChunkGroup g = all.get(i);
            String n = g.name();
            boolean on = spawn ? g.spawn() : g.randomTick();
            boolean may = command.canSwitch(p, g, flag) && (spawn ? spawner.enabled() : randomTicks.enabled());
            List<Component> lore = new ArrayList<>(groupLore(g));
            lore.addAll(lore(may ? "toggle.click" : "denied"));
            menu.set(i - at * PAGE, on ? Material.LIME_DYE : Material.GRAY_DYE, t("toggle.name", p("name", n), p("state", on ? "ON" : "OFF")),
                    lore, may ? c -> run(p, flag + " " + n + (on ? " off" : " on"), again) : null);
        }
        if (all.isEmpty()) button(menu, 22, Material.COBWEB, "empty", null);
        back(menu, 45, () -> main(p));
        button(menu, 47, Material.LIME_CONCRETE, "all-on", c -> run(p, flag + " all on", again));
        if (at > 0) button(menu, 48, Material.ARROW, "prev", c -> toggles(p, flag, at - 1));
        if (at < pages - 1) button(menu, 50, Material.ARROW, "next", c -> toggles(p, flag, at + 1));
        button(menu, 51, Material.RED_CONCRETE, "all-off", c -> run(p, flag + " all off", again));
        closeButton(menu, 53, p);
        menu.open(p);
    }

    // =================================================================== settings (config.yml, admin only)
    private void settings(Player p) {
        if (!command.allowed(p, "admin")) {
            main(p);
            return;
        }
        Menu menu = new Menu(6, t("title.settings"));
        String lang = plugin.getConfig().getString("language", "ja");
        cycle(menu, 0, p, Material.WRITABLE_BOOK, "language", lang, "ja".equals(lang) ? "en" : "ja");
        number(menu, 1, p, Material.SPYGLASS, "limits.max-radius", 4, 0, 32, 1, 5);
        number(menu, 2, p, Material.BUNDLE, "limits.max-chunks-per-group", 100, 1, 10000, 10, 100);
        number(menu, 3, p, Material.BARREL, "limits.max-chunks-total", 200, 1, 100000, 10, 100);
        number(menu, 4, p, Material.PLAYER_HEAD, "limits.max-groups-per-player", 5, 0, 1000, 1, 5);
        boolean spawn = plugin.getConfig().getBoolean("spawn.enabled", true);
        cycle(menu, 5, p, spawn ? Material.ZOMBIE_HEAD : Material.SKELETON_SKULL, "spawn.enabled", spawn, !spawn);
        number(menu, 6, p, Material.SPECTRAL_ARROW, "undo.limit", 20, 0, 200, 1, 10);
        number(menu, 7, p, Material.PAPER, "list.page-size", 8, 3, 50, 1, 5);

        String mode = plugin.getConfig().getString("inspector.mode", "edges");
        cycle(menu, 18, p, Material.ENDER_EYE, "inspector.mode", mode, "full".equalsIgnoreCase(mode) ? "edges" : "full");
        number(menu, 19, p, Material.RECOVERY_COMPASS, "inspector.radius", 6, 1, 32, 1, 4);
        number(menu, 20, p, Material.SCAFFOLDING, "inspector.height", 16, 1, 128, 1, 8);
        number(menu, 21, p, Material.CLOCK, "inspector.interval-ticks", 5, 1, 100, 1, 5);
        number(menu, 22, p, Material.STRING, "inspector.step", 0.5, 0.25, 8, 0.25, 1);
        number(menu, 23, p, Material.LADDER, "inspector.ring-spacing", 2, 1, 64, 1, 4);
        number(menu, 24, p, Material.IRON_BARS, "inspector.post-spacing", 8, 2, 64, 1, 4);
        number(menu, 25, p, Material.FEATHER, "inspector.falloff", 24, 8, 256, 4, 16);
        number(menu, 27, p, Material.GLOWSTONE_DUST, "inspector.max-particles", 1500, 50, 20000, 100, 500);
        number(menu, 28, p, Material.REDSTONE, "inspector.all-max-particles", 600, 50, 20000, 100, 500);
        color(menu, 30, p, Material.ORANGE_DYE, "inspector.color", "#ffa200");
        number(menu, 31, p, Material.SLIME_BALL, "inspector.size", 1.6, 0.3, 4, 0.1, 0.5);
        color(menu, 33, p, Material.MAGENTA_DYE, "inspector.corner-color", "#ff1f6d");
        number(menu, 34, p, Material.MAGMA_CREAM, "inspector.corner-size", 2.4, 0.3, 4, 0.1, 0.5);

        back(menu, 45, () -> main(p));
        closeButton(menu, 53, p);
        menu.open(p);
    }

    private List<Component> settingLore(String path, String value, String hint) {
        List<Component> out = new ArrayList<>(lore("setting." + path.replace('.', '-')));
        out.add(t("setting.value", p("value", value)));
        out.addAll(lore(hint));
        return out;
    }

    private void number(Menu menu, int slot, Player p, Material icon, String path, double def, double min, double max,
                        double step, double big) {
        double cur = plugin.getConfig().getDouble(path, def);
        menu.set(slot, icon, t("setting.name", p("key", path)), settingLore(path, fmt(cur), "setting.number"), c -> {
            double now = plugin.getConfig().getDouble(path, def);
            double delta = (c.isShiftClick() ? big : step) * (c.isRightClick() ? -1 : 1);
            // round away binary noise such as 0.30000000000000004
            double next = Math.max(min, Math.min(max, Math.round((now + delta) * 100) / 100.0));
            boolean whole = step == Math.rint(step) && next == Math.rint(next);
            save(p, path, whole ? (Object) (int) next : (Object) next);
        });
    }

    private static String fmt(double v) { return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString(); }

    private void cycle(Menu menu, int slot, Player p, Material icon, String path, Object current, Object next) {
        menu.set(slot, icon, t("setting.name", p("key", path)), settingLore(path, String.valueOf(current), "setting.toggle"),
                c -> save(p, path, next));
    }

    private void color(Menu menu, int slot, Player p, Material icon, String path, String def) {
        String cur = plugin.getConfig().getString(path, def);
        menu.set(slot, icon, t("setting.name", p("key", path)), settingLore(path, cur, "setting.color"), c -> {
            int i = Arrays.asList(COLORS).indexOf(cur.toLowerCase(Locale.ROOT));
            int step = c.isRightClick() ? -1 : 1;
            save(p, path, COLORS[Math.floorMod(i < 0 ? 0 : i + step, COLORS.length)]);
        });
    }

    private void save(Player p, String path, Object value) {
        if (!command.allowed(p, "admin")) {
            main(p);
            return;
        }
        plugin.reloadConfig(); // keep edits made to the file by hand
        FileConfiguration cfg = plugin.getConfig();
        cfg.set(path, value);
        plugin.saveConfig();
        plugin.reloadAll();
        plugin.getLogger().info(p.getName() + " set " + path + " = " + value);
        settings(p);
    }
}
