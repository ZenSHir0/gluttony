package com.gluttony.telegram;

import com.gluttony.core.Messages;
import java.util.*;
import static com.gluttony.core.Messages.text;

final class BotMenu {
    private static boolean valid(String page) {
        return page.matches("[a-z0-9_-]{1,48}") && Messages.has("menu." + page + ".title")
                && Messages.has("menu." + page + ".body");
    }

    static boolean known(String page) {
        return page.equals("home") || valid(page) && Messages.has("menu." + page + ".button");
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static Map<String,Object> screen(long chat, long message, String page, String firstName) {
        var rows = new ArrayList<List<Map<String,String>>>();
        if (page.equals("home")) {
            for (String line : text("menu.rows").split(";")) {
                var row = new ArrayList<Map<String,String>>();
                for (String item : line.split(",")) {
                    String key = item.strip();
                    if (known(key) && !key.equals("home"))
                        row.add(Map.of("text", text("menu." + key + ".button"), "callback_data", "menu:" + key));
                }
                if (!row.isEmpty()) rows.add(row);
            }
        } else {
            rows.add(List.of(Map.of("text", text("menu.back"), "callback_data", "menu:home")));
        }
        String name = firstName.isBlank() ? "" : text("menu.name").replace("{firstName}", firstName.strip().replaceAll("\\R", " "));
        String title = text("menu." + page + ".title").replace("{name}", name);
        var data = new HashMap<String,Object>();
        data.put("chat_id", chat);
        if (message > 0) data.put("message_id", message);
        data.put("text", "<b>" + escape(title) + "</b>\n\n" + escape(text("menu." + page + ".body")));
        data.put("parse_mode", "HTML");
        data.put("reply_markup", Map.of("inline_keyboard", rows));
        return data;
    }
}
