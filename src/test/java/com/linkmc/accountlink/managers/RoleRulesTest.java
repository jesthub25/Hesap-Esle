package com.linkmc.accountlink.managers;

import com.linkmc.accountlink.managers.ConfigManager.RoleInfo;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class RoleRulesTest {

    @Test
    public void parsesDurations() {
        assertEquals(0L, ConfigManager.parseDuration("0"));
        assertEquals(0L, ConfigManager.parseDuration(""));
        assertEquals(2592000L, ConfigManager.parseDuration("30d"));
        assertEquals(2592000L, ConfigManager.parseDuration(" 30D "));
        assertEquals(7200L, ConfigManager.parseDuration("2h"));
        assertEquals(1800L, ConfigManager.parseDuration("30m"));
        assertEquals(604800L, ConfigManager.parseDuration("1w"));
        assertEquals(45L, ConfigManager.parseDuration("45"));
    }

    @Test
    public void rejectsInvalidDurationsInsteadOfTreatingThemAsPermanent() {
        for (String bad : new String[]{"30 gun", "d", "-5d", "1d2h", "99999999999d"}) {
            assertEquals(bad, -1L, ConfigManager.parseDuration(bad));
        }
    }

    @Test
    public void longestDurationWinsWhenGroupsShareARole() {
        Map<String, RoleInfo> mapping = new HashMap<>();
        mapping.put("vip", new RoleInfo("A", 100));
        mapping.put("mvip", new RoleInfo("A", 500));
        mapping.put("medya", new RoleInfo("A", 0));
        mapping.put("sponsor", new RoleInfo("B", 50));

        assertEquals(Collections.singletonMap("A", 500L),
                RoleSyncManager.desiredRoles(new HashSet<>(Arrays.asList("vip", "mvip", "default")), mapping));
        assertEquals("0 = sonsuz", Collections.singletonMap("A", 0L),
                RoleSyncManager.desiredRoles(new HashSet<>(Arrays.asList("vip", "medya")), mapping));
    }
}
