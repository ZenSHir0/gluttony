package com.gluttony.telegram;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class VkLoginTest {
    private final ObjectMapper json = new ObjectMapper();
    private final VkLogin vk = new VkLogin("123", "https://example.org", (url, form) -> {
        if (url.endsWith("/auth")) {
            assertEquals("authcode", form.get("code"));
            assertEquals("https://example.org/vk/callback", form.get("redirect_uri"));
            assertEquals(43, form.get("code_verifier").length());
            return json.createObjectNode().put("access_token", "private").put("user_id", 45).put("expires_in", 600);
        }
        assertEquals("45", form.get("owner_id"));
        assertEquals("private", form.get("access_token"));
        if (url.endsWith("/audio.get")) return json.readTree("""
                {"response":{"count":12,"items":[{"artist":"Artist","title":"Track","url":"secret"}]}}
                """);
        return json.readTree("""
                {"error":{"error_code":15,"error_msg":"private"}}
                """);
    }, Clock.systemUTC());

    private Map<String,String> start() {
        String url = vk.begin();
        assertTrue(url.contains("code_challenge_method=S256"));
        String state = url.split("state=")[1].split("&")[0];
        return Map.of("state",state, "device_id","device", "code","authcode");
    }

    @Test
    void oneTimeConfirmationAndMetadataOnly() throws Exception {
        var query = start();
        assertEquals(400, vk.callback(Map.of()).getStatusCode().value());
        var result = vk.callback(query);
        assertEquals(200, result.getStatusCode().value());
        assertEquals("no-store", result.getHeaders().getCacheControl());
        assertEquals(400, vk.callback(query).getStatusCode().value());
        assertTrue(vk.command("/vk_music").contains("/vk_login"));
        String command = result.getBody().substring(result.getBody().indexOf("/vk_confirm"));
        assertTrue(vk.command(command).contains("VK ID 45"));
        assertFalse(vk.command(command).contains("VK ID 45"));
        String tracks = vk.command("/vk_music");
        assertTrue(tracks.contains("Artist — Track"));
        assertFalse(tracks.contains("secret"));
        String lists = vk.command("/vk_playlists");
        assertTrue(lists.contains("ошибка 15"));
        assertFalse(lists.contains("private"));
        vk.command("/vk_logout");
        assertTrue(vk.command("/vk_music").contains("/vk_login"));
    }

    @Test
    void newLoginAndLogoutInvalidateOldLinks() throws Exception {
        var old = start();
        var current = start();
        assertEquals(400, vk.callback(old).getStatusCode().value());
        vk.command("/vk_logout");
        assertEquals(400, vk.callback(current).getStatusCode().value());
        assertNull(new VkLogin("", "").begin());
    }
}
