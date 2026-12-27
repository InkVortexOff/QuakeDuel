package com.example.quakeduel;

import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.boss.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.scoreboard.*;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;

public final class QuakeDuelPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private NamespacedKey gunKey;

    private File arenasFile;
    private FileConfiguration arenasCfg;

    private Connection db;
    private volatile boolean dbOk = false;
    private final Object dbLock = new Object();
    private final Map<UUID, Integer> eloCache = new ConcurrentHashMap<>();

    private static final Set<String> STAT_FIELDS =
            Set.of("wins", "losses", "kills", "deaths", "shots", "hits");
    private static final long CACHE_CLEANUP_MS = 3_600_000L; 

    private final Map<String, Arena> arenas = new HashMap<>();
    private final Map<UUID, Duel> playerDuel = new HashMap<>();
    private final Map<UUID, DuelRequest> requests = new HashMap<>();
    private final Set<UUID> frozen = new HashSet<>();

    private final Map<UUID, Long> shotCooldown = new HashMap<>();
    private final Map<UUID, Long> dashCooldown = new HashMap<>();
    private final Map<UUID, BossBar> reloadBars = new HashMap<>();

    private final Map<UUID, UUID> lastOpponent = new HashMap<>();
    private final Map<UUID, Integer> lastBestOf = new HashMap<>();

    private final Map<UUID, Set<UUID>> parties = new HashMap<>();
    private final Map<UUID, UUID> memberParty = new HashMap<>();
    private final Map<UUID, UUID> partyInvites = new HashMap<>();

    @Override
    public void onEnable() {
        gunKey = new NamespacedKey(this, "railgun");

        setupConfig();
        setupArenas();
        setupDatabase();

        Bukkit.getPluginManager().registerEvents(this, this);

        Objects.requireNonNull(getCommand("qduel")).setExecutor(this);
        Objects.requireNonNull(getCommand("qduel")).setTabCompleter(this);

        Objects.requireNonNull(getCommand("qarena")).setExecutor(this);
        Objects.requireNonNull(getCommand("qarena")).setTabCompleter(this);

        Objects.requireNonNull(getCommand("qparty")).setExecutor(this);
        Objects.requireNonNull(getCommand("qparty")).setTabCompleter(this);

        Bukkit.getScheduler().runTaskTimer(this, this::updateAllScoreboards, 20L, 10L);
        Bukkit.getScheduler().runTaskTimer(this, this::cleanupCaches, 12000L, 12000L);

        getLogger().info("QuakeDuel enabled.");
    }

    @Override
    public void onDisable() {
        for (BossBar bar : reloadBars.values()) {
            bar.removeAll();
        }
        reloadBars.clear();

        for (Duel duel : new HashSet<>(playerDuel.values())) {
            forceEndDuel(duel, null, false);
        }

        try {
            if (db != null && !db.isClosed()) db.close();
        } catch (SQLException ignored) {
        }
    }

    private void setupConfig() {
        getConfig().addDefault("railgun.cooldown-ms", 900);
        getConfig().addDefault("railgun.range", 70.0);
        getConfig().addDefault("railgun.damage", 20.0);
        getConfig().addDefault("railgun.one-shot", true);

        getConfig().addDefault("dash.cooldown-ms", 2500);
        getConfig().addDefault("dash.power", 1.55);
        getConfig().addDefault("dash.y", 0.35);

        getConfig().addDefault("duel.countdown", 3);
        getConfig().addDefault("duel.default-best-of", 3);
        getConfig().addDefault("duel.max-best-of", 9);
        getConfig().addDefault("duel.block-commands", true);
        getConfig().addDefault("duel.return-to-lobby", true);

        getConfig().addDefault("elo.default", 1000);
        getConfig().addDefault("elo.k-factor", 32);

        getConfig().addDefault("ranks.Bronze", 0);
        getConfig().addDefault("ranks.Silver", 1100);
        getConfig().addDefault("ranks.Gold", 1300);
        getConfig().addDefault("ranks.Diamond", 1500);
        getConfig().addDefault("ranks.Master", 1800);
        getConfig().addDefault("ranks.Grandmaster", 2100);

        getConfig().options().copyDefaults(true);
        saveConfig();
    }

    private void setupArenas() {
        arenasFile = new File(getDataFolder(), "arenas.yml");
        if (!arenasFile.exists()) {
            try {
                arenasFile.getParentFile().mkdirs();
                arenasFile.createNewFile();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }

        arenasCfg = YamlConfiguration.loadConfiguration(arenasFile);
        loadArenas();
    }

    private void loadArenas() {
        arenas.clear();

        ConfigurationSection section = arenasCfg.getConfigurationSection("arenas");
        if (section == null) return;

        for (String name : section.getKeys(false)) {
            Location s1 = readLoc("arenas." + name + ".spawn1");
            Location s2 = readLoc("arenas." + name + ".spawn2");
            Location lobby = readLoc("arenas." + name + ".lobby");

            Arena arena = new Arena(name, s1, s2, lobby);
            arenas.put(name.toLowerCase(Locale.ROOT), arena);
        }
    }

    private void saveArenas() {
        try {
            arenasCfg.save(arenasFile);
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void setupDatabase() {
        try {
            File dbFile = new File(getDataFolder(), "stats.db");

            synchronized (dbLock) {
                db = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());

                try (Statement st = db.createStatement()) {
                    st.executeUpdate("PRAGMA journal_mode=WAL;");
                    st.executeUpdate("PRAGMA busy_timeout=3000;");
                    st.executeUpdate("PRAGMA synchronous=NORMAL;");
                    st.executeUpdate("""
                            CREATE TABLE IF NOT EXISTS stats (
                              uuid TEXT PRIMARY KEY,
                              name TEXT,
                              wins INTEGER DEFAULT 0,
                              losses INTEGER DEFAULT 0,
                              kills INTEGER DEFAULT 0,
                              deaths INTEGER DEFAULT 0,
                              shots INTEGER DEFAULT 0,
                              hits INTEGER DEFAULT 0,
                              elo INTEGER DEFAULT 1000
                            );
                            """);
                }
            }

            dbOk = true;
        } catch (SQLException e) {
            db = null;
            dbOk = false;
            getLogger().severe("Не удалось подключиться к stats.db: " + e.getMessage());
            getLogger().warning("Статистика и ELO отключены, но дуэли продолжат работать.");
        }
    }

    private void ensureStats(Player p) {
        runAsync(() -> ensureStatsDb(p));
    }

    private void ensureStatsDb(Player p) {
        if (!dbOk) return;

        UUID uuid = p.getUniqueId();
        int defaultElo = getConfig().getInt("elo.default", 1000);

        synchronized (dbLock) {
            try (PreparedStatement ps = db.prepareStatement("""
                    INSERT OR IGNORE INTO stats(uuid,name,elo) VALUES(?,?,?)
                    """)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, p.getName());
                ps.setInt(3, defaultElo);
                ps.executeUpdate();

                try (PreparedStatement upd = db.prepareStatement("UPDATE stats SET name=? WHERE uuid=?")) {
                    upd.setString(1, p.getName());
                    upd.setString(2, uuid.toString());
                    upd.executeUpdate();
                }
            } catch (SQLException e) {
                e.printStackTrace();
            }
        }

        eloCache.put(uuid, getEloDb(uuid));
    }

                                                             
    private int getEloDb(UUID uuid) {
        if (!dbOk) return getConfig().getInt("elo.default", 1000);

        synchronized (dbLock) {
            try (PreparedStatement ps = db.prepareStatement("SELECT elo FROM stats WHERE uuid=?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt("elo");
                }
            } catch (SQLException e) {
                e.printStackTrace();
            }
        }
        return getConfig().getInt("elo.default", 1000);
    }

                                                                            
    private int getElo(UUID uuid) {
        return eloCache.getOrDefault(uuid, getConfig().getInt("elo.default", 1000));
    }

    private void addStat(UUID uuid, String field, int amount) {
        if (!STAT_FIELDS.contains(field)) return;

        runAsync(() -> {
            if (!dbOk) return;

            synchronized (dbLock) {
                try (PreparedStatement ps = db.prepareStatement("UPDATE stats SET " + field + " = " + field + " + ? WHERE uuid=?")) {
                    ps.setInt(1, amount);
                    ps.setString(2, uuid.toString());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    e.printStackTrace();
                }
            }
        });
    }

    private void setElo(UUID uuid, int elo) {
        
        eloCache.put(uuid, elo);

        runAsync(() -> {
            if (!dbOk) return;

            synchronized (dbLock) {
                try (PreparedStatement ps = db.prepareStatement("UPDATE stats SET elo=? WHERE uuid=?")) {
                    ps.setInt(1, elo);
                    ps.setString(2, uuid.toString());
                    ps.executeUpdate();
                } catch (SQLException e) {
                    e.printStackTrace();
                }
            }
        });
    }

    private String getRank(int elo) {
        String best = "Unranked";
        int bestValue = Integer.MIN_VALUE;

        ConfigurationSection ranks = getConfig().getConfigurationSection("ranks");
        if (ranks == null) return best;

        for (String rank : ranks.getKeys(false)) {
            int need = ranks.getInt(rank);
            if (elo >= need && need >= bestValue) {
                bestValue = need;
                best = rank;
            }
        }
        return best;
    }

    private void updateElo(Player winner, Player loser) {
        int k = getConfig().getInt("elo.k-factor", 32);

        int rw = getElo(winner.getUniqueId());
        int rl = getElo(loser.getUniqueId());

        double ew = 1.0 / (1.0 + Math.pow(10.0, (rl - rw) / 400.0));
        double el = 1.0 / (1.0 + Math.pow(10.0, (rw - rl) / 400.0));

        int nw = (int) Math.round(rw + k * (1 - ew));
        int nl = (int) Math.round(rl + k * (0 - el));

        setElo(winner.getUniqueId(), nw);
        setElo(loser.getUniqueId(), nl);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Only players.");
            return true;
        }

        ensureStats(p);

        String name = cmd.getName().toLowerCase(Locale.ROOT);

        if (name.equals("qduel")) return qduel(p, args);
        if (name.equals("qarena")) return qarena(p, args);
        if (name.equals("qparty")) return qparty(p, args);

        return true;
    }

    private boolean qduel(Player p, String[] args) {
        if (!p.hasPermission("quakeduel.use")) {
            p.sendMessage(color("&cНет прав: quakeduel.use"));
            return true;
        }

        if (args.length == 0) {
            p.sendMessage(color("&e/qduel invite <ник> [до_скольки_побед]"));
            p.sendMessage(color("&e/qduel accept"));
            p.sendMessage(color("&e/qduel deny"));
            p.sendMessage(color("&e/qduel rematch"));
            p.sendMessage(color("&e/qduel stats [ник]"));
            p.sendMessage(color("&e/qduel top"));
            if (p.hasPermission("quakeduel.admin")) {
                p.sendMessage(color("&c/qduel reload"));
                p.sendMessage(color("&c/qduel stop <ник>"));
            }
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "invite" -> {
                if (args.length < 2) {
                    p.sendMessage(color("&c/qduel invite <ник> [побед]"));
                    return true;
                }

                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null || target.equals(p)) {
                    p.sendMessage(color("&cИгрок не найден."));
                    return true;
                }

                if (playerDuel.containsKey(p.getUniqueId()) || playerDuel.containsKey(target.getUniqueId())) {
                    p.sendMessage(color("&cОдин из игроков уже в дуэли."));
                    return true;
                }

                int best = getConfig().getInt("duel.default-best-of", 3);
                if (args.length >= 3) {
                    try {
                        best = Integer.parseInt(args[2]);
                    } catch (NumberFormatException ignored) {
                    }
                }

                int max = getConfig().getInt("duel.max-best-of", 9);
                best = Math.max(1, Math.min(best, max));

                requests.put(target.getUniqueId(), new DuelRequest(p.getUniqueId(), best, System.currentTimeMillis() + 60000));

                p.sendMessage(color("&aЗапрос отправлен игроку &e" + target.getName()));
                target.sendMessage(color("&e" + p.getName() + " &aвызывает тебя на Quake-дуэль до &e" + best + " &aпобед."));
                target.sendMessage(color("&aПринять: &e/qduel accept &7| &c/qduel deny"));
                target.playSound(target.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
                return true;
            }

            case "accept" -> {
                DuelRequest req = requests.remove(p.getUniqueId());
                if (req == null || req.expire < System.currentTimeMillis()) {
                    p.sendMessage(color("&cНет активного запроса."));
                    return true;
                }

                Player challenger = Bukkit.getPlayer(req.from);
                if (challenger == null) {
                    p.sendMessage(color("&cИгрок вышел."));
                    return true;
                }

                startDuel(challenger, p, req.bestOf);
                return true;
            }

            case "deny" -> {
                requests.remove(p.getUniqueId());
                p.sendMessage(color("&cЗапрос отклонён."));
                return true;
            }

            case "rematch" -> {
                UUID oppId = lastOpponent.get(p.getUniqueId());
                if (oppId == null) {
                    p.sendMessage(color("&cНекого вызвать на реванш."));
                    return true;
                }

                Player opp = Bukkit.getPlayer(oppId);
                if (opp == null) {
                    p.sendMessage(color("&cПрошлый соперник не онлайн."));
                    return true;
                }

                int best = lastBestOf.getOrDefault(p.getUniqueId(), getConfig().getInt("duel.default-best-of", 3));
                requests.put(opp.getUniqueId(), new DuelRequest(p.getUniqueId(), best, System.currentTimeMillis() + 60000));

                p.sendMessage(color("&aЗапрос на реванш отправлен."));
                opp.sendMessage(color("&e" + p.getName() + " &aпредлагает реванш. &e/qduel accept"));
                return true;
            }

            case "stats" -> {
                Player target = p;
                if (args.length >= 2) {
                    Player online = Bukkit.getPlayerExact(args[1]);
                    if (online != null) target = online;
                }
                showStats(p, target);
                return true;
            }

            case "top" -> {
                showTop(p);
                return true;
            }

            case "reload" -> {
                if (!p.hasPermission("quakeduel.admin")) {
                    p.sendMessage(color("&cНет прав."));
                    return true;
                }
                reloadConfig();
                arenasCfg = YamlConfiguration.loadConfiguration(arenasFile);
                loadArenas();
                p.sendMessage(color("&aКонфиг и арены перезагружены."));
                return true;
            }

            case "stop" -> {
                if (!p.hasPermission("quakeduel.admin")) {
                    p.sendMessage(color("&cНет прав."));
                    return true;
                }

                if (args.length < 2) {
                    p.sendMessage(color("&c/qduel stop <ник>"));
                    return true;
                }

                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    p.sendMessage(color("&cИгрок не найден."));
                    return true;
                }

                Duel duel = playerDuel.get(target.getUniqueId());
                if (duel == null) {
                    p.sendMessage(color("&cИгрок не в дуэли."));
                    return true;
                }

                forceEndDuel(duel, null, true);
                p.sendMessage(color("&aДуэль остановлена."));
                return true;
            }
        }

        return true;
    }

    private boolean qarena(Player p, String[] args) {
        if (!p.hasPermission("quakeduel.admin")) {
            p.sendMessage(color("&cНет прав: quakeduel.admin"));
            return true;
        }

        if (args.length == 0) {
            p.sendMessage(color("&e/qarena create <name>"));
            p.sendMessage(color("&e/qarena setspawn1 <name>"));
            p.sendMessage(color("&e/qarena setspawn2 <name>"));
            p.sendMessage(color("&e/qarena setlobby <name>"));
            p.sendMessage(color("&e/qarena delete <name>"));
            p.sendMessage(color("&e/qarena list"));
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("list")) {
            p.sendMessage(color("&aАрены: &e" + String.join(", ", arenas.keySet())));
            return true;
        }

        if (args.length < 2) {
            p.sendMessage(color("&cУкажи название арены."));
            return true;
        }

        String name = args[1].toLowerCase(Locale.ROOT);
        String path = "arenas." + name;

        switch (sub) {
            case "create" -> {
                if (arenas.containsKey(name)) {
                    p.sendMessage(color("&cАрена уже существует."));
                    return true;
                }

                arenasCfg.set(path + ".spawn1", null);
                arenasCfg.set(path + ".spawn2", null);
                arenasCfg.set(path + ".lobby", null);
                saveArenas();

                arenas.put(name, new Arena(name, null, null, null));
                p.sendMessage(color("&aАрена создана: &e" + name));
            }

            case "setspawn1" -> {
                writeLoc(path + ".spawn1", p.getLocation());
                saveArenas();
                loadArenas();
                p.sendMessage(color("&aSpawn1 установлен."));
            }

            case "setspawn2" -> {
                writeLoc(path + ".spawn2", p.getLocation());
                saveArenas();
                loadArenas();
                p.sendMessage(color("&aSpawn2 установлен."));
            }

            case "setlobby" -> {
                writeLoc(path + ".lobby", p.getLocation());
                saveArenas();
                loadArenas();
                p.sendMessage(color("&aLobby установлен."));
            }

            case "delete" -> {
                arenasCfg.set(path, null);
                saveArenas();
                loadArenas();
                p.sendMessage(color("&cАрена удалена."));
            }

            default -> p.sendMessage(color("&cНеизвестная команда."));
        }

        return true;
    }

    private boolean qparty(Player p, String[] args) {
        if (!p.hasPermission("quakeduel.party")) {
            p.sendMessage(color("&cНет прав: quakeduel.party"));
            return true;
        }

        if (args.length == 0) {
            p.sendMessage(color("&e/qparty create"));
            p.sendMessage(color("&e/qparty invite <ник>"));
            p.sendMessage(color("&e/qparty accept"));
            p.sendMessage(color("&e/qparty leave"));
            p.sendMessage(color("&e/qparty list"));
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create" -> {
                if (memberParty.containsKey(p.getUniqueId())) {
                    p.sendMessage(color("&cТы уже в пати."));
                    return true;
                }

                Set<UUID> set = new HashSet<>();
                set.add(p.getUniqueId());
                parties.put(p.getUniqueId(), set);
                memberParty.put(p.getUniqueId(), p.getUniqueId());

                p.sendMessage(color("&aПати создана."));
            }

            case "invite" -> {
                UUID leader = memberParty.get(p.getUniqueId());
                if (leader == null || !leader.equals(p.getUniqueId())) {
                    p.sendMessage(color("&cТы не лидер пати."));
                    return true;
                }

                if (args.length < 2) {
                    p.sendMessage(color("&c/qparty invite <ник>"));
                    return true;
                }

                Player target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    p.sendMessage(color("&cИгрок не найден."));
                    return true;
                }

                partyInvites.put(target.getUniqueId(), p.getUniqueId());
                target.sendMessage(color("&e" + p.getName() + " &aпригласил тебя в пати. &e/qparty accept"));
                p.sendMessage(color("&aПриглашение отправлено."));
            }

            case "accept" -> {
                UUID leader = partyInvites.remove(p.getUniqueId());
                if (leader == null || !parties.containsKey(leader)) {
                    p.sendMessage(color("&cНет приглашения."));
                    return true;
                }

                parties.get(leader).add(p.getUniqueId());
                memberParty.put(p.getUniqueId(), leader);

                p.sendMessage(color("&aТы вступил в пати."));
                Player l = Bukkit.getPlayer(leader);
                if (l != null) l.sendMessage(color("&e" + p.getName() + " &aвступил в пати."));
            }

            case "leave" -> leaveParty(p);

            case "list" -> {
                UUID leader = memberParty.get(p.getUniqueId());
                if (leader == null) {
                    p.sendMessage(color("&cТы не в пати."));
                    return true;
                }

                Set<UUID> set = parties.get(leader);
                List<String> names = new ArrayList<>();
                for (UUID id : set) {
                    OfflinePlayer op = Bukkit.getOfflinePlayer(id);
                    names.add(op.getName() == null ? id.toString() : op.getName());
                }

                p.sendMessage(color("&aПати: &e" + String.join(", ", names)));
            }
        }

        return true;
    }

    private void leaveParty(Player p) {
        UUID leader = memberParty.remove(p.getUniqueId());
        if (leader == null) {
            p.sendMessage(color("&cТы не в пати."));
            return;
        }

        Set<UUID> set = parties.get(leader);
        if (set != null) set.remove(p.getUniqueId());

        if (leader.equals(p.getUniqueId()) || set == null || set.isEmpty()) {
            if (set != null) {
                for (UUID id : set) memberParty.remove(id);
            }
            parties.remove(leader);
            p.sendMessage(color("&cПати распущена."));
        } else {
            p.sendMessage(color("&aТы вышел из пати."));
        }
    }

    private void startDuel(Player a, Player b, int bestOf) {
        ensureStats(a);
        ensureStats(b);

        Arena arena = findFreeArena();
        if (arena == null) {
            a.sendMessage(color("&cНет свободных настроенных арен."));
            b.sendMessage(color("&cНет свободных настроенных арен."));
            return;
        }

        if (!arena.ready()) {
            a.sendMessage(color("&cАрена не настроена."));
            return;
        }

        arena.busy = true;

        Duel duel = new Duel(a.getUniqueId(), b.getUniqueId(), arena, bestOf);
        playerDuel.put(a.getUniqueId(), duel);
        playerDuel.put(b.getUniqueId(), duel);

        preparePlayer(a);
        preparePlayer(b);

        a.teleport(arena.spawn1);
        b.teleport(arena.spawn2);

        frozen.add(a.getUniqueId());
        frozen.add(b.getUniqueId());

        createScoreboard(a, duel);
        createScoreboard(b, duel);

        a.sendMessage(color("&aДуэль начинается против &e" + b.getName()));
        b.sendMessage(color("&aДуэль начинается против &e" + a.getName()));

        int seconds = getConfig().getInt("duel.countdown", 3);
        countdown(duel, seconds);
    }

    private void countdown(Duel duel, int seconds) {
        if (seconds <= 0) {
            Player a = Bukkit.getPlayer(duel.p1);
            Player b = Bukkit.getPlayer(duel.p2);

            if (a == null || b == null) {
                forceEndDuel(duel, null, false);
                return;
            }

            frozen.remove(a.getUniqueId());
            frozen.remove(b.getUniqueId());

            duel.started = true;

            a.sendTitle(color("&aGO!"), "", 0, 20, 5);
            b.sendTitle(color("&aGO!"), "", 0, 20, 5);

            a.playSound(a.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.4f);
            b.playSound(b.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.4f);
            return;
        }

        Player a = Bukkit.getPlayer(duel.p1);
        Player b = Bukkit.getPlayer(duel.p2);

        if (a == null || b == null) {
            forceEndDuel(duel, null, false);
            return;
        }

        a.sendTitle(color("&e" + seconds), color("&7Не двигайся"), 0, 25, 0);
        b.sendTitle(color("&e" + seconds), color("&7Не двигайся"), 0, 25, 0);

        a.playSound(a.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1f, 1f);
        b.playSound(b.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1f, 1f);

        Bukkit.getScheduler().runTaskLater(this, () -> countdown(duel, seconds - 1), 20L);
    }

    private void preparePlayer(Player p) {
        p.setGameMode(GameMode.ADVENTURE);
        p.setHealth(20);
        p.setFoodLevel(20);
        p.setSaturation(20);
        p.setFireTicks(0);
        p.setFallDistance(0);

        for (PotionEffect effect : p.getActivePotionEffects()) {
            p.removePotionEffect(effect.getType());
        }

        p.getInventory().clear();
        p.getInventory().setItem(0, createRailgun());
        p.updateInventory();
    }

    private Arena findFreeArena() {
        for (Arena arena : arenas.values()) {
            if (!arena.busy && arena.ready()) return arena;
        }
        return null;
    }

    private ItemStack createRailgun() {
        ItemStack item = new ItemStack(Material.BLAZE_ROD);
        ItemMeta meta = item.getItemMeta();

        meta.setDisplayName(color("&d&lRailgun"));
        meta.setCustomModelData(1);
        meta.getPersistentDataContainer().set(gunKey, PersistentDataType.BYTE, (byte) 1);

        item.setItemMeta(meta);
        return item;
    }

    private boolean isRailgun(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();
        return meta.getPersistentDataContainer().has(gunKey, PersistentDataType.BYTE);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        Player p = e.getPlayer();

        if (!isRailgun(e.getItem())) return;

        
        Duel duel = playerDuel.get(p.getUniqueId());
        if (duel == null || !duel.started) return;

        e.setCancelled(true);

        Action action = e.getAction();

        if (action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK) {
            shoot(p);
        }

        if (action == Action.LEFT_CLICK_AIR || action == Action.LEFT_CLICK_BLOCK) {
            dash(p);
        }
    }

                                                                         
    @EventHandler
    public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;

        Duel duel = playerDuel.get(p.getUniqueId());
        if (duel == null || !duel.started) return;

        ItemStack current = e.getCurrentItem();
        ItemStack cursor = e.getCursor();

        if (!isRailgun(current) && !isRailgun(cursor)) return;
        if (e.getClickedInventory() == null) return;

        boolean stash = (isRailgun(cursor) && e.getClickedInventory() != p.getInventory())
                || (isRailgun(current) && e.getClickedInventory() == p.getInventory() && e.isShiftClick());

        if (stash) {
            e.setCancelled(true);
        }
    }

    private void shoot(Player shooter) {
        long now = System.currentTimeMillis();
        long cd = getConfig().getLong("railgun.cooldown-ms", 900);
        long last = shotCooldown.getOrDefault(shooter.getUniqueId(), 0L);

        if (now - last < cd) {
            long left = cd - (now - last);
            shooter.sendActionBar(Component.text(color("&cПерезарядка: " + String.format(Locale.US, "%.1f", left / 1000.0) + "s")));
            return;
        }

        shotCooldown.put(shooter.getUniqueId(), now);
        addStat(shooter.getUniqueId(), "shots", 1);
        startReloadBar(shooter, cd);

        World world = shooter.getWorld();
        Location start = shooter.getEyeLocation();
        Vector dir = start.getDirection().normalize();
        double range = getConfig().getDouble("railgun.range", 70.0);

        RayTraceResult blockHit = world.rayTraceBlocks(start, dir, range, FluidCollisionMode.NEVER, true);
        double maxDistance = range;
        Location end = start.clone().add(dir.clone().multiply(range));

        if (blockHit != null) {
            end = blockHit.getHitPosition().toLocation(world);
            maxDistance = start.distance(end);
        }

        RayTraceResult entityHit = world.rayTraceEntities(
                start,
                dir,
                maxDistance,
                entity -> entity instanceof Player target
                        && !target.getUniqueId().equals(shooter.getUniqueId())
                        && playerDuel.containsKey(target.getUniqueId())
        );

        Player target = null;

        if (entityHit != null && entityHit.getHitEntity() instanceof Player hit) {
            target = hit;
            end = entityHit.getHitPosition().toLocation(world);
        }

        drawBeam(world, start, end);

        world.playSound(shooter.getLocation(), Sound.ENTITY_ENDER_DRAGON_SHOOT, 1f, 1.3f);

        if (target != null) {
            Duel d1 = playerDuel.get(shooter.getUniqueId());
            Duel d2 = playerDuel.get(target.getUniqueId());

            if (d1 != null && d1 == d2) {
                addStat(shooter.getUniqueId(), "hits", 1);

                shooter.sendActionBar(Component.text(color("&a&lHIT!")));
                shooter.playSound(shooter.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 2f);
                target.playSound(target.getLocation(), Sound.ENTITY_PLAYER_HURT, 1f, 0.7f);

                world.spawnParticle(Particle.CRIT, target.getLocation().add(0, 1.1, 0), 30, 0.25, 0.45, 0.25, 0.05);

                boolean oneShot = getConfig().getBoolean("railgun.one-shot", true);

                if (oneShot) {
                    roundWin(d1, shooter, target);
                } else {
                    double damage = getConfig().getDouble("railgun.damage", 20.0);
                    target.damage(damage, shooter);
                }
            }
        }
    }

    private void dash(Player p) {
        long now = System.currentTimeMillis();
        long cd = getConfig().getLong("dash.cooldown-ms", 2500);
        long last = dashCooldown.getOrDefault(p.getUniqueId(), 0L);

        if (now - last < cd) {
            long left = cd - (now - last);
            p.sendActionBar(Component.text(color("&cDash: " + String.format(Locale.US, "%.1f", left / 1000.0) + "s")));
            return;
        }

        dashCooldown.put(p.getUniqueId(), now);

        double power = getConfig().getDouble("dash.power", 1.55);
        double y = getConfig().getDouble("dash.y", 0.35);

        Vector v = p.getLocation().getDirection().normalize().multiply(power);
        v.setY(y);

        p.setVelocity(v);
        p.playSound(p.getLocation(), Sound.ENTITY_ENDERMAN_TELEPORT, 1f, 1.7f);
        p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation(), 25, 0.25, 0.1, 0.25, 0.03);
    }

    private void startReloadBar(Player p, long cd) {
        BossBar old = reloadBars.remove(p.getUniqueId());
        if (old != null) old.removeAll();

        BossBar bar = Bukkit.createBossBar(color("&dRailgun"), BarColor.PURPLE, BarStyle.SEGMENTED_10);
        bar.addPlayer(p);
        bar.setProgress(1.0);
        reloadBars.put(p.getUniqueId(), bar);

        long start = System.currentTimeMillis();

        Bukkit.getScheduler().runTaskTimer(this, task -> {
            if (!p.isOnline() || !reloadBars.containsKey(p.getUniqueId())) {
                bar.removeAll();
                task.cancel();
                return;
            }

            long passed = System.currentTimeMillis() - start;
            double progress = Math.max(0.0, 1.0 - ((double) passed / cd));
            bar.setProgress(progress);

            if (passed >= cd) {
                bar.setTitle(color("&aRailgun готов"));
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1.8f);

                Bukkit.getScheduler().runTaskLater(this, () -> {
                    bar.removeAll();
                    reloadBars.remove(p.getUniqueId());
                }, 10L);

                task.cancel();
            }
        }, 0L, 2L);
    }

    private void drawBeam(World world, Location from, Location to) {
        Vector v = to.toVector().subtract(from.toVector());
        double length = v.length();
        if (length <= 0.01) return;

        v.normalize();

        for (double d = 0; d <= length; d += 0.22) {
            Location loc = from.clone().add(v.clone().multiply(d));
            world.spawnParticle(Particle.END_ROD, loc, 1, 0, 0, 0, 0);
        }

        world.spawnParticle(Particle.ELECTRIC_SPARK, to, 12, 0.12, 0.12, 0.12, 0.02);
    }

    private void roundWin(Duel duel, Player winner, Player loser) {
        if (!duel.started) return;

        duel.started = false;

        addStat(winner.getUniqueId(), "kills", 1);
        addStat(loser.getUniqueId(), "deaths", 1);

        if (winner.getUniqueId().equals(duel.p1)) duel.score1++;
        else duel.score2++;

        winner.playSound(winner.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1.5f);
        loser.playSound(loser.getLocation(), Sound.ENTITY_WITHER_HURT, 0.8f, 0.8f);

        winner.sendTitle(color("&aРаунд выигран"), color("&e" + duel.score1 + " : " + duel.score2), 5, 30, 10);
        loser.sendTitle(color("&cРаунд проигран"), color("&e" + duel.score1 + " : " + duel.score2), 5, 30, 10);

        if (duel.score1 >= duel.bestOf || duel.score2 >= duel.bestOf) {
            forceEndDuel(duel, winner, true);
            return;
        }

        Bukkit.getScheduler().runTaskLater(this, () -> {
            Player a = Bukkit.getPlayer(duel.p1);
            Player b = Bukkit.getPlayer(duel.p2);

            if (a == null || b == null) {
                forceEndDuel(duel, null, false);
                return;
            }

            preparePlayer(a);
            preparePlayer(b);

            a.teleport(duel.arena.spawn1);
            b.teleport(duel.arena.spawn2);

            frozen.add(a.getUniqueId());
            frozen.add(b.getUniqueId());

            countdown(duel, getConfig().getInt("duel.countdown", 3));
        }, 40L);
    }

    private void forceEndDuel(Duel duel, Player winner, boolean sounds) {
        Player a = Bukkit.getPlayer(duel.p1);
        Player b = Bukkit.getPlayer(duel.p2);

        Player loser = null;
        if (winner != null) {
            loser = winner.getUniqueId().equals(duel.p1) ? b : a;
        }

        if (winner != null && loser != null) {
            addStat(winner.getUniqueId(), "wins", 1);
            addStat(loser.getUniqueId(), "losses", 1);
            updateElo(winner, loser);

            lastOpponent.put(winner.getUniqueId(), loser.getUniqueId());
            lastOpponent.put(loser.getUniqueId(), winner.getUniqueId());
            lastBestOf.put(winner.getUniqueId(), duel.bestOf);
            lastBestOf.put(loser.getUniqueId(), duel.bestOf);
        }

        for (UUID id : List.of(duel.p1, duel.p2)) {
            playerDuel.remove(id);
            frozen.remove(id);

            BossBar bar = reloadBars.remove(id);
            if (bar != null) bar.removeAll();

            Player p = Bukkit.getPlayer(id);
            if (p == null) continue;

            p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
            p.getInventory().clear();
            p.setHealth(20);
            p.setFoodLevel(20);
            p.setFireTicks(0);

            if (getConfig().getBoolean("duel.return-to-lobby", true) && duel.arena.lobby != null) {
                p.teleport(duel.arena.lobby);
            }
        }

        duel.arena.busy = false;

        if (winner != null && loser != null) {
            winner.sendTitle(color("&aПобеда!"), color("&7ELO: &e" + getElo(winner.getUniqueId()) + " &8(" + getRank(getElo(winner.getUniqueId())) + ")"), 10, 50, 20);
            loser.sendTitle(color("&cПоражение"), color("&7ELO: &e" + getElo(loser.getUniqueId()) + " &8(" + getRank(getElo(loser.getUniqueId())) + ")"), 10, 50, 20);

            if (sounds) {
                winner.playSound(winner.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1.2f);
                loser.playSound(loser.getLocation(), Sound.ENTITY_WITHER_DEATH, 0.4f, 1f);
            }

            winner.sendMessage(color("&aТы победил! Для реванша: &e/qduel rematch"));
            loser.sendMessage(color("&cТы проиграл. Для реванша: &e/qduel rematch"));
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        if (!frozen.contains(e.getPlayer().getUniqueId())) return;

        Location from = e.getFrom();
        Location to = e.getTo();
        if (to == null) return;

        if (from.getX() != to.getX()
                || from.getY() != to.getY()
                || from.getZ() != to.getZ()
                || from.getYaw() != to.getYaw()
                || from.getPitch() != to.getPitch()) {
            e.setTo(from);
        }
    }

    @EventHandler
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;

        Duel duel = playerDuel.get(p.getUniqueId());
        if (duel == null) return;

        if (e.getCause() == EntityDamageEvent.DamageCause.VOID) {
            e.setCancelled(true);

            if (duel.started) {
                UUID oppId = duel.opponent(p.getUniqueId());
                Player opp = Bukkit.getPlayer(oppId);
                if (opp != null) roundWin(duel, opp, p);
            } else {
                
                
                Location lane = p.getUniqueId().equals(duel.p1) ? duel.arena.spawn1 : duel.arena.spawn2;
                if (lane != null) {
                    p.teleport(lane);
                }
            }
            return;
        }

        e.setCancelled(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID uid = p.getUniqueId();

        Duel duel = playerDuel.get(uid);
        if (duel != null) {
            boolean started = duel.started;
            UUID oppId = duel.opponent(uid);
            Player opp = Bukkit.getPlayer(oppId);

            
            
            forceEndDuel(duel, started ? opp : null, true);
            if (!started && opp != null) {
                opp.sendMessage(color("&cТвой соперник вышел до начала дуэли — дуэль отменена."));
            }
        }

        
        shotCooldown.remove(uid);
        dashCooldown.remove(uid);
        requests.remove(uid);
        lastOpponent.remove(uid);
        lastBestOf.remove(uid);
        eloCache.remove(uid);

        BossBar bar = reloadBars.remove(uid);
        if (bar != null) bar.removeAll();

        leavePartySilently(uid);
    }

    private void leavePartySilently(UUID uuid) {
        UUID leader = memberParty.remove(uuid);
        if (leader == null) return;

        Set<UUID> set = parties.get(leader);
        if (set != null) set.remove(uuid);

        if (leader.equals(uuid) || set == null || set.isEmpty()) {
            if (set != null) {
                for (UUID id : set) memberParty.remove(id);
            }
            parties.remove(leader);
        }
    }

    @EventHandler
    public void onCommandBlock(PlayerCommandPreprocessEvent e) {
        if (!getConfig().getBoolean("duel.block-commands", true)) return;

        Player p = e.getPlayer();
        if (!playerDuel.containsKey(p.getUniqueId())) return;
        if (p.hasPermission("quakeduel.admin")) return;

        String msg = e.getMessage().toLowerCase(Locale.ROOT);

        if (msg.startsWith("/qduel stop")) return;

        e.setCancelled(true);
        p.sendMessage(color("&cВо время дуэли команды запрещены."));
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent e) {
        if (isRailgun(e.getItemDrop().getItemStack())) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        
        
        ensureStats(e.getPlayer());
    }

    private void createScoreboard(Player p, Duel duel) {
        Scoreboard board = Bukkit.getScoreboardManager().getNewScoreboard();
        Objective obj = board.registerNewObjective("quake", "dummy", color("&d&lQuake Duel"));
        obj.setDisplaySlot(DisplaySlot.SIDEBAR);
        p.setScoreboard(board);
        updateScoreboard(p, duel);
    }

    private void updateAllScoreboards() {
        for (Map.Entry<UUID, Duel> entry : playerDuel.entrySet()) {
            Player p = Bukkit.getPlayer(entry.getKey());
            if (p != null) updateScoreboard(p, entry.getValue());
        }
    }

    private void updateScoreboard(Player p, Duel duel) {
        Scoreboard board = p.getScoreboard();
        Objective obj = board.getObjective("quake");
        if (obj == null) return;

        for (String s : board.getEntries()) {
            board.resetScores(s);
        }

        Player a = Bukkit.getPlayer(duel.p1);
        Player b = Bukkit.getPlayer(duel.p2);

        String an = a == null ? "P1" : a.getName();
        String bn = b == null ? "P2" : b.getName();

        int elo = getElo(p.getUniqueId());

        int line = 10;
        obj.getScore(color("&7Арена: &e" + duel.arena.name)).setScore(line--);
        obj.getScore(color("&7Счёт: &a" + duel.score1 + " &7- &c" + duel.score2)).setScore(line--);
        obj.getScore(color("&7До побед: &e" + duel.bestOf)).setScore(line--);
        obj.getScore(color("&7Игрок 1: &a" + an)).setScore(line--);
        obj.getScore(color("&7Игрок 2: &c" + bn)).setScore(line--);
        obj.getScore(color("&7ELO: &e" + elo)).setScore(line--);
        obj.getScore(color("&7Ранг: &b" + getRank(elo))).setScore(line--);

        long cd = getConfig().getLong("railgun.cooldown-ms", 900);
        long last = shotCooldown.getOrDefault(p.getUniqueId(), 0L);
        long left = Math.max(0, cd - (System.currentTimeMillis() - last));

        obj.getScore(color("&7Railgun: " + (left <= 0 ? "&aГотов" : "&c" + String.format(Locale.US, "%.1fs", left / 1000.0)))).setScore(line);
    }

    private void showStats(Player viewer, Player target) {
        ensureStats(target);

        runAsync(() -> {
            List<String> lines = new ArrayList<>();

            synchronized (dbLock) {
                try (PreparedStatement ps = db.prepareStatement("SELECT * FROM stats WHERE uuid=?")) {
                    ps.setString(1, target.getUniqueId().toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            int elo = rs.getInt("elo");

                            lines.add("&d&m----------------------");
                            lines.add("&dСтатистика: &e" + target.getName());
                            lines.add("&7Победы: &a" + rs.getInt("wins"));
                            lines.add("&7Поражения: &c" + rs.getInt("losses"));
                            lines.add("&7Киллы: &a" + rs.getInt("kills"));
                            lines.add("&7Смерти: &c" + rs.getInt("deaths"));
                            lines.add("&7Выстрелы: &e" + rs.getInt("shots"));
                            lines.add("&7Попадания: &e" + rs.getInt("hits"));
                            lines.add("&7ELO: &e" + elo);
                            lines.add("&7Ранг: &b" + getRank(elo));
                            lines.add("&d&m----------------------");

                            eloCache.put(target.getUniqueId(), elo);
                        }
                    }
                } catch (SQLException ex) {
                    ex.printStackTrace();
                }
            }

            if (lines.isEmpty()) {
                lines.add("&cСтатистика не найдена.");
            }

            List<String> finalLines = lines;
            runSync(() -> {
                for (String line : finalLines) {
                    viewer.sendMessage(color(line));
                }
            });
        });
    }

    private void showTop(Player p) {
        p.sendMessage(color("&d&m------ &dTop ELO &d&m------"));

        runAsync(() -> {
            List<String> lines = new ArrayList<>();

            synchronized (dbLock) {
                try (PreparedStatement ps = db.prepareStatement("SELECT name,elo FROM stats ORDER BY elo DESC LIMIT 10")) {
                    try (ResultSet rs = ps.executeQuery()) {
                        int i = 1;
                        while (rs.next()) {
                            int elo = rs.getInt("elo");
                            lines.add("&e#" + i + " &f" + rs.getString("name") + " &7- &e" + elo + " &8(" + getRank(elo) + ")");
                            i++;
                        }
                    }
                } catch (SQLException ex) {
                    ex.printStackTrace();
                }
            }

            runSync(() -> {
                for (String line : lines) {
                    p.sendMessage(color(line));
                }
            });
        });
    }

    private void writeLoc(String path, Location loc) {
        arenasCfg.set(path + ".world", loc.getWorld().getName());
        arenasCfg.set(path + ".x", loc.getX());
        arenasCfg.set(path + ".y", loc.getY());
        arenasCfg.set(path + ".z", loc.getZ());
        arenasCfg.set(path + ".yaw", loc.getYaw());
        arenasCfg.set(path + ".pitch", loc.getPitch());
    }

    private Location readLoc(String path) {
        if (!arenasCfg.contains(path + ".world")) return null;

        World world = Bukkit.getWorld(arenasCfg.getString(path + ".world"));
        if (world == null) return null;

        return new Location(
                world,
                arenasCfg.getDouble(path + ".x"),
                arenasCfg.getDouble(path + ".y"),
                arenasCfg.getDouble(path + ".z"),
                (float) arenasCfg.getDouble(path + ".yaw"),
                (float) arenasCfg.getDouble(path + ".pitch")
        );
    }

    private void runAsync(Runnable r) {
        Bukkit.getScheduler().runTaskAsynchronously(this, r);
    }

    private void runSync(Runnable r) {
        Bukkit.getScheduler().runTask(this, r);
    }

                                                                                
    private void cleanupCaches() {
        long now = System.currentTimeMillis();

        shotCooldown.entrySet().removeIf(e ->
                !playerDuel.containsKey(e.getKey()) && now - e.getValue() > CACHE_CLEANUP_MS);
        dashCooldown.entrySet().removeIf(e ->
                !playerDuel.containsKey(e.getKey()) && now - e.getValue() > CACHE_CLEANUP_MS);
        requests.entrySet().removeIf(e -> e.getValue().expire < now);
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        String name = cmd.getName().toLowerCase(Locale.ROOT);

        if (args.length == 1) {
            if (name.equals("qduel")) return List.of("invite", "accept", "deny", "rematch", "stats", "top", "reload", "stop");
            if (name.equals("qarena")) return List.of("create", "setspawn1", "setspawn2", "setlobby", "delete", "list");
            if (name.equals("qparty")) return List.of("create", "invite", "accept", "leave", "list");
        }

        if (args.length == 2) {
            if (name.equals("qarena")) return new ArrayList<>(arenas.keySet());

            List<String> players = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                players.add(p.getName());
            }
            return players;
        }

        return Collections.emptyList();
    }

    static final class Arena {
        final String name;
        final Location spawn1;
        final Location spawn2;
        final Location lobby;
        boolean busy;

        Arena(String name, Location spawn1, Location spawn2, Location lobby) {
            this.name = name;
            this.spawn1 = spawn1;
            this.spawn2 = spawn2;
            this.lobby = lobby;
        }

        boolean ready() {
            return spawn1 != null && spawn2 != null;
        }
    }

    static final class Duel {
        final UUID p1;
        final UUID p2;
        final Arena arena;
        final int bestOf;

        int score1 = 0;
        int score2 = 0;
        boolean started = false;

        Duel(UUID p1, UUID p2, Arena arena, int bestOf) {
            this.p1 = p1;
            this.p2 = p2;
            this.arena = arena;
            this.bestOf = bestOf;
        }

        UUID opponent(UUID uuid) {
            return uuid.equals(p1) ? p2 : p1;
        }
    }

    static final class DuelRequest {
        final UUID from;
        final int bestOf;
        final long expire;

        DuelRequest(UUID from, int bestOf, long expire) {
            this.from = from;
            this.bestOf = bestOf;
            this.expire = expire;
        }
    }
}