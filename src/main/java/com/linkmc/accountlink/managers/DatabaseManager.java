package com.linkmc.accountlink.managers;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SQLite erisimi. Ana thread, JDA ve scheduler thread'leri ayni baglantiyi kullandigi icin
 * baglantiya dokunan tum metotlar synchronized'dir.
 */
public class DatabaseManager {

    private final File dbFile;
    private final Logger logger;
    private Connection connection;
    private boolean closed;

    /** Tab tamamlama icin esli oyuncu adlari; ana thread'de DB sorgusu yapilmasini onler. */
    private final Map<UUID, String> linkedNames = new ConcurrentHashMap<>();

    public DatabaseManager(File dataFolder, Logger logger) {
        this.dbFile = new File(dataFolder, "accounts.db");
        this.logger = logger;
    }

    // ---------------------------------------------------------------
    //  Baglanti ve sema
    // ---------------------------------------------------------------

    public synchronized void init() throws SQLException {
        File folder = dbFile.getParentFile();
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new SQLException("Klasor olusturulamadi: " + folder);
        }
        try {
            // Surucu sunucu jar'inda (CraftBukkit/Paper) hazir gelir
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC surucusu bulunamadi!", e);
        }

        try (Statement st = conn().createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS linked_accounts ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "discord_id TEXT NOT NULL UNIQUE,"
                    + "discord_name TEXT,"
                    + "link_date TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                    + "mc_name TEXT)");
            st.execute("CREATE TABLE IF NOT EXISTS link_codes ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "code TEXT UNIQUE NOT NULL,"
                    + "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                    + "expires_at TIMESTAMP NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS role_expirations ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "uuid TEXT NOT NULL,"
                    + "discord_id TEXT NOT NULL,"
                    + "role_id TEXT NOT NULL,"
                    + "granted_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                    + "expires_at TIMESTAMP NOT NULL,"
                    + "expired INTEGER NOT NULL DEFAULT 0,"
                    + "UNIQUE(uuid, role_id))");
            st.execute("CREATE TABLE IF NOT EXISTS discord_reward_history ("
                    + "discord_id TEXT PRIMARY KEY,"
                    + "first_mc_name TEXT,"
                    + "first_uuid TEXT,"
                    + "reward_date TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE TABLE IF NOT EXISTS pending_rewards ("
                    + "uuid TEXT PRIMARY KEY,"
                    + "discord_id TEXT NOT NULL,"
                    + "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_expires ON role_expirations(expires_at)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_reward_uuid ON discord_reward_history(first_uuid)");
        }

        // v1.0 veritabanlarini yukselt
        addColumnIfMissing("linked_accounts", "mc_name", "TEXT");
        addColumnIfMissing("role_expirations", "expired", "INTEGER NOT NULL DEFAULT 0");

        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT uuid, mc_name FROM linked_accounts WHERE mc_name IS NOT NULL");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) linkedNames.put(UUID.fromString(rs.getString(1)), rs.getString(2));
        }
    }

    private void addColumnIfMissing(String table, String column, String definition) throws SQLException {
        try (Statement st = conn().createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) return;
            }
        }
        try (Statement st = conn().createStatement()) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    private Connection conn() throws SQLException {
        // Kapanistan sonra gelen gec bir async gorev dosyayi yeniden acip kilitlemesin
        if (closed) throw new SQLException("Database kapali");
        if (connection == null || connection.isClosed()) {
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
            try (Statement st = connection.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000");
                st.execute("PRAGMA foreign_keys = OFF"); // sure kayitlari esleme silinince de kalmali
            }
        }
        return connection;
    }

    public synchronized void close() {
        closed = true;
        if (connection == null) return;
        try {
            connection.close();
        } catch (SQLException e) {
            logger.log(Level.WARNING, "Database kapatilamadi", e);
        }
    }

    // ---------------------------------------------------------------
    //  Hesaplar
    // ---------------------------------------------------------------

    public LinkedAccount getAccount(UUID uuid) {
        return findAccount("uuid = ?", uuid.toString());
    }

    public LinkedAccount getAccountByDiscord(String discordId) {
        return findAccount("discord_id = ?", discordId);
    }

    public LinkedAccount getAccountByName(String mcName) {
        return findAccount("mc_name = ? COLLATE NOCASE", mcName);
    }

    private synchronized LinkedAccount findAccount(String where, String value) {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT uuid, discord_id, discord_name, mc_name FROM linked_accounts WHERE " + where)) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readAccount(rs) : null;
            }
        } catch (SQLException e) {
            throw fail("Hesap okunamadi", e);
        }
    }

    public synchronized List<LinkedAccount> getAllAccounts() {
        List<LinkedAccount> accounts = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT uuid, discord_id, discord_name, mc_name FROM linked_accounts");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) accounts.add(readAccount(rs));
        } catch (SQLException e) {
            throw fail("Hesaplar okunamadi", e);
        }
        return accounts;
    }

    private static LinkedAccount readAccount(ResultSet rs) throws SQLException {
        return new LinkedAccount(UUID.fromString(rs.getString("uuid")), rs.getString("discord_id"),
                rs.getString("discord_name"), rs.getString("mc_name"));
    }

    /**
     * Kodu tuketip hesaplari tek transaction icinde esler; ayni kod veya ayni Discord hesabi
     * iki kez kullanilamaz.
     */
    public synchronized LinkResult linkWithCode(String code, String discordId, String discordName) {
        try {
            return inTransaction(() -> {
                UUID uuid = findUuidByCode(code);
                if (uuid == null) return new LinkResult(LinkResult.Status.INVALID_CODE, null);
                if (getAccountByDiscord(discordId) != null) {
                    return new LinkResult(LinkResult.Status.DISCORD_ALREADY_LINKED, uuid);
                }
                update("DELETE FROM link_codes WHERE uuid = ?", uuid.toString());
                if (getAccount(uuid) != null) {
                    return new LinkResult(LinkResult.Status.MINECRAFT_ALREADY_LINKED, uuid);
                }
                update("INSERT INTO linked_accounts (uuid, discord_id, discord_name) VALUES (?, ?, ?)",
                        uuid.toString(), discordId, discordName);
                return new LinkResult(LinkResult.Status.SUCCESS, uuid);
            });
        } catch (SQLException e) {
            throw fail("Esleme kaydedilemedi", e);
        }
    }

    /** @return silinen esleme, zaten yoksa null */
    public synchronized LinkedAccount unlink(UUID uuid) {
        try {
            LinkedAccount removed = inTransaction(() -> {
                LinkedAccount account = getAccount(uuid);
                if (account == null) return null;
                update("DELETE FROM linked_accounts WHERE uuid = ?", uuid.toString());
                update("DELETE FROM pending_rewards WHERE uuid = ?", uuid.toString());
                // role_expirations bilerek kalir: kaldir + yeniden esle ile sure sifirlanamasin
                return account;
            });
            linkedNames.remove(uuid);
            return removed;
        } catch (SQLException e) {
            throw fail("Esleme silinemedi", e);
        }
    }

    /** Esli oyuncunun adini gunceller; esli degilse etkisizdir. */
    public synchronized void updateName(UUID uuid, String mcName) {
        if (mcName == null || mcName.equals(linkedNames.get(uuid))) return;
        try {
            int changed = update("UPDATE linked_accounts SET mc_name = ? WHERE uuid = ?", mcName, uuid.toString());
            if (changed == 0) return;
            // Ad el degistirdiyse eski sahibinin kaydi artik bu adla bulunmasin
            update("UPDATE linked_accounts SET mc_name = NULL WHERE mc_name = ? COLLATE NOCASE AND uuid <> ?",
                    mcName, uuid.toString());
            linkedNames.entrySet().removeIf(e -> e.getValue().equalsIgnoreCase(mcName));
            linkedNames.put(uuid, mcName);
        } catch (SQLException e) {
            throw fail("Oyuncu adi guncellenemedi", e);
        }
    }

    /** Bellekten okur, ana thread'de cagrilabilir. */
    public Collection<String> getLinkedNames() {
        return Collections.unmodifiableCollection(linkedNames.values());
    }

    // ---------------------------------------------------------------
    //  Kodlar
    // ---------------------------------------------------------------

    public synchronized String getCode(UUID uuid) {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT code FROM link_codes WHERE uuid = ? AND expires_at > datetime('now')")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw fail("Kod okunamadi", e);
        }
    }

    /** @return kod baska bir oyuncuda kullaniliyorsa false */
    public synchronized boolean saveCode(UUID uuid, String code, int expireMinutes) {
        try {
            return inTransaction(() -> {
                update("DELETE FROM link_codes WHERE uuid = ? OR expires_at <= datetime('now')", uuid.toString());
                return update("INSERT OR IGNORE INTO link_codes (uuid, code, expires_at) "
                        + "VALUES (?, ?, datetime('now', ?))",
                        uuid.toString(), code.toUpperCase(Locale.ROOT), "+" + expireMinutes + " minutes") > 0;
            });
        } catch (SQLException e) {
            throw fail("Kod kaydedilemedi", e);
        }
    }

    private UUID findUuidByCode(String code) throws SQLException {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT uuid FROM link_codes WHERE code = ? AND expires_at > datetime('now')")) {
            ps.setString(1, code.toUpperCase(Locale.ROOT));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? UUID.fromString(rs.getString(1)) : null;
            }
        }
    }

    // ---------------------------------------------------------------
    //  Rol sureleri
    // ---------------------------------------------------------------

    /** Oyuncunun sure sayaclari: rol ID -> suresi doldu mu. */
    public synchronized Map<String, Boolean> getRoleTimers(UUID uuid) {
        Map<String, Boolean> timers = new HashMap<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT role_id, (expired = 1 OR expires_at <= datetime('now')) "
                        + "FROM role_expirations WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) timers.put(rs.getString(1), rs.getInt(2) != 0);
            }
        } catch (SQLException e) {
            throw fail("Rol sureleri okunamadi", e);
        }
        return timers;
    }

    /** Sayac yoksa baslatir. Var olan sayaca dokunmaz; aksi halde sure hic dolmaz. */
    public synchronized void startRoleTimer(UUID uuid, String discordId, String roleId, long seconds) {
        try {
            update("INSERT OR IGNORE INTO role_expirations (uuid, discord_id, role_id, expires_at) "
                    + "VALUES (?, ?, ?, datetime('now', ?))",
                    uuid.toString(), discordId, roleId, "+" + seconds + " seconds");
        } catch (SQLException e) {
            throw fail("Rol suresi kaydedilemedi", e);
        }
    }

    public synchronized void deleteRoleTimer(UUID uuid, String roleId) {
        try {
            update("DELETE FROM role_expirations WHERE uuid = ? AND role_id = ?", uuid.toString(), roleId);
        } catch (SQLException e) {
            throw fail("Rol suresi silinemedi", e);
        }
    }

    /**
     * Suresi yeni dolan sayaclari "doldu" olarak isaretleyip doner. Kayit silinmez: oyuncu
     * LuckPerms grubunda kaldigi surece rolun geri verilmesini bu isaret engeller.
     */
    public synchronized List<ExpiredRole> markExpiredRoles() {
        List<ExpiredRole> expired = new ArrayList<>();
        try {
            inTransaction(() -> {
                try (PreparedStatement ps = conn().prepareStatement(
                        "SELECT id, uuid, role_id FROM role_expirations "
                                + "WHERE expired = 0 AND expires_at <= datetime('now')");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        expired.add(new ExpiredRole(rs.getLong(1), UUID.fromString(rs.getString(2)), rs.getString(3)));
                    }
                }
                for (ExpiredRole role : expired) {
                    update("UPDATE role_expirations SET expired = 1 WHERE id = ?", String.valueOf(role.id));
                }
                return null;
            });
        } catch (SQLException e) {
            throw fail("Dolan rol sureleri islenemedi", e);
        }
        return expired;
    }

    /** Eslemesi kaldirilmis ama hala sayaci olan oyuncular. */
    public synchronized List<UUID> getUnlinkedTimerOwners() {
        List<UUID> owners = new ArrayList<>();
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT DISTINCT uuid FROM role_expirations WHERE uuid NOT IN (SELECT uuid FROM linked_accounts)");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) owners.add(UUID.fromString(rs.getString(1)));
        } catch (SQLException e) {
            throw fail("Rol sureleri okunamadi", e);
        }
        return owners;
    }

    // ---------------------------------------------------------------
    //  Oduller
    // ---------------------------------------------------------------

    /** Discord hesabi VEYA Minecraft hesabi daha once odul aldiysa true. */
    public synchronized boolean hasReceivedReward(String discordId, UUID uuid) {
        try (PreparedStatement ps = conn().prepareStatement(
                "SELECT 1 FROM discord_reward_history WHERE discord_id = ? OR first_uuid = ?")) {
            ps.setString(1, discordId);
            ps.setString(2, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw fail("Odul gecmisi okunamadi", e);
        }
    }

    public synchronized void addPendingReward(UUID uuid, String discordId) {
        try {
            update("INSERT OR REPLACE INTO pending_rewards (uuid, discord_id) VALUES (?, ?)",
                    uuid.toString(), discordId);
        } catch (SQLException e) {
            throw fail("Bekleyen odul kaydedilemedi", e);
        }
    }

    public synchronized boolean hasPendingReward(UUID uuid) {
        try (PreparedStatement ps = conn().prepareStatement("SELECT 1 FROM pending_rewards WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw fail("Bekleyen odul okunamadi", e);
        }
    }

    /**
     * Bekleyen odulu tuketip gecmise yazar. Odul komutu yalnizca true donerse calistirilmalidir;
     * boylece ayni odul iki kez verilemez.
     */
    public synchronized boolean claimPendingReward(UUID uuid, String mcName) {
        try {
            return inTransaction(() -> {
                String discordId;
                try (PreparedStatement ps = conn().prepareStatement(
                        "SELECT discord_id FROM pending_rewards WHERE uuid = ?")) {
                    ps.setString(1, uuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) return false;
                        discordId = rs.getString(1);
                    }
                }
                update("DELETE FROM pending_rewards WHERE uuid = ?", uuid.toString());
                if (hasReceivedReward(discordId, uuid)) return false;
                update("INSERT INTO discord_reward_history (discord_id, first_mc_name, first_uuid) VALUES (?, ?, ?)",
                        discordId, mcName, uuid.toString());
                return true;
            });
        } catch (SQLException e) {
            throw fail("Odul kaydedilemedi", e);
        }
    }

    // ---------------------------------------------------------------
    //  Yardimcilar
    // ---------------------------------------------------------------

    private interface SqlWork<T> {
        T run() throws SQLException;
    }

    private <T> T inTransaction(SqlWork<T> work) throws SQLException {
        Connection c = conn();
        c.setAutoCommit(false);
        boolean committed = false;
        try {
            T result = work.run();
            c.commit();
            committed = true;
            return result;
        } finally {
            if (!committed) {
                try { c.rollback(); } catch (SQLException e) { logger.log(Level.WARNING, "Rollback basarisiz", e); }
            }
            c.setAutoCommit(true);
        }
    }

    private int update(String sql, String... params) throws SQLException {
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setString(i + 1, params[i]);
            return ps.executeUpdate();
        }
    }

    /** Hata "kayit yok" gibi yorumlanmasin diye yutulmaz, cagirana iletilir. */
    private DatabaseException fail(String message, SQLException cause) {
        return new DatabaseException(message + ": " + cause.getMessage(), cause);
    }

    // ---------------------------------------------------------------
    //  Veri siniflari
    // ---------------------------------------------------------------

    public static final class DatabaseException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        DatabaseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class LinkedAccount {
        public final UUID uuid;
        public final String discordId;
        public final String discordName;
        public final String mcName;

        LinkedAccount(UUID uuid, String discordId, String discordName, String mcName) {
            this.uuid = uuid;
            this.discordId = discordId;
            this.discordName = discordName;
            this.mcName = mcName;
        }

        /** "isim (id)" */
        public String getDiscordInfo() {
            return (discordName != null ? discordName : "?") + " (" + discordId + ")";
        }
    }

    public static final class LinkResult {
        public enum Status { SUCCESS, INVALID_CODE, DISCORD_ALREADY_LINKED, MINECRAFT_ALREADY_LINKED }

        public final Status status;
        public final UUID uuid;

        LinkResult(Status status, UUID uuid) {
            this.status = status;
            this.uuid = uuid;
        }
    }

    public static final class ExpiredRole {
        final long id;
        public final UUID uuid;
        public final String roleId;

        ExpiredRole(long id, UUID uuid, String roleId) {
            this.id = id;
            this.uuid = uuid;
            this.roleId = roleId;
        }
    }
}
