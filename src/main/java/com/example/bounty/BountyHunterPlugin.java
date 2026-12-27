package com.example.bounty;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.Statistic;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.ArrayList;
import java.nio.file.*;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

public class BountyHunterPlugin extends JavaPlugin implements Listener {

    private Economy econ;
    private NamespacedKey compassKey;
    private NamespacedKey targetUuidKey;
    private NamespacedKey targetNameKey;
    private NamespacedKey targetDeathsKey;
    private NamespacedKey deactivatedKey;
    private NamespacedKey streakKey;
    private NamespacedKey villagerKey;

    private final Random random = new Random();
    private final Map<UUID, Long> compassCooldowns = new HashMap<>();


    private final YamlConfiguration ledger = new YamlConfiguration();
    private Path file;
    private final long driftSalt = random.nextLong();
    private boolean frozen;

    private boolean saveLedger() {
        try {
            Path temp = file.resolveSibling("orders.tmp");
            Files.writeString(temp, ledger.saveToString());
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Exception ex) {
            frozen = true;
            getLogger().severe("Ошибка записи orders.yml. Выплаты остановлены: " + ex);
            return false;
        }
    }

    // Vault and the local ledger cannot commit atomically. Never retry ambiguous transfers.
    private boolean begin(String operation) {
        if (frozen) return false;
        frozen = true;
        ledger.set("pending", operation);
        return saveLedger();
    }
    private boolean finish() {
        ledger.set("pending", null);
        if (!saveLedger()) return false;
        frozen = false;
        return true;
    }
    private String key(Player p) { return "orders." + p.getUniqueId(); }
    private double pool(Player p) { return ledger.getDouble(key(p) + ".amount"); }

    private void order(Player payer, String[] args) {
        if (frozen) { payer.sendMessage("§cОперации приостановлены. Сообщите администратору."); return; }
        if (args.length != 3 || !args[2].matches("[0-9]{1,9}")) {
            payer.sendMessage("§e/bounty set <ник онлайн> <целая сумма>"); return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null || target.equals(payer)) {
            payer.sendMessage("§cВыберите другого игрока онлайн."); return;
        }
        int amount = Integer.parseInt(args[2]);
        int min = Math.max(1,getConfig().getInt("orders.min",100));
        int max = getConfig().getInt("orders.max",1000000);
        if (amount < min || amount > max) {
            payer.sendMessage("§cСумма от " + min + " до " + max); return;
        }
        int fee = Math.max(0, Math.min(100,getConfig().getInt("orders.fee-percent",10)));
        double cost = Math.round(amount * (100.0 + fee)) / 100.0;
        if (!econ.has(payer,cost)) { payer.sendMessage("§cНужно с комиссией: " + formatMoney(cost)); return; }
        if (!begin("SET payer=" + payer.getUniqueId() + " target=" + target.getUniqueId() + " cost=" + cost + " add=" + amount)) {
            payer.sendMessage("§cОшибка сохранения."); return;
        }
        if (!econ.withdrawPlayer(payer,cost).transactionSuccess()) {
            finish(); payer.sendMessage("§cСписание отклонено."); return;
        }
        ledger.set(key(target)+".name",target.getName());
        ledger.set(key(target)+".amount",pool(target)+amount);
        if (!finish()) { payer.sendMessage("§cДеньги списаны. Нужна проверка администратора."); return; }
        payer.sendMessage("§aСписано с комиссией: " + formatMoney(cost));
        Bukkit.broadcastMessage("§6☠ За голову " + target.getName() + " добавлено " + formatMoney(amount)
                + ". Всего в заказах: " + formatMoney(pool(target)));
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();

        if (!setupEconomy()) {
            getLogger().severe("Плагин Vault или экономика не найдены! Отключаем BountyHunter.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        file = getDataFolder().toPath().resolve("orders.yml");
        try {
            if (Files.exists(file)) ledger.load(file.toFile());
            frozen = ledger.contains("pending");
            if (frozen) getLogger().severe("Проверьте pending в orders.yml. Денежные операции остановлены.");
        } catch (Exception ex) { throw new IllegalStateException("Ошибка чтения orders.yml",ex); }

        compassKey = new NamespacedKey(this, "hunter_compass");
        targetUuidKey = new NamespacedKey(this, "compass_target_uuid");
        targetNameKey = new NamespacedKey(this, "compass_target_name");
        targetDeathsKey = new NamespacedKey(this, "compass_target_deaths");
        deactivatedKey = new NamespacedKey(this, "compass_deactivated");
        streakKey = new NamespacedKey(this, "kill_streak");
        villagerKey = new NamespacedKey(this, "has_hunter_trade");

        getServer().getPluginManager().registerEvents(this, this);
        startRichestBroadcastTask();

        getLogger().info("BountyHunter v1.2 включен! Экономика подключена через Vault.");
    }

    private boolean setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) {
            return false;
        }
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        econ = rsp.getProvider();
        return econ != null;
    }

