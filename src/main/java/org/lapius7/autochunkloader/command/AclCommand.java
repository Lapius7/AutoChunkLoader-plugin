package org.lapius7.autochunkloader.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.lapius7.autochunkloader.AutoChunkLoaderPlugin;
import org.lapius7.autochunkloader.inspector.Inspector;
import org.lapius7.autochunkloader.lang.Messages;
import org.lapius7.autochunkloader.loader.GroupManager;
import org.lapius7.autochunkloader.model.ChunkGroup;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

import static org.lapius7.autochunkloader.lang.Messages.c;
import static org.lapius7.autochunkloader.lang.Messages.p;

/** /acl and /autochunkloader. */
public final class AclCommand implements CommandExecutor, TabCompleter {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern HAS_LETTER = Pattern.compile(".*[A-Za-z].*");
    private static final int MAX_CHUNK_COORD = 1_875_000;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final List<String> SUBS = List.of("help", "add", "here", "remove", "list", "info", "resize",
            "expand", "rename", "spawn", "randomtick", "pos1", "pos2", "inspector", "i", "inspectorall", "iall", "undo", "redo", "reload");

    private static final Set<String> RESERVED = Set.of("sel", "selection", "chunk", "confirm", "all");
    private static final Pattern COORD_TOKEN = Pattern.compile("~(-?\\d+)?|-?\\d+");

    private record Sel(String world, int x, int z) { }

    private final AutoChunkLoaderPlugin plugin;
    private final GroupManager mgr;
    private final Inspector inspector;
    private final Map<UUID, Sel> pos1 = new HashMap<>();
    private final Map<UUID, Sel> pos2 = new HashMap<>();

    /** Thrown to abort a command with a prepared error message. */
    private static final class Fail extends RuntimeException {
        final Component msg;
        Fail(Component msg) { super(null, null, false, false); this.msg = msg; }
    }

    public AclCommand(AutoChunkLoaderPlugin plugin, GroupManager mgr, Inspector inspector, org.lapius7.autochunkloader.spawn.SpawnService spawner,
                      org.lapius7.autochunkloader.randomtick.RandomTickService randomTicks,
                      org.lapius7.autochunkloader.undo.UndoService undo) {
        this.undo = undo;
        this.plugin = plugin;
        this.spawner = spawner;
        this.randomTicks = randomTicks;
        this.mgr = mgr;
        this.inspector = inspector;
    }

    private final org.lapius7.autochunkloader.spawn.SpawnService spawner;
    private final org.lapius7.autochunkloader.randomtick.RandomTickService randomTicks;
    private final org.lapius7.autochunkloader.undo.UndoService undo;
    private org.lapius7.autochunkloader.gui.Gui gui;

    public void gui(org.lapius7.autochunkloader.gui.Gui gui) { this.gui = gui; }

    private Messages m() { return plugin.messages(); }
    private Fail fail(String key, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... r) { return new Fail(m().err(key, r)); }

    public void forget(UUID u) { pos1.remove(u); pos2.remove(u); }

