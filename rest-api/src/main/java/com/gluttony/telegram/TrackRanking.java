package com.gluttony.telegram;

import java.text.Normalizer;
import java.util.*;
import static com.gluttony.telegram.SoundCloudSearch.Track;

final class TrackRanking {
    private TrackRanking() {}

    // Keep SoundCloud's order for ties, including queries with no literal word matches.
    static List<Track> best(String query, List<Track> tracks, int limit) {
        String normalized = normalize(query);
        if (normalized.isEmpty()) return tracks.stream().limit(limit).toList();
        var terms = Arrays.stream(normalized.split(" ")).distinct().toList();
        record Match(Track track, int score) {}
        return tracks.stream().map(t -> {
            String title = normalize(t.title());
            String label = normalize(t.label());
            String[] words = label.split(" ");
            int score = title.equals(normalized) || label.equals(normalized) ? 20 : 0;
            for (String term : terms) {
                int best = 0;
                for (String word : words) {
                    if (word.equals(term)) { best = 5; break; }
                    if (term.length() >= 2 && word.startsWith(term)) best = Math.max(best, 4);
                    else if (term.length() >= 4 && near(term, word)) best = Math.max(best, 3);
                    else if (term.length() >= 3 && word.contains(term)) best = Math.max(best, 2);
                }
                score += best;
            }
            return new Match(t, score);
        }).sorted(Comparator.comparingInt(Match::score).reversed()).limit(limit).map(Match::track).toList();
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replace("и\u0306", "й")
                .replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    // One insertion, deletion, substitution or swapped adjacent pair.
    private static boolean near(String a, String b) {
        if (a.length() > b.length()) return near(b, a);
        if (b.length() - a.length() > 1) return false;
        int i = 0;
        while (i < a.length() && a.charAt(i) == b.charAt(i)) i++;
        if (i == a.length()) return true;
        if (a.length() != b.length()) return a.regionMatches(i, b, i + 1, a.length() - i);
        return a.regionMatches(i + 1, b, i + 1, a.length() - i - 1)
                || (i + 1 < a.length() && a.charAt(i) == b.charAt(i + 1) && a.charAt(i + 1) == b.charAt(i)
                && a.regionMatches(i + 2, b, i + 2, a.length() - i - 2));
    }
}
