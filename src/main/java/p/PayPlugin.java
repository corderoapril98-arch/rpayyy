package p;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class PayPlugin extends JavaPlugin implements Listener {

    // ---- vault (reflection, soft dependency) ----
    Object eco;
    Method bal, sub, add, hasAcc;

    // ---- storage ----
    File pf;                       // pending.yml  (offline "you received" messages)
    YamlConfiguration pending;
    File lf;                       // paylist.yml  (players each person added to their pay list)
    YamlConfiguration lists;

    // ---- per-player session ----
    final Map<UUID, UUID> targetMap = new ConcurrentHashMap<>();
    final Map<UUID, Double> amtMap = new ConcurrentHashMap<>();

    private static final String[][] PRESETS = {
            {"1", "1"}, {"2", "2"}, {"29", "29"}, {"100", "100"},
            {"150", "150"}, {"290", "290"}, {"1000", "1K"}
    };

    // ================= helpers =================

    Component mm(String s) {
        return MiniMessage.miniMessage().deserialize(s);
    }

    /** small caps text, same as before */
    String sc(String s) {
        String a = "abcdefghijklmnopqrstuvwxyz";
        String b = "ᴀʙᴄᴅᴇꜰɢʜɪᴊᴋʟᴍɴᴏᴘǫʀꜱᴛᴜᴠᴡxʏᴢ";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toLowerCase().toCharArray()) {
            int i = a.indexOf(c);
            sb.append(i >= 0 ? b.charAt(i) : c);
        }
        return sb.toString();
    }

    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        pf = new File(getDataFolder(), "pending.yml");
        pending = YamlConfiguration.loadConfiguration(pf);
        lf = new File(getDataFolder(), "paylist.yml");
        lists = YamlConfiguration.loadConfiguration(lf);

        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskLater(this, this::hookVault, 40L);

        registerCommand("pay", new BasicCommand() {
            @Override
            public void execute(CommandSourceStack stack, String[] args) {
                if (!(stack.getSender() instanceof Player p)) return;
                if (eco == null) hookVault();
                List<String> a = Arrays.asList(args);

                // /pay  -> pay list gui
                if (a.isEmpty()) {
                    openList(p);
                    return;
                }
                // /pay <player> [amount]
                OfflinePlayer t = findTarget(p, a.get(0));
                if (t == null) {
                    p.sendMessage(mm("<red>" + sc("player not found.") + "</red>"));
                    return;
                }
                targetMap.put(p.getUniqueId(), t.getUniqueId());
                if (a.size() >= 2) {
                    double amt = parseAmt(a.get(1));
                    if (amt <= 0) {
                        p.sendMessage(mm("<red>" + sc("invalid amount.") + "</red>"));
                        return;
                    }
                    amtMap.put(p.getUniqueId(), amt);
                    openConfirm(p, t, amt);
                } else {
                    openAmounts(p, t);
                }
            }

            @Override
            public Collection<String> suggest(CommandSourceStack stack, String[] args) {
                if (args.length <= 1) {
                    String pre = args.length == 0 ? "" : args[0].toLowerCase();
                    List<String> out = new ArrayList<>();
                    for (Player o : Bukkit.getOnlinePlayers())
                        if (o.getName().toLowerCase().startsWith(pre)) out.add(o.getName());
                    return out;
                }
                if (args.length == 2) return List.of("1", "2", "29", "100", "150", "290", "1K");
                return List.of();
            }
        });
    }

    // deliver messages saved while the receiver was offline
    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        String key = "p." + p.getUniqueId();
        List<String> msgs = pending.getStringList(key);
        if (msgs.isEmpty()) return;
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (String m : msgs) p.sendMessage(mm(m));
            pending.set(key, null);
            try { pending.save(pf); } catch (Exception ignored) {}
        }, 40L);
    }

    // ================= pay list storage =================

    List<UUID> savedList(UUID owner) {
        List<UUID> out = new ArrayList<>();
        for (String s : lists.getStringList("l." + owner)) {
            try { out.add(UUID.fromString(s)); } catch (Exception ignored) {}
        }
        return out;
    }

    void addToList(UUID owner, UUID target) {
        List<String> l = new ArrayList<>(lists.getStringList("l." + owner));
        l.remove(target.toString());
        l.add(0, target.toString());           // newest first
        lists.set("l." + owner, l);
        try { lists.save(lf); } catch (Exception ex) { getLogger().warning("could not save paylist: " + ex.getMessage()); }
    }

    // ================= target lookup =================

    OfflinePlayer findTarget(Player from, String name) {
        if (name == null || name.isBlank()) return null;
        name = name.trim();
        Player on = Bukkit.getPlayerExact(name);
        if (on != null && !on.equals(from)) return on;

        OfflinePlayer op = Bukkit.getOfflinePlayerIfCached(name);
        if (op != null && !op.getUniqueId().equals(from.getUniqueId())) return op;

        op = Bukkit.getOfflinePlayer(name);
        if (op != null && !op.getUniqueId().equals(from.getUniqueId()) && op.hasPlayedBefore()) return op;
        return null;
    }

    // ================= vault =================

    void hookVault() {
        try {
            if (Bukkit.getPluginManager().getPlugin("Vault") == null) return;
            Class<?> ec = Class.forName("net.milkbowl.vault.economy.Economy", true,
                    Bukkit.getPluginManager().getPlugin("Vault").getClass().getClassLoader());
            RegisteredServiceProvider<?> rsp = Bukkit.getServicesManager().getRegistration(ec);
            if (rsp == null) {
                getLogger().info("Vault found, but no Economy provider registered yet.");
                return;
            }
            eco = rsp.getProvider();
            bal = ec.getMethod("getBalance", OfflinePlayer.class);
            sub = ec.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
            add = ec.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            hasAcc = ec.getMethod("hasAccount", OfflinePlayer.class);
            getLogger().info("Hooked Vault Economy: " + eco.getClass().getName());
        } catch (Exception ex) {
            getLogger().warning("Vault hook error: " + ex.getMessage());
        }
    }

    // ================= formatting =================

    ItemStack head(OfflinePlayer p) {
        ItemStack it = new ItemStack(Material.PLAYER_HEAD);
        if (it.getItemMeta() instanceof SkullMeta sm) {
            sm.setOwningPlayer(p);
            it.setItemMeta(sm);
        }
        return it;
    }

    /** inline player head icon for a button label (1.21.9+). If the API isn't there, no icon. */
    Component headIcon(UUID id) {
        try {
            Class<?> oc = Class.forName("net.kyori.adventure.text.object.ObjectContents");
            Object contents = oc.getMethod("playerHead", UUID.class).invoke(null, id);
            return (Component) Component.class.getMethod("object", oc).invoke(null, contents);
        } catch (Throwable t) {
            return Component.empty();
        }
    }

    double parseAmt(String s) {
        if (s == null) return -1;
        s = s.trim().replace("$", "").replace(",", "").toLowerCase();
        if (s.isEmpty()) return -1;
        double mult = 1;
        if (s.endsWith("k")) { mult = 1_000d; s = s.substring(0, s.length() - 1); }
        else if (s.endsWith("m")) { mult = 1_000_000d; s = s.substring(0, s.length() - 1); }
        else if (s.endsWith("b")) { mult = 1_000_000_000d; s = s.substring(0, s.length() - 1); }
        try {
            double v = Double.parseDouble(s) * mult;
            if (Double.isNaN(v) || Double.isInfinite(v)) return -1;
            return v;
        } catch (Exception ex) {
            return -1;
        }
    }

    String fmt(double d) {
        if (d >= 1_000_000_000d) return String.format("%.2f", d / 1_000_000_000d).replace(".00", "") + "ʙ";
        if (d >= 1_000_000d) return String.format("%.2f", d / 1_000_000d).replace(".00", "") + "ᴍ";
        if (d >= 1_000d) return String.format("%.1f", d / 1_000d).replace(".0", "") + "ᴋ";
        return String.format("%.2f", d).replace(".00", "");
    }

    // ================= dialogs =================

    private ActionButton btn(Component label, String id) {
        return ActionButton.builder(label)
                .action(DialogAction.customClick(Key.key(id), null))
                .build();
    }

    /** 1) PAY LIST: added players + online players, then "+ Add Player to List" */
    void openList(Player p) {
        // order: players this person added (newest first), then everyone online
        LinkedHashMap<UUID, OfflinePlayer> shown = new LinkedHashMap<>();
        for (UUID id : savedList(p.getUniqueId())) {
            if (id.equals(p.getUniqueId())) continue;
            shown.put(id, Bukkit.getOfflinePlayer(id));
        }
        for (Player o : Bukkit.getOnlinePlayers()) {
            if (o.getUniqueId().equals(p.getUniqueId())) continue;
            shown.putIfAbsent(o.getUniqueId(), o);
        }

        List<ActionButton> buttons = new ArrayList<>();
        for (Map.Entry<UUID, OfflinePlayer> en : shown.entrySet()) {
            String name = en.getValue().getName() != null ? en.getValue().getName() : "Player";
            Component label = headIcon(en.getKey())
                    .append(Component.text(" " + name, net.kyori.adventure.text.format.NamedTextColor.WHITE));
            buttons.add(btn(label, "pay:t_" + en.getKey()));
        }

        // add button is the last cell of the grid
        buttons.add(btn(mm("<gray>+ " + sc("add player to list") + "</gray>"), "pay:addp"));

        // bottom button = Close. No action, so it just closes the dialog (and Esc uses it too)
        ActionButton closeBtn = ActionButton.builder(mm("<white>" + sc("close") + "</white>")).build();

        Dialog d = Dialog.create(f -> f.empty()
                .base(DialogBase.builder(mm("<white>" + sc("pay") + "</white>"))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(mm("<gray>" + sc("click a player to pay") + "</gray>"))))
                        .build())
                .type(DialogType.multiAction(buttons, closeBtn, 2)));
        p.showDialog(d);
    }

    /** 2) ADD A PLAYER: text input, "Add to List" / "Back" */
    void openSearch(Player p) {
        Dialog d = Dialog.create(f -> f.empty()
                .base(DialogBase.builder(mm("<white>" + sc("add a player") + "</white>"))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(mm("<gray>" + sc("type a name to add to your pay list") + "</gray>"))))
                        .inputs(List.of(DialogInput.text("q", mm("<white>" + sc("player name") + "</white>")).build()))
                        .build())
                .type(DialogType.confirmation(
                        btn(mm("<green>" + sc("add to list") + "</green>"), "pay:search_do"),
                        btn(mm("<white>" + sc("back") + "</white>"), "pay:back_l"))));
        p.showDialog(d);
    }

    /** 3) AMOUNTS: presets + Custom, with Back */
    void openAmounts(Player p, OfflinePlayer t) {
        String name = t.getName() != null ? t.getName() : "Player";
        Dialog d = Dialog.create(f -> {
            List<ActionButton> buttons = new ArrayList<>();
            for (String[] pr : PRESETS)
                buttons.add(btn(mm("<green>$</green> <white>" + pr[1].replace("K", "ᴋ") + "</white>"), "pay:a_" + pr[0]));
            buttons.add(btn(mm("<white>" + sc("custom") + "</white>"), "pay:custom"));

            f.empty()
                    .base(DialogBase.builder(mm("<white>" + sc("pay") + " " + name + "</white>"))
                            .canCloseWithEscape(true)
                            .body(List.of(
                                    DialogBody.item(head(t)).build(),
                                    DialogBody.plainMessage(mm("<white>" + name + "</white>")),
                                    DialogBody.plainMessage(mm("<gray>" + sc("choose an amount to pay") + "</gray>"))))
                            .build())
                    .type(DialogType.multiAction(buttons,
                            btn(mm("<white>" + sc("back") + "</white>"), "pay:back_p"), 2));
        });
        p.showDialog(d);
    }

    /** 4) CUSTOM AMOUNT: text input, "Continue" / "Back" */
    void openCustom(Player p, OfflinePlayer t) {
        String name = t.getName() != null ? t.getName() : "Player";
        Dialog d = Dialog.create(f -> f.empty()
                .base(DialogBase.builder(mm("<white>" + sc("pay") + " " + name + "</white>"))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(mm("<gray>" + sc("type the amount to pay") + " " + name + "</gray>"))))
                        .inputs(List.of(DialogInput.text("amt", mm("<white>" + sc("amount") + "</white>")).build()))
                        .build())
                .type(DialogType.confirmation(
                        btn(mm("<green>" + sc("continue") + "</green>"), "pay:c_ok"),
                        btn(mm("<white>" + sc("back") + "</white>"), "pay:back_a"))));
        p.showDialog(d);
    }

    /** 5) CONFIRM */
    void openConfirm(Player p, OfflinePlayer t, double amt) {
        String name = t.getName() != null ? t.getName() : "Player";
        Dialog d = Dialog.create(f -> f.empty()
                .base(DialogBase.builder(mm("<white>" + sc("pay") + " " + name + "</white>"))
                        .canCloseWithEscape(false)
                        .body(List.of(
                                DialogBody.item(head(t)).build(),
                                DialogBody.plainMessage(mm("<white>" + sc("are you sure you want to pay ") + name + " <green>$" + fmt(amt) + "</green>?</white>"))))
                        .build())
                .type(DialogType.confirmation(
                        btn(mm("<green>" + sc("yes") + "</green>"), "pay:yes"),
                        btn(mm("<red>" + sc("back") + "</red>"), "pay:back_a"))));
        p.showDialog(d);
    }

    // ================= click handling =================

    @EventHandler
    public void onClick(PlayerCustomClickEvent e) {
        if (!(e.getCommonConnection() instanceof PlayerGameConnection gc)) return;
        Key k = e.getIdentifier();
        if (!k.namespace().equals("pay")) return;
        Player p = gc.getPlayer();
        String v = k.value();
        UUID me = p.getUniqueId();

        // pay list: a player was clicked
        if (v.startsWith("t_")) {
            UUID tid;
            try { tid = UUID.fromString(v.substring(2)); } catch (Exception ex) { return; }
            if (tid.equals(me)) return;
            targetMap.put(me, tid);
            openAmounts(p, Bukkit.getOfflinePlayer(tid));
            return;
        }

        switch (v) {
            case "addp" -> openSearch(p);
            case "back_l" -> openList(p);
            case "back_p" -> openList(p);

            case "search_do" -> {
                String q = null;
                var view = e.getDialogResponseView();
                if (view != null) q = view.getText("q");
                OfflinePlayer t = findTarget(p, q == null ? "" : q);
                if (t == null) {
                    p.sendMessage(mm("<red>" + sc("player not found.") + "</red>"));
                    openSearch(p);
                    return;
                }
                addToList(me, t.getUniqueId());     // add to pay list, then show the list
                openList(p);
            }

            case "back_a" -> {
                UUID tid = targetMap.get(me);
                if (tid == null) { openList(p); return; }
                openAmounts(p, Bukkit.getOfflinePlayer(tid));
            }

            case "custom" -> {
                UUID tid = targetMap.get(me);
                if (tid == null) { openList(p); return; }
                openCustom(p, Bukkit.getOfflinePlayer(tid));
            }

            case "c_ok" -> {
                UUID tid = targetMap.get(me);
                if (tid == null) { openList(p); return; }
                String raw = null;
                var view = e.getDialogResponseView();
                if (view != null) raw = view.getText("amt");
                double amt = parseAmt(raw);
                if (amt <= 0) {
                    p.sendMessage(mm("<red>" + sc("invalid amount.") + "</red>"));
                    openCustom(p, Bukkit.getOfflinePlayer(tid));
                    return;
                }
                amtMap.put(me, amt);
                openConfirm(p, Bukkit.getOfflinePlayer(tid), amt);
            }

            case "yes" -> doPay(p);

            default -> {
                // preset amount: a_<n>
                if (v.startsWith("a_")) {
                    UUID tid = targetMap.get(me);
                    if (tid == null) { openList(p); return; }
                    double amt = parseAmt(v.substring(2));
                    if (amt <= 0) return;
                    amtMap.put(me, amt);
                    openConfirm(p, Bukkit.getOfflinePlayer(tid), amt);
                }
            }
        }
    }

    // ================= the actual payment =================

    void doPay(Player p) {
        UUID me = p.getUniqueId();
        UUID tid = targetMap.get(me);
        double amt = amtMap.getOrDefault(me, -1.0);
        if (tid == null || amt <= 0) return;

        if (eco == null) hookVault();
        if (eco == null) {
            p.sendMessage(mm("<red>" + sc("vault economy not found.") + "</red>"));
            return;
        }
        OfflinePlayer t = Bukkit.getOfflinePlayer(tid);
        String tn = t.getName() != null ? t.getName() : "player";

        try {
            double have = (double) bal.invoke(eco, p);
            if (have < amt) {
                p.sendMessage(mm("<red>" + sc("you don't have $") + fmt(amt) + ".</red>"));
                return;
            }
            sub.invoke(eco, p, amt);
            add.invoke(eco, t, amt);
        } catch (Exception ex) {
            p.sendMessage(mm("<red>" + sc("payment failed.") + "</red>"));
            getLogger().warning("pay error: " + ex.getMessage());
            return;
        }

        addToList(me, tid);   // paid players stay on the pay list
        targetMap.remove(me);
        amtMap.remove(me);

        p.sendMessage(mm("<green>" + sc("you paid ") + tn + " $" + fmt(amt) + ".</green>"));

        String msg = "<green>" + sc("you received $") + fmt(amt) + sc(" from ") + p.getName() + ".</green>";
        Player tp = Bukkit.getPlayer(tid);
        if (tp != null && tp.isOnline()) {
            tp.sendMessage(mm(msg));
        } else {
            List<String> l = new ArrayList<>(pending.getStringList("p." + tid));
            l.add("<green>" + sc("you received $") + fmt(amt) + sc(" from ") + p.getName() + sc(" while offline.") + "</green>");
            pending.set("p." + tid, l);
            try { pending.save(pf); } catch (Exception ignored) {}
        }
    }
}