    public double calculateBounty(Player target) {
        double balance = Math.max(0,econ.getBalance(target));
        double percent = getConfig().getDouble("rewards.balance-percent", 10.0);
        double balanceReward = balance * (percent / 100.0);

        int ticksAlive = target.getStatistic(Statistic.TIME_SINCE_DEATH);
        double minutesAlive = ticksAlive / 20.0 / 60.0;
        double perMinute = getConfig().getDouble("rewards.per-minute-alive", 5.0);
        double maxAliveBonus = getConfig().getDouble("rewards.max-alive-bonus", 1000.0);
        double aliveReward = Math.min(minutesAlive * perMinute, maxAliveBonus);

        int streak = getKillStreak(target);
        double perKill = getConfig().getDouble("rewards.per-killstreak", 250.0);
        double streakReward = streak * perKill;

        return pool(target) + Math.round((balanceReward + aliveReward + streakReward) * 100.0) / 100.0;
    }

    private int getKillStreak(Player player) {
        return player.getPersistentDataContainer().getOrDefault(streakKey, PersistentDataType.INTEGER, 0);
    }

    private void setKillStreak(Player player, int streak) {
        player.getPersistentDataContainer().set(streakKey, PersistentDataType.INTEGER, streak);
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player victim = event.getEntity();
        Player killer = victim.getKiller();

        // Деактивируем все компасы у онлайн-игроков, которые отслеживали эту жертву
        deactivateCompassesFor(victim);

        double totalReward = calculateBounty(victim);
        double balancePercent = getConfig().getDouble("rewards.balance-percent", 10.0);
        double victimBalancePart = Math.round((econ.getBalance(victim) * (balancePercent / 100.0)) * 100.0) / 100.0;

        setKillStreak(victim, 0);

        if (killer == null || killer.equals(victim)) return;

        long cooldownSec = getConfig().getLong("rewards.same-player-cooldown-seconds", 600);
        String pairKey = killer.getUniqueId() + ":" + victim.getUniqueId();
        long now = System.currentTimeMillis();
        if (frozen) { killer.sendMessage("§cВыплаты приостановлены."); return; }
        String cd = "cooldowns." + pairKey;
        if (now - ledger.getLong(cd) < cooldownSec * 1000L) {
            killer.sendMessage("§eПовторное убийство. Заказ сохранён, награды нет."); return;
        }
        double take = getConfig().getBoolean("rewards.steal-from-victim",true) ? Math.max(0,victimBalancePart) : 0;
        double bounty = pool(victim);
        if (totalReward <= 0) {
            ledger.set(cd,now);
            if (saveLedger()) setKillStreak(killer,getKillStreak(killer)+1);
            return;
        }
        if (!begin("KILL victim=" + victim.getUniqueId() + " killer=" + killer.getUniqueId()
                + " withdraw=" + take + " deposit=" + totalReward + " order=" + bounty + " time=" + now)) return;
        if (take > 0 && !econ.withdrawPlayer(victim,take).transactionSuccess()) {
            finish(); killer.sendMessage("§cСписание отклонено. Заказ сохранён."); return;
        }
        if (!econ.depositPlayer(killer,totalReward).transactionSuccess()) {
            if (take == 0 || econ.depositPlayer(victim,take).transactionSuccess()) finish();
            else getLogger().severe("Ошибка возврата! Проверьте pending.");
            killer.sendMessage("§cОшибка выплаты. Заказ сохранён."); return;
        }
        ledger.set(cd,now);
        ledger.set(key(victim),null);
        if (!finish()) return;
        setKillStreak(killer,getKillStreak(killer)+1);
        if (take > 0) victim.sendMessage("§cПотеряно " + formatMoney(take));
        killer.sendMessage("§aНаграда за " + victim.getName() + ": " + formatMoney(totalReward));
        if (bounty > 0) Bukkit.broadcastMessage("§6☠ " + killer.getName() + " выполнил заказ на "
                + victim.getName() + " за " + formatMoney(bounty));
    }