    // =================================================================== execute
    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (a.length == 0 && s instanceof Player pl) {
            gui.open(pl);
            return true;
        }
        String first = a.length == 0 ? "" : a[0].toLowerCase(Locale.ROOT);
        boolean tracked = s instanceof Player && UNDOABLE.contains(first) && undo.limit() > 0;
        var before = tracked ? undo.capture() : null;
        try {
            return run(s, a);
        } finally {
            if (tracked) {
                var d = undo.record(((Player) s).getUniqueId(), "/acl " + String.join(" ", a), before);
                if (d != null) s.sendMessage(Component.empty().append(m().text("ui.indent"))
                        .append(m().button("btn.undo", "hover.undo", "/acl undo " + d.id(), true)));
            }
        }
    }

    private static final Set<String> UNDOABLE = Set.of("add", "remove", "rm", "delete", "del", "resize", "expand", "rename", "spawn", "randomtick", "rt");

    private void undoRedo(CommandSender s, String[] r, boolean isUndo) {
        Player p = player(s);
        Integer id = null;
        if (r.length > 0) { try { id = Integer.parseInt(r[0]); } catch (NumberFormatException e) { throw fail("err.usage", p("usage", "/acl " + (isUndo ? "undo" : "redo"))); } }
        try {
            var d = isUndo ? undo.undo(p.getUniqueId(), id) : undo.redo(p.getUniqueId(), id);
            Component msg = m().ok(isUndo ? "ok.undone" : "ok.redone", p("cmd", d.label()), p("left", d.remaining()));
            int other = isUndo ? undo.redoSize(p.getUniqueId()) : undo.undoSize(p.getUniqueId());
            if (other > 0) msg = msg.append(Component.space()).append(isUndo
                    ? m().button("btn.redo", "hover.redo", "/acl redo " + d.id(), true)
                    : m().button("btn.undo", "hover.undo", "/acl undo " + d.id(), true));
            p.sendMessage(msg);
        } catch (org.lapius7.autochunkloader.undo.UndoService.Refused x) {
            throw fail(x.key, p("name", x.arg == null ? "" : x.arg));
        }
    }

    private boolean run(CommandSender s, String[] a) {
        try {
            String sub = a.length == 0 ? "help" : a[0].toLowerCase(Locale.ROOT);
            String[] r = a.length == 0 ? a : Arrays.copyOfRange(a, 1, a.length);
            switch (sub) {
                case "help", "?" -> help(s);
                case "add" -> { need(s, "manage"); add(s, r); }
                case "here", "h" -> here(s);
                case "remove", "rm", "delete", "del" -> { need(s, "manage"); remove(s, r); }
                case "list", "ls" -> list(s, r);
                case "info" -> info(s, r);
                case "resize" -> { need(s, "manage"); resize(s, r); }
                case "expand" -> { need(s, "manage"); expand(s, r); }
                case "rename" -> { need(s, "manage"); rename(s, r); }
                case "spawn" -> { need(s, "spawn"); toggle(s, r, Flag.SPAWN); }
            case "randomtick", "rt" -> { need(s, "randomtick"); toggle(s, r, Flag.RANDOMTICK); }
                case "pos1", "pos2" -> { need(s, "manage"); pos(s, sub.equals("pos1")); }
                case "inspector", "i" -> toggleInspector(s, r);
            case "inspectorall", "iall" -> { need(s, "inspectorall"); toggleInspectorAll(s, r); }
                case "undo" -> undoRedo(s, r, true);
            case "redo" -> undoRedo(s, r, false);
            case "reload" -> { need(s, "admin"); reload(s); }
                default -> s.sendMessage(m().err("err.unknown-sub", p("sub", a[0]))
                        .append(Component.space()).append(m().button("btn.help", "hover.help", "/acl help", true)));
            }
        } catch (Fail f) {
            if (s instanceof Player pl) gui.failed(pl, f.msg);
            s.sendMessage(f.msg);
        }
        return true;
    }

    // =================================================================== helpers
    private boolean has(CommandSender s, String perm) { return s.hasPermission("autochunkloader." + perm); }
    private boolean isAdmin(CommandSender s) { return has(s, "admin"); }

    private void need(CommandSender s, String perm) {
        if (!has(s, perm) && !isAdmin(s)) throw fail("err.no-permission");
    }

    private Player player(CommandSender s) {
        if (s instanceof Player pl) return pl;
        throw fail("err.player-only");
    }

    private ChunkGroup group(String name) {
        ChunkGroup g = mgr.get(name);
        if (g == null) throw fail("err.no-such-group", p("name", name));
        return g;
    }

    private ChunkGroup ownGroup(CommandSender s, String name) {
        ChunkGroup g = group(name);
        checkOwner(s, g);
        return g;
    }

    private void checkOwner(CommandSender s, ChunkGroup g) {
        if (isAdmin(s)) return;
        if (s instanceof Player pl && pl.getUniqueId().equals(g.owner())) return;
        throw fail("err.not-owner", p("name", g.name()));
    }

    private static int cx(Location l) { return Math.floorDiv(l.getBlockX(), 16); }
    private static int cz(Location l) { return Math.floorDiv(l.getBlockZ(), 16); }

    public String ownerName(ChunkGroup g) {
        if (g.owner().equals(ChunkGroup.NO_OWNER)) return m().raw("owner.console");
        OfflinePlayer op = Bukkit.getOfflinePlayer(g.owner());
        return op.getName() != null ? op.getName() : g.owner().toString().substring(0, 8);
    }

    private int parseInt(String s, String what) {
        try { return Integer.parseInt(s); }
        catch (NumberFormatException e) { throw fail("err.not-a-number", p("value", s), p("what", what)); }
    }

    /** Integer with optional '~' / '~N' relative to {@code base}. */
    private int coord(CommandSender s, String arg, int base, boolean hasBase, String what) {
        if (arg.startsWith("~")) {
            if (!hasBase) throw fail("err.relative-needs-player");
            return base + (arg.length() == 1 ? 0 : parseInt(arg.substring(1), what));
        }
        return parseInt(arg, what);
    }

    private void checkName(String name) {
        if (!NAME.matcher(name).matches() || !HAS_LETTER.matcher(name).matches()) throw fail("err.bad-name");
        if (mgr.get(name) != null) throw fail("err.name-taken", p("name", name));
        if (SUBS.contains(name.toLowerCase(Locale.ROOT)) || RESERVED.contains(name.toLowerCase(Locale.ROOT)))
            throw fail("err.reserved-name", p("name", name));
    }

    /** Why this can not be a new group name, or null when it can. */
    public Component nameError(String name) {
        try {
            checkName(name);
            return null;
        } catch (Fail f) {
            return f.msg;
        }
    }

    private World world(String name) {
        World w = Bukkit.getWorld(name);
        if (w == null) throw fail("err.no-such-world", p("world", name));
        return w;
    }

    private int pageSize() { return Math.max(3, plugin.getConfig().getInt("list.page-size", 8)); }

    private Component prefixed(Component body) { return Component.empty().append(m().text("prefix")).append(body); }

    private Component rule(Component title) {
        return m().text("ui.rule", c("title", title));
    }

    private Component rule() { return m().text("ui.rule-end"); }

    private String levelName(Chunk.LoadLevel l) { return m().raw("level." + l.name().toLowerCase(Locale.ROOT)); }

    // =================================================================== add
    private void add(CommandSender s, String[] a) {
        if (a.length > 0 && (a[0].equalsIgnoreCase("here") || a[0].equalsIgnoreCase("chunk"))) {
            addChunk(s, Arrays.copyOfRange(a, 1, a.length));
            return;
        }
        UUID owner = s instanceof Player pl ? pl.getUniqueId() : ChunkGroup.NO_OWNER;
        Player pl = s instanceof Player p0 ? p0 : null;
        String name;
        int rest;           // index of the first geometry arg
        if (a.length == 0) {
            name = null; rest = 0;
        } else if (a[0].chars().allMatch(Character::isDigit)    // "/acl add 2": radius only, auto name
                || a[0].equalsIgnoreCase("sel") || a[0].equalsIgnoreCase("selection")) {
            name = null; rest = 0;
        } else {
            name = a[0]; rest = 1;
        }
        String[] g = Arrays.copyOfRange(a, rest, a.length);

        String world;
        int x1, z1, x2, z2;
        boolean radiusForm = true;
        switch (g.length) {
            case 0, 1 -> {                                   // here [radius] | sel
                if (g.length == 1 && (g[0].equalsIgnoreCase("sel") || g[0].equalsIgnoreCase("selection"))) {
                    Player p = player(s);
                    Sel a1 = pos1.get(p.getUniqueId()), a2 = pos2.get(p.getUniqueId());
                    if (a1 == null || a2 == null) throw fail("err.sel-missing");
                    if (!a1.world.equals(a2.world)) throw fail("err.sel-world");
                    world = a1.world; x1 = a1.x; z1 = a1.z; x2 = a2.x; z2 = a2.z; radiusForm = false;
                } else {
                    Player p = player(s);
                    int r = g.length == 1 ? parseInt(g[0], "radius") : 0;
                    world = p.getWorld().getName();
                    x1 = cx(p.getLocation()) - r; x2 = cx(p.getLocation()) + r;
                    z1 = cz(p.getLocation()) - r; z2 = cz(p.getLocation()) + r;
                    checkRadius(s, r);
                }
            }
            case 2, 3, 4 -> {                                // x z [radius] [world]
                int bx = pl != null ? cx(pl.getLocation()) : 0, bz = pl != null ? cz(pl.getLocation()) : 0;
                int x = coord(s, g[0], bx, pl != null, "x"), z = coord(s, g[1], bz, pl != null, "z");
                int r = g.length >= 3 ? parseInt(g[2], "radius") : 0;
                if (g.length == 4) world = g[3];
                else if (pl != null) world = pl.getWorld().getName();
                else throw fail("err.console-world");
                checkRadius(s, r);
                x1 = x - r; x2 = x + r; z1 = z - r; z2 = z + r;
            }
            case 6, 7 -> {                                   // x1 y1 z1 x2 y2 z2 [world]  (block coordinates, y ignored)
                Location l = pl != null ? pl.getLocation() : null;
                int bx = l != null ? l.getBlockX() : 0, bz = l != null ? l.getBlockZ() : 0, by = l != null ? l.getBlockY() : 0;
                int ax = coord(s, g[0], bx, pl != null, "x1");
                coord(s, g[1], by, pl != null, "y1");
                int az = coord(s, g[2], bz, pl != null, "z1");
                int bx2 = coord(s, g[3], bx, pl != null, "x2");
                coord(s, g[4], by, pl != null, "y2");
                int bz2 = coord(s, g[5], bz, pl != null, "z2");
                if (g.length == 7) world = g[6];
                else if (pl != null) world = pl.getWorld().getName();
                else throw fail("err.console-world");
                x1 = Math.floorDiv(ax, 16); z1 = Math.floorDiv(az, 16);
                x2 = Math.floorDiv(bx2, 16); z2 = Math.floorDiv(bz2, 16);
                radiusForm = false;
            }
            default -> throw fail("err.add-usage");
        }

        world(world);
        if (Math.max(Math.max(Math.abs(x1), Math.abs(x2)), Math.max(Math.abs(z1), Math.abs(z2))) > MAX_CHUNK_COORD)
            throw fail("err.out-of-range");
        if (name == null) name = autoName(Math.min(x1, x2), Math.min(z1, z2), Math.max(x1, x2), Math.max(z1, z2));
        else checkName(name);

        long count = ((long) Math.abs(x2 - x1) + 1) * (Math.abs(z2 - z1) + 1);
        checkCounts(s, count, 0, true);
        ChunkGroup grp = new ChunkGroup(name, world, x1, z1, x2, z2, owner, null);
        mgr.add(grp);
        s.sendMessage(m().ok("ok.added", p("name", grp.name()), p("chunks", grp.chunkCount()), p("world", world))
                .append(Component.space()).append(m().button("btn.info", "hover.info", "/acl info " + grp.name(), true)));
    }

    public String autoName(int x1, int z1, int x2, int z2) {
        String base = ((x1 == x2 && z1 == z2) ? "chunk_" : "area_") + nc(x1) + "_" + nc(z1);
        String n = base;
        for (int i = 2; mgr.get(n) != null; i++) n = base + "-" + i;
        return n;
    }

    /** Name-safe coordinate: -3 becomes n3. */
    private static String nc(int v) { return v < 0 ? "n" + (-v) : Integer.toString(v); }

    private void checkRadius(CommandSender s, int r) {
        if (r < 0) throw fail("err.negative");
        int max = plugin.getConfig().getInt("limits.max-radius", 4);
        if (r > max && !isAdmin(s)) throw fail("err.radius-limit", p("max", max));
    }

    /** Group-size, total, and per-player limits. {@code oldCount} is the group's current size when changing one. */
    private void checkCounts(CommandSender s, long newCount, long oldCount, boolean isNew) {
        if (isAdmin(s)) return;
        var cfg = plugin.getConfig();
        int perGroup = cfg.getInt("limits.max-chunks-per-group", 100);
        if (newCount > perGroup) throw fail("err.group-limit", p("max", perGroup), p("chunks", (int) Math.min(newCount, Integer.MAX_VALUE)));
        int total = cfg.getInt("limits.max-chunks-total", 200);
        if (mgr.totalChunks() - oldCount + newCount > total) throw fail("err.total-limit", p("max", total), p("now", mgr.totalChunks()));
        if (isNew && s instanceof Player pl) {
            int maxG = cfg.getInt("limits.max-groups-per-player", 5);
            if (mgr.countOwnedBy(pl.getUniqueId()) >= maxG) throw fail("err.player-limit", p("max", maxG));
        }
    }

    // =================================================================== single chunk add / remove
    /** Chunk target: optional group name, then optional "x z" (chunk coordinates, ~ ok). */
    private record Target(ChunkGroup g, String world, int x, int z) { }

    private Target target(CommandSender s, String[] a) {
        int i = 0;
        ChunkGroup g = null;
        if (a.length > 0 && !COORD_TOKEN.matcher(a[0]).matches()) { g = group(a[0]); i = 1; }
        int left = a.length - i;
        if (left != 0 && left != 2) throw fail("err.chunk-usage");
        if (left == 2) {
            Player pl = s instanceof Player p0 ? p0 : null;
            int bx = pl != null ? cx(pl.getLocation()) : 0, bz = pl != null ? cz(pl.getLocation()) : 0;
            int x = coord(s, a[i], bx, pl != null, "x"), z = coord(s, a[i + 1], bz, pl != null, "z");
            if (Math.max(Math.abs(x), Math.abs(z)) > MAX_CHUNK_COORD) throw fail("err.out-of-range");
            String world = g != null ? g.world() : player(s).getWorld().getName();
            return new Target(g, world, x, z);
        }
        Player p = player(s);
        if (g != null && !g.world().equals(p.getWorld().getName())) throw fail("err.other-world");
        return new Target(g, p.getWorld().getName(), cx(p.getLocation()), cz(p.getLocation()));
    }

    /** /acl add here|chunk <name> [x z] : add one chunk to an existing group. */
    private void addChunk(CommandSender s, String[] a) {
        Target t = target(s, a);
        if (t.g == null) throw fail("err.add-chunk-usage");
        ChunkGroup g = t.g;
        checkOwner(s, g);
        if (g.contains(g.world(), t.x, t.z)) throw fail("err.chunk-already-in", p("name", g.name()), p("x", t.x), p("z", t.z));
        checkCounts(s, g.chunkCount() + 1L, g.chunkCount(), false);
        mgr.addChunk(g, t.x, t.z);
        s.sendMessage(m().ok("ok.chunk-added", p("name", g.name()), p("x", t.x), p("z", t.z), p("chunks", g.chunkCount()))
                .append(Component.space()).append(m().button("btn.info", "hover.info", "/acl info " + g.name(), true)));
    }

    /** /acl remove here|chunk [name] [x z] : take one chunk out of a group. */
    private void removeChunk(CommandSender s, String[] a) {
        Target t = target(s, a);
        ChunkGroup g = t.g;
        if (g == null) {
            List<ChunkGroup> gs = mgr.groupsAt(t.world, t.x, t.z);
            if (gs.isEmpty()) throw fail("err.not-registered-here");
            if (gs.size() > 1) {
                List<Component> parts = new ArrayList<>();
                parts.add(m().info("remove.pick-chunk"));
                for (ChunkGroup x : gs) parts.add(Component.empty().append(m().text("ui.indent"))
                        .append(m().button("btn.remove-chunk-named", "hover.remove-chunk",
                                "/acl remove chunk " + x.name() + " " + t.x + " " + t.z, true, p("name", x.name()))));
                send(s, parts);
                return;
            }
            g = gs.get(0);
        }
        checkOwner(s, g);
        if (!g.contains(g.world(), t.x, t.z)) throw fail("err.chunk-not-in", p("name", g.name()), p("x", t.x), p("z", t.z));
        if (g.chunkCount() == 1) {
            mgr.remove(g);
            s.sendMessage(m().ok("ok.chunk-removed-last", p("name", g.name()), p("x", t.x), p("z", t.z)));
            return;
        }
        mgr.removeChunk(g, t.x, t.z);
        Component msg = m().ok("ok.chunk-removed", p("name", g.name()), p("x", t.x), p("z", t.z), p("chunks", g.chunkCount()));
        int regions = g.regions();
        if (regions > 1) msg = msg.append(Component.space()).append(m().text("ok.split", p("regions", regions)));
        s.sendMessage(msg.append(Component.space()).append(m().button("btn.info", "hover.info", "/acl info " + g.name(), true)));
    }

    // =================================================================== here
    private void here(CommandSender s) {
        Player p = player(s);
        int x = cx(p.getLocation()), z = cz(p.getLocation());
        World w = p.getWorld();
        List<ChunkGroup> gs = mgr.groupsAt(w.getName(), x, z);
        Chunk ch = w.isChunkLoaded(x, z) ? w.getChunkAt(x, z, false) : null;

        List<Component> lines = new ArrayList<>();
        lines.add(rule(m().text("here.title", p("x", x), p("z", z))));
        lines.add(m().text("row", p("k", m().raw("lbl.world")), c("v", dim(w.getName()))));
        lines.add(m().text("row", p("k", m().raw("lbl.block-range")),
                c("v", Component.text((x * 16) + ".." + (x * 16 + 15) + " / " + (z * 16) + ".." + (z * 16 + 15)))));
        if (ch != null) {
            lines.add(m().text("row", p("k", m().raw("lbl.level")), c("v", levelComp(ch.getLoadLevel()))));
            Collection<org.bukkit.plugin.Plugin> holders = ch.getPluginChunkTickets();
            String h = holders.isEmpty() ? m().raw("here.no-tickets")
                    : String.join(", ", holders.stream().map(org.bukkit.plugin.Plugin::getName).toList());
            lines.add(m().text("row", p("k", m().raw("lbl.tickets")), c("v", Component.text(h))));
        } else {
            lines.add(m().text("row", p("k", m().raw("lbl.level")), c("v", levelComp(Chunk.LoadLevel.UNLOADED))));
        }
        if (gs.isEmpty()) {
            lines.add(m().text("row", p("k", m().raw("lbl.status")), c("v", m().text("here.unregistered"))));
            if (has(s, "manage") || isAdmin(s)) {
                Component r = Component.empty().append(m().text("ui.indent"))
                        .append(m().button("btn.add-here", "hover.add-here", "/acl add", true));
                if (mgr.all().stream().anyMatch(g -> canManage(s, g) && g.world().equals(w.getName())))
                    r = r.append(Component.space()).append(m().button("btn.add-chunk", "hover.add-chunk", "/acl add chunk ", false));
                lines.add(r);
            }
        } else {
            lines.add(m().text("row", p("k", m().raw("lbl.status")), c("v", m().text("here.registered"))));
            for (ChunkGroup g : gs) {
                Component row = Component.empty().append(m().text("ui.indent"))
                        .append(m().text("here.group", p("name", g.name()), p("chunks", g.chunkCount())))
                        .append(Component.space()).append(m().button("btn.info", "hover.info", "/acl info " + g.name(), true))
                        .append(Component.space()).append(m().button("btn.remove", "hover.remove", "/acl remove " + g.name(), true));
                if (canManage(s, g)) row = row.append(Component.space())
                        .append(m().button("btn.remove-chunk", "hover.remove-chunk", "/acl remove chunk " + g.name() + " " + x + " " + z, true));
                lines.add(row);
            }
        }
        lines.add(rule());
        send(s, lines);
    }

    private Component levelComp(Chunk.LoadLevel l) {
        return m().text("level.fmt." + l.name().toLowerCase(Locale.ROOT), p("level", levelName(l)));
    }

    private void send(CommandSender s, List<Component> lines) {
        s.sendMessage(Component.join(JoinConfiguration.newlines(), lines));
    }

    // =================================================================== remove
    private void remove(CommandSender s, String[] a) {
        if (a.length > 0 && (a[0].equalsIgnoreCase("here") || a[0].equalsIgnoreCase("chunk"))) {
            removeChunk(s, Arrays.copyOfRange(a, 1, a.length));
            return;
        }
        ChunkGroup g;
        if (a.length == 0) {
            Player p = player(s);
            List<ChunkGroup> gs = mgr.groupsAt(p.getWorld().getName(), cx(p.getLocation()), cz(p.getLocation()));
            if (gs.isEmpty()) throw fail("err.not-registered-here");
            if (gs.size() > 1) {
                List<Component> parts = new ArrayList<>();
                parts.add(m().info("remove.pick"));
                for (ChunkGroup x : gs) parts.add(Component.empty().append(m().text("ui.indent"))
                        .append(m().button("btn.remove-named", "hover.remove", "/acl remove " + x.name(), true, p("name", x.name()))));
                send(s, parts);
                return;
            }
            g = gs.get(0);
        } else {
            g = group(a[0]);
        }
        checkOwner(s, g);
        boolean confirmed = a.length >= 2 && a[1].equalsIgnoreCase("confirm");
        if (g.chunkCount() > 1 && !confirmed) {
            s.sendMessage(m().info("remove.confirm", p("name", g.name()), p("chunks", g.chunkCount()))
                    .append(Component.space())
                    .append(m().button("btn.confirm", "hover.confirm", "/acl remove " + g.name() + " confirm", true)));
            return;
        }
        mgr.remove(g);
        s.sendMessage(m().ok("ok.removed", p("name", g.name()), p("chunks", g.chunkCount())));
    }

    // =================================================================== list
    private void list(CommandSender s, String[] a) {
        List<ChunkGroup> all = new ArrayList<>(mgr.all());
        if (all.isEmpty()) {
            s.sendMessage(m().info("list.empty"));
            return;
        }
        int size = pageSize();
        int pages = (all.size() + size - 1) / size;
        int page = a.length > 0 ? parseInt(a[0], "page") : 1;
        page = Math.max(1, Math.min(page, pages));
        List<Component> lines = new ArrayList<>();
        lines.add(rule(m().text("list.title", p("count", all.size()), p("chunks", mgr.totalChunks()))));
        for (ChunkGroup g : all.subList((page - 1) * size, Math.min(all.size(), page * size))) {
            Component row = Component.empty().append(m().text("ui.indent"))
                    .append(m().text(!g.active() ? "list.row-inactive" : g.isRectangle() ? "list.row" : "list.row-shape",
                            p("name", g.name()), c("world", dim(g.world())),
                            p("x", g.centerX()), p("z", g.centerZ()), p("chunks", g.chunkCount()),
                            p("w", g.width()), p("d", g.depth())))
                    .append(Component.space()).append(m().button("btn.info", "hover.info", "/acl info " + g.name(), true));
            if (canManage(s, g)) {
                row = row.append(Component.space())
                        .append(m().button("btn.remove", "hover.remove", "/acl remove " + g.name(), true));
                if (s instanceof Player) row = row.append(Component.space())
                        .append(m().button("btn.chunk-add", "hover.chunk-add", "/acl add chunk " + g.name(), true))
                        .append(m().button("btn.chunk-remove", "hover.chunk-remove", "/acl remove chunk " + g.name(), true));
            }
            lines.add(row);
        }
        Component prev = page > 1 ? m().button("btn.prev", "hover.prev", "/acl list " + (page - 1), true) : m().text("btn.prev-off");
        Component next = page < pages ? m().button("btn.next", "hover.next", "/acl list " + (page + 1), true) : m().text("btn.next-off");
        lines.add(m().text("list.footer", c("prev", prev), c("next", next), p("page", page), p("pages", pages)));
        send(s, lines);
    }

    public boolean canManage(CommandSender s, ChunkGroup g) {
        if (!(has(s, "manage") || isAdmin(s))) return false;
        return isAdmin(s) || (s instanceof Player pl && pl.getUniqueId().equals(g.owner()));
    }

    // =================================================================== info
    private void info(CommandSender s, String[] a) {
        List<ChunkGroup> gs;
        if (a.length > 0) gs = List.of(group(a[0]));
        else {
            Player p = player(s);
            gs = mgr.groupsAt(p.getWorld().getName(), cx(p.getLocation()), cz(p.getLocation()));
            if (gs.isEmpty()) throw fail("err.not-registered-here");
        }
        for (ChunkGroup g : gs) showInfo(s, g);
    }

    private void showInfo(CommandSender s, ChunkGroup g) {
        World w = Bukkit.getWorld(g.world());
        List<Component> lines = new ArrayList<>();
        lines.add(rule(m().text("info.title", p("name", g.name()))));
        lines.add(m().text("row", p("k", m().raw("lbl.world")), c("v", Component.text(g.world() + (w == null ? " " + m().raw("info.world-missing") : "")))));
        lines.add(m().text("row", p("k", m().raw("lbl.range")), c("v", m().text(g.isRectangle() ? "info.range" : "info.range-shape",
                p("x1", g.minX()), p("z1", g.minZ()), p("x2", g.maxX()), p("z2", g.maxZ()),
                p("w", g.width()), p("d", g.depth()), p("chunks", g.chunkCount()), p("regions", g.regions())))));
        lines.add(m().text("row", p("k", m().raw("lbl.block-range")), c("v", Component.text(
                (g.minX() * 16) + ".." + (g.maxX() * 16 + 15) + " / " + (g.minZ() * 16) + ".." + (g.maxZ() * 16 + 15)))));
        lines.add(m().text("row", p("k", m().raw("lbl.center")), c("v", Component.text(g.centerX() + ", " + g.centerZ()))));
        lines.add(m().text("row", p("k", m().raw("lbl.owner")), c("v", Component.text(ownerName(g)))));
        lines.add(m().text("row", p("k", m().raw("lbl.created")), c("v", Component.text(DATE.format(g.created())))));

        if (w != null && g.active()) {
            EnumMap<Chunk.LoadLevel, Integer> count = new EnumMap<>(Chunk.LoadLevel.class);
            for (long k : g.chunks()) {
                int x = GroupManager.unpackX(k), z = GroupManager.unpackZ(k);
                Chunk.LoadLevel lv = w.isChunkLoaded(x, z) ? w.getChunkAt(x, z, false).getLoadLevel() : Chunk.LoadLevel.UNLOADED;
                count.merge(lv, 1, Integer::sum);
            }
            List<Component> parts = new ArrayList<>();
            count.forEach((lv, n) -> parts.add(m().text("info.level-count", c("level", levelComp(lv)), p("n", n), p("total", g.chunkCount()))));
            lines.add(m().text("row", p("k", m().raw("lbl.level")), c("v", Component.join(JoinConfiguration.separator(Component.text("  ")), parts))));
        } else {
            lines.add(m().text("row", p("k", m().raw("lbl.status")), c("v", m().text("info.inactive"))));
        }

        lines.add(m().text("row", p("k", m().raw("lbl.spawn")), c("v", !spawner.enabled() ? m().text("info.spawn-disabled")
                : switchButtons(s, g, Flag.SPAWN))));
        lines.add(m().text("row", p("k", m().raw("lbl.randomtick")), c("v", !randomTicks.enabled() ? m().text("info.randomtick-unavailable")
                : switchButtons(s, g, Flag.RANDOMTICK))));

        Component btns = Component.empty().append(m().text("ui.indent"));
        if (s instanceof Player) btns = btns.append(m().button("btn.inspector", "hover.inspector", "/acl inspector", true)).append(Component.space());
        if (canManage(s, g)) {
            btns = btns.append(m().button("btn.grow", "hover.grow", "/acl resize " + g.name() + " +1", true)).append(Component.space())
                    .append(m().button("btn.shrink", "hover.shrink", "/acl resize " + g.name() + " -1", true)).append(Component.space())
                    .append(m().button("btn.rename", "hover.rename", "/acl rename " + g.name() + " ", false)).append(Component.space())
                    .append(m().button("btn.remove", "hover.remove", "/acl remove " + g.name(), true));
            if (s instanceof Player) btns = btns.append(Component.space())
                    .append(m().button("btn.chunk-add", "hover.chunk-add", "/acl add chunk " + g.name(), true)).append(Component.space())
                    .append(m().button("btn.chunk-remove", "hover.chunk-remove", "/acl remove chunk " + g.name(), true));
        }
        lines.add(btns);
        lines.add(rule());
        send(s, lines);
    }

    // =================================================================== display helpers
    /** World name coloured by dimension: overworld green, nether red, end purple, other aqua, not loaded gray. */
    private static Component dim(String name) {
        World w = Bukkit.getWorld(name);
        net.kyori.adventure.text.format.NamedTextColor col = w == null ? net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY
                : switch (w.getEnvironment()) {
                    case NORMAL -> net.kyori.adventure.text.format.NamedTextColor.GREEN;
                    case NETHER -> net.kyori.adventure.text.format.NamedTextColor.RED;
                    case THE_END -> net.kyori.adventure.text.format.NamedTextColor.LIGHT_PURPLE;
                    default -> net.kyori.adventure.text.format.NamedTextColor.AQUA;
                };
        return Component.text(name, col);
    }

    // =================================================================== resize / expand
    private void resize(CommandSender s, String[] a) {
        if (a.length < 2) throw fail("err.usage", p("usage", "/acl resize <name> <+n|-n>"));
        ChunkGroup g = ownGroup(s, a[0]);
        int d = parseInt(a[1].startsWith("+") ? a[1].substring(1) : a[1], "amount");
        if (d == 0) throw fail("err.negative");
        if (!isAdmin(s) && d > 0 && (long) (g.width() + 2L * d) * (g.depth() + 2L * d) > 1_000_000L)
            throw fail("err.group-limit", p("max", plugin.getConfig().getInt("limits.max-chunks-per-group", 100)), p("chunks", 1_000_000));
        Set<Long> next = g.resized(d);
        if (next.isEmpty()) throw fail("err.too-small");
        applyChunks(s, g, next);
        s.sendMessage(m().ok("ok.resized", p("name", g.name()), p("w", g.width()), p("d", g.depth()), p("chunks", g.chunkCount())));
    }

    private void expand(CommandSender s, String[] a) {
        Player pl = player(s);
        ChunkGroup g;
        if (a.length > 0) g = ownGroup(s, a[0]);
        else {
            Location l = pl.getLocation();
            List<ChunkGroup> near = new ArrayList<>(mgr.all());
            near.removeIf(x -> !x.world().equals(pl.getWorld().getName()) || !canManage(s, x));
            if (near.size() != 1) throw fail("err.usage", p("usage", "/acl expand <name>"));
            g = near.get(0);
        }
        if (!g.world().equals(pl.getWorld().getName())) throw fail("err.other-world");
        int x = cx(pl.getLocation()), z = cz(pl.getLocation());
        int x1 = Math.min(g.minX(), x), z1 = Math.min(g.minZ(), z), x2 = Math.max(g.maxX(), x), z2 = Math.max(g.maxZ(), z);
        checkCounts(s, ((long) x2 - x1 + 1) * (z2 - z1 + 1), g.chunkCount(), false);
        ChunkGroup probe = new ChunkGroup("probe", g.world(), x1, z1, x2, z2, g.owner(), null);
        applyChunks(s, g, probe.chunks());
        s.sendMessage(m().ok("ok.expanded", p("name", g.name()), p("w", g.width()), p("d", g.depth()), p("chunks", g.chunkCount())));
    }

    private void applyChunks(CommandSender s, ChunkGroup g, Set<Long> chunks) {
        for (long k : chunks)
            if (Math.max(Math.abs(GroupManager.unpackX(k)), Math.abs(GroupManager.unpackZ(k))) > MAX_CHUNK_COORD) throw fail("err.out-of-range");
        checkCounts(s, chunks.size(), g.chunkCount(), false);
        mgr.replaceChunks(g, chunks);
    }

    // =================================================================== rename
    private void rename(CommandSender s, String[] a) {
        if (a.length < 2) throw fail("err.usage", p("usage", "/acl rename <old> <new>"));
        ChunkGroup g = ownGroup(s, a[0]);
        String old = g.name();
        if (!a[1].equalsIgnoreCase(old)) checkName(a[1]);
        mgr.rename(g, a[1]);
        s.sendMessage(m().ok("ok.renamed", p("old", old), p("name", g.name())));
    }

    /** The two per-group on/off switches. */
    private enum Flag {
        SPAWN("spawn", "spawn", "toggles.spawn-title"),
        RANDOMTICK("randomtick", "randomtick", "toggles.randomtick-title");
        final String cmd, perm, title;
        Flag(String cmd, String perm, String title) { this.cmd = cmd; this.perm = perm; this.title = title; }
        boolean get(ChunkGroup g) { return this == SPAWN ? g.spawn() : g.randomTick(); }
        void set(ChunkGroup g, boolean v) { if (this == SPAWN) g.spawn(v); else g.randomTick(v); }
    }

    /** May the sender flip the "spawn" / "randomtick" switch of this group? */
    public boolean canSwitch(CommandSender s, ChunkGroup g, String flag) {
        return canSwitch(s, g, Flag.valueOf(flag.toUpperCase(Locale.ROOT)));
    }

    /** Same check as the command's permission gate (admin passes everything). */
    public boolean allowed(CommandSender s, String perm) { return has(s, perm) || isAdmin(s); }

    /** pos1 / pos2 of the player as {x, z}, or null. */
    public int[] selection(Player p, boolean first) {
        Sel s = (first ? pos1 : pos2).get(p.getUniqueId());
        return s == null ? null : new int[]{s.x, s.z};
    }

    private boolean canSwitch(CommandSender s, ChunkGroup g, Flag f) {
        if (!(has(s, f.perm) || isAdmin(s))) return false;
        return isAdmin(s) || (s instanceof Player pl && pl.getUniqueId().equals(g.owner()));
    }

    /** "[ON] [OFF]": the current state is bold, the other one is a click to switch (only for those who may). */
    private Component switchButtons(CommandSender s, ChunkGroup g, Flag f) {
        boolean cur = f.get(g), may = canSwitch(s, g, f);
        Component on = cur || !may ? m().text(cur ? "btn.sw-on-cur" : "btn.sw-on")
                : m().button("btn.sw-on", "hover." + f.cmd + "-on", "/acl " + f.cmd + " " + g.name() + " on", true);
        Component off = !cur || !may ? m().text(!cur ? "btn.sw-off-cur" : "btn.sw-off")
                : m().button("btn.sw-off", "hover." + f.cmd + "-off", "/acl " + f.cmd + " " + g.name() + " off", true);
        return Component.empty().append(on).append(Component.space()).append(off);
    }

    /** /acl spawn|randomtick <name|all> [on|off] */
    private void toggle(CommandSender s, String[] a, Flag f) {
        String usage = "/acl " + f.cmd + " <name|all> [on|off]";
        if (a.length < 1 || a.length > 2) throw fail("err.usage", p("usage", usage));
        Boolean v = null;
        if (a.length == 2) {
            if (a[1].equalsIgnoreCase("on")) v = true;
            else if (a[1].equalsIgnoreCase("off")) v = false;
            else throw fail("err.usage", p("usage", usage));
        }
        if (a[0].equalsIgnoreCase("all")) {
            if (v == null) { toggleList(s, f); return; }
            int n = 0;
            for (ChunkGroup g : mgr.all()) {
                if (!canSwitch(s, g, f)) continue;
                f.set(g, v);
                n++;
            }
            if (n > 0) mgr.touch();
            s.sendMessage(m().ok("ok." + f.cmd + "-all-" + (v ? "on" : "off"), p("n", n)));
            return;
        }
        ChunkGroup g = ownGroup(s, a[0]);
        boolean nv = v != null ? v : !f.get(g);
        f.set(g, nv);
        mgr.touch();
        s.sendMessage(m().ok("ok." + f.cmd + (nv ? "-on" : "-off"), p("name", g.name())));
    }

    /** /acl spawn|randomtick all: state of every group. */
    private void toggleList(CommandSender s, Flag f) {
        List<Component> lines = new ArrayList<>();
        List<ChunkGroup> all = new ArrayList<>(mgr.all());
        all.sort(Comparator.comparing(g -> g.name().toLowerCase(Locale.ROOT)));
        lines.add(rule(m().text(f.title, p("count", all.size()))));
        if (all.isEmpty()) lines.add(Component.empty().append(m().text("ui.indent")).append(m().text("toggles.empty")));
        for (ChunkGroup g : all) {
            lines.add(Component.empty().append(m().text("ui.indent")).append(m().text("toggles.row",
                    p("name", g.name()), c("world", dim(g.world())), c("state", switchButtons(s, g, f)))));
        }
        lines.add(rule());
        send(s, lines);
    }

    // =================================================================== pos1 / pos2
    private void pos(CommandSender s, boolean first) {
        Player p = player(s);
        Location l = p.getLocation();
        Sel sel = new Sel(p.getWorld().getName(), cx(l), cz(l));
        (first ? pos1 : pos2).put(p.getUniqueId(), sel);
        Sel o = (first ? pos2 : pos1).get(p.getUniqueId());
        Component msg = m().ok(first ? "ok.pos1" : "ok.pos2", p("x", sel.x), p("z", sel.z));
        if (o != null && o.world.equals(sel.world)) {
            int n = (Math.abs(sel.x - o.x) + 1) * (Math.abs(sel.z - o.z) + 1);
            msg = msg.append(Component.space()).append(m().text("pos.ready", p("chunks", n)))
                    .append(Component.space()).append(m().button("btn.add-sel", "hover.add-sel", "/acl add sel", false));
        }
        p.sendMessage(msg);
    }

    // =================================================================== inspector / reload / help
    private void toggleInspector(CommandSender s, String[] a) {
        Player p = player(s);
        boolean on = a.length > 0 ? a[0].equalsIgnoreCase("on") : !inspector.enabled(p);
        if (a.length > 0 && !a[0].equalsIgnoreCase("on") && !a[0].equalsIgnoreCase("off")) throw fail("err.usage", p("usage", "/acl inspector [on|off]"));
        inspector.set(p, on);
        p.sendMessage(m().ok(on ? "ok.inspector-on" : "ok.inspector-off"));
        if (!on && inspector.forceAll()) p.sendMessage(m().ok("ok.inspector-forced"));
    }

    private void toggleInspectorAll(CommandSender s, String[] a) {
        if (a.length > 0 && !a[0].equalsIgnoreCase("on") && !a[0].equalsIgnoreCase("off")) throw fail("err.usage", p("usage", "/acl inspectorall [on|off]"));
        boolean on = a.length > 0 ? a[0].equalsIgnoreCase("on") : !inspector.forceAll();
        inspector.setForceAll(on);
        s.sendMessage(m().ok(on ? "ok.inspectorall-on" : "ok.inspectorall-off"));
    }

    private void reload(CommandSender s) {
        plugin.reloadAll();
        s.sendMessage(m().ok("ok.reloaded"));
    }

    private void help(CommandSender s) {
        List<Component> lines = new ArrayList<>();
        lines.add(rule(m().text("help.title", p("version", plugin.getPluginMeta().getVersion()))));
        for (String k : new String[]{"here", "add", "add-range", "add-chunk", "remove", "remove-chunk", "list", "info", "resize", "expand", "rename", "spawn", "randomtick", "pos", "inspector", "inspectorall", "undo", "redo", "reload"}) {
            String cmd = m().raw("help.cmd." + k);
            lines.add(Component.empty().append(m().text("ui.indent")).append(
                    m().text("help.row", p("cmd", cmd), p("desc", m().raw("help.desc." + k)))
                            .clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand(cmd.split(" [<\\[]")[0] + " "))
                            .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(m().text("hover.suggest")))));
        }
        lines.add(rule());
        send(s, lines);
    }

    // =================================================================== tab completion
    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String label, String[] a) {
        List<String> out = new ArrayList<>();
        String cur = a[a.length - 1].toLowerCase(Locale.ROOT);
        if (a.length == 1) {
            for (String sub : SUBS) {
                String perm = switch (sub) {
                    case "add", "remove", "resize", "expand", "rename", "pos1", "pos2" -> "manage";
                    case "spawn" -> "spawn";
            case "randomtick", "rt" -> "randomtick";
                    case "reload" -> "admin";
                    case "inspectorall", "iall" -> "inspectorall";
                    default -> "use";
                };
                if (has(s, perm) || isAdmin(s)) out.add(sub);
            }
            return filter(out, cur);
        }
        String sub = a[0].toLowerCase(Locale.ROOT);
        int i = a.length - 1; // index of the arg being typed
        Player pl = s instanceof Player p0 ? p0 : null;
        switch (sub) {
            case "add" -> {
                if (!(has(s, "manage") || isAdmin(s))) return List.of();
                int g = i - 1; // geometry arg index after the name
                if (g == 0) out.addAll(List.of("<name>", "here", "chunk", "sel", "0", "1", "2"));
                else if (a[1].equalsIgnoreCase("here") || a[1].equalsIgnoreCase("chunk")) {
                    if (i == 2) out.addAll(names(s, true));
                    else chunkCoords(out, pl, i - 3);
                } else if (!a[1].equalsIgnoreCase("sel")) {
                    out.add("~");
                    if (pl != null) {
                        Location l = pl.getLocation();
                        // chunk form: x z [radius] [world]; block form: x1 y1 z1 x2 y2 z2 [world]
                        out.add(String.valueOf(g == 1 ? cx(l) : g == 2 ? cz(l) : 0));
                        out.add(String.valueOf(switch (g % 3) { case 1 -> l.getBlockX(); case 2 -> l.getBlockY(); default -> l.getBlockZ(); }));
                    }
                    if (g >= 3) out.addAll(List.of("0", "1", "2"));
                    if (g >= 3) out.addAll(worlds());
                }
            }
            case "remove", "rm", "delete", "del" -> {
                if (i == 1) { out.addAll(names(s, true)); out.addAll(List.of("here", "chunk")); }
                else if (a[1].equalsIgnoreCase("here") || a[1].equalsIgnoreCase("chunk")) {
                    boolean named = a.length > 2 && !COORD_TOKEN.matcher(a[2]).matches() && i > 2;
                    if (i == 2) { out.addAll(names(s, true)); chunkCoords(out, pl, 0); }
                    else chunkCoords(out, pl, named ? i - 3 : i - 2);
                } else if (i == 2) out.add("confirm");
            }
            case "info" -> { if (i == 1) out.addAll(names(s, false)); }
            case "resize" -> {
                if (i == 1) out.addAll(names(s, true));
                else if (i == 2) out.addAll(List.of("+1", "-1", "+2", "-2"));
            }
            case "expand" -> { if (i == 1) out.addAll(names(s, true)); }
            case "rename" -> { if (i == 1) out.addAll(names(s, true)); else if (i == 2) out.add("<new-name>"); }
            case "spawn", "randomtick", "rt" -> {
                if (i == 1) { out.add("all"); out.addAll(names(s, true)); }
                else if (i == 2) out.addAll(List.of("on", "off"));
            }
            case "list", "ls" -> {
                if (i == 1) {
                    int pages = Math.max(1, (mgr.all().size() + pageSize() - 1) / pageSize());
                    for (int n = 1; n <= pages && n <= 20; n++) out.add(String.valueOf(n));
                }
            }
            case "inspector", "i", "inspectorall", "iall" -> { if (i == 1) out.addAll(List.of("on", "off")); }
            default -> { }
        }
        return filter(out, cur);
    }

    /** Candidates for the x (idx 0) / z (idx 1) chunk coordinate. */
    private void chunkCoords(List<String> out, Player pl, int idx) {
        if (idx < 0 || idx > 1) return;
        out.add("~");
        if (pl != null) out.add(String.valueOf(idx == 0 ? cx(pl.getLocation()) : cz(pl.getLocation())));
    }

    private List<String> worlds() { return Bukkit.getWorlds().stream().map(World::getName).toList(); }

    private List<String> names(CommandSender s, boolean ownOnly) {
        List<String> out = new ArrayList<>();
        for (ChunkGroup g : mgr.all()) if (!ownOnly || canManage(s, g)) out.add(g.name());
        return out;
    }

    private static List<String> filter(List<String> in, String cur) {
        List<String> out = new ArrayList<>();
        for (String x : in) if (x.toLowerCase(Locale.ROOT).startsWith(cur)) out.add(x);
        return out;
    }
}
