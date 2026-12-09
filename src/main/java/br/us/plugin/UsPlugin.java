package br.us.plugin;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public class UsPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final List<String> DEFAULT_KITS = List.of("Usmp 1", "Usmp 2", "Secret Wars");
    private static final int MAX_KITS = 28;
    /** Delay between the end of a match and sending everybody to the spawn (5 seconds). */
    private static final long END_DELAY_TICKS = 100L;
    private static final String TEAM_BLUE = "us_blue";
    private static final String TEAM_RED = "us_red";

    // ------------------------------------------------------------------ match model

    private enum State { OPEN, RUNNING, ENDING }

    /** A public party (state OPEN) that becomes a match (RUNNING) when the host uses /us iniciar. */
    private static class Match {
        final UUID host;
        final String hostName;
        final String kit;
        State state = State.OPEN;
        final Set<UUID> members = new LinkedHashSet<>();
        final Set<UUID> blue = new HashSet<>();
        final Set<UUID> red = new HashSet<>();
        final Set<UUID> alive = new HashSet<>();
        final Set<UUID> spectators = new HashSet<>();
        String arenaKey;
        Location blueSpawn;
        Location redSpawn;

        Match(UUID host, String hostName, String kit) {
            this.host = host;
            this.hostName = hostName;
            this.kit = kit;
        }
    }

    /** Matches by host. */
    private final Map<UUID, Match> matchByHost = new HashMap<>();
    /** Party or match of each participant (host included). */
    private final Map<UUID, Match> matchOfPlayer = new HashMap<>();
    /** Match being watched by each spectator. */
    private final Map<UUID, Match> spectatorOf = new HashMap<>();
    private final Map<UUID, GameMode> previousGameMode = new HashMap<>();
    /** Players who were dead when their match ended: they go to the spawn when they respawn. */
    private final Set<UUID> sendToSpawnOnRespawn = new HashSet<>();
    /** Players who left in the middle of a match: they go to the spawn when they join again. */
    private final Set<UUID> sendToSpawnOnJoin = new HashSet<>();

    /** Kits created with /us createkit. */
    private File kitsFile;
    private YamlConfiguration kitsConfig;
    /** Arenas created with /ua (team 1 = blue and team 2 = red spawn points). */
    private File teamArenasFile;
    private YamlConfiguration teamArenasConfig;
    /** Inventories of the players while they are in a match (restored when it ends). */
    private File savedFile;
    private YamlConfiguration savedConfig;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        kitsFile = new File(getDataFolder(), "kits.yml");
        kitsConfig = YamlConfiguration.loadConfiguration(kitsFile);
        teamArenasFile = new File(getDataFolder(), "team-arenas.yml");
        teamArenasConfig = YamlConfiguration.loadConfiguration(teamArenasFile);
        savedFile = new File(getDataFolder(), "saved-inventories.yml");
        savedConfig = YamlConfiguration.loadConfiguration(savedFile);

        var usCommand = getCommand("us");
        if (usCommand != null) {
            usCommand.setExecutor(this);
            usCommand.setTabCompleter(this);
        }
        var uaCommand = getCommand("ua");
        if (uaCommand != null) {
            uaCommand.setExecutor(this);
            uaCommand.setTabCompleter(this);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        clearTeams();
        getLogger().info("UsPlugin enabled.");
    }

    @Override
    public void onDisable() {
        // Give everybody their inventory and game mode back before the server stops or reloads.
        Set<UUID> everyone = new HashSet<>(matchOfPlayer.keySet());
        everyone.addAll(spectatorOf.keySet());
        for (UUID id : everyone) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) restorePlayer(player);
        }
        clearTeams();
    }

    // ------------------------------------------------------------------ helpers

    private static Component text(String message, NamedTextColor color) {
        return Component.text(message, color);
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT).replace(" ", "");
    }

    /** All kits: the 3 default ones plus the ones created with /us createkit. */
    private List<String> allKits() {
        Map<String, String> map = new LinkedHashMap<>();
        for (String kit : DEFAULT_KITS) map.put(key(kit), kit);
        ConfigurationSection section = kitsConfig.getConfigurationSection("kits");
        if (section != null) {
            for (String k : section.getKeys(false)) {
                String name = section.getString(k + ".name", k);
                map.putIfAbsent(key(name), name);
            }
        }
        return new ArrayList<>(map.values());
    }

    private String findKit(String input) {
        String k = key(input);
        for (String kit : allKits()) {
            if (key(kit).equals(k)) return kit;
        }
        return null;
    }

    private ItemStack makeItem(Material material, String name, NamedTextColor color, String... lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(name, color).decoration(TextDecoration.ITALIC, false));
        if (lore.length > 0) {
            List<Component> lines = new ArrayList<>();
            for (String line : lore) {
                lines.add(Component.text(line, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false));
            }
            meta.lore(lines);
        }
        stack.setItemMeta(meta);
        return stack;
    }

    private Material kitIcon(String kit) {
        String saved = kitsConfig.getString("kits." + key(kit) + ".icon");
        if (saved != null) {
            Material material = Material.matchMaterial(saved);
            if (material != null && !material.isAir()) return material;
        }
        return switch (key(kit)) {
            case "usmp1" -> Material.IRON_SWORD;
            case "usmp2" -> Material.DIAMOND_SWORD;
            case "secretwars" -> Material.GOLDEN_APPLE;
            default -> Material.CHEST;
        };
    }

    private boolean saveKits() {
        try {
            kitsConfig.save(kitsFile);
            return true;
        } catch (IOException e) {
            getLogger().severe("Could not save kits.yml: " + e.getMessage());
            return false;
        }
    }

    private boolean saveTeamArenas() {
        try {
            teamArenasConfig.save(teamArenasFile);
            return true;
        } catch (IOException e) {
            getLogger().severe("Could not save team-arenas.yml: " + e.getMessage());
            return false;
        }
    }

    private void saveSavedInventories() {
        try {
            savedConfig.save(savedFile);
        } catch (IOException e) {
            getLogger().severe("Could not save saved-inventories.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ kit menu

    private static class MenuHolder implements InventoryHolder {
        final List<String> kits;
        Inventory inventory;

        MenuHolder(List<String> kits) {
            this.kits = kits;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private static int menuRows(int totalKits) {
        int innerRows = (int) Math.ceil(totalKits / 7.0);
        return Math.max(3, Math.min(6, innerRows + 2));
    }

    private static List<Integer> kitSlots(int rows) {
        List<Integer> slots = new ArrayList<>();
        for (int row = 1; row < rows - 1; row++) {
            for (int col = 1; col <= 7; col++) slots.add(row * 9 + col);
        }
        return slots;
    }

    private void openKitMenu(Player player) {
        List<String> kits = allKits();
        int rows = menuRows(kits.size());
        MenuHolder holder = new MenuHolder(kits);
        Inventory inventory = Bukkit.createInventory(holder, rows * 9,
                Component.text("Escolha o kit da party", NamedTextColor.DARK_GREEN));
        holder.inventory = inventory;

        ItemStack glass = makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", NamedTextColor.GRAY);
        for (int i = 0; i < rows * 9; i++) inventory.setItem(i, glass);

        List<Integer> slots = kitSlots(rows);
        for (int i = 0; i < kits.size() && i < slots.size(); i++) {
            String kit = kits.get(i);
            inventory.setItem(slots.get(i), makeItem(kitIcon(kit), kit, NamedTextColor.GOLD,
                    "Clique para abrir uma party com este kit."));
        }
        player.openInventory(inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof MenuHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (event.getClickedInventory() == null
                || event.getClickedInventory() != event.getView().getTopInventory()) return;

        List<Integer> slots = kitSlots(menuRows(holder.kits.size()));
        int index = slots.indexOf(event.getRawSlot());
        if (index >= 0 && index < holder.kits.size()) {
            player.playSound(player.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1f);
            player.closeInventory();
            openParty(player, holder.kits.get(index));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof MenuHolder) event.setCancelled(true);
    }

    // ------------------------------------------------------------------ team colors (scoreboard)

    private Team teamFor(boolean blue) {
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        String name = blue ? TEAM_BLUE : TEAM_RED;
        Team team = board.getTeam(name);
        if (team == null) team = board.registerNewTeam(name);
        team.color(blue ? NamedTextColor.BLUE : NamedTextColor.RED);
        team.setAllowFriendlyFire(false);
        return team;
    }

    private void removeFromTeams(Player player) {
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        for (String name : List.of(TEAM_BLUE, TEAM_RED)) {
            Team team = board.getTeam(name);
            if (team != null) team.removeEntry(player.getName());
        }
    }

    private void clearTeams() {
        if (Bukkit.getScoreboardManager() == null) return;
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        for (String name : List.of(TEAM_BLUE, TEAM_RED)) {
            Team team = board.getTeam(name);
            if (team == null) continue;
            for (String entry : new ArrayList<>(team.getEntries())) team.removeEntry(entry);
        }
    }

    // ------------------------------------------------------------------ inventory stash

    private void wipeInventory(Player player) {
        PlayerInventory inventory = player.getInventory();
        inventory.clear();
        inventory.setArmorContents(new ItemStack[4]);
        inventory.setItemInOffHand(new ItemStack(Material.AIR));
    }

    /** Saves the player's inventory to disk and empties it, so the kit can be given. */
    private void stashInventory(Player player) {
        String base = "saved." + player.getUniqueId();
        if (!savedConfig.isConfigurationSection(base)) {
            ItemStack[] contents = player.getInventory().getContents();
            for (int slot = 0; slot < contents.length; slot++) {
                ItemStack item = contents[slot];
                if (item == null || item.getType().isAir()) continue;
                savedConfig.set(base + "." + slot, item);
            }
            saveSavedInventories();
        }
        wipeInventory(player);
    }

    /** Gives back the inventory saved by stashInventory (does nothing if there is none). */
    private void restoreInventory(Player player) {
        String base = "saved." + player.getUniqueId();
        ConfigurationSection section = savedConfig.getConfigurationSection(base);
        if (section == null) return;
        wipeInventory(player);
        PlayerInventory inventory = player.getInventory();
        for (String slotKey : section.getKeys(false)) {
            int slot;
            try {
                slot = Integer.parseInt(slotKey);
            } catch (NumberFormatException ex) {
                continue;
            }
            ItemStack item = section.getItemStack(slotKey);
            if (item != null && slot >= 0 && slot <= 40) inventory.setItem(slot, item);
        }
        savedConfig.set(base, null);
        saveSavedInventories();
    }

    /** Inventory, game mode and team color back to normal. */
    private void restorePlayer(Player player) {
        removeFromTeams(player);
        restoreInventory(player);
        GameMode before = previousGameMode.remove(player.getUniqueId());
        if (before != null) player.setGameMode(before);
    }

    // ------------------------------------------------------------------ kits

    private void giveItem(Player player, ItemStack item) {
        player.getInventory().addItem(item).values()
                .forEach(leftover -> player.getWorld().dropItemNaturally(player.getLocation(), leftover));
    }

    private void giveKit(Player player, String kit) {
        ConfigurationSection saved = kitsConfig.getConfigurationSection("kits." + key(kit) + ".items");
        if (saved != null) {
            giveSavedKit(player, saved);
            return;
        }

        PlayerInventory inventory = player.getInventory();
        List<ItemStack> items = new ArrayList<>();
        switch (key(kit)) {
            case "usmp1" -> {
                items.add(new ItemStack(Material.IRON_SWORD));
                items.add(new ItemStack(Material.BOW));
                items.add(new ItemStack(Material.ARROW, 32));
                items.add(new ItemStack(Material.COOKED_BEEF, 16));
                inventory.setHelmet(new ItemStack(Material.IRON_HELMET));
                inventory.setChestplate(new ItemStack(Material.IRON_CHESTPLATE));
                inventory.setLeggings(new ItemStack(Material.IRON_LEGGINGS));
                inventory.setBoots(new ItemStack(Material.IRON_BOOTS));
            }
            case "usmp2" -> {
                items.add(new ItemStack(Material.DIAMOND_SWORD));
                items.add(new ItemStack(Material.GOLDEN_APPLE, 4));
                items.add(new ItemStack(Material.COOKED_BEEF, 16));
                inventory.setHelmet(new ItemStack(Material.DIAMOND_HELMET));
                inventory.setChestplate(new ItemStack(Material.DIAMOND_CHESTPLATE));
                inventory.setLeggings(new ItemStack(Material.DIAMOND_LEGGINGS));
                inventory.setBoots(new ItemStack(Material.DIAMOND_BOOTS));
            }
            default -> { // Secret Wars
                items.add(new ItemStack(Material.STONE_SWORD));
                items.add(new ItemStack(Material.STONE_PICKAXE));
                items.add(new ItemStack(Material.OAK_PLANKS, 32));
                items.add(new ItemStack(Material.COOKED_BEEF, 16));
                inventory.setChestplate(new ItemStack(Material.CHAINMAIL_CHESTPLATE));
            }
        }
        for (ItemStack item : items) giveItem(player, item);
    }

    /** Gives a kit saved with /us createkit, keeping the original slot of each item. */
    private void giveSavedKit(Player player, ConfigurationSection items) {
        PlayerInventory inventory = player.getInventory();
        for (String slotKey : items.getKeys(false)) {
            int slot;
            try {
                slot = Integer.parseInt(slotKey);
            } catch (NumberFormatException ex) {
                continue;
            }
            ItemStack item = items.getItemStack(slotKey);
            if (item == null || item.getType().isAir()) continue;

            boolean validSlot = slot >= 0 && slot <= 40;
            ItemStack current = validSlot ? inventory.getItem(slot) : null;
            if (validSlot && (current == null || current.getType().isAir())) {
                inventory.setItem(slot, item.clone());
            } else {
                giveItem(player, item.clone());
            }
        }
    }

    private void createKit(Player player, String typedName) {
        ItemStack[] contents = player.getInventory().getContents();
        boolean empty = true;
        for (ItemStack item : contents) {
            if (item != null && !item.getType().isAir()) {
                empty = false;
                break;
            }
        }
        if (empty) {
            player.sendMessage(text("Seu inventário está vazio. Coloque os itens do kit nele e tente de novo.",
                    NamedTextColor.RED));
            return;
        }

        String existing = findKit(typedName);
        String name = existing != null ? existing : typedName;
        if (existing == null && allKits().size() >= MAX_KITS) {
            player.sendMessage(text("Limite de " + MAX_KITS + " kits atingido.", NamedTextColor.RED));
            return;
        }

        String base = "kits." + key(name);
        kitsConfig.set(base, null);
        kitsConfig.set(base + ".name", name);
        Material icon = null;
        for (int slot = 0; slot < contents.length; slot++) {
            ItemStack item = contents[slot];
            if (item == null || item.getType().isAir()) continue;
            kitsConfig.set(base + ".items." + slot, item);
            if (icon == null && slot < 36) icon = item.getType();
        }
        kitsConfig.set(base + ".icon", (icon != null ? icon : Material.CHEST).name());

        if (!saveKits()) {
            player.sendMessage(text("Erro ao salvar o kit. Veja o console do servidor.", NamedTextColor.RED));
            return;
        }
        if (existing != null) {
            player.sendMessage(text("O kit " + name + " foi atualizado com o seu inventário atual.",
                    NamedTextColor.GREEN));
        } else {
            player.sendMessage(text("Kit " + name + " criado com o seu inventário atual.", NamedTextColor.GREEN));
        }
    }

    // ------------------------------------------------------------------ arenas

    /** Arenas created with /ua that have both team positions set. */
    private List<String> readyArenas() {
        List<String> ready = new ArrayList<>();
        ConfigurationSection section = teamArenasConfig.getConfigurationSection("arenas");
        if (section == null) return ready;
        for (String k : section.getKeys(false)) {
            Location a = section.getLocation(k + ".team1");
            Location b = section.getLocation(k + ".team2");
            if (a != null && a.getWorld() != null && b != null && b.getWorld() != null) ready.add(k);
        }
        return ready;
    }

    private List<String> freeArenas() {
        List<String> free = readyArenas();
        for (Match m : matchByHost.values()) {
            if (m.state != State.OPEN && m.arenaKey != null) free.remove(m.arenaKey);
        }
        return free;
    }

    private String arenaName(Match m) {
        return teamArenasConfig.getString("arenas." + m.arenaKey + ".name", m.arenaKey);
    }

    // ------------------------------------------------------------------ party and match flow

    private boolean isBusy(Player player) {
        UUID id = player.getUniqueId();
        return matchOfPlayer.containsKey(id) || spectatorOf.containsKey(id);
    }

    private void sendBusy(Player player) {
        if (spectatorOf.containsKey(player.getUniqueId())) {
            player.sendMessage(text("Você está espectando uma partida. Use /us sair antes.", NamedTextColor.RED));
        } else {
            player.sendMessage(text("Você já está em uma party ou partida. Use /us sair para sair dela.",
                    NamedTextColor.RED));
        }
    }

    private void broadcastToMatch(Match match, Component message) {
        Set<UUID> everyone = new LinkedHashSet<>(match.members);
        everyone.addAll(match.spectators);
        for (UUID id : everyone) {
            Player player = Bukkit.getPlayer(id);
            if (player != null) player.sendMessage(message);
        }
    }

    /** Called when the host picks a kit in the /us abrir menu. */
    private void openParty(Player host, String kit) {
        if (isBusy(host)) {
            sendBusy(host);
            return;
        }
        if (readyArenas().isEmpty()) {
            host.sendMessage(text("Nenhuma arena está pronta. Peça a um administrador para criar uma com /ua.",
                    NamedTextColor.RED));
            return;
        }

        UUID id = host.getUniqueId();
        Match match = new Match(id, host.getName(), kit);
        match.members.add(id);
        matchByHost.put(id, match);
        matchOfPlayer.put(id, match);

        Component join = Component.text(" [CLIQUE AQUI PARA ENTRAR]", NamedTextColor.GREEN, TextDecoration.BOLD)
                .clickEvent(ClickEvent.runCommand("/us entrar " + host.getName()))
                .hoverEvent(HoverEvent.showText(
                        Component.text("Entrar na party de " + host.getName(), NamedTextColor.GRAY)));
        Component announcement = Component.text(host.getName(), NamedTextColor.GOLD)
                .append(Component.text(" abriu uma party com o kit ", NamedTextColor.YELLOW))
                .append(Component.text(kit, NamedTextColor.GOLD))
                .append(Component.text("!", NamedTextColor.YELLOW))
                .append(join);
        Bukkit.getServer().broadcast(announcement);
        Bukkit.getServer().broadcast(text("Ou digite /us entrar " + host.getName(), NamedTextColor.GRAY));

        host.sendMessage(text("Party aberta com o kit " + kit + ". Quando os jogadores entrarem, "
                + "use /us iniciar. Para cancelar, use /us sair.", NamedTextColor.GREEN));
    }

    private void joinParty(Player player, String[] args) {
        if (isBusy(player)) {
            sendBusy(player);
            return;
        }
        List<Match> open = new ArrayList<>();
        for (Match m : matchByHost.values()) {
            if (m.state == State.OPEN) open.add(m);
        }
        if (open.isEmpty()) {
            player.sendMessage(text("Nenhuma party aberta no momento. Use /us abrir para abrir uma.",
                    NamedTextColor.RED));
            return;
        }

        Match target = null;
        if (args.length >= 2) {
            for (Match m : open) {
                if (m.hostName.equalsIgnoreCase(args[1])) target = m;
            }
            if (target == null) {
                player.sendMessage(text("Não encontrei uma party aberta de " + args[1] + ".", NamedTextColor.RED));
                return;
            }
        } else if (open.size() == 1) {
            target = open.get(0);
        } else {
            List<String> names = new ArrayList<>();
            for (Match m : open) names.add(m.hostName);
            player.sendMessage(text("Há mais de uma party aberta. Use /us entrar <jogador>. Parties: "
                    + String.join(", ", names), NamedTextColor.YELLOW));
            return;
        }

        UUID id = player.getUniqueId();
        target.members.add(id);
        matchOfPlayer.put(id, target);
        broadcastToMatch(target, text(player.getName() + " entrou na party (" + target.members.size()
                + " jogadores).", NamedTextColor.YELLOW));
        player.sendMessage(text("Você entrou na party de " + target.hostName + " (kit " + target.kit
                + "). Aguarde o dono usar /us iniciar.", NamedTextColor.GREEN));
    }

    /** Leaves an OPEN party. If the host leaves, the party is closed. */
    private void leaveParty(Player player, Match match) {
        UUID id = player.getUniqueId();
        if (match.host.equals(id)) {
            broadcastToMatch(match, text("A party de " + match.hostName + " foi fechada.", NamedTextColor.YELLOW));
            for (UUID member : new ArrayList<>(match.members)) matchOfPlayer.remove(member, match);
            match.members.clear();
            matchByHost.remove(match.host);
        } else {
            match.members.remove(id);
            matchOfPlayer.remove(id, match);
            broadcastToMatch(match, text(player.getName() + " saiu da party.", NamedTextColor.YELLOW));
        }
    }

    private void removeFromMatch(Match match, UUID id) {
        match.members.remove(id);
        match.blue.remove(id);
        match.red.remove(id);
        match.alive.remove(id);
        matchOfPlayer.remove(id, match);
    }

    /** /us iniciar: teleports everybody in the party to a free arena and splits them in blue and red. */
    private void startCommand(Player player) {
        Match match = matchByHost.get(player.getUniqueId());
        if (match == null) {
            player.sendMessage(text("Você não tem uma party aberta. Use /us abrir.", NamedTextColor.RED));
            return;
        }
        if (match.state != State.OPEN) {
            player.sendMessage(text("A partida já começou.", NamedTextColor.RED));
            return;
        }
        if (match.members.size() < 2) {
            player.sendMessage(text("É preciso ter pelo menos 2 jogadores na party para iniciar.",
                    NamedTextColor.RED));
            return;
        }
        List<String> free = freeArenas();
        if (free.isEmpty()) {
            player.sendMessage(text("Todas as arenas estão em uso no momento. Tente de novo daqui a pouco.",
                    NamedTextColor.RED));
            return;
        }
        startMatch(match, free.get(ThreadLocalRandom.current().nextInt(free.size())));
    }

    private void startMatch(Match match, String arenaKey) {
        match.state = State.RUNNING;
        match.arenaKey = arenaKey;
        match.blueSpawn = teamArenasConfig.getLocation("arenas." + arenaKey + ".team1");
        match.redSpawn = teamArenasConfig.getLocation("arenas." + arenaKey + ".team2");
        String arena = arenaName(match);

        List<UUID> order = new ArrayList<>(match.members);
        Collections.shuffle(order);
        for (int i = 0; i < order.size(); i++) {
            UUID id = order.get(i);
            Player player = Bukkit.getPlayer(id);
            if (player == null) continue;

            boolean blue = i % 2 == 0;
            (blue ? match.blue : match.red).add(id);
            match.alive.add(id);

            previousGameMode.putIfAbsent(id, player.getGameMode());
            stashInventory(player);
            player.setGameMode(GameMode.SURVIVAL);
            player.setFoodLevel(20);
            giveKit(player, match.kit);
            teamFor(blue).addEntry(player.getName());
            player.teleport(blue ? match.blueSpawn : match.redSpawn);
            player.playSound(player.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
            player.sendMessage(text("A partida começou na arena " + arena + "! Você está no time ",
                    NamedTextColor.GREEN)
                    .append(Component.text(blue ? "AZUL" : "VERMELHO",
                            blue ? NamedTextColor.BLUE : NamedTextColor.RED, TextDecoration.BOLD))
                    .append(text(". Elimine o outro time!", NamedTextColor.GREEN)));
        }
        checkWin(match);
    }

    /** Ends the match when one of the teams has no player alive. */
    private void checkWin(Match match) {
        if (match.state != State.RUNNING) return;
        boolean blueAlive = match.alive.stream().anyMatch(match.blue::contains);
        boolean redAlive = match.alive.stream().anyMatch(match.red::contains);
        if (blueAlive && redAlive) return;

        Component result;
        if (!blueAlive && !redAlive) {
            result = text("Empate! Ninguém sobrou na partida.", NamedTextColor.YELLOW);
        } else if (blueAlive) {
            result = Component.text("O time ", NamedTextColor.GOLD)
                    .append(Component.text("AZUL", NamedTextColor.BLUE, TextDecoration.BOLD))
                    .append(Component.text(" venceu a partida!", NamedTextColor.GOLD));
        } else {
            result = Component.text("O time ", NamedTextColor.GOLD)
                    .append(Component.text("VERMELHO", NamedTextColor.RED, TextDecoration.BOLD))
                    .append(Component.text(" venceu a partida!", NamedTextColor.GOLD));
        }

        match.state = State.ENDING;
        broadcastToMatch(match, result);
        broadcastToMatch(match, text("Todos voltarão para o spawn em instantes...", NamedTextColor.GRAY));
        Bukkit.getScheduler().runTaskLater(this, () -> finishMatch(match), END_DELAY_TICKS);
    }

    /** Sends everybody (players and spectators) back to the spawn and cleans up the match. */
    private void finishMatch(Match match) {
        Set<UUID> everyone = new LinkedHashSet<>(match.members);
        everyone.addAll(match.spectators);
        for (UUID id : everyone) {
            matchOfPlayer.remove(id, match);
            spectatorOf.remove(id, match);
            Player player = Bukkit.getPlayer(id);
            if (player == null) continue;
            if (player.isDead()) {
                removeFromTeams(player);
                sendToSpawnOnRespawn.add(id);
            } else {
                restorePlayer(player);
                goToSpawn(player);
            }
        }
        matchByHost.remove(match.host);
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        UUID id = player.getUniqueId();
        Match match = matchOfPlayer.get(id);
        if (match == null || match.state != State.RUNNING || !match.alive.contains(id)) return;

        // Items are given back from the saved inventory when the match ends.
        event.getDrops().clear();
        event.setDroppedExp(0);
        match.alive.remove(id);
        checkWin(match);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();

        if (sendToSpawnOnRespawn.remove(id)) {
            Bukkit.getScheduler().runTask(this, () -> {
                restorePlayer(player);
                goToSpawn(player);
            });
            return;
        }

        Match match = matchOfPlayer.get(id);
        if (match != null && match.state != State.OPEN && !match.alive.contains(id)) {
            event.setRespawnLocation(match.blue.contains(id) ? match.blueSpawn : match.redSpawn);
            Bukkit.getScheduler().runTask(this, () -> player.setGameMode(GameMode.SPECTATOR));
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        // Recovers the items of a player whose match was interrupted (for example by a server crash).
        if (!matchOfPlayer.containsKey(id)) restoreInventory(player);
        if (sendToSpawnOnJoin.remove(id)) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (player.isOnline()) goToSpawn(player);
            }, 20L);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        sendToSpawnOnRespawn.remove(id);

        Match watching = spectatorOf.remove(id);
        if (watching != null) {
            watching.spectators.remove(id);
            restorePlayer(player);
            sendToSpawnOnJoin.add(id);
            return;
        }

        Match match = matchOfPlayer.get(id);
        if (match == null) return;
        if (match.state == State.OPEN) {
            leaveParty(player, match);
            return;
        }

        boolean running = match.state == State.RUNNING;
        removeFromMatch(match, id);
        restorePlayer(player);
        sendToSpawnOnJoin.add(id);
        if (running) {
            broadcastToMatch(match, text(player.getName() + " saiu da partida.", NamedTextColor.YELLOW));
            checkWin(match);
        }
    }

    /** /us sair: leaves the party, the match or the spectator mode, and goes to the spawn. */
    private void leaveCommand(Player player) {
        UUID id = player.getUniqueId();

        Match watching = spectatorOf.remove(id);
        if (watching != null) {
            watching.spectators.remove(id);
            restorePlayer(player);
            goToSpawn(player);
            return;
        }

        Match match = matchOfPlayer.get(id);
        if (match == null) {
            goToSpawn(player);
            return;
        }
        if (match.state == State.OPEN) {
            boolean host = match.host.equals(id);
            leaveParty(player, match);
            if (!host) player.sendMessage(text("Você saiu da party.", NamedTextColor.YELLOW));
            return;
        }

        boolean running = match.state == State.RUNNING;
        removeFromMatch(match, id);
        restorePlayer(player);
        goToSpawn(player);
        if (running) {
            broadcastToMatch(match, text(player.getName() + " saiu da partida.", NamedTextColor.YELLOW));
            checkWin(match);
        }
    }

    /** /us espectar: teleports the player to a running match in spectator mode. */
    private void spectate(Player player, String[] args) {
        UUID id = player.getUniqueId();

        if (args.length >= 2 && args[1].equalsIgnoreCase("sair")) {
            if (!spectatorOf.containsKey(id)) {
                player.sendMessage(text("Você não está espectando nenhuma partida.", NamedTextColor.RED));
                return;
            }
            leaveCommand(player);
            return;
        }
        if (isBusy(player)) {
            sendBusy(player);
            return;
        }

        List<Match> running = new ArrayList<>();
        for (Match m : matchByHost.values()) {
            if (m.state == State.RUNNING) running.add(m);
        }
        if (running.isEmpty()) {
            player.sendMessage(text("Nenhuma partida em andamento no momento.", NamedTextColor.RED));
            return;
        }

        Match target = null;
        if (args.length >= 2) {
            String typed = args[1];
            for (Match m : running) {
                if (m.hostName.equalsIgnoreCase(typed) || arenaName(m).equalsIgnoreCase(typed)) {
                    target = m;
                    continue;
                }
                for (UUID memberId : m.members) {
                    Player member = Bukkit.getPlayer(memberId);
                    if (member != null && member.getName().equalsIgnoreCase(typed)) target = m;
                }
            }
            if (target == null) {
                player.sendMessage(text("Partida não encontrada. Use /us espectar <jogador> ou o nome da arena.",
                        NamedTextColor.RED));
                return;
            }
        } else if (running.size() == 1) {
            target = running.get(0);
        } else {
            List<String> names = new ArrayList<>();
            for (Match m : running) names.add(m.hostName + " (" + arenaName(m) + ")");
            player.sendMessage(text("Há mais de uma partida em andamento. Use /us espectar <jogador>. Partidas: "
                    + String.join(", ", names), NamedTextColor.YELLOW));
            return;
        }

        previousGameMode.putIfAbsent(id, player.getGameMode());
        spectatorOf.put(id, target);
        target.spectators.add(id);
        player.setGameMode(GameMode.SPECTATOR);
        player.teleport(target.blueSpawn);
        player.sendMessage(text("Você está espectando a partida de " + target.hostName + " na arena "
                + arenaName(target) + ". Use /us sair para voltar.", NamedTextColor.AQUA));
    }

    /** Sends the player to the EssentialsX spawn, or to the world spawn if EssentialsX Spawn is not available. */
    private void goToSpawn(Player player) {
        boolean essentials = getConfig().getBoolean("use-essentials-spawn", true)
                && Bukkit.getPluginManager().isPluginEnabled("EssentialsSpawn");
        if (essentials) {
            player.performCommand("spawn");
        } else {
            player.teleport(player.getWorld().getSpawnLocation());
            player.sendMessage(text("Você voltou para o spawn.", NamedTextColor.YELLOW));
        }
    }

    // ------------------------------------------------------------------ commands

    private static String joinArgs(String[] args, int start) {
        return String.join(" ", Arrays.copyOfRange(args, start, args.length)).trim().replaceAll("\\s+", " ");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(text("Este comando só pode ser usado por jogadores.", NamedTextColor.RED));
            return true;
        }
        if (command.getName().equalsIgnoreCase("ua")) return handleUa(player, args);

        if (args.length == 0) {
            sendHelp(player);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "abrir" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                if (isBusy(player)) {
                    sendBusy(player);
                    return true;
                }
                if (readyArenas().isEmpty()) {
                    player.sendMessage(text("Nenhuma arena está pronta. Peça a um administrador para criar uma "
                            + "com /ua.", NamedTextColor.RED));
                    return true;
                }
                openKitMenu(player);
            }
            case "entrar" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                joinParty(player, args);
            }
            case "iniciar" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                startCommand(player);
            }
            case "espectar" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                spectate(player, args);
            }
            case "sair" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                leaveCommand(player);
            }
            case "kits" -> {
                if (!player.hasPermission("us.use")) return noPermission(player);
                player.sendMessage(text("Kits disponíveis: " + String.join(", ", allKits()), NamedTextColor.GOLD));
            }
            case "createkit" -> {
                if (!player.hasPermission("us.admin")) return noPermission(player);
                if (args.length < 2) {
                    player.sendMessage(text("Uso: /us createkit <nome do kit>", NamedTextColor.RED));
                    return true;
                }
                String typed = joinArgs(args, 1);
                if (!typed.matches("[\\p{L}\\p{N} ]{1,24}")) {
                    player.sendMessage(text("Nome inválido. Use só letras, números e espaços (máximo 24 caracteres).",
                            NamedTextColor.RED));
                    return true;
                }
                createKit(player, typed);
            }
            default -> sendHelp(player);
        }
        return true;
    }

    private boolean handleUa(Player player, String[] args) {
        if (!player.hasPermission("us.admin")) return noPermission(player);
        if (args.length == 0) {
            sendUaHelp(player);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "create" -> {
                if (args.length < 2) {
                    player.sendMessage(text("Uso: /ua create <nome da arena>", NamedTextColor.RED));
                    return true;
                }
                String name = args[1];
                if (!name.matches("[\\p{L}\\p{N}_-]{1,24}")) {
                    player.sendMessage(text("Nome inválido. Use só letras, números, _ ou - (sem espaços, "
                            + "máximo 24 caracteres).", NamedTextColor.RED));
                    return true;
                }
                String k = name.toLowerCase(Locale.ROOT);
                if (teamArenasConfig.isConfigurationSection("arenas." + k)) {
                    player.sendMessage(text("Já existe uma arena chamada " + name + ".", NamedTextColor.RED));
                    return true;
                }
                teamArenasConfig.set("arenas." + k + ".name", name);
                if (!saveTeamArenas()) {
                    player.sendMessage(text("Erro ao salvar a arena. Veja o console do servidor.",
                            NamedTextColor.RED));
                    return true;
                }
                player.sendMessage(text("Arena " + name + " criada.", NamedTextColor.GREEN));
                player.sendMessage(text("Agora use /ua set " + name + " 1 (time azul) e /ua set " + name
                        + " 2 (time vermelho) para definir o ponto de cada time.", NamedTextColor.YELLOW));
            }
            case "set" -> {
                if (args.length < 3) {
                    player.sendMessage(text("Uso: /ua set <nome da arena> <1|2>", NamedTextColor.RED));
                    return true;
                }
                String k = args[1].toLowerCase(Locale.ROOT);
                if (!teamArenasConfig.isConfigurationSection("arenas." + k)) {
                    player.sendMessage(text("A arena " + args[1] + " não existe. Crie com /ua create "
                            + args[1] + ".", NamedTextColor.RED));
                    return true;
                }
                String team = args[2];
                if (!team.equals("1") && !team.equals("2")) {
                    player.sendMessage(text("O time deve ser 1 (azul) ou 2 (vermelho).", NamedTextColor.RED));
                    return true;
                }
                teamArenasConfig.set("arenas." + k + ".team" + team, player.getLocation());
                if (!saveTeamArenas()) {
                    player.sendMessage(text("Erro ao salvar a posição. Veja o console do servidor.",
                            NamedTextColor.RED));
                    return true;
                }
                String name = teamArenasConfig.getString("arenas." + k + ".name", k);
                player.sendMessage(text("Posição do time " + team + (team.equals("1") ? " (azul)" : " (vermelho)")
                        + " da arena " + name + " definida.", NamedTextColor.GREEN));
                if (readyArenas().contains(k)) {
                    player.sendMessage(text("A arena " + name + " está pronta e pode ser sorteada nas partidas.",
                            NamedTextColor.GOLD));
                } else {
                    String missing = team.equals("1") ? "2" : "1";
                    if (teamArenasConfig.getLocation("arenas." + k + ".team" + missing) == null) {
                        player.sendMessage(text("Falta definir o time " + missing + ": /ua set " + name + " "
                                + missing, NamedTextColor.YELLOW));
                    }
                }
            }
            case "list" -> {
                ConfigurationSection section = teamArenasConfig.getConfigurationSection("arenas");
                if (section == null || section.getKeys(false).isEmpty()) {
                    player.sendMessage(text("Nenhuma arena criada ainda. Use /ua create <nome>.",
                            NamedTextColor.YELLOW));
                    return true;
                }
                player.sendMessage(text("=== Arenas ===", NamedTextColor.GOLD));
                for (String k : section.getKeys(false)) {
                    String name = section.getString(k + ".name", k);
                    String t1 = section.getLocation(k + ".team1") != null ? "definido" : "faltando";
                    String t2 = section.getLocation(k + ".team2") != null ? "definido" : "faltando";
                    player.sendMessage(text(name + " - time 1 (azul): " + t1 + ", time 2 (vermelho): " + t2,
                            NamedTextColor.YELLOW));
                }
            }
            case "delete" -> {
                if (args.length < 2) {
                    player.sendMessage(text("Uso: /ua delete <nome da arena>", NamedTextColor.RED));
                    return true;
                }
                String k = args[1].toLowerCase(Locale.ROOT);
                if (!teamArenasConfig.isConfigurationSection("arenas." + k)) {
                    player.sendMessage(text("A arena " + args[1] + " não existe.", NamedTextColor.RED));
                    return true;
                }
                for (Match m : matchByHost.values()) {
                    if (m.state != State.OPEN && k.equals(m.arenaKey)) {
                        player.sendMessage(text("Essa arena está em uso por uma partida agora.",
                                NamedTextColor.RED));
                        return true;
                    }
                }
                teamArenasConfig.set("arenas." + k, null);
                saveTeamArenas();
                player.sendMessage(text("Arena " + args[1] + " apagada.", NamedTextColor.GREEN));
            }
            default -> sendUaHelp(player);
        }
        return true;
    }

    private boolean noPermission(Player player) {
        player.sendMessage(text("Você não tem permissão para isso.", NamedTextColor.RED));
        return true;
    }

    private void sendHelp(Player player) {
        player.sendMessage(text("=== Comandos do /us ===", NamedTextColor.GOLD));
        player.sendMessage(text("/us abrir - abre uma party pública (você escolhe o kit)", NamedTextColor.YELLOW));
        player.sendMessage(text("/us entrar [jogador] - entra em uma party aberta", NamedTextColor.YELLOW));
        player.sendMessage(text("/us iniciar - o dono da party inicia a partida", NamedTextColor.YELLOW));
        player.sendMessage(text("/us espectar [jogador] - espectar uma partida em andamento", NamedTextColor.YELLOW));
        player.sendMessage(text("/us sair - sai da party, da partida ou do modo espectador", NamedTextColor.YELLOW));
        player.sendMessage(text("/us kits - lista os kits", NamedTextColor.YELLOW));
        player.sendMessage(text("/us createkit <nome> - cria um kit com o seu inventário (admin)",
                NamedTextColor.YELLOW));
        player.sendMessage(text("/ua - cria e configura as arenas (admin)", NamedTextColor.YELLOW));
    }

    private void sendUaHelp(Player player) {
        player.sendMessage(text("=== Comandos do /ua ===", NamedTextColor.GOLD));
        player.sendMessage(text("/ua create <nome> - cria uma arena", NamedTextColor.YELLOW));
        player.sendMessage(text("/ua set <nome> 1 - define o ponto do time azul (onde você está)",
                NamedTextColor.YELLOW));
        player.sendMessage(text("/ua set <nome> 2 - define o ponto do time vermelho (onde você está)",
                NamedTextColor.YELLOW));
        player.sendMessage(text("/ua list - lista as arenas", NamedTextColor.YELLOW));
        player.sendMessage(text("/ua delete <nome> - apaga uma arena", NamedTextColor.YELLOW));
    }

    // ------------------------------------------------------------------ tab completion

    private List<String> suggestKits(String[] args) {
        String[] completed = Arrays.copyOfRange(args, 1, args.length - 1);
        String current = args[args.length - 1].toLowerCase(Locale.ROOT);
        Set<String> out = new LinkedHashSet<>();
        for (String kit : allKits()) {
            String[] parts = kit.split(" ");
            if (parts.length <= completed.length) continue;
            boolean matches = true;
            for (int i = 0; i < completed.length; i++) {
                if (!parts[i].equalsIgnoreCase(completed[i])) {
                    matches = false;
                    break;
                }
            }
            if (!matches) continue;
            String next = parts[completed.length];
            if (next.toLowerCase(Locale.ROOT).startsWith(current)) out.add(next);
        }
        return new ArrayList<>(out);
    }

    private List<String> hostNames(State state, String prefix) {
        List<String> out = new ArrayList<>();
        for (Match m : matchByHost.values()) {
            if (m.state == state && m.hostName.toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(m.hostName);
        }
        return out;
    }

    private List<String> teamArenaNames() {
        List<String> out = new ArrayList<>();
        ConfigurationSection section = teamArenasConfig.getConfigurationSection("arenas");
        if (section != null) {
            for (String k : section.getKeys(false)) out.add(section.getString(k + ".name", k));
        }
        return out;
    }

    private List<String> completeUa(String[] args) {
        List<String> out = new ArrayList<>();
        String current = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            for (String s : List.of("create", "set", "list", "delete")) {
                if (s.startsWith(current)) out.add(s);
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("set") || args[0].equalsIgnoreCase("delete"))) {
            for (String name : teamArenaNames()) {
                if (name.toLowerCase(Locale.ROOT).startsWith(current)) out.add(name);
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("set")) {
            for (String s : List.of("1", "2")) {
                if (s.startsWith(current)) out.add(s);
            }
        }
        return out;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (command.getName().equalsIgnoreCase("ua")) return completeUa(args);
        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            for (String s : List.of("abrir", "entrar", "iniciar", "espectar", "sair", "kits", "createkit")) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT))) out.add(s);
            }
            return out;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        String current = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (sub.equals("createkit")) return suggestKits(args);
        if (sub.equals("entrar") && args.length == 2) return hostNames(State.OPEN, current);
        if (sub.equals("espectar") && args.length == 2) {
            List<String> out = hostNames(State.RUNNING, current);
            if ("sair".startsWith(current)) out.add("sair");
            return out;
        }
        return new ArrayList<>();
    }
}
