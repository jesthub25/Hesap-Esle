package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.managers.DatabaseManager.LinkResult;
import com.linkmc.accountlink.managers.DatabaseManager.LinkResult.Status;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DatabaseManagerTest {

    private static final UUID STEVE = UUID.randomUUID();
    private static final UUID ALEX = UUID.randomUUID();

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private DatabaseManager db;

    @Before
    public void open() throws Exception {
        db = new DatabaseManager(folder.getRoot(), Logger.getLogger("test"));
        db.init();
    }

    @After
    public void close() {
        db.close();
    }

    private void link(UUID uuid, String discordId) {
        String code = "C" + discordId;
        assertTrue(db.saveCode(uuid, code, 5));
        assertEquals(Status.SUCCESS, db.linkWithCode(code, discordId, "user" + discordId).status);
    }

    private void sql(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + new File(folder.getRoot(), "accounts.db"));
             Statement st = c.createStatement()) {
            st.executeUpdate(sql);
        }
    }

    @Test
    public void codeWorksOnceAndIsCaseInsensitive() {
        db.saveCode(STEVE, "ABC234", 5);
        assertEquals("ABC234", db.getCode(STEVE));
        LinkResult result = db.linkWithCode("abc234", "1", "steve");
        assertEquals(Status.SUCCESS, result.status);
        assertEquals(STEVE, result.uuid);
        assertEquals("steve (1)", db.getAccount(STEVE).getDiscordInfo());
        assertEquals(Status.INVALID_CODE, db.linkWithCode("ABC234", "2", "x").status);
    }

    @Test
    public void expiredCodeIsRejected() throws Exception {
        db.saveCode(STEVE, "ABC234", 5);
        sql("UPDATE link_codes SET expires_at = datetime('now', '-1 seconds')");
        assertNull(db.getCode(STEVE));
        assertEquals(Status.INVALID_CODE, db.linkWithCode("ABC234", "1", "x").status);
    }

    @Test
    public void codeOfAnotherPlayerIsNotOverwritten() {
        assertTrue(db.saveCode(STEVE, "ABC234", 5));
        assertFalse(db.saveCode(ALEX, "ABC234", 5));
        assertEquals("ABC234", db.getCode(STEVE));
    }

    @Test
    public void existingLinksAreNeverReplaced() {
        link(STEVE, "1");
        db.saveCode(ALEX, "ALEX23", 5);
        assertEquals(Status.DISCORD_ALREADY_LINKED, db.linkWithCode("ALEX23", "1", "x").status);
        db.saveCode(STEVE, "STEVE2", 5);
        assertEquals(Status.MINECRAFT_ALREADY_LINKED, db.linkWithCode("STEVE2", "2", "x").status);
        assertEquals("1", db.getAccount(STEVE).discordId);
    }

    @Test
    public void concurrentUseOfOneCodeLinksOnce() throws Exception {
        db.saveCode(STEVE, "ABC234", 5);
        AtomicInteger success = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 40; i++) {
            String id = String.valueOf(i);
            pool.execute(() -> {
                if (db.linkWithCode("ABC234", id, "x").status == Status.SUCCESS) success.incrementAndGet();
            });
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertEquals(1, success.get());
    }

    @Test
    public void repeatedSyncDoesNotExtendTimer() throws Exception {
        link(STEVE, "1");
        db.startRoleTimer(STEVE, "1", "role", 100);
        sql("UPDATE role_expirations SET expires_at = datetime('now', '-1 seconds')");
        db.startRoleTimer(STEVE, "1", "role", 100);
        assertEquals(Collections.singletonMap("role", true), db.getRoleTimers(STEVE));
        assertEquals(1, db.markExpiredRoles().size());
        assertEquals("ikinci kez bildirilmemeli", 0, db.markExpiredRoles().size());
        assertEquals(Collections.singletonMap("role", true), db.getRoleTimers(STEVE));
    }

    @Test
    public void sameRoleExpiringForSeveralPlayersReturnsAll() throws Exception {
        link(STEVE, "1");
        link(ALEX, "2");
        db.startRoleTimer(STEVE, "1", "role", 100);
        db.startRoleTimer(ALEX, "2", "role", 100);
        sql("UPDATE role_expirations SET expires_at = datetime('now', '-1 seconds')");
        assertEquals(2, db.markExpiredRoles().size());
    }

    @Test
    public void unlinkKeepsTimers() {
        link(STEVE, "1");
        db.startRoleTimer(STEVE, "1", "role", 100);
        assertNotNull(db.unlink(STEVE));
        assertNull(db.unlink(STEVE));
        assertEquals(Collections.singletonList(STEVE), db.getUnlinkedTimerOwners());
        link(STEVE, "2");
        assertEquals(Collections.singletonMap("role", false), db.getRoleTimers(STEVE));
        assertTrue(db.getUnlinkedTimerOwners().isEmpty());
    }

    @Test
    public void rewardIsGivenOncePerDiscordAndPerMinecraftAccount() {
        link(STEVE, "1");
        db.addPendingReward(STEVE, "1");
        assertTrue(db.claimPendingReward(STEVE, "Steve"));
        assertFalse(db.claimPendingReward(STEVE, "Steve"));

        assertTrue("ayni MC, farkli Discord", db.hasReceivedReward("2", STEVE));
        assertTrue("ayni Discord, farkli MC", db.hasReceivedReward("1", ALEX));
        assertFalse(db.hasReceivedReward("2", ALEX));

        db.addPendingReward(STEVE, "2");
        assertFalse(db.claimPendingReward(STEVE, "Steve"));
    }

    @Test
    public void namesFollowThePlayer() {
        link(STEVE, "1");
        link(ALEX, "2");
        db.updateName(STEVE, "Steve");
        assertEquals(STEVE, db.getAccountByName("sTeVe").uuid);
        db.updateName(ALEX, "steve"); // ad el degistirdi
        assertEquals(ALEX, db.getAccountByName("Steve").uuid);
        assertEquals(1, db.getLinkedNames().size());
        db.unlink(ALEX);
        assertTrue(db.getLinkedNames().isEmpty());
        db.updateName(UUID.randomUUID(), "Yabanci");
        assertTrue("esli olmayan listeye girmemeli", db.getLinkedNames().isEmpty());
    }

    @Test
    public void upgradesVersion10Database() throws Exception {
        db.close();
        File dir = folder.newFolder("eski");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + new File(dir, "accounts.db"));
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE linked_accounts (uuid TEXT PRIMARY KEY, discord_id TEXT NOT NULL UNIQUE,"
                    + " discord_name TEXT, link_date TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
            st.execute("CREATE TABLE role_expirations (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL,"
                    + " discord_id TEXT NOT NULL, role_id TEXT NOT NULL,"
                    + " granted_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, expires_at TIMESTAMP NOT NULL,"
                    + " FOREIGN KEY (uuid) REFERENCES linked_accounts(uuid) ON DELETE CASCADE, UNIQUE(uuid, role_id))");
            st.execute("INSERT INTO linked_accounts (uuid, discord_id) VALUES ('" + STEVE + "', '1')");
            st.execute("INSERT INTO role_expirations (uuid, discord_id, role_id, expires_at)"
                    + " VALUES ('" + STEVE + "', '1', 'role', datetime('now', '-1 seconds'))");
        }
        db = new DatabaseManager(dir, Logger.getLogger("test"));
        db.init();
        assertEquals("? (1)", db.getAccount(STEVE).getDiscordInfo());
        assertEquals(1, db.markExpiredRoles().size());
        db.unlink(STEVE);
        assertEquals("sure kaydi esleme ile silinmemeli", 1, db.getRoleTimers(STEVE).size());

        db.close();
        db = new DatabaseManager(dir, Logger.getLogger("test"));
        db.init(); // ikinci acilis sorunsuz olmali
    }

    @Test(expected = DatabaseManager.DatabaseException.class)
    public void closedDatabaseIsNotReopened() {
        db.close();
        db.getAccount(STEVE);
    }
}