    private void deactivateCompassesFor(Player victim) {
        String victimId = victim.getUniqueId().toString();
        for (Player p : Bukkit.getOnlinePlayers()) {
            boolean notified = false;
            for (ItemStack item : p.getInventory().getContents()) {
                if (item == null || item.getType() != Material.COMPASS || !item.hasItemMeta()) continue;
                CompassMeta meta = (CompassMeta) item.getItemMeta();
                PersistentDataContainer pdc = meta.getPersistentDataContainer();

                if (!pdc.has(compassKey, PersistentDataType.BYTE)) continue;
                if (pdc.getOrDefault(deactivatedKey, PersistentDataType.BYTE, (byte) 0) == 1) continue;

                String savedUuid = pdc.get(targetUuidKey, PersistentDataType.STRING);
                if (victimId.equals(savedUuid)) {
                    markCompassDeactivated(item, victim.getName());
                    if (!notified) {
                        p.sendMessage(ChatColor.RED + "Жертва " + ChatColor.WHITE + victim.getName()
                                + ChatColor.RED + " уже убита! Ваш Компас Охотника деактивирован.");
                        p.playSound(p.getLocation(), Sound.ENTITY_ITEM_BREAK, 1.0f, 0.8f);
                        notified = true;
                    }
                }
            }
        }
    }

    private void markCompassDeactivated(ItemStack item, String targetName) {
        CompassMeta meta = (CompassMeta) item.getItemMeta();
        if (meta == null) return;
        meta.getPersistentDataContainer().set(deactivatedKey, PersistentDataType.BYTE, (byte) 1);
        meta.setLodestone(null);
        meta.setLodestoneTracked(false);
        meta.setDisplayName(ChatColor.DARK_GRAY + "✖ Деактивированный компас");
        meta.setLore(List.of(
                ChatColor.RED + "Жертва (" + targetName + ") уже убита.",
                ChatColor.GRAY + "Этот компас больше не работает."
        ));
        item.setItemMeta(meta);
    }

