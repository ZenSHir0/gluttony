package com.gluttony.telegram;

import java.net.URI;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static com.gluttony.telegram.SoundCloudSearch.Track;

// Per-bot, public metadata only. Never persist users, queries, token URLs or audio bytes.
final class TrackIndex implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(TrackIndex.class.getName());
    private final Connection db;

    static TrackIndex open(String location, String bot) {
        try {
            if (location.isBlank()) return new TrackIndex(":memory:");
            Path directory = Files.createDirectories(Path.of(location));
            return new TrackIndex(directory.resolve("tracks-" + bot + ".sqlite").toString());
        } catch (Exception failure) {
            LOG.log(System.Logger.Level.WARNING, "SoundCloud index unavailable", failure);
            return null;
        }
    }

    private TrackIndex(String path) throws SQLException {
        db = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (var s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=200");
            s.execute("PRAGMA cache_size=-1024");
            s.execute("PRAGMA max_page_count=8192");
            s.execute("CREATE VIRTUAL TABLE IF NOT EXISTS tracks USING fts5(title,artist,url UNINDEXED,license UNINDEXED,seen UNINDEXED)");
            s.execute("CREATE TABLE IF NOT EXISTS audio(id TEXT PRIMARY KEY, file TEXT NOT NULL, seen INTEGER NOT NULL)");
        } catch (SQLException e) {
            db.close();
            throw e;
        }
    }

    synchronized void save(List<Track> rows) {
        try (var put = db.prepareStatement("INSERT OR REPLACE INTO tracks(rowid,title,artist,url,license,seen) VALUES(?,?,?,?,?,unixepoch())");
             var remove = db.prepareStatement("DELETE FROM tracks WHERE rowid=?");
             var clean = db.createStatement()) {
            db.setAutoCommit(false);
            for (var t : rows) {
                if (!t.id().matches("[1-9][0-9]{0,17}")) continue;
                if (!t.downloadable()) {
                    remove.setLong(1, Long.parseLong(t.id()));
                    remove.executeUpdate();
                    continue;
                }
                put.setLong(1, Long.parseLong(t.id()));
                put.setString(2, t.title());
                put.setString(3, t.artist());
                put.setString(4, t.url().toString());
                put.setString(5, t.license());
                put.executeUpdate();
            }
            clean.executeUpdate("DELETE FROM tracks WHERE rowid IN (SELECT rowid FROM tracks ORDER BY seen DESC LIMIT -1 OFFSET 10000)");
            db.commit();
        } catch (SQLException e) {
            try { db.rollback(); } catch (SQLException ignored) {}
            LOG.log(System.Logger.Level.WARNING, "Index write failed", e);
        } finally {
            try { db.setAutoCommit(true); } catch (SQLException ignored) {}
        }
    }

    synchronized List<Track> search(String term) {
        String pattern = Arrays.stream(term.split("[^\\p{L}\\p{N}]+")).filter(s -> !s.isEmpty())
                .distinct().limit(12).map(s -> "\"" + s + "\"*").collect(java.util.stream.Collectors.joining(" AND "));
        if (pattern.isEmpty()) return List.of();
        try (var q = db.prepareStatement("SELECT rowid,url,title,artist,license FROM tracks WHERE tracks MATCH ? AND seen > unixepoch()-900 ORDER BY rank LIMIT 20")) {
            q.setString(1, pattern);
            var results = new ArrayList<Track>();
            try (var r = q.executeQuery()) {
                while (r.next()) results.add(new Track(URI.create(r.getString(2)), r.getString(3), r.getString(4),
                        true, r.getString(1), r.getString(5)));
            }
            return results;
        } catch (SQLException | IllegalArgumentException e) {
            LOG.log(System.Logger.Level.WARNING, "Index lookup failed", e);
            return List.of();
        }
    }

    synchronized void remember(String id, String file) {
        if (!id.matches("[0-9]+") || file.isBlank() || file.length() > 1024) return;
        try (var put = db.prepareStatement("INSERT OR REPLACE INTO audio VALUES(?,?,unixepoch())");
             var clean = db.createStatement()) {
            put.setString(1, id);
            put.setString(2, file);
            put.executeUpdate();
            clean.executeUpdate("DELETE FROM audio WHERE rowid IN (SELECT rowid FROM audio ORDER BY seen DESC, rowid DESC LIMIT -1 OFFSET 10000)");
        } catch (SQLException e) { LOG.log(System.Logger.Level.WARNING, "Audio cache write failed", e); }
    }

    synchronized String file(String id) {
        try (var q = db.prepareStatement("SELECT file FROM audio WHERE id=?")) {
            q.setString(1, id);
            try (var r = q.executeQuery()) { return r.next() ? r.getString(1) : null; }
        } catch (SQLException e) { return null; }
    }

    public synchronized void close() {
        try { db.close(); } catch (SQLException ignored) {}
    }
}
