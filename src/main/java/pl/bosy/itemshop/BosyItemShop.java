package pl.bosy.itemshop;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.*;

public class BosyItemShop extends JavaPlugin implements Listener {

    enum Category {
        RANGI("&6&lRANGI", Material.GOLDEN_HELMET),
        KLUCZE("&b&lKLUCZE", Material.TRIPWIRE_HOOK),
        PAKIETY("&d&lPAKIETY", Material.CHEST);
        final String title; final Material icon;
        Category(String title, Material icon) { this.title = title; this.icon = icon; }
    }

    /** Oferta w trakcie edycji. */
    static class Draft {
        String id, name = "&fNowa oferta";
        Category category;
        ItemStack icon = new ItemStack(Material.PAPER);
        List<String> description = new ArrayList<>(), commands = new ArrayList<>();
        long price;
        boolean give;
    }

    static class Menu implements InventoryHolder {
        final String type; Inventory inv; Category category; Draft draft; String id; long price;
        final List<String> ids = new ArrayList<>();
        Menu(String type) { this.type = type; }
        @Override public Inventory getInventory() { return inv; }
    }

    private record Input(Draft draft, String field) {}
    private final Map<UUID, Input> inputs = new java.util.concurrent.ConcurrentHashMap<>();

    // vPLN trzyma BosyBoard (w groszach)
    private Plugin board;
    private Method balance, setBalance;

