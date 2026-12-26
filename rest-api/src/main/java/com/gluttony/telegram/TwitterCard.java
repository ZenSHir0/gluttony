package com.gluttony.telegram;

import com.gluttony.core.Extractor.Post;
import com.gluttony.core.Messages;
import static com.gluttony.telegram.BotMenu.escape;
import java.util.ArrayList;
import java.util.List;

final class TwitterCard {

    static List<String> render(Post post) {
        if (post == null) return List.of();
        String handle = post.handle().matches("[A-Za-z0-9_]{1,15}") ? post.handle() : "";
        String name = post.name().replaceAll("\\R", " ").strip();
        if (name.length() > 150) name = name.substring(0, name.offsetByCodePoints(0, 70)) + "…";
        String header = "<b>" + escape(Messages.text("twitter.brand")) + (name.isBlank() ? "" : "  ·  " + escape(name)) + "</b>";
        if (!handle.isEmpty()) header += "  <a href=\"https://x.com/" + handle + "\">@" + handle + "</a>";
        String url = "https://x.com/" + (handle.isEmpty() ? "i" : handle) + "/status/" + post.id();
        String footer = "<a href=\"" + url + "\">" + escape(Messages.text("twitter.source")) + "</a>";
        String text = post.text();
        var cards = new ArrayList<String>();
        int start = 0;
        do {
            int end = Math.min(start + 3800, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            String body = escape(text.substring(start, end));
            cards.add(header + "\n\n" + (body.isEmpty() ? "" : body + "\n\n") + footer);
            start = end;
        } while (start < text.length());
        return cards;
    }
}