    @EventHandler
    public void onVillagerInteract(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof Villager villager)) return;
        if (villager.getProfession() != Villager.Profession.CARTOGRAPHER) return;
        if (villager.getVillagerLevel() < 5) return;

        if (villager.getPersistentDataContainer().has(villagerKey, PersistentDataType.BYTE)) return;

        int emeraldCost = getConfig().getInt("cartographer.emerald-cost", 32);
        MerchantRecipe recipe = new MerchantRecipe(createHunterCompass(), 0, 5, true, 15, 0.05f);
        recipe.addIngredient(new ItemStack(Material.EMERALD, Math.min(64, Math.max(1, emeraldCost))));
        recipe.addIngredient(new ItemStack(Material.COMPASS, 1));

        List<MerchantRecipe> recipes = new ArrayList<>(villager.getRecipes());
        recipes.add(recipe);
        villager.setRecipes(recipes);
        villager.getPersistentDataContainer().set(villagerKey, PersistentDataType.BYTE, (byte) 1);
    }

    private ItemStack createHunterCompass() {
        ItemStack compass = new ItemStack(Material.COMPASS);
        CompassMeta meta = (CompassMeta) compass.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(ChatColor.GOLD + "Компас Охотника");
            meta.setLore(List.of(
                    ChatColor.GRAY + "ПКМ — выбрать случайную жертву",
                    ChatColor.DARK_GRAY + "После её убийства компас деактивируется"
            ));
            meta.getPersistentDataContainer().set(compassKey, PersistentDataType.BYTE, (byte) 1);
            compass.setItemMeta(meta);
        }
        return compass;
    }

    @EventHandler
    public void onCompassUse(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_AIR && event.getAction() != Action.RIGHT_CLICK_BLOCK) return;

        ItemStack item = event.getItem();
        if (item == null || item.getType() != Material.COMPASS || !item.hasItemMeta()) return;

        CompassMeta meta = (CompassMeta) item.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        if (!pdc.has(compassKey, PersistentDataType.BYTE)) return;

        Player player = event.getPlayer();

        // Если компас уже деактивирован
        if (pdc.getOrDefault(deactivatedKey, PersistentDataType.BYTE, (byte) 0) == 1) {
            String deadName = pdc.getOrDefault(targetNameKey, PersistentDataType.STRING, "Цель");
            player.sendMessage(ChatColor.RED + "Жертва (" + deadName + ") уже убита! Этот компас больше не работает.");
            return;
        }

        // Проверка кулдауна
        long cdSec = getConfig().getLong("compass.cooldown-seconds", 15);
        long now = System.currentTimeMillis();
        if (compassCooldowns.containsKey(player.getUniqueId())) {
            long left = (cdSec * 1000L - (now - compassCooldowns.get(player.getUniqueId()))) / 1000L;
            if (left > 0) {
                player.sendMessage(ChatColor.RED + "Компас перезаряжается... Подождите " + left + " сек.");
                return;
            }
        }

        String savedUuidStr = pdc.get(targetUuidKey, PersistentDataType.STRING);
        Player target;

        if (savedUuidStr == null) {
            // Первый запуск компаса — выбираем случайного игрока онлайн
            List<Player> candidates = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!p.equals(player)) {
                    candidates.add(p);
                }
            }
            if (candidates.isEmpty()) {
                player.sendMessage(ChatColor.YELLOW + "Сейчас на сервере нет других игроков для охоты.");
                return;
            }

            target = candidates.get(random.nextInt(candidates.size()));
            pdc.set(targetUuidKey, PersistentDataType.STRING, target.getUniqueId().toString());
            pdc.set(targetNameKey, PersistentDataType.STRING, target.getName());
            pdc.set(targetDeathsKey, PersistentDataType.INTEGER, target.getStatistic(Statistic.DEATHS));
            meta.setDisplayName(ChatColor.GOLD + "Компас Охотника: " + ChatColor.RED + target.getName());
            meta.setLore(List.of(
                    ChatColor.GRAY + "Цель: " + ChatColor.WHITE + target.getName(),
                    ChatColor.GRAY + "ПКМ — обновить приблизительное направление",
                    ChatColor.DARK_GRAY + "Деактивируется после убийства цели"
            ));
            item.setItemMeta(meta);
            // Перечитываем meta после сохранения
            meta = (CompassMeta) item.getItemMeta();
        } else {
            // Цель уже привязана — проверяем, не умерла ли она пока компас лежал в сундуке/оффлайне
            UUID targetUuid = UUID.fromString(savedUuidStr);
            String targetName = pdc.getOrDefault(targetNameKey, PersistentDataType.STRING, "Цель");
            int deathsAtLock = pdc.getOrDefault(targetDeathsKey, PersistentDataType.INTEGER, 0);

            OfflinePlayer offlineTarget = Bukkit.getOfflinePlayer(targetUuid);
            if (offlineTarget.getStatistic(Statistic.DEATHS) > deathsAtLock) {
                markCompassDeactivated(item, targetName);
                player.sendMessage(ChatColor.RED + "Жертва " + ChatColor.WHITE + targetName
                        + ChatColor.RED + " уже убита! Компас деактивирован.");
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 1.0f, 0.8f);
                return;
            }

            target = Bukkit.getPlayer(targetUuid);
            if (target == null) {
                player.sendMessage(ChatColor.YELLOW + "Ваша цель (" + targetName + ") сейчас не в сети.");
                return;
            }
        }

        if (!target.getWorld().equals(player.getWorld())) {
            player.sendMessage(ChatColor.YELLOW + "Ваша цель (" + target.getName() + ") сейчас в другом измерении!");
            return;
        }

        // Наводим компас с погрешностью
        int offset = getConfig().getInt("compass.inaccuracy-blocks", 150);
        // Keep the same error across hunters for a five-minute window.
        Random drift = new Random(target.getUniqueId().getLeastSignificantBits()
                ^ driftSalt ^ Long.rotateLeft(now / 300000L, 23));
        double dx = (drift.nextDouble() * 2 - 1) * offset;
        double dz = (drift.nextDouble() * 2 - 1) * offset;
        Location approxLoc = target.getLocation().clone().add(dx, 0, dz);

        meta.setLodestone(approxLoc);
        meta.setLodestoneTracked(false);
        item.setItemMeta(meta);

        compassCooldowns.put(player.getUniqueId(), now);
        player.playSound(player.getLocation(), "item.lodestone_compass.lock", 1.0f, 1.0f);

        int approxDist = (int) player.getLocation().distance(approxLoc);
        double bounty = calculateBounty(target);
        player.sendMessage(ChatColor.GOLD + "Компас указывает на " + ChatColor.RED + target.getName()
                + ChatColor.GOLD + " (примерно " + approxDist + " бл., награда: " + formatMoney(bounty) + ")");
    }

    private Player findRichestPlayer(Player exclude) {
        Player richest = null;
        double maxBal = -1;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (exclude != null && p.equals(exclude)) continue;
            double bal = econ.getBalance(p);
            if (bal > maxBal) {
                maxBal = bal;
                richest = p;
            }
        }
        return richest;
    }

    private void startRichestBroadcastTask() {
        long minutes = getConfig().getLong("broadcast.interval-minutes", 15);
        if (minutes <= 0) return;

        long ticks = minutes * 60L * 20L;
        new BukkitRunnable() {
            @Override
            public void run() {
                int minPlayers = getConfig().getInt("broadcast.min-players", 1);
                if (Bukkit.getOnlinePlayers().size() < minPlayers) return;

                Player richest = findRichestPlayer(null);
                if (richest == null) return;

                double balance = econ.getBalance(richest);
                double bounty = calculateBounty(richest);

                Bukkit.broadcastMessage("");
                Bukkit.broadcastMessage(ChatColor.GOLD + "⚔ " + ChatColor.BOLD + "ОХОТА ЗА ГОЛОВОЙ");
                Bukkit.broadcastMessage(ChatColor.YELLOW + "Самый богатый игрок сейчас: " + ChatColor.RED + ChatColor.BOLD + richest.getName()
                        + ChatColor.GRAY + " (Баланс: " + formatMoney(balance) + ")");
                Bukkit.broadcastMessage(ChatColor.YELLOW + "Награда за его убийство: " + ChatColor.GREEN + ChatColor.BOLD + formatMoney(bounty));
                Bukkit.broadcastMessage("");
            }
        }.runTaskTimer(this, ticks, ticks);
    }

    private String formatMoney(double amount) {
        return econ.format(amount);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0 && args[0].equalsIgnoreCase("set")) {
            if (sender instanceof Player p) order(p,args);
            else sender.sendMessage("Только для игроков.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
            var section = ledger.getConfigurationSection("orders");
            if (section == null || section.getKeys(false).isEmpty()) sender.sendMessage("§eЗаказов пока нет.");
            else section.getKeys(false).stream().sorted((a,b) -> Double.compare(section.getDouble(b+".amount"),section.getDouble(a+".amount")))
                .forEach(id -> sender.sendMessage("§6" + section.getString(id+".name") + " — " + formatMoney(section.getDouble(id+".amount"))));
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("compass")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Команда только для игроков.");
                return true;
            }
            if (!player.hasPermission("bounty.admin")) {
                player.sendMessage(ChatColor.RED + "Нет прав!");
                return true;
            }
            player.getInventory().addItem(createHunterCompass());
            player.sendMessage(ChatColor.GREEN + "Вы получили Компас Охотника.");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("top")) {
            Player richest = findRichestPlayer(null);
            if (richest == null) {
                sender.sendMessage(ChatColor.YELLOW + "На сервере никого нет.");
                return true;
            }
            sender.sendMessage(ChatColor.GOLD + "Самый богатый игрок: " + ChatColor.RED + richest.getName()
                    + ChatColor.GOLD + " | Награда за голову: " + ChatColor.GREEN + formatMoney(calculateBounty(richest)));
            return true;
        }

        sender.sendMessage(ChatColor.YELLOW + "/bounty list | top | compass | set <ник> <сумма> (без возврата, комиссия сверху: " + Math.max(0,Math.min(100,getConfig().getInt("orders.fee-percent",10))) + "%)");
        return true;
    }
}