    @Override
    public void onEnable() {
        board = getServer().getPluginManager().getPlugin("BosyBoard");
        try {
            balance = board.getClass().getDeclaredMethod("balance", UUID.class, String.class);
            setBalance = board.getClass().getDeclaredMethod("setBalance", UUID.class, String.class, long.class);
            balance.setAccessible(true);
            setBalance.setAccessible(true);
        } catch (Exception e) {
            getLogger().severe("Nie moge polaczyc sie z BosyBoard: " + e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        saveDefaultConfig();
        ranksFile = new File(getDataFolder(), "rangi.yml");
        ranks = YamlConfiguration.loadConfiguration(ranksFile);
        Bukkit.getScheduler().runTaskTimer(this, this::expireRanks, 100, 600);
        getServer().getPluginManager().registerEvents(this, this);
    }

    private static Component text(String s) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(s).decoration(TextDecoration.ITALIC, false);
    }
    private void msg(CommandSender s, String m) { s.sendMessage(text("&8[&bItemShop&8] &7" + m)); }
    private static String money(long cents) { return BigDecimal.valueOf(cents, 2).toPlainString() + " vPLN"; }

    private static long parsePrice(String s) {
        s = s.trim().replace(',', '.');
        if (!s.matches("\\d{1,7}(\\.\\d{1,2})?")) return -1;
        return new BigDecimal(s).movePointRight(2).longValue();
    }

    private ItemStack item(ItemStack base, String name, List<String> lore) {
        ItemStack i = base.clone();
        ItemMeta m = i.getItemMeta();
        m.displayName(text(name));
        m.lore(lore.stream().map(BosyItemShop::text).toList());
        m.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        i.setItemMeta(m);
        return i;
    }

    private ItemStack item(Material mat, String name, String... lore) {
        return item(new ItemStack(mat), name, List.of(lore));
    }

    private Menu menu(String type, int size, String title) {
        Menu m = new Menu(type);
        m.inv = Bukkit.createInventory(m, size, text(title));
        return m;
    }

    // ---------- rangi czasowe ----------
    // wpis w ofercie: @dni@ranga@komenda
    private record RankEntry(int days, String rank, String command) {}

    private static RankEntry timed(String entry) {
        String[] t = entry.split("@", 4);
        if (!entry.startsWith("@") || t.length < 4) return null;
        return new RankEntry(Integer.parseInt(t[1]), t[2], t[3]);
    }

    private YamlConfiguration ranks;
    private File ranksFile;

    private void saveRanks() {
        try {
            ranks.save(ranksFile);
        } catch (IOException e) {
            getLogger().severe("Nie zapisano rang.yml: " + e);
        }
    }

    /** Ta sama ranga kupiona ponownie przedluza czas. days = 0 to na zawsze. */
    private void remember(Player p, RankEntry r) {
        String key = p.getUniqueId().toString();
        if (r.days() == 0) ranks.set(key, null);
        else {
            long now = System.currentTimeMillis();
            long from = r.rank().equalsIgnoreCase(ranks.getString(key + ".ranga"))
                    ? Math.max(now, ranks.getLong(key + ".koniec")) : now;
            ranks.set(key + ".ranga", r.rank());
            ranks.set(key + ".koniec", from + r.days() * 86_400_000L);
        }
        saveRanks();
    }

    private void expireRanks() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            String key = p.getUniqueId().toString();
            if (!ranks.contains(key) || ranks.getLong(key + ".koniec") > System.currentTimeMillis()) continue;
            String command = getConfig().getString("komenda-ranga-koniec", "rangi ustaw {gracz} Gracz");
            if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("{gracz}", p.getName()))) continue;
            msg(p, "&eTwoja ranga &f" + ranks.getString(key + ".ranga") + " &ewygasła.");
            ranks.set(key, null);
            saveRanks();
        }
    }

    // ---------- oferty ----------
    private List<String> offers(Category c) {
        ConfigurationSection s = getConfig().getConfigurationSection("oferty");
        if (s == null) return List.of();
        return s.getKeys(false).stream().filter(k -> c.name().equals(s.getString(k + ".kategoria"))).toList();
    }

    private Draft load(String id) {
        ConfigurationSection s = getConfig().getConfigurationSection("oferty." + id);
        if (s == null) return null;
        Draft d = new Draft();
        d.id = id;
        d.category = Category.valueOf(s.getString("kategoria"));
        d.name = s.getString("nazwa");
        d.icon = s.getItemStack("ikona");
        d.description = new ArrayList<>(s.getStringList("opis"));
        d.commands = new ArrayList<>(s.getStringList("komendy"));
        d.price = s.getLong("cena");
        d.give = s.getBoolean("daj");
        return d;
    }

    private void save(Draft d) {
        if (d.id == null) d.id = "o" + System.currentTimeMillis();
        String p = "oferty." + d.id + ".";
        getConfig().set(p + "kategoria", d.category.name());
        getConfig().set(p + "nazwa", d.name);
        getConfig().set(p + "ikona", d.icon);
        getConfig().set(p + "opis", d.description);
        getConfig().set(p + "komendy", d.commands);
        getConfig().set(p + "cena", d.price);
        getConfig().set(p + "daj", d.give);
        saveConfig();
    }

    // ---------- GUI ----------
    private void openMain(Player p) {
        Menu m = menu("main", 27, "&8Item Shop");
        int slot = 11;
        for (Category c : Category.values()) {
            m.inv.setItem(slot, item(c.icon, c.title, "&7Ofert: &f" + offers(c).size(), "&aKliknij, aby otworzyć"));
            slot += 2;
        }
        m.inv.setItem(22, item(Material.SUNFLOWER, "&bTwoje vPLN", "&f" + money(wallet(p))));
        String key = p.getUniqueId().toString();
        if (ranks.contains(key)) {
            long left = Math.max(0, ranks.getLong(key + ".koniec") - System.currentTimeMillis());
            m.inv.setItem(4, item(Material.CLOCK, "&6Twoja ranga: &f" + ranks.getString(key + ".ranga"),
                    "&7Zostało: &f" + left / 86_400_000L + " dni " + left / 3_600_000L % 24 + " godz."));
        }
        p.openInventory(m.inv);
    }

    private void openCategory(Player p, Category c) {
        boolean admin = p.hasPermission("itemshop.admin");
        Menu m = menu("category", 54, "&8Item Shop: " + c.title);
        m.category = c;
        for (String id : offers(c)) {
            if (m.ids.size() >= 45) break;
            Draft d = load(id);
            List<String> lore = new ArrayList<>(d.description);
            for (String c2 : d.commands) {
                RankEntry r = timed(c2);
                if (r != null) lore.add("&6Ranga " + r.rank() + "&7: " + (r.days() == 0 ? "na zawsze" : r.days() + " dni"));
            }
            lore.add("&8 ");
            lore.add("&7Cena: &b" + money(d.price));
            lore.add("&aKliknij, aby kupić");
            if (admin) lore.add("&eShift + prawy: edytuj");
            m.inv.setItem(m.ids.size(), item(d.icon, d.name, lore));
            m.ids.add(id);
        }
        m.inv.setItem(45, item(Material.ARROW, "&ePowrót"));
        m.inv.setItem(49, item(Material.SUNFLOWER, "&bTwoje vPLN", "&f" + money(wallet(p))));
        if (admin) m.inv.setItem(53, item(Material.EMERALD_BLOCK, "&aDodaj ofertę"));
        p.openInventory(m.inv);
    }

    private void openEditor(Player p, Draft d) {
        Menu m = menu("editor", 27, "&8Edytor oferty");
        m.draft = d;
        m.category = d.category;
        m.inv.setItem(4, item(d.icon, d.name, d.description));
        m.inv.setItem(10, item(d.icon, "&eIkona / przedmiot", List.of("&7Kliknij przedmiot w swoim ekwipunku")));
        m.inv.setItem(11, item(Material.NAME_TAG, "&eNazwa", d.name));
        m.inv.setItem(12, item(Material.WRITABLE_BOOK, "&eOpis", "&7Linie rozdzielaj znakiem |"));
        m.inv.setItem(13, item(Material.SUNFLOWER, "&eCena", "&b" + money(d.price)));
        List<String> cmds = new ArrayList<>(d.commands.stream().map(x -> {
            RankEntry r = timed(x);
            if (r == null) return "&f/" + x;
            return "&f/" + r.command() + " &7(" + (r.days() == 0 ? "na zawsze" : r.days() + " dni") + ")";
        }).toList());
        cmds.add("&aLewy: dodaj komendę");
        cmds.add("&cPrawy: usuń wszystkie");
        m.inv.setItem(14, item(new ItemStack(Material.COMMAND_BLOCK), "&eKomendy po zakupie", cmds));
        m.inv.setItem(15, item(d.give ? Material.LIME_DYE : Material.GRAY_DYE, "&eDawaj przedmiot z ikony",
                d.give ? "&aTAK" : "&cNIE"));
        m.inv.setItem(16, item(Material.GOLDEN_HELMET, "&6Dodaj rangę", "&7Wpisujesz rangę i liczbę dni"));
        m.inv.setItem(17, item(Material.TRIPWIRE_HOOK, "&bDodaj klucz", "&7Wpisujesz nazwę klucza i ilość"));
        if (d.id != null) m.inv.setItem(18, item(Material.BARRIER, "&cUsuń ofertę", "&7Shift + klik"));
        m.inv.setItem(22, item(Material.LIME_CONCRETE, "&a&lZAPISZ"));
        m.inv.setItem(26, item(Material.RED_CONCRETE, "&c&lANULUJ"));
        p.openInventory(m.inv);
    }

    private void openConfirm(Player p, Draft d) {
        Menu m = menu("confirm", 27, "&8Potwierdź zakup");
        m.id = d.id;
        m.price = d.price;
        m.category = d.category;
        m.inv.setItem(11, item(Material.LIME_CONCRETE, "&a&lKUPUJĘ", "&7Cena: &b" + money(d.price)));
        m.inv.setItem(13, item(d.icon, d.name, d.description));
        m.inv.setItem(15, item(Material.RED_CONCRETE, "&c&lANULUJ"));
        p.openInventory(m.inv);
    }

    // ---------- klikanie ----------
    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        int slot = e.getRawSlot();
        ItemStack clicked = e.getCurrentItem() == null ? null : e.getCurrentItem().clone();
        boolean own = slot >= e.getView().getTopInventory().getSize();
        ClickType click = e.getClick();
        // GUI otwieramy w nastepnym ticku
        Bukkit.getScheduler().runTask(this, () -> handle(p, m, slot, own, clicked, click));
    }

    private void handle(Player p, Menu m, int slot, boolean own, ItemStack clicked, ClickType click) {
        if (p.getOpenInventory().getTopInventory().getHolder() != m) return; // podwojne klikniecie
        boolean admin = p.hasPermission("itemshop.admin");
        switch (m.type) {
            case "main" -> {
                if (slot == 11) openCategory(p, Category.RANGI);
                else if (slot == 13) openCategory(p, Category.KLUCZE);
                else if (slot == 15) openCategory(p, Category.PAKIETY);
            }
            case "category" -> {
                if (slot == 45) openMain(p);
                else if (slot == 53 && admin) {
                    Draft d = new Draft();
                    d.category = m.category;
                    openEditor(p, d);
                } else if (slot >= 0 && slot < m.ids.size()) {
                    Draft d = load(m.ids.get(slot));
                    if (d == null) openCategory(p, m.category);
                    else if (admin && click == ClickType.SHIFT_RIGHT) openEditor(p, d);
                    else openConfirm(p, d);
                }
            }
            case "editor" -> {
                if (!admin) return;
                Draft d = m.draft;
                if (own && clicked != null && !clicked.getType().isAir()) {
                    d.icon = clicked;
                    openEditor(p, d);
                } else if (slot == 11) ask(p, d, "nazwa", "Wpisz nazwę na czacie (kolory z &).");
                else if (slot == 12) ask(p, d, "opis", "Wpisz opis. Nowa linia to znak |");
                else if (slot == 13) ask(p, d, "cena", "Wpisz cenę w vPLN, np. 19.99");
                else if (slot == 14 && click.isRightClick()) { d.commands.clear(); openEditor(p, d); }
                else if (slot == 14) ask(p, d, "komenda", "Wpisz komendę. {gracz} to nick kupującego.");
                else if (slot == 15) { d.give = !d.give; openEditor(p, d); }
                else if (slot == 16) ask(p, d, "ranga", "Wpisz rangę i liczbę dni, np. VIP 30 (bez liczby = na zawsze)");
                else if (slot == 17) ask(p, d, "klucz", "Wpisz nazwę klucza i ilość, np. vip 3");
                else if (slot == 18 && d.id != null && click.isShiftClick()) {
                    getConfig().set("oferty." + d.id, null);
                    saveConfig();
                    openCategory(p, d.category);
                } else if (slot == 22) {
                    if (d.price <= 0 || (!d.give && d.commands.isEmpty())) {
                        msg(p, "&cUstaw cenę oraz komendę albo włącz dawanie przedmiotu.");
                        return;
                    }
                    save(d);
                    openCategory(p, d.category);
                } else if (slot == 26) openCategory(p, d.category);
            }
            case "confirm" -> {
                if (slot == 11) {
                    p.closeInventory();
                    buy(p, m);
                } else if (slot == 15) openCategory(p, m.category);
            }
            default -> { }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    // ---------- wpisywanie na czacie ----------
    private void ask(Player p, Draft d, String field, String question) {
        inputs.put(p.getUniqueId(), new Input(d, field));
        p.closeInventory();
        msg(p, "&e" + question + " &7(anuluj = powrót)");
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        Input in = inputs.remove(e.getPlayer().getUniqueId());
        if (in == null) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        String value = PlainTextComponentSerializer.plainText().serialize(e.message()).trim();
        Bukkit.getScheduler().runTask(this, () -> {
            Draft d = in.draft();
            if (!value.equalsIgnoreCase("anuluj")) {
                switch (in.field()) {
                    case "nazwa" -> d.name = value;
                    case "opis" -> d.description = new ArrayList<>(Arrays.asList(value.split("\\|")));
                    case "komenda" -> d.commands.add(value.replaceFirst("^/", ""));
                    case "ranga" -> {
                        String rank = value;
                        int days = 0;
                        if (value.matches(".+\\s+\\d{1,4}")) { // ostatnie slowo to dni
                            days = Integer.parseInt(value.substring(value.lastIndexOf(' ') + 1));
                            rank = value.substring(0, value.lastIndexOf(' ')).trim();
                        }
                        String command = getConfig().getString("komenda-ranga", "rangi ustaw {gracz} {nazwa}")
                                .replace("{nazwa}", rank);
                        d.commands.add("@" + days + "@" + rank.replace("@", "") + "@" + command);
                    }
                    case "klucz" -> {
                        String key = value, amount = "1";
                        if (value.matches(".+\\s+\\d+")) { // ostatnie slowo to ilosc
                            amount = value.substring(value.lastIndexOf(' ') + 1);
                            key = value.substring(0, value.lastIndexOf(' ')).trim();
                        }
                        String template = getConfig().getString("komenda-klucz", "create daj {gracz} {nazwa}");
                        if (!template.contains("{ilosc}")) template += " {ilosc}";
                        d.commands.add(template.replace("{nazwa}", key).replace("{ilosc}", amount));
                    }
                    case "cena" -> {
                        long price = parsePrice(value);
                        if (price > 0) d.price = price;
                        else msg(p, "&cZła cena.");
                    }
                    default -> { }
                }
            }
            openEditor(p, d);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) { inputs.remove(e.getPlayer().getUniqueId()); }

    // ---------- zakup ----------
    private long wallet(Player p) {
        try {
            return (long) balance.invoke(board, p.getUniqueId(), "vpln");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean pay(Player p, long newBalance) {
        try {
            setBalance.invoke(board, p.getUniqueId(), "vpln", newBalance);
            return true;
        } catch (Exception e) {
            getLogger().warning(e.toString());
            return false;
        }
    }

    private void buy(Player p, Menu m) {
        Draft d = load(m.id);
        if (d == null || d.price != m.price) { msg(p, "&cTa oferta się zmieniła."); return; }
        if (d.give) {
            Inventory test = Bukkit.createInventory(null, 36);
            test.setContents(Arrays.stream(p.getInventory().getStorageContents())
                    .map(i -> i == null ? null : i.clone()).toArray(ItemStack[]::new));
            if (!test.addItem(d.icon.clone()).isEmpty()) { msg(p, "&cZrób miejsce w ekwipunku."); return; }
        }
        long have = wallet(p);
        if (have < d.price) { msg(p, "&cBrakuje Ci " + money(d.price - have) + "."); return; }
        if (!pay(p, have - d.price)) { msg(p, "&cBłąd płatności."); return; }

        int done = 0;
        boolean failed = false;
        for (String entry : d.commands) {
            RankEntry r = timed(entry);
            String command = r == null ? entry : r.command();
            if (Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("{gracz}", p.getName()))) {
                done++;
                if (r != null) remember(p, r);
            } else failed = true;
        }
        if (failed && done == 0) { // nic nie wydane - zwrot
            pay(p, wallet(p) + d.price);
            log(p, d, "BLAD-ZWROT");
            msg(p, "&cZakup się nie udał, vPLN wróciły na konto.");
            return;
        }
        if (d.give) p.getInventory().addItem(d.icon.clone());
        log(p, d, failed ? "CZESCIOWY-BLAD" : "OK");
        if (failed) msg(p, "&cCzęść nagrody nie została wydana, zgłoś się do administracji.");
        else msg(p, "&aDziękujemy za zakup! Zostało: &b" + money(have - d.price));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1, 1.4f);
    }

    private void log(Player p, Draft d, String status) {
        String line = LocalDateTime.now() + " " + status + " " + p.getName() + " " + p.getUniqueId()
                + " oferta=" + d.name + " cena=" + money(d.price) + System.lineSeparator();
        try {
            Files.writeString(getDataFolder().toPath().resolve("zakupy.log"), line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            getLogger().warning("Nie zapisano logu: " + line);
        }
    }

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (s instanceof Player p) openMain(p);
        else msg(s, "Tylko dla graczy.");
        return true;
    }
}
