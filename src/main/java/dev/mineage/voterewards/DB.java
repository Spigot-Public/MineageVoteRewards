package dev.mineage.voterewards;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public final class DB {
    private static final Logger LOG = Logger.getLogger(DB.class.getName());
    // SQLite JDBC 3.7.2's pure-Java fallback shares a process-local file-lock table.
    private static final Object SQLITE_OPERATIONS = new Object();
    private static final String VOTE_COLUMNS = "id,display_name,service,vote_time,address,vote_total,accepted_at,"
            + "delivery_plan,next_action,dispatching,world_restricted,milestone_eligible,action_token";

    private final boolean mysql;
    private final Path databaseFile;
    private final String host;
    private final int port;
    private final String database;
    private final String user;
    private final String password;
    private final String prefix;
    private final String totalsTable;
    private final String queueTable;
    private final String metadataTable;
    private final String receiptTable;

    public DB(Path dataFolder, boolean mysql, String dbFile, String host, int port, String dbUser, String dbPass,
              String dbName, String dbPrefix) {
        if (dbPrefix == null || !dbPrefix.matches("[a-zA-Z0-9_-]*")) {
            throw new IllegalArgumentException("settings/dbPrefix must contain only letters, digits, underscores or hyphens.");
        }
        if (mysql) {
            if (dbPrefix.length() > 55) {
                throw new IllegalArgumentException("settings/dbPrefix must contain at most 55 characters for MySQL.");
            }
            if (dbName == null || !dbName.matches("[a-zA-Z0-9_$-]{1,64}")) {
                throw new IllegalArgumentException("settings/dbName must be a valid MySQL database name.");
            }
            if (host == null || !host.matches("[a-zA-Z0-9_.:%\\[\\]-]+") || port < 1 || port > 65535) {
                throw new IllegalArgumentException("settings/dbHost or settings/dbPort is invalid.");
            }
        } else if (dbFile == null || dbFile.trim().isEmpty()) {
            throw new IllegalArgumentException("settings/dbFile must name the SQLite database file.");
        }
        this.mysql = mysql;
        this.databaseFile = mysql ? null : dataFolder.resolve(dbFile).toAbsolutePath().normalize();
        this.host = host;
        this.port = port;
        this.database = dbName;
        this.user = dbUser;
        this.password = dbPass;
        this.prefix = dbPrefix;
        this.totalsTable = table("MVRTotals");
        this.queueTable = table("MVRQueue");
        this.metadataTable = table("MVRMeta");
        this.receiptTable = table("MVRLedger");
    }

    public static String key(String player) {
        return player.toLowerCase(Locale.ROOT);
    }

    public boolean sameDatabase(DB other) {
        if (other == null || mysql != other.mysql) return false;
        if (mysql) {
            return port == other.port && prefix.equals(other.prefix) && host.equalsIgnoreCase(other.host)
                    && database.equals(other.database);
        }
        if (!prefix.equalsIgnoreCase(other.prefix)) return false;
        if (databaseFile.equals(other.databaseFile)) return true;
        try {
            return Files.isSameFile(databaseFile, other.databaseFile);
        } catch (IOException ignored) {
            return false;
        }
    }

    public boolean sameConnection(DB other) {
        return sameDatabase(other) && Objects.equals(user, other.user) && Objects.equals(password, other.password);
    }

    public String identity() {
        if (mysql) return "mysql\0" + host.toLowerCase(Locale.ROOT) + "\0" + port + "\0" + database + "\0" + prefix;
        return "sqlite\0" + databaseFile + "\0" + prefix.toLowerCase(Locale.ROOT);
    }

    String journalIdentity(Path dataFolder) {
        if (mysql) return identity();
        Path base = resolvedPath(dataFolder);
        Path file = resolvedPath(databaseFile);
        Path locator = file.startsWith(base) ? base.relativize(file) : file;
        return "sqlite\0" + locator + "\0" + prefix.toLowerCase(Locale.ROOT);
    }

    private static Path resolvedPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException unavailable) {
            Path parent = path.getParent();
            if (parent == null) return path;
            return resolvedPath(parent).resolve(path.getFileName());
        }
    }

    public void initialize() throws SQLException {
        if (mysql) {
            loadMysqlDriver();
            createMysqlDatabaseIfMissing();
        } else {
            loadDriver("org.sqlite.JDBC");
            try {
                Files.createDirectories(databaseFile.getParent());
            } catch (IOException failure) {
                throw new SQLException("Could not create the SQLite database directory.", failure);
            }
        }

        // MySQL DDL commits its own transaction. All migration writes below run in one InnoDB transaction.
        useConnection(connection -> {
            createTables(connection);
            addQueueColumn(connection, "world_restricted", "INTEGER NOT NULL DEFAULT 0");
            addQueueColumn(connection, "milestone_eligible", "INTEGER NOT NULL DEFAULT 1");
            // A null token identifies an existing reservation made before this upgrade.
            addQueueColumn(connection, "action_token", "VARCHAR(36) DEFAULT NULL");
            return null;
        });
        write(connection -> {
            importLegacy(connection);
            backfillReceipts(connection);
            return null;
        });
    }

    private void createTables(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            String engine = mysql ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin" : "";
            statement.execute("CREATE TABLE IF NOT EXISTS " + metadataTable + " (id INTEGER NOT NULL PRIMARY KEY,"
                    + " legacy_imported INTEGER NOT NULL, next_sequence BIGINT NOT NULL, write_lock INTEGER NOT NULL)"
                    + engine);
            statement.execute("CREATE TABLE IF NOT EXISTS " + totalsTable + " (player_key VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + " display_name VARCHAR(64) NOT NULL, votes INTEGER NOT NULL, last_voted BIGINT NOT NULL)" + engine);
            statement.execute("CREATE TABLE IF NOT EXISTS " + queueTable + " (id VARCHAR(36) NOT NULL PRIMARY KEY,"
                    + " sequence_no BIGINT NOT NULL UNIQUE, player_key VARCHAR(64) NOT NULL,"
                    + " display_name VARCHAR(64) NOT NULL, service TEXT NOT NULL, vote_time TEXT NOT NULL,"
                    + " address TEXT NOT NULL, vote_total INTEGER NOT NULL, accepted_at BIGINT NOT NULL,"
                    + " delivery_plan " + (mysql ? "MEDIUMTEXT" : "TEXT") + ", next_action INTEGER NOT NULL,"
                    + " dispatching INTEGER NOT NULL, world_restricted INTEGER NOT NULL DEFAULT 0,"
                    + " milestone_eligible INTEGER NOT NULL DEFAULT 1, action_token VARCHAR(36) DEFAULT NULL)" + engine);
            statement.execute("CREATE TABLE IF NOT EXISTS " + receiptTable + " (id VARCHAR(36) NOT NULL PRIMARY KEY,"
                    + " player_key VARCHAR(64) NOT NULL, provider_key VARCHAR(128) NOT NULL, accepted_at BIGINT NOT NULL,"
                    + " counted INTEGER NOT NULL" + (mysql ? ", INDEX recent_player (player_key,accepted_at)" : "")
                    + ")" + engine);
            if (mysql) {
                statement.execute("INSERT INTO " + metadataTable + " (id,legacy_imported,next_sequence,write_lock)"
                        + " VALUES (1,0,1,0) ON DUPLICATE KEY UPDATE id=id");
            } else {
                statement.execute("CREATE INDEX IF NOT EXISTS " + table("MVRRecent") + " ON "
                        + receiptTable + " (player_key,accepted_at)");
                statement.execute("INSERT OR IGNORE INTO " + metadataTable + " (id,legacy_imported,next_sequence,write_lock)"
                        + " VALUES (1,0,1,0)");
            }
        }
    }

    private void addQueueColumn(Connection connection, String name, String definition) throws SQLException {
        if (queueHasColumn(connection, name)) return;
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + queueTable + " ADD COLUMN " + name
                    + " " + definition);
        } catch (SQLException failure) {
            // Another server may have completed the same additive upgrade first.
            if (!queueHasColumn(connection, name)) throw failure;
        }
    }

    private boolean queueHasColumn(Connection connection, String column) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM " + queueTable + " WHERE 1=0")) {
            return hasColumn(rows.getMetaData(), column);
        }
    }

    Snapshot snapshot() throws SQLException {
        // Read both views of a vote from one database revision. The cache does not use rank order.
        return useConnection(connection -> {
            if (mysql) connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return transaction(connection, db -> new Snapshot(readTotals(db, false), readPending(db)));
        });
    }

    public Map<String, Tally> totals() throws SQLException {
        return useConnection(connection -> readTotals(connection, true));
    }

    private Map<String, Tally> readTotals(Connection connection, boolean ordered) throws SQLException {
        Map<String, Tally> totals = new LinkedHashMap<>();
        String order = ordered ? " ORDER BY votes DESC,player_key ASC" : "";
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT player_key,display_name,votes,last_voted FROM "
                     + totalsTable + order)) {
            while (rows.next()) {
                totals.put(rows.getString(1), new Tally(rows.getString(2), rows.getInt(3), rows.getLong(4)));
            }
        }
        return totals;
    }

    public List<Tally> top(int limit) throws SQLException {
        if (limit < 1) throw new IllegalArgumentException("Leaderboard limit must be positive.");
        return useConnection(connection -> {
            List<Tally> top = new ArrayList<>();
            try (PreparedStatement statement = prepare(connection, "SELECT display_name,votes,last_voted FROM " + totalsTable
                    + " ORDER BY votes DESC,player_key ASC LIMIT ?", limit);
                 ResultSet rows = statement.executeQuery()) {
                while (rows.next()) top.add(new Tally(rows.getString(1), rows.getInt(2), rows.getLong(3)));
            }
            return top;
        });
    }

    public List<PendingVote> pending() throws SQLException {
        return useConnection(this::readPending);
    }

    private List<PendingVote> readPending(Connection connection) throws SQLException {
        List<PendingVote> pending = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT " + VOTE_COLUMNS + " FROM " + queueTable
                     + " ORDER BY sequence_no ASC")) {
            while (rows.next()) pending.add(readVote(rows));
        }
        return pending;
    }

    public PendingVote pending(String id) throws SQLException {
        return useConnection(connection -> findVote(connection, id));
    }

    public PendingVote record(String player, String service, String timestamp, String address, long acceptedAt)
            throws SQLException {
        return record(UUID.randomUUID().toString(), player, service, timestamp, address, acceptedAt);
    }

    public PendingVote record(String id, String player, String service, String timestamp, String address, long acceptedAt)
            throws SQLException {
        return recordDurable(id, player, service, timestamp, address, acceptedAt, legacyProvider(service, address),
                0, false).pending;
    }

    public Receipt recordDurable(String id, String player, String service, String timestamp, String address,
                                 long acceptedAt, String providerKey, int rateLimitSeconds, boolean worldRestricted)
            throws SQLException {
        if (id == null || !UUID.fromString(id).toString().equals(id)) {
            throw new IllegalArgumentException("Vote storage requires a canonical vote ID.");
        }
        validatePlayer(player);
        if (acceptedAt < 0) throw new IllegalArgumentException("Vote time cannot be negative.");
        if (rateLimitSeconds < 0 || providerKey == null || providerKey.length() > 128) {
            throw new IllegalArgumentException("Vote storage requires a valid provider key and rate limit.");
        }
        String provider = providerKey.toLowerCase(Locale.ROOT);
        return write(connection -> {
            PendingVote existing = findVote(connection, id);
            if (existing != null) return new Receipt(existing, false);
            if (hasRows(connection, "SELECT 1 FROM " + receiptTable + " WHERE id=?", id)) {
                return new Receipt(null, true);
            }

            String playerKey = key(player);
            if (rateLimitSeconds > 0 && withinReceiptWindow(connection, playerKey, provider, acceptedAt,
                    TimeUnit.SECONDS.toMillis(rateLimitSeconds))) {
                insertReceipt(connection, id, playerKey, provider, acceptedAt, false);
                return new Receipt(null, true);
            }

            Tally previous = findTally(connection, playerKey);
            int previousTotal = previous == null ? 0 : previous.votes;
            boolean milestoneEligible = previousTotal < Integer.MAX_VALUE;
            Tally tally = new Tally(player, milestoneEligible ? previousTotal + 1 : previousTotal,
                    Math.max(previous == null ? 0 : previous.lastVoted, acceptedAt));
            PendingVote vote = new PendingVote(id, player, text(service), text(timestamp),
                    text(address), tally.votes, acceptedAt, null, 0, false, worldRestricted, milestoneEligible);
            saveTally(connection, tally, previous != null);
            long sequence = nextSequence(connection);
            insertVote(connection, vote, sequence);
            insertReceipt(connection, id, playerKey, provider, acceptedAt, true);
            updateSequence(connection, followingSequence(sequence));
            return new Receipt(vote, false);
        });
    }

    private boolean withinReceiptWindow(Connection connection, String playerKey, String providerKey,
                                        long acceptedAt, long window) throws SQLException {
        // Local journals can recover out of order across servers. Only accept one vote in
        // the same window even when the newer receipt reaches the database first.
        long lower = acceptedAt - window;
        long upper = acceptedAt > Long.MAX_VALUE - window ? Long.MAX_VALUE : acceptedAt + window - 1;
        return hasRows(connection, "SELECT 1 FROM " + receiptTable + " WHERE player_key=? AND provider_key=?"
                + " AND counted=1 AND accepted_at>? AND accepted_at<=? LIMIT 1", playerKey, providerKey, lower, upper);
    }

    public void savePlan(String id, String serializedPlan) throws SQLException {
        savePlan(id, serializedPlan, null);
    }

    void savePlan(String id, String serializedPlan, String expectedPlayer) throws SQLException {
        Objects.requireNonNull(serializedPlan, "serializedPlan");
        String sql = "UPDATE " + queueTable + " SET delivery_plan=? WHERE id=?"
                + " AND delivery_plan IS NULL AND next_action=0 AND dispatching=0";
        if (expectedPlayer == null) changeVote(id, "save the plan", sql, serializedPlan, id);
        else changeVote(id, "save the plan", sql + " AND display_name=?", serializedPlan, id, expectedPlayer);
    }

    // Legacy calls use an untagged reservation. A tagged reservation can only be released by
    // its owner, even after an operator retries the very same command on another server.
    public void beginAction(String id, int index) throws SQLException {
        changeVote(id, "begin a reward command", "UPDATE " + queueTable + " SET dispatching=1 WHERE id=?"
                + " AND delivery_plan IS NOT NULL AND next_action=? AND dispatching=0", id, index);
    }

    String beginAction(String id, int index, String expectedPlan) throws SQLException {
        String token = UUID.randomUUID().toString();
        changeVote(id, "begin a reward command", "UPDATE " + queueTable
                + " SET dispatching=1,action_token=? WHERE id=? AND delivery_plan=? AND next_action=? AND dispatching=0",
                token, id, expectedPlan, index);
        return token;
    }

    public void actionDone(String id, int index) throws SQLException {
        actionDone(id, index, null);
    }

    void actionDone(String id, int index, String token) throws SQLException {
        finishAction(id, index, token, true, "record a completed reward command");
    }

    public void actionNotRun(String id, int index) throws SQLException {
        actionNotRun(id, index, null);
    }

    void actionNotRun(String id, int index, String token) throws SQLException {
        finishAction(id, index, token, false, "requeue a reward command");
    }

    private void finishAction(String id, int index, String token, boolean advance, String operation) throws SQLException {
        changeVote(id, operation, releaseAction(advance)
                + " WHERE id=? AND next_action=? AND dispatching=1 AND COALESCE(action_token,'')=?",
                id, index, text(token));
    }

    private String releaseAction(boolean advance) {
        return "UPDATE " + queueTable + " SET dispatching=0,action_token=NULL"
                + (advance ? ",next_action=next_action+1" : "");
    }

    public void resolveAction(String id, boolean skip) throws SQLException {
        changeVote(id, "resolve an uncertain reward command", releaseAction(skip)
                + " WHERE id=? AND dispatching=1 AND action_token IS NULL", id);
    }

    void resolveAction(String id, boolean skip, int expectedIndex, String expectedPlan, String expectedToken)
            throws SQLException {
        changeVote(id, "resolve an uncertain reward command", releaseAction(skip)
                + " WHERE id=? AND dispatching=1 AND next_action=? AND delivery_plan=? AND COALESCE(action_token,'')=?",
                id, expectedIndex, expectedPlan, text(expectedToken));
    }

    public void repairAction(String id, int expectedIndex, String newPlan, boolean skip) throws SQLException {
        repairAction(id, expectedIndex, newPlan, skip, null);
    }

    void repairAction(String id, int expectedIndex, String newPlan, boolean skip, String expectedPlan)
            throws SQLException {
        if (expectedIndex < 0 || (!skip && newPlan == null)) {
            throw new IllegalArgumentException("A reward repair requires a valid pending command.");
        }
        String sql = "UPDATE " + queueTable + " SET "
                + (newPlan == null ? "next_action=next_action+1"
                        : "delivery_plan=?" + (skip ? ",next_action=next_action+1" : ""))
                + " WHERE id=? AND next_action=? AND dispatching=0 AND delivery_plan ";
        List<Object> values = new ArrayList<>();
        if (newPlan != null) values.add(newPlan);
        values.add(id);
        values.add(expectedIndex);
        if (expectedPlan != null) values.add(expectedPlan);
        changeVote(id, skip ? "skip an unrun reward command" : "repair an unrun reward command",
                sql + (expectedPlan == null ? "IS NOT NULL" : "=?"), values.toArray());
    }

    public void requireAllowedWorld(String id) throws SQLException {
        changeVote(id, "preserve the reward world restriction", "UPDATE " + queueTable
                + " SET world_restricted=1 WHERE id=?", id);
    }

    /** A shutdown can overtake the initial snapshot, before individual reward IDs are available. */
    void holdBlockedPlayers(Set<String> keys) throws SQLException {
        if (keys.isEmpty()) return;
        write(connection -> {
            for (String key : keys) {
                execute(connection, "UPDATE " + queueTable
                        + " SET world_restricted=1 WHERE player_key=? AND world_restricted=0", key);
            }
            return null;
        });
    }

    public void complete(String id) throws SQLException {
        changeVote(id, "complete delivery", "DELETE FROM " + queueTable
                + " WHERE id=? AND delivery_plan IS NOT NULL AND dispatching=0", id);
    }

    void complete(String id, int expectedIndex, String expectedPlan) throws SQLException {
        changeVote(id, "complete delivery", "DELETE FROM " + queueTable
                + " WHERE id=? AND delivery_plan=? AND next_action=? AND dispatching=0", id, expectedPlan, expectedIndex);
    }

    public void setTotal(String player, int amount) throws SQLException {
        validatePlayer(player);
        if (amount < 0) throw new IllegalArgumentException("Vote totals cannot be negative.");
        write(connection -> {
            Tally previous = findTally(connection, key(player));
            saveTally(connection, new Tally(player, amount, previous == null ? 0 : previous.lastVoted), previous != null);
            return null;
        });
    }

    public void clearTotals() throws SQLException {
        write(connection -> {
            execute(connection, "DELETE FROM " + totalsTable);
            return null;
        });
    }

    public void clearQueue(String player) throws SQLException {
        deleteQueuedRewards(player);
    }

    int deleteQueuedRewards(String player) throws SQLException {
        if (player != null) validatePlayer(player);
        return write(connection -> {
            if (player == null) {
                return execute(connection, "DELETE FROM " + queueTable);
            }
            return execute(connection, "DELETE FROM " + queueTable + " WHERE player_key=?", key(player));
        });
    }

    boolean knowsPlayer(String player) throws SQLException {
        String playerKey = key(player);
        return useConnection(connection ->
                hasRows(connection, "SELECT 1 FROM " + totalsTable + " WHERE player_key=? LIMIT 1", playerKey)
                || hasRows(connection, "SELECT 1 FROM " + receiptTable
                        + " WHERE player_key=? AND counted=1 LIMIT 1", playerKey)
                || hasRows(connection, "SELECT 1 FROM " + queueTable + " WHERE player_key=? LIMIT 1", playerKey));
    }

    public void rename(String from, String to) throws SQLException {
        validatePlayer(from);
        validatePlayer(to);
        if (from.equals(to)) return;
        String oldKey = key(from);
        String newKey = key(to);
        write(connection -> {
            Tally source = findTally(connection, oldKey);
            // Plans with dispatched commands already contain the old name. Finish or resolve them before transferring.
            if (hasRows(connection, "SELECT 1 FROM " + queueTable
                    + " WHERE player_key=? AND (next_action>0 OR dispatching=1) LIMIT 1", oldKey)) {
                throw new SQLException("Resolve the unfinished reward delivery for " + from + " before transferring votes.");
            }
            if (oldKey.equals(newKey)) {
                if (source != null) saveTally(connection, new Tally(to, source.votes, source.lastVoted), true);
            } else if (source != null) {
                Tally destination = findTally(connection, newKey);
                int votes = addVotes(source.votes, destination == null ? 0 : destination.votes);
                long lastVoted = Math.max(source.lastVoted, destination == null ? 0 : destination.lastVoted);
                saveTally(connection, new Tally(to, votes, lastVoted), destination != null);
                execute(connection, "DELETE FROM " + totalsTable + " WHERE player_key=?", oldKey);
            }
            execute(connection, "UPDATE " + queueTable + " SET player_key=?,display_name=?,delivery_plan=NULL"
                    + " WHERE player_key=?", newKey, to, oldKey);
            if (!oldKey.equals(newKey)) {
                execute(connection, "UPDATE " + receiptTable + " SET player_key=? WHERE player_key=?", newKey, oldKey);
            }
            return null;
        });
    }

    private void importLegacy(Connection connection) throws SQLException {
        if (hasRows(connection, "SELECT 1 FROM " + metadataTable + " WHERE id=1 AND legacy_imported=1")) return;
        if (hasRows(connection, "SELECT 1 FROM " + totalsTable + " LIMIT 1")
                || hasRows(connection, "SELECT 1 FROM " + queueTable + " LIMIT 1")) {
            throw new SQLException("Vote storage contains data without a recorded legacy import.");
        }

        Map<String, Tally> tallyByKey = readLegacyTotals(connection);
        List<PendingVote> legacyVotes = readLegacyQueue(connection);
        legacyVotes.sort(Comparator.comparingLong(vote -> vote.acceptedAt));
        long sequence = nextSequence(connection);
        for (PendingVote legacy : legacyVotes) {
            String playerKey = key(legacy.player);
            Tally previous = tallyByKey.get(playerKey);
            int previousTotal = previous == null ? 0 : previous.votes;
            boolean milestoneEligible = previousTotal < Integer.MAX_VALUE;
            int total = milestoneEligible ? previousTotal + 1 : previousTotal;
            long lastVoted = Math.max(previous == null ? 0 : previous.lastVoted, legacy.acceptedAt);
            String display = previous == null || legacy.acceptedAt > previous.lastVoted ? legacy.player : previous.player;
            tallyByKey.put(playerKey, new Tally(display, total, lastVoted));
            PendingVote imported = new PendingVote(legacy.id, display, legacy.service, legacy.timestamp, legacy.address,
                    total, legacy.acceptedAt, null, 0, false, false, milestoneEligible);
            insertVote(connection, imported, sequence);
            sequence = followingSequence(sequence);
        }
        for (Tally tally : tallyByKey.values()) saveTally(connection, tally, false);
        updateSequence(connection, sequence);
        execute(connection, "UPDATE " + metadataTable + " SET legacy_imported=1 WHERE id=1");
    }

    private void backfillReceipts(Connection connection) throws SQLException {
        List<PendingVote> missing = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT " + VOTE_COLUMNS + " FROM " + queueTable + " pending"
                     + " WHERE NOT EXISTS (SELECT 1 FROM " + receiptTable + " receipt WHERE receipt.id=pending.id)")) {
            while (rows.next()) missing.add(readVote(rows));
        }
        for (PendingVote vote : missing) {
            insertReceipt(connection, vote.id, key(vote.player), legacyProvider(vote.service, vote.address),
                    vote.acceptedAt, true);
        }
    }

    private static String legacyProvider(String service, String address) {
        String provider = text(service);
        if ("fakeVote.local".equals(address)) provider = provider.split("\\|", 2)[0];
        provider = provider.replaceAll("[^A-Za-z0-9._-]", "").toLowerCase(Locale.ROOT);
        return provider.substring(0, Math.min(provider.length(), 128));
    }

    private Map<String, Tally> readLegacyTotals(Connection connection) throws SQLException {
        Map<String, Tally> tallies = new LinkedHashMap<>();
        if (!tableExists(connection, prefix + "GALTotals")) return tallies;
        int skipped = 0;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM " + table("GALTotals"))) {
            boolean hasVoteTime = hasColumn(rows.getMetaData(), "lastvoted");
            while (rows.next()) {
                String player = rows.getString("IGN");
                if (!validPlayer(player)) {
                    skipped++;
                    continue;
                }
                // Legacy rows are score snapshots. Adding variants would double-count the same player's history.
                int votes = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, rows.getLong("votes")));
                long lastVoted = hasVoteTime ? Math.max(0L, rows.getLong("lastvoted")) : 0L;
                String playerKey = key(player);
                Tally previous = tallies.get(playerKey);
                if (previous != null) {
                    if (previous.votes > votes || (previous.votes == votes && previous.lastVoted > lastVoted)) {
                        player = previous.player;
                    }
                    votes = Math.max(previous.votes, votes);
                    lastVoted = Math.max(previous.lastVoted, lastVoted);
                }
                tallies.put(playerKey, new Tally(player, votes, lastVoted));
            }
        }
        if (skipped > 0) LOG.warning("Skipped " + skipped + " invalid player names in the legacy vote totals table.");
        return tallies;
    }

    private List<PendingVote> readLegacyQueue(Connection connection) throws SQLException {
        List<PendingVote> votes = new ArrayList<>();
        if (!tableExists(connection, prefix + "GALQueue")) return votes;
        int skipped = 0;
        long now = System.currentTimeMillis();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT IGN,service,`timestamp`,ip FROM " + table("GALQueue"))) {
            while (rows.next()) {
                String player = rows.getString("IGN");
                if (!validPlayer(player)) {
                    skipped++;
                    continue;
                }
                String stamp = text(rows.getString("timestamp"));
                votes.add(new PendingVote(UUID.randomUUID().toString(), player, text(rows.getString("service")), stamp,
                        text(rows.getString("ip")), 0, recoveredTime(stamp, now), null, 0, false));
            }
        }
        if (skipped > 0) LOG.warning("Skipped " + skipped + " invalid player names in the legacy vote queue.");
        return votes;
    }

    private static long recoveredTime(String stamp, long now) {
        try {
            long time = Long.parseLong(stamp.trim());
            if (time <= 0) return 0L;
            return Math.min(now, time < 10_000_000_000L ? time * 1000L : time);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static boolean hasColumn(ResultSetMetaData metadata, String name) throws SQLException {
        for (int column = 1; column <= metadata.getColumnCount(); column++) {
            if (name.equalsIgnoreCase(metadata.getColumnName(column))) return true;
        }
        return false;
    }

    private boolean tableExists(Connection connection, String name) throws SQLException {
        try (ResultSet tables = connection.getMetaData().getTables(mysql ? database : null, null, name,
                new String[] { "TABLE" })) {
            while (tables.next()) {
                if (name.equalsIgnoreCase(tables.getString("TABLE_NAME"))) return true;
            }
        }
        return false;
    }

    private Tally findTally(Connection connection, String playerKey) throws SQLException {
        try (PreparedStatement statement = prepare(connection, "SELECT display_name,votes,last_voted FROM "
                + totalsTable + " WHERE player_key=?", playerKey); ResultSet rows = statement.executeQuery()) {
            return rows.next() ? new Tally(rows.getString(1), rows.getInt(2), rows.getLong(3)) : null;
        }
    }

    private PendingVote findVote(Connection connection, String id) throws SQLException {
        try (PreparedStatement statement = prepare(connection, "SELECT " + VOTE_COLUMNS + " FROM " + queueTable
                + " WHERE id=?", id); ResultSet rows = statement.executeQuery()) {
            return rows.next() ? readVote(rows) : null;
        }
    }

    private PendingVote readVote(ResultSet rows) throws SQLException {
        return new PendingVote(rows.getString("id"), rows.getString("display_name"), rows.getString("service"),
                rows.getString("vote_time"), rows.getString("address"), rows.getInt("vote_total"),
                rows.getLong("accepted_at"), rows.getString("delivery_plan"), rows.getInt("next_action"),
                rows.getInt("dispatching") != 0, rows.getInt("world_restricted") != 0,
                rows.getInt("milestone_eligible") != 0, rows.getString("action_token"));
    }

    private void saveTally(Connection connection, Tally tally, boolean exists) throws SQLException {
        if (exists) {
            execute(connection, "UPDATE " + totalsTable + " SET display_name=?,votes=?,last_voted=? WHERE player_key=?",
                    tally.player, tally.votes, tally.lastVoted, key(tally.player));
        } else {
            execute(connection, "INSERT INTO " + totalsTable + " (display_name,votes,last_voted,player_key) VALUES (?,?,?,?)",
                    tally.player, tally.votes, tally.lastVoted, key(tally.player));
        }
    }

    private void insertVote(Connection connection, PendingVote vote, long sequence) throws SQLException {
        execute(connection, "INSERT INTO " + queueTable + " (" + VOTE_COLUMNS + ",player_key,sequence_no)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                vote.id, vote.player, vote.service, vote.timestamp, vote.address, vote.total, vote.acceptedAt,
                vote.plan, vote.nextAction, vote.dispatching ? 1 : 0, vote.worldRestricted ? 1 : 0,
                vote.milestoneEligible ? 1 : 0, vote.actionToken, key(vote.player), sequence);
    }

    private void insertReceipt(Connection connection, String id, String playerKey, String providerKey,
                               long acceptedAt, boolean counted) throws SQLException {
        execute(connection, "INSERT INTO " + receiptTable + " (id,player_key,provider_key,accepted_at,counted)"
                + " VALUES (?,?,?,?,?)", id, playerKey, providerKey, acceptedAt, counted ? 1 : 0);
    }

    private long nextSequence(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                "SELECT next_sequence FROM " + metadataTable + " WHERE id=1")) {
            if (!rows.next()) throw new SQLException("Vote queue sequence is missing.");
            return rows.getLong(1);
        }
    }

    private void updateSequence(Connection connection, long sequence) throws SQLException {
        execute(connection, "UPDATE " + metadataTable + " SET next_sequence=? WHERE id=1", sequence);
    }

    private static long followingSequence(long sequence) throws SQLException {
        if (sequence == Long.MAX_VALUE) throw new PermanentVoteException("Vote queue sequence has reached its limit.");
        return sequence + 1;
    }

    private static int addVotes(int previous, int count) throws SQLException {
        if (count > Integer.MAX_VALUE - previous) throw new SQLException("Vote total has reached its limit.");
        return previous + count;
    }

    private void changeVote(String id, String operation, String sql, Object... values) throws SQLException {
        write(connection -> {
            if (execute(connection, sql, values) != 1) {
                throw new SQLException("Could not " + operation + " for vote " + id + " because its state changed.");
            }
            return null;
        });
    }

    private <T> T write(Transaction<T> operation) throws SQLException {
        return useConnection(connection -> transaction(connection, db -> {
            // Keep compound writes serialized even when two plugin instances use the same database.
            if (execute(db, "UPDATE " + metadataTable
                    + " SET write_lock=CASE WHEN write_lock=0 THEN 1 ELSE 0 END WHERE id=1") != 1) {
                throw new SQLException("Vote storage metadata is missing.");
            }
            return operation.run(db);
        }));
    }

    private <T> T transaction(Connection connection, Transaction<T> operation) throws SQLException {
        connection.setAutoCommit(false);
        for (int attempt = 0; ; attempt++) {
            boolean committing = false;
            try {
                T result = operation.run(connection);
                committing = true;
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                    throw failure;
                }
                // Opening the SQLite journal can fail transiently after the database has
                // already opened. Only repeat SQL after a confirmed rollback, never a commit.
                if (mysql || committing || attempt != 0 || !sqliteOpenFailed(failure)
                        || Thread.currentThread().isInterrupted()) throw failure;
                LOG.fine("Retrying a rolled-back SQLite transaction after SQLITE_CANTOPEN.");
            }
        }
    }

    private static boolean sqliteOpenFailed(Exception failure) {
        if (!(failure instanceof SQLException)) return false;
        SQLException sql = (SQLException) failure;
        // SQLite JDBC 3.7.2 reports the symbolic name in the message without a vendor code.
        return (sql.getErrorCode() & 0xff) == 14 || (sql.getErrorCode() == 0
                && sql.getMessage() != null && sql.getMessage().startsWith("[SQLITE_CANTOPEN]"));
    }

    private <T> T useConnection(Transaction<T> operation) throws SQLException {
        if (mysql) return useOpenConnection(operation);
        synchronized (SQLITE_OPERATIONS) {
            return useOpenConnection(operation);
        }
    }

    private <T> T useOpenConnection(Transaction<T> operation) throws SQLException {
        try (Connection connection = connect()) {
            return operation.run(connection);
        }
    }

    private Connection connect() throws SQLException {
        if (mysql) return connectMysql(database);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            return connection;
        } catch (SQLException failure) {
            try {
                connection.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private Connection connectMysql(String catalog) throws SQLException {
        String endpoint = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        Properties options = new Properties();
        options.setProperty("user", text(user));
        options.setProperty("password", text(password));
        // Older Connector/J releases do not recognize newer server default collations.
        options.setProperty("characterEncoding", "UTF-8");
        options.setProperty("connectTimeout", "5000");
        options.setProperty("socketTimeout", "10000");
        Connection connection = DriverManager.getConnection("jdbc:mysql://" + endpoint + ":" + port + "/" + catalog, options);
        try {
            // 1.8 servers can bundle Connector/J versions that map UTF-8 to three-byte utf8.
            // Our tables use utf8mb4. Keep supplementary characters intact in provider names.
            if (connection.getMetaData().getDriverMajorVersion() < 6) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET NAMES utf8mb4");
                }
            }
            return connection;
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    private void createMysqlDatabaseIfMissing() throws SQLException {
        try (Connection connection = connectMysql(database); Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1");
            return;
        } catch (SQLException failure) {
            if (failure.getErrorCode() != 1049) throw failure;
        }
        try (Connection connection = connectMysql(""); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database + "`");
        }
    }

    private static void loadMysqlDriver() throws SQLException {
        try {
            Class.forName("com.mysql.cj.jdbc.Driver");
        } catch (ClassNotFoundException unavailable) {
            loadDriver("com.mysql.jdbc.Driver");
        } catch (LinkageError broken) {
            throw new SQLException("The MySQL JDBC driver could not be loaded.", broken);
        }
    }

    private static void loadDriver(String driver) throws SQLException {
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException | LinkageError failure) {
            throw new SQLException("JDBC driver is unavailable: " + driver, failure);
        }
    }

    private String table(String name) {
        return "`" + prefix + name + "`";
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int index = 0; index < values.length; index++) statement.setObject(index + 1, values[index]);
            return statement;
        } catch (SQLException | RuntimeException failure) {
            try {
                statement.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    private static int execute(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values)) {
            return statement.executeUpdate();
        }
    }

    private static boolean hasRows(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values); ResultSet rows = statement.executeQuery()) {
            return rows.next();
        }
    }

    private static boolean validPlayer(String player) {
        return player != null && !player.trim().isEmpty() && player.length() <= 64;
    }

    private static void validatePlayer(String player) {
        if (!validPlayer(player)) throw new IllegalArgumentException("Vote storage requires a valid player name.");
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    @FunctionalInterface
    private interface Transaction<T> {
        T run(Connection connection) throws SQLException;
    }

    static final class Snapshot {
        final Map<String, Tally> totals;
        final List<PendingVote> pending;

        private Snapshot(Map<String, Tally> totals, List<PendingVote> pending) {
            this.totals = totals;
            this.pending = pending;
        }
    }

    public static final class Tally {
        public final String player;
        public final int votes;
        public final long lastVoted;

        public Tally(String player, int votes, long lastVoted) {
            this.player = player;
            this.votes = votes;
            this.lastVoted = lastVoted;
        }
    }

    public static final class PendingVote {
        public final String id;
        public final String player;
        public final String service;
        public final String timestamp;
        public final String address;
        public final int total;
        public final long acceptedAt;
        public final String plan;
        public final int nextAction;
        public final boolean dispatching;
        public final boolean worldRestricted;
        public final boolean milestoneEligible;
        final String actionToken;

        public PendingVote(String id, String player, String service, String timestamp, String address, int total,
                           long acceptedAt, String plan, int nextAction, boolean dispatching) {
            this(id, player, service, timestamp, address, total, acceptedAt, plan, nextAction, dispatching, false, true);
        }

        public PendingVote(String id, String player, String service, String timestamp, String address, int total,
                           long acceptedAt, String plan, int nextAction, boolean dispatching, boolean worldRestricted,
                           boolean milestoneEligible) {
            this(id, player, service, timestamp, address, total, acceptedAt, plan, nextAction, dispatching,
                    worldRestricted, milestoneEligible, null);
        }

        private PendingVote(String id, String player, String service, String timestamp, String address, int total,
                            long acceptedAt, String plan, int nextAction, boolean dispatching, boolean worldRestricted,
                            boolean milestoneEligible, String actionToken) {
            this.id = id;
            this.player = player;
            this.service = service;
            this.timestamp = timestamp;
            this.address = address;
            this.total = total;
            this.acceptedAt = acceptedAt;
            this.plan = plan;
            this.nextAction = nextAction;
            this.dispatching = dispatching;
            this.worldRestricted = worldRestricted;
            this.milestoneEligible = milestoneEligible;
            this.actionToken = actionToken;
        }
    }

    public static final class Receipt {
        public final PendingVote pending;
        public final boolean duplicate;

        private Receipt(PendingVote pending, boolean duplicate) {
            this.pending = pending;
            this.duplicate = duplicate;
        }
    }

    public static final class PermanentVoteException extends SQLException {
        private static final long serialVersionUID = 1;

        private PermanentVoteException(String message) {
            super(message);
        }
    }
}
