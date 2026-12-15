package dev.mineage.voterewards;

import com.vexsoftware.votifier.model.Vote;
import com.vexsoftware.votifier.model.VotifierEvent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;

public final class MineageVoteRewards extends JavaPlugin implements Listener {
    private static final String FAKE_ADDRESS = "fakeVote.local";
    private static final int INTAKE_LIMIT = 4096;
    private static final int RECENT_KEY_LIMIT = 65536;
    private static final long VOTE_DAY = TimeUnit.DAYS.toMillis(1);

    public static volatile MineageVoteRewards p;

    private final Deque<Submission> intake = new ArrayDeque<>();
    private final Map<String, Long> recentlyReceived = new HashMap<>();
    private final Map<Vote, FakeRequest> fakeRequests = new IdentityHashMap<>();
    private final Map<String, QueuedVote> pending = new LinkedHashMap<>();
    private final DeliveryQueue delivery = new DeliveryQueue();
    private final Set<String> forceDelivery = new HashSet<>();
    private final Set<String> joinedPlayers = new HashSet<>();
    // A player can join and quit before the initial SQL read returns any rows.
    private final Set<String> blockedDuringLoad = new HashSet<>();
    private final Set<String> held = new HashSet<>();
    private final Map<String, Long> rewardRetries = new HashMap<>();
    private final Deque<Maintenance> maintenance = new ArrayDeque<>();
    private final Map<CommandSender, Integer> leaderboardRequests = new LinkedHashMap<>();

    private volatile Map<String, DB.Tally> totals = new ConcurrentHashMap<>();
    private volatile boolean ready;
    private volatile boolean stopping;
    private ExecutorService worker;
    private VoteSettings settings;
    private VoteLanguage language;
    private DB store;
    private VoteInbox inbox;
    private String storeKey;
    private QueuedVote active;
    private Submission intakeInProgress;
    private StoreLoad loading;
    private boolean maintenanceRunning;
    private boolean reloadRequested;
    private boolean deliveryRequested;
    private boolean leaderboardInProgress;
    private boolean indexedOfflinePlayers;
    private long intakeSequence;
    private long nextRecovery;
    private long nextPrune;
    private long nextReminder;

    @Override
    public void onLoad() {
        BundledExpansion.install(this);
    }

    @Override
    public void onEnable() {
        if (!getServer().getPluginManager().isPluginEnabled("Votifier")) {
            getLogger().severe("Enable NuVotifier before starting MineageVoteRewards.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try {
            saveDefaultConfig();
            language = VoteLanguage.load(this, true);
            settings = readSettings();
            store = settings.open(dataPath());
            inbox = new VoteInbox(dataPath().resolve("vote-inbox"), getLogger());
            storeKey = VoteInbox.storeKey(store, dataPath());
            intake.clear();
            recentlyReceived.clear();
            intakeSequence = 0;
            for (VoteInbox.Entry entry : inbox.readAll()) {
                intake.addLast(new Submission(entry, null));
                intakeSequence = Math.max(intakeSequence, entry.sequence);
            }
            if (!intake.isEmpty()) getLogger().info("Recovered " + intake.size() + " journaled incoming votes.");
        } catch (Exception failure) {
            getLogger().log(Level.SEVERE, "Could not initialize MineageVoteRewards.", failure);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        stopping = false;
        ready = false;
        totals = new ConcurrentHashMap<>();
        joinedPlayers.clear();
        blockedDuringLoad.clear();
        loading = null;
        indexedOfflinePlayers = false;
        intakeInProgress = null;
        active = null;
        pending.clear();
        delivery.clear();
        held.clear();
        forceDelivery.clear();
        rewardRetries.clear();
        maintenance.clear();
        leaderboardRequests.clear();
        maintenanceRunning = false;
        reloadRequested = false;
        leaderboardInProgress = false;
        deliveryRequested = false;
        nextRecovery = 0L;
        p = this;
        worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "MineageVoteRewards storage");
            thread.setDaemon(true);
            return thread;
        });
        Commands commands = new Commands(this);
        for (String command : new String[]{"mineagevoterewards", "vote", "votetop", "rewards", "fakevote"}) {
            getCommand(command).setExecutor(commands);
        }
        getServer().getPluginManager().registerEvents(this, this);
        nextPrune = 0L;
        getServer().getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
        loadStore(settings, store, language, null);
    }

    @Override
    public void onDisable() {
        stopping = true;
        ready = false;
        if (p == this) p = null;
        if (worker == null || worker.isShutdown()) return;

        // Intake already lives in the local inbox. Only an unused command reservation
        // needs an explicit release after the writer finishes its current operation.
        DB previous = store;
        Set<String> blocked = new HashSet<>(blockedDuringLoad);
        StoreLoad unfinished = loading;
        List<QueuedVote> release = new ArrayList<>();
        for (QueuedVote job : pending.values()) {
            if (job == active || (job.reservationOwned && !job.dispatched)) release.add(job);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9);
        worker.execute(() -> {
            if (unfinished != null) saveHolds(unfinished.target, unfinished.blocked);
            saveHolds(previous, blocked);
            for (QueuedVote job : release) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0) break;
                if (!job.reservationOwned || job.dispatched) continue;
                try {
                    previous.actionNotRun(job.row.id, job.next, job.actionToken);
                } catch (SQLException failure) {
                    getLogger().log(Level.WARNING, "Could not close an unused reward reservation " + job.row.id, failure);
                }
            }
        });
        worker.shutdown();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
                getLogger().warning("Vote storage did not finish in the shutdown window. Check pending rewards after restart.");
                worker.shutdownNow();
            }
        } catch (InterruptedException failure) {
            worker.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void saveHolds(DB database, Set<String> blocked) {
        if (blocked.isEmpty()) return;
        try {
            database.holdBlockedPlayers(blocked);
        } catch (SQLException failure) {
            getLogger().log(Level.WARNING, "Could not persist blocked-world holds during shutdown.", failure);
        }
    }

    VoteSettings settings() {
        return settings;
    }

    VoteLanguage language() {
        return language;
    }

    public boolean isVoteStoreReady() {
        return ready && !stopping;
    }

    int voteTotal(String player) {
        if (player == null) return 0;
        DB.Tally tally = totals.get(DB.key(player));
        return tally == null ? 0 : tally.votes;
    }

    long lastVoted(String player) {
        if (player == null) return 0L;
        DB.Tally tally = totals.get(DB.key(player));
        return tally == null ? 0L : tally.lastVoted;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onVotifierEvent(VotifierEvent event) {
        Vote vote = event.getVote();
        if (Bukkit.isPrimaryThread()) {
            receive(vote, fakeRequests.get(vote));
        } else if (vote != null) {
            String player = vote.getUsername();
            String service = vote.getServiceName();
            String timestamp = vote.getTimeStamp();
            String address = vote.getAddress();
            onMain(() -> receive(newVote(player, service, timestamp, address), null));
        }
    }

    public void processVote(Vote vote) {
        if (vote == null) return;
        Vote snapshot = newVote(vote.getUsername(), vote.getServiceName(), vote.getTimeStamp(), vote.getAddress());
        onMain(() -> receive(snapshot, null));
    }

    void fakeVote(CommandSender sender, String player, String provider, int forcedLucky) {
        Vote vote = newVote(player, provider, String.valueOf(System.currentTimeMillis()), FAKE_ADDRESS);
        fakeRequests.put(vote, new FakeRequest(sender, forcedLucky));
        try {
            getServer().getPluginManager().callEvent(new VotifierEvent(vote));
        } finally {
            fakeRequests.remove(vote);
        }
    }

    private void receive(Vote vote, FakeRequest fake) {
        if (stopping || vote == null) return;
        CommandSender sender = fake == null ? null : fake.sender;
        String player = playerName(vote.getUsername());
        String provider = printable(vote.getServiceName(), 128);
        if (player == null || !VoteSettings.validServiceName(provider)) {
            send(sender, "Vote ignored because its username or service is invalid.");
            getLogger().warning("Ignored a vote with an invalid username or service.");
            return;
        }
        Player online = getServer().getPlayerExact(player);
        if (online != null) player = online.getName();

        long now = System.currentTimeMillis();
        String normalizedProvider = VoteSettings.serviceKey(provider);
        String pair = receiptKey(storeKey, player, normalizedProvider);
        Long previousVoteAt = recentlyReceived.get(pair);
        long cutoff = now - TimeUnit.SECONDS.toMillis(settings.rateLimit);
        if (settings.rateLimit > 0 && previousVoteAt != null && previousVoteAt > cutoff) {
            send(sender, "Vote ignored because this player voted at that service too recently.");
            return;
        }
        if (queuedFor(storeKey, Long.MAX_VALUE) >= INTAKE_LIMIT) {
            send(sender, "Vote storage is busy. The vote could not be accepted.");
            getLogger().severe("Vote intake is full. Could not accept a vote for " + player + " at " + provider);
            return;
        }
        String address = printable(vote.getAddress(), 150);
        String timestamp = printable(vote.getTimeStamp(), 150);
        String recordedService = provider;
        if (fake != null) {
            address = FAKE_ADDRESS;
            if (fake.forcedLucky > 0) recordedService += "|" + fake.forcedLucky;
        } else if (FAKE_ADDRESS.equalsIgnoreCase(address)) {
            address = null;
        }
        VoteInbox.Entry entry = new VoteInbox.Entry(UUID.randomUUID().toString(), storeKey, ++intakeSequence,
                player, recordedService, normalizedProvider, timestamp == null ? "" : timestamp,
                address == null ? "" : address, now, settings.rateLimit, inBlockedWorld(online), settings.logEnabled);
        try {
            inbox.write(entry);
        } catch (IOException failure) {
            getLogger().log(Level.SEVERE, "Could not journal a vote for " + player + ".", failure);
            send(sender, "The vote could not be saved to the local inbox.");
            return;
        }
        intake.addLast(new Submission(entry, sender));
        if (!ready) send(sender, "Vote saved locally. Reward processing will resume when vote storage is available.");
    }

    private static String receiptKey(String store, String player, String provider) {
        return store + '\0' + DB.key(player) + '\0' + provider;
    }

    private void rememberReceived(VoteInbox.Entry entry) {
        // A rejected duplicate must never push the start of the next eligible window forward.
        // The SQL ledger remains authoritative even when this optional cache is full.
        if (entry.rateLimit > 0 && recentlyReceived.size() < RECENT_KEY_LIMIT) {
            recentlyReceived.merge(receiptKey(entry.store, entry.player, entry.provider), entry.acceptedAt, Math::max);
        }
    }

    private int queuedFor(String key, long cutoff) {
        int size = 0;
        for (Submission submission : intake) {
            if (submission.entry.store.equals(key) && submission.entry.sequence <= cutoff) size++;
        }
        return size;
    }

    private DB.Receipt persist(DB db, VoteInbox.Entry entry) throws SQLException {
        DB.Receipt receipt = db.recordDurable(entry.id, entry.player, entry.service, entry.timestamp, entry.address,
                entry.acceptedAt, entry.provider, entry.rateLimit, entry.worldRestricted);
        if (entry.log && receipt.pending != null && !receipt.duplicate) logVote(entry);
        return receipt;
    }

    private void tick() {
        long now = System.currentTimeMillis();
        if (now >= nextPrune) {
            long cutoff = now - TimeUnit.SECONDS.toMillis(settings.rateLimit);
            recentlyReceived.values().removeIf(time -> time <= cutoff);
            nextPrune = now + TimeUnit.SECONDS.toMillis(30);
        }

        if (settings.voteRemind && ready && now >= nextReminder) {
            nextReminder = now + TimeUnit.SECONDS.toMillis(settings.remindSeconds);
            for (Player player : getServer().getOnlinePlayers()) {
                if (!player.hasPermission("mineagevoterewards.noremind") && lastVoted(player.getName()) <= now - VOTE_DAY) {
                    sendMessages(player, settings.remindMessage);
                }
            }
        }

        if (maintenanceRunning) return;
        if (!maintenance.isEmpty()) {
            Maintenance next = maintenance.getFirst();
            if (!ready && next.replacement == null) {
                if (now >= nextRecovery) loadStore(settings, store, language, null);
                return;
            }
            if (intakeInProgress != null) return;
            if (ready && drainIntake(now, next.snapshotAfter)) return;
            if (ready && queuedFor(storeKey, next.snapshotAfter) > 0
                    && next.replacement != null && !next.replacement.sameDatabase(store)) {
                maintenance.removeFirst();
                reloadRequested = false;
                send(next.sender, "Votes are saved in the local inbox for the current database. Restore it before switching databases.");
                return;
            }
            if (active == null) maintenance.removeFirst().action.run();
            return;
        }
        if (!ready) {
            if (now >= nextRecovery) loadStore(settings, store, language, null);
            return;
        }
        drainIntake(now, Long.MAX_VALUE);
        if (rewardRetries.entrySet().removeIf(entry -> {
            if (entry.getValue() > now) return false;
            delivery.offer(entry.getKey());
            return true;
        })) deliveryRequested = true;
        if (active == null && deliveryRequested) startDelivery();
        loadLeaderboard();
    }

    private boolean drainIntake(long now, long cutoff) {
        if (intakeInProgress != null || intake.isEmpty()) return false;
        Set<String> waitingPlayers = new HashSet<>();
        for (Submission submission : intake) {
            VoteInbox.Entry entry = submission.entry;
            if (entry.sequence > cutoff) break;
            if (!entry.store.equals(storeKey) || !waitingPlayers.add(DB.key(entry.player))) continue;
            if (submission.retryAt <= now) {
                accept(submission);
                return true;
            }
        }
        return false;
    }

    private void accept(Submission submission) {
        VoteInbox.Entry entry = submission.entry;
        DB target = store;
        intakeInProgress = submission;
        storage("save a vote for " + entry.player, () -> persist(target, entry), receipt -> {
            DB.PendingVote row = receipt.pending;
            if (row != null && submission.entry.worldRestricted && !row.worldRestricted) {
                QueuedVote known = pending.get(row.id);
                if (known != null) known.worldRestricted = true;
                storage("save the world restriction for " + row.id, () -> {
                    target.requireAllowedWorld(row.id);
                    return null;
                }, ignored -> acceptReceipt(submission, receipt),
                        failure -> delayIntake(submission));
            } else {
                acceptReceipt(submission, receipt);
            }
        }, failure -> {
            if (!(failure instanceof DB.PermanentVoteException || failure instanceof IllegalArgumentException)) {
                delayIntake(submission);
                return;
            }
            try {
                inbox.quarantine(entry.id);
                intakeInProgress = null;
                intake.remove(submission);
                getLogger().warning("Vote " + entry.id + " could not be stored. The rejected inbox file was preserved.");
                send(submission.sender, "Vote could not be stored. The rejected receipt was preserved as " + entry.id + ".");
            } catch (IOException quarantineFailure) {
                getLogger().log(Level.WARNING, "Could not separate rejected inbox vote " + entry.id, quarantineFailure);
                delayIntake(submission);
            }
        });
    }

    private void acceptReceipt(Submission submission, DB.Receipt receipt) {
        intakeInProgress = null;
        intake.remove(submission);
        try {
            inbox.remove(submission.entry.id);
        } catch (IOException failure) {
            getLogger().log(Level.WARNING, "Vote receipt is in the database, but inbox cleanup failed: "
                    + submission.entry.id, failure);
        }
        if (receipt.duplicate && receipt.pending == null) {
            send(submission.sender, "Vote ignored because it was already recorded or received too recently.");
            return;
        }
        DB.PendingVote row = receipt.pending;
        rememberReceived(submission.entry);
        boolean worldRestricted = row.worldRestricted || submission.entry.worldRestricted;
        QueuedVote job = pending.get(row.id);
        if (job == null) {
            job = new QueuedVote(row, !eligible(row.player, worldRestricted, false));
            totals.put(DB.key(row.player), new DB.Tally(row.player, row.total, Math.max(lastVoted(row.player), row.acceptedAt)));
            pending.put(row.id, job);
            delivery.index(row.player, row.id);
            if (job.queued) ProcessReward.announceQueued(this, settings, deliveryVote(row));
        }
        job.worldRestricted |= worldRestricted;
        job.restrictionSaved |= worldRestricted;
        job.restrictionJournaled = false;
        delivery.offer(row.id);
        send(submission.sender, "Recorded vote for " + row.player + " (" + row.total + " total)."
                + (job.queued ? " Reward queued." : ""));
        deliveryRequested = true;
    }

    private void delayIntake(Submission submission) {
        intakeInProgress = null;
        submission.retryAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
        if (!submission.reported) {
            submission.reported = true;
            send(submission.sender, "Vote kept in the local inbox. The next storage attempt will retry it.");
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        joinedPlayers.add(DB.key(player.getName()));
        playerChanged(player);
        if (settings.onJoin) {
            getServer().getScheduler().runTaskLater(this, () -> {
                if (getServer().getPlayer(player.getUniqueId()) == player) sendMessages(player, settings.joinMessage);
            }, 20L);
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        playerChanged(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        playerChanged(event.getPlayer());
    }

    private void playerChanged(Player player) {
        delivery.offerPlayer(player.getName());
        deliveryRequested = true;
        String name = player.getName();
        if (loading != null && loading.settings.blockedWorlds.contains(player.getWorld().getName())) {
            loading.blocked.add(DB.key(name));
        }
        if (!inBlockedWorld(player)) return;
        if (!ready) blockedDuringLoad.add(DB.key(name));
        for (Submission submission : intake) {
            if (submission.entry.worldRestricted || !submission.entry.store.equals(storeKey)
                    || !submission.entry.player.equalsIgnoreCase(name)) continue;
            restrictInboxEntry(submission);
        }
        for (String id : delivery.idsFor(name)) preserveBlockedWorld(pending.get(id));
    }

    private boolean restrictInboxEntry(Submission submission) {
        VoteInbox.Entry restricted = submission.entry.restrictWorld();
        submission.entry = restricted;
        try {
            inbox.write(restricted);
            return true;
        } catch (IOException failure) {
            getLogger().log(Level.WARNING, "Could not update the blocked-world state in the inbox for "
                    + restricted.id, failure);
            return false;
        }
    }

    private void startDelivery() {
        // Bound the work for a large offline queue, including after a database reload.
        for (int remaining = 256; remaining > 0; remaining--) {
            String id = delivery.poll();
            if (id == null) {
                deliveryRequested = false;
                return;
            }
            QueuedVote job = pending.get(id);
            if (job == null) continue;
            boolean force = forceDelivery.contains(job.row.id);
            if (!force && inBlockedWorld(getServer().getPlayerExact(job.row.player))) preserveBlockedWorld(job);
            if (job.worldRestricted && !job.restrictionSaved) preserveBlockedWorld(job);
            if (rewardRetries.containsKey(job.row.id)) continue;
            if (job.retryRelease) {
                active = job;
                releaseUnusedAction(job, job.releaseWasMissing);
                return;
            }
            if (job.refreshNeeded) {
                active = job;
                refreshReward(job);
                return;
            }
            if (job.uncertain || held.contains(job.row.id)
                    || !eligible(job.row.player, job.worldRestricted, force)) continue;
            prepareDelivery(job);
            return;
        }
    }

    private void prepareDelivery(QueuedVote job) {
        active = job;
        try {
            if (job.savedPlan != null) {
                if (job.plan == null) job.plan = DeliveryPlan.decode(job.savedPlan);
                advance(job);
            } else {
                if (job.plan == null) {
                    job.plan = ProcessReward.plan(this, settings, deliveryVote(job.row), getServer().getPlayerExact(job.row.player),
                            job.row.total, forcedLucky(job.row), job.queued, job.row.milestoneEligible);
                }
                String saved = job.plan.encode();
                DB target = store;
                storage("save the reward plan " + job.row.id, () -> {
                    target.savePlan(job.row.id, saved, job.row.player);
                    return null;
                }, result -> {
                    job.savedPlan = saved;
                    advance(job);
                }, failure -> refreshReward(job));
            }
        } catch (RuntimeException failure) {
            getLogger().log(Level.WARNING, "Cannot plan reward " + job.row.id + " for " + job.row.player, failure);
            hold(job, false);
        }
    }

    private void advance(QueuedVote job) {
        // If a player message is itself the reward, reserve and checkpoint it just like
        // a command. Otherwise a logout between deleting the row and sending it loses the reward.
        int actions = job.plan.isMessageOnly() ? 1 : job.plan.commands.size();
        if (job.next >= actions) {
            complete(job);
            return;
        }
        if (!canDeliver(job)) {
            finish();
            return;
        }
        DB target = store;
        job.dispatched = false;
        storage("reserve reward action " + job.row.id, () -> {
            job.actionToken = target.beginAction(job.row.id, job.next, job.savedPlan);
            job.reservationOwned = true;
            return null;
        }, result -> dispatch(job), failure -> refreshReward(job));
    }

    private void dispatch(QueuedVote job) {
        if (!canDeliver(job)) {
            releaseUnusedAction(job, false);
            return;
        }
        job.dispatched = true;
        try {
            RewardDispatch.Result result;
            if (job.plan.isMessageOnly()) {
                job.plan.announce(this, settings, job.row.player);
                result = RewardDispatch.Result.EXECUTED;
            } else {
                result = RewardDispatch.dispatch(job.plan.commands.get(job.next));
            }
            if (result == RewardDispatch.Result.NOT_RUN) {
                job.dispatched = false;
                releaseUnusedAction(job, true);
                return;
            }
            if (result == RewardDispatch.Result.UNCERTAIN) {
                getLogger().warning("Reward " + job.row.id + " command " + (job.next + 1)
                        + " returned failure after execution started. Check its outcome before resolving it.");
                hold(job, true);
                return;
            }
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(Level.SEVERE, "Reward " + job.row.id + " command " + (job.next + 1)
                    + " failed during dispatch. Check its outcome before resolving it.", failure);
            hold(job, true);
            return;
        }

        DB target = store;
        storage("confirm reward action " + job.row.id, () -> {
            target.actionDone(job.row.id, job.next, job.actionToken);
            job.reservationOwned = false;
            return null;
        }, result -> {
            job.dispatched = false;
            job.next++;
            advance(job);
        }, failure -> refreshReward(job));
    }

    private void releaseUnusedAction(QueuedVote job, boolean missing) {
        DB target = store;
        storage("release unused reward action " + job.row.id, () -> {
            target.actionNotRun(job.row.id, job.next, job.actionToken);
            job.reservationOwned = false;
            return null;
        }, result -> {
            job.retryRelease = false;
            if (missing) {
                getLogger().warning("Reward " + job.row.id + " for " + job.row.player + " is pending because command "
                        + (job.next + 1) + " could not be dispatched.");
                hold(job, false);
            } else {
                finish();
            }
        }, failure -> reconcileUnusedReservation(job, missing));
    }

    private void reconcileUnusedReservation(QueuedVote job, boolean missing) {
        DB target = store;
        storage("check the unused reservation " + job.row.id, () -> target.pending(job.row.id), row -> {
            if (row == null) {
                removeReward(job.row.id);
                finish();
            } else if (row.dispatching && row.nextAction == job.next && Objects.equals(row.actionToken, job.actionToken)) {
                retryRelease(job, missing);
            } else {
                job.reservationOwned = false;
                QueuedVote updated = refreshed(job, row);
                if (row.dispatching || (missing && row.nextAction == job.next)) {
                    hold(updated, row.dispatching);
                } else {
                    retryReward(updated);
                }
            }
        }, failure -> retryRelease(job, missing));
    }

    private void retryRelease(QueuedVote job, boolean missing) {
        job.retryRelease = true;
        job.releaseWasMissing = missing;
        retryReward(job);
    }

    private void complete(QueuedVote job) {
        DB target = store;
        storage("complete reward " + job.row.id, () -> {
            target.complete(job.row.id, job.next, job.savedPlan);
            return null;
        }, result -> {
            removeReward(job.row.id);
            finish();
            if (!job.plan.isMessageOnly()) job.plan.announce(this, settings, job.row.player);
        }, failure -> refreshReward(job));
    }

    private void hold(QueuedVote job, boolean uncertain) {
        job.uncertain = uncertain;
        held.add(job.row.id);
        forceDelivery.remove(job.row.id);
        finish();
    }

    private void refreshReward(QueuedVote job) {
        job.refreshNeeded = true;
        DB target = store;
        storage("read the saved state of reward " + job.row.id, () -> target.pending(job.row.id), row -> {
            if (row == null) {
                removeReward(job.row.id);
                finish();
            } else {
                QueuedVote updated = refreshed(job, row);
                if (row.dispatching) hold(updated, true);
                else retryReward(updated);
            }
        }, failure -> retryReward(job));
    }

    private void removeReward(String id) {
        QueuedVote removed = pending.remove(id);
        if (removed != null) delivery.remove(removed.row.player, id);
        forceDelivery.remove(id);
        held.remove(id);
        rewardRetries.remove(id);
    }

    private QueuedVote refreshed(QueuedVote job, DB.PendingVote row) {
        QueuedVote updated = new QueuedVote(row, job.queued);
        updated.worldRestricted |= job.worldRestricted;
        if (!row.player.equals(job.row.player)) {
            delivery.remove(job.row.player, row.id);
            delivery.index(row.player, row.id);
        } else if (row.plan == null) {
            updated.plan = job.plan;
        }
        pending.put(row.id, updated);
        return updated;
    }

    private void retryReward(QueuedVote job) {
        rewardRetries.put(job.row.id, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(3));
        finish();
    }

    private void finish() {
        active = null;
        deliveryRequested = true;
    }

    private boolean canDeliver(QueuedVote job) {
        Player online = getServer().getPlayerExact(job.row.player);
        // A forced console command can run offline. A chat-only reward needs a recipient.
        if (online == null && job.plan.isMessageOnly()) {
            forceDelivery.remove(job.row.id);
            return false;
        }
        if (forceDelivery.contains(job.row.id)) return true;
        if (inBlockedWorld(online)) {
            preserveBlockedWorld(job);
            return false;
        }
        return online != null || (!settings.onlineOnly && !job.worldRestricted);
    }

    private boolean inBlockedWorld(Player player) {
        return player != null && settings.blockedWorlds.contains(player.getWorld().getName());
    }

    private boolean eligible(String player, boolean worldRestricted, boolean force) {
        if (force) return true;
        Player online = getServer().getPlayerExact(player);
        return online == null ? !settings.onlineOnly && !worldRestricted : !inBlockedWorld(online);
    }

    private void preserveBlockedWorld(QueuedVote job) {
        job.worldRestricted = true;
        if (job.restrictionSaved || job.restrictionJournaled || job.restrictionWriting) return;
        for (Submission submission : intake) {
            if (submission.entry.id.equals(job.row.id)) {
                job.restrictionJournaled = restrictInboxEntry(submission);
                return;
            }
        }
        String provider = VoteSettings.serviceKey(deliveryVote(job.row).getServiceName());
        VoteInbox.Entry hold = new VoteInbox.Entry(job.row.id, storeKey, ++intakeSequence, job.row.player,
                job.row.service, provider.isEmpty() ? "default" : provider, job.row.timestamp,
                job.row.address, job.row.acceptedAt, 0, true, false);
        try {
            inbox.write(hold);
            intake.addLast(new Submission(hold, null));
            job.restrictionJournaled = true;
            return;
        } catch (IOException failure) {
            getLogger().log(Level.WARNING, "Could not journal the blocked-world hold for " + job.row.id, failure);
        }
        if (!ready || rewardRetries.containsKey(job.row.id)) return;
        DB target = store;
        job.restrictionWriting = true;
        storage("save the blocked-world hold for " + job.row.id, () -> {
            if (target.pending(job.row.id) != null) target.requireAllowedWorld(job.row.id);
            return null;
        }, ignored -> {
            job.restrictionWriting = false;
            job.restrictionSaved = true;
        }, failure -> {
            job.restrictionWriting = false;
            rewardRetries.put(job.row.id, System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(3));
        });
    }

    void reload(CommandSender sender) {
        if (reloadRequested) {
            send(sender, "A MineageVoteRewards reload is already pending.");
            return;
        }
        try {
            VoteSettings configured = readSettings();
            VoteLanguage configuredLanguage = VoteLanguage.load(this, false);
            DB replacement = configured.open(dataPath());
            boolean recovering = !ready;
            reloadRequested = true;
            Maintenance request = new Maintenance(recovering ? 0 : intakeSequence, replacement, sender,
                    () -> loadStore(configured, replacement, configuredLanguage, sender));
            if (recovering) maintenance.addFirst(request);
            else maintenance.addLast(request);
        } catch (Exception failure) {
            getLogger().warning("Could not reload MineageVoteRewards: " + firstLine(failure));
            send(sender, "MineageVoteRewards reload failed. " + firstLine(failure));
        }
    }

    void resetTotals(CommandSender sender) {
        maintain(sender, "reset vote totals", DB::clearTotals, language.message("cleartotals.success"));
    }

    void clearPending(CommandSender sender, String player) {
        if (player == null) {
            maintain(sender, "clear pending rewards", db -> db.clearQueue(null),
                    language.message("clearqueue.success"));
            return;
        }
        VoteLanguage messages = language;
        maintainForPlayer(sender, "clear pending rewards", player, db -> {
            int removed = db.deleteQueuedRewards(player);
            return messages.message(removed == 0 ? "clearqueue.player-empty" : "clearqueue.player-success",
                    "{player}", player);
        });
    }

    void setTotal(CommandSender sender, String player, int total) {
        maintainForPlayer(sender, "update the vote total", player, db -> {
            db.setTotal(player, total);
            return "Set " + player + "'s vote total to " + total + ".";
        });
    }

    void withKnownPlayer(CommandSender sender, String player, Runnable action) {
        if (!ready) {
            language.send(sender, "storage-unavailable");
            return;
        }
        String key = DB.key(player);
        if (totals.containsKey(key)
                || !delivery.idsFor(player).isEmpty()
                || hasJoined(player)) {
            action.run();
            return;
        }
        String operation = "verify the vote player";
        runMaintenance(sender, operation, null, db -> db.knowsPlayer(player), known -> {
            if (known) action.run();
            else sendInvalidPlayer(sender);
        }, reason -> "Could not " + operation + ". " + reason);
    }

    void sendInvalidPlayer(CommandSender sender) {
        language.sendUnprefixed(sender, "pending.invalid-player");
    }

    private boolean hasJoined(String name) {
        String key = DB.key(name);
        if (joinedPlayers.contains(key) || getServer().getPlayerExact(name) != null) return true;
        if (!indexedOfflinePlayers) {
            // Spigot 1.8's name lookup can request an online profile for a typo.
            // Index local player saves once and keep the names current as players join.
            for (OfflinePlayer player : getServer().getOfflinePlayers()) {
                String savedName = player.getName();
                if (savedName != null) joinedPlayers.add(DB.key(savedName));
            }
            indexedOfflinePlayers = true;
        }
        return joinedPlayers.contains(key);
    }

    void renamePlayer(String oldPlayer, String newPlayer) {
        String from = playerName(oldPlayer);
        String to = playerName(newPlayer);
        if (from == null || to == null) throw new IllegalArgumentException("Invalid player name");
        onMain(() -> maintain(null, "transfer votes from " + from + " to " + to, db -> db.rename(from, to),
                "Transferred votes from " + from + " to " + to + "."));
    }

    void resolve(CommandSender sender, String id, boolean skip) {
        VoteLanguage messages = language;
        QueuedVote job = pending.get(id);
        if (job == null || !job.uncertain) {
            messages.send(sender, "resolve.no-action");
            return;
        }
        held.remove(id);
        maintain(sender, "resolve pending reward " + id, db -> db.resolveAction(id, skip, job.next, job.savedPlan, job.actionToken),
                messages.message(skip ? "resolve.skipped" : "resolve.retried", "{id}", id),
                reason -> messages.message("resolve.storage-error", "{id}", id, "{reason}", reason));
    }

    void listPending(CommandSender sender, int page, String player) {
        if (!ready) {
            language.send(sender, "storage-unavailable");
            return;
        }
        List<QueuedVote> matches = new ArrayList<>();
        for (QueuedVote job : pending.values()) {
            if (player == null || job.row.player.equalsIgnoreCase(player)) matches.add(job);
        }
        matches.sort(Comparator.comparingInt(job -> job.uncertain ? 0 : held.contains(job.row.id) ? 1 : 2));
        int pages = Math.max(1, (matches.size() + 19) / 20);
        if (page < 1 || page > pages) {
            language.send(sender, "pending.page-out-of-range", "{pages}", Integer.toString(pages));
            return;
        }
        language.send(sender, "pending.header", "{count}", Integer.toString(matches.size()),
                "{page}", Integer.toString(page), "{pages}", Integer.toString(pages));
        int from = (page - 1) * 20;
        for (QueuedVote job : matches.subList(from, Math.min(from + 20, matches.size()))) {
            String statusKey = job.uncertain ? "uncertain" : held.contains(job.row.id) ? "held"
                    : rewardRetries.containsKey(job.row.id) ? "storage-retry" : "queued";
            String status = language.text("pending.status." + statusKey, "{action}", Integer.toString(job.next + 1));
            language.send(sender, "pending.entry", "{id}", job.row.id, "{player}", job.row.player, "{status}", status);
        }
    }

    void repair(CommandSender sender, String id, String replacement) {
        VoteLanguage messages = language;
        QueuedVote job = pending.get(id);
        if (!ready || job == null || job == active || job.uncertain || job.reservationOwned || job.savedPlan == null) {
            messages.send(sender, "repair.no-action");
            return;
        }
        int index = job.next;
        String newPlan;
        try {
            DeliveryPlan oldPlan = DeliveryPlan.decode(job.savedPlan);
            if (index >= oldPlan.commands.size()) throw new IllegalArgumentException("All actions are already complete.");
            newPlan = replacement == null ? null : oldPlan.replaceCommand(index, replacement).encode();
        } catch (IllegalArgumentException failure) {
            messages.send(sender, "repair.invalid-plan", "{reason}", firstLine(failure));
            return;
        }
        held.remove(id);
        rewardRetries.remove(id);
        maintain(sender, "repair reward " + id, db -> db.repairAction(id, index, newPlan, replacement == null, job.savedPlan),
                messages.message(replacement == null ? "repair.skipped" : "repair.replaced", "{id}", id),
                reason -> messages.message("repair.storage-error", "{id}", id, "{reason}", reason));
    }

    void forcePending(CommandSender sender) {
        if (!ready) {
            language.send(sender, "storage-unavailable");
            return;
        }
        int count = 0;
        int uncertain = 0;
        // Rebuild from the full queue so newly scheduled votes cannot jump ahead of waiting ones.
        delivery.clearScheduled();
        for (QueuedVote job : pending.values()) {
            if (job.uncertain) {
                uncertain++;
            } else {
                held.remove(job.row.id);
                rewardRetries.remove(job.row.id);
                delivery.offer(job.row.id);
                if (forceDelivery.add(job.row.id)) count++;
            }
        }
        deliveryRequested = true;
        send(sender, "Scheduled " + count + " pending rewards."
                + (uncertain > 0 ? " " + uncertain + " require a separate action decision." : ""));
    }

    void showTop(CommandSender sender, int count) {
        if (!ready) {
            language.send(sender, "storage-unavailable");
            return;
        }
        leaderboardRequests.put(sender, count);
    }

    private void loadLeaderboard() {
        if (leaderboardInProgress || leaderboardRequests.isEmpty()) return;
        Map<CommandSender, Integer> requests = new LinkedHashMap<>(leaderboardRequests);
        leaderboardRequests.clear();
        int count = java.util.Collections.max(requests.values());
        DB target = store;
        leaderboardInProgress = true;
        storage("load the vote leaderboard", () -> target.top(count), leaders -> {
            leaderboardInProgress = false;
            requests.forEach((sender, limit) -> sendLeaderboard(sender, leaders, limit));
        }, failure -> {
            leaderboardInProgress = false;
            requests.keySet().forEach(sender -> send(sender, "Could not load the vote leaderboard."));
        });
    }

    private void sendLeaderboard(CommandSender sender, List<DB.Tally> leaders, int limit) {
        if (sender instanceof Player && !((Player) sender).isOnline()) return;
        sendMessages(sender, settings.voteTopHeader);
        for (int index = 0; index < Math.min(limit, leaders.size()); index++) {
            DB.Tally tally = leaders.get(index);
            String line = settings.voteTopFormat.replace("{POSITION}", String.valueOf(index + 1))
                    .replace("{TOTAL}", String.valueOf(tally.votes)).replace("{username}", tally.player);
            send(sender, formatMessage(line));
        }
    }

    private void maintain(CommandSender sender, String operation, DatabaseChange change, String success) {
        maintain(sender, operation, change, success, reason -> "Could not " + operation + ". " + reason);
    }

    private void maintain(CommandSender sender, String operation, DatabaseChange change, String success,
                          Function<String, String> errorMessage) {
        maintainResult(sender, operation, null, db -> {
            change.apply(db);
            return success;
        }, errorMessage);
    }

    private void maintainForPlayer(CommandSender sender, String operation, String player,
                                   DatabaseOperation<String> change) {
        maintainResult(sender, operation, player, change, reason -> "Could not " + operation + ". " + reason);
    }

    private void maintainResult(CommandSender sender, String operation, String player, DatabaseOperation<String> change,
                                Function<String, String> errorMessage) {
        runMaintenance(sender, operation, player, db -> {
            String message = change.apply(db);
            return new MaintenanceResult(db.snapshot(), message);
        }, result -> {
            if (result == null) {
                sendInvalidPlayer(sender);
                return;
            }
            applySnapshot(result.snapshot);
            held.retainAll(pending.keySet());
            forceDelivery.retainAll(pending.keySet());
            if (sender == null) getLogger().info(result.message);
            else if (!result.message.isEmpty()) send(sender, result.message);
        }, errorMessage);
    }

    private <T> void runMaintenance(CommandSender sender, String operation, String player, DatabaseOperation<T> task,
                                    Consumer<T> resultHandler, Function<String, String> errorMessage) {
        if (!ready) {
            language.send(sender, "storage-unavailable");
            if (sender == null) getLogger().warning("Could not " + operation + " because vote storage is unavailable.");
            return;
        }
        long cutoff = intakeSequence;
        DB requestedStore = store;
        maintenance.addLast(new Maintenance(intakeSequence, null, sender, () -> {
            DB target = store;
            if (requestedStore != target && !requestedStore.sameDatabase(target)) {
                reportSkipped(sender, operation, "the vote database changed");
                return;
            }
            if (blockedByIntake(player, cutoff)) {
                reportSkipped(sender, operation, "earlier votes are still waiting for storage");
                return;
            }
            boolean validatePlayer = player != null && !hasJoined(player);
            maintenanceRunning = true;
            storage(operation, () -> {
                if (validatePlayer && !target.knowsPlayer(player)) return null;
                return task.apply(target);
            }, result -> {
                maintenanceRunning = false;
                resultHandler.accept(result);
            }, failure -> {
                maintenanceRunning = false;
                ready = false;
                nextRecovery = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(3);
                String message = errorMessage.apply(firstLine(failure));
                if (!message.isEmpty()) send(sender, message);
            });
        }));
    }

    private boolean blockedByIntake(String player, long cutoff) {
        for (Submission submission : intake) {
            VoteInbox.Entry entry = submission.entry;
            if (entry.sequence > cutoff) break;
            if (entry.store.equals(storeKey) && (player == null || entry.player.equalsIgnoreCase(player))) return true;
        }
        return false;
    }

    private void reportSkipped(CommandSender sender, String operation, String reason) {
        String text = "Could not " + operation + " because " + reason + ". Please try again.";
        if (sender == null) getLogger().warning(text);
        else send(sender, text);
    }

    private static final class StoreLoad {
        final DB target;
        final VoteSettings settings;
        final Set<String> blocked = new HashSet<>();

        StoreLoad(DB target, VoteSettings settings) {
            this.target = target;
            this.settings = settings;
        }
    }

    private void loadStore(VoteSettings configured, DB replacement, VoteLanguage configuredLanguage,
                           CommandSender sender) {
        maintenanceRunning = true;
        StoreLoad request = new StoreLoad(replacement, configured);
        loading = request;
        boolean changed = sender != null && !store.sameDatabase(replacement);
        String previousDatabase = store.identity().replace('\0', ' ');
        int previousQueueSize = pending.size();
        storage("load vote storage", () -> {
            replacement.initialize();
            return replacement.snapshot();
        }, snapshot -> {
            loading = null;
            // A vote may have arrived while the replacement connection was opening.
            // Finish those writes on their original store before allowing a switch.
            if (changed && ready && queuedFor(storeKey, Long.MAX_VALUE) > 0) {
                maintenanceRunning = false;
                reloadRequested = false;
                reportSkipped(sender, "switch databases", "votes arrived during reload");
                return;
            }
            if (changed) {
                pending.clear();
                blockedDuringLoad.clear();
                recentlyReceived.clear();
            }
            blockedDuringLoad.addAll(request.blocked);
            store = replacement;
            storeKey = VoteInbox.storeKey(replacement, dataPath());
            settings = configured;
            language = configuredLanguage;
            applySnapshot(snapshot);
            if (sender != null) {
                held.clear();
                forceDelivery.clear();
                rewardRetries.clear();
            } else {
                held.retainAll(pending.keySet());
                forceDelivery.retainAll(pending.keySet());
                rewardRetries.keySet().retainAll(pending.keySet());
            }
            ready = true;
            maintenanceRunning = false;
            if (sender != null) reloadRequested = false;
            nextReminder = System.currentTimeMillis() + 1000L;
            getLogger().info("Loaded " + pending.size() + " queued votes from storage.");
            if (sender != null) {
                language.send(sender, "reload.success", "{version}", getDescription().getVersion());
                if (changed) {
                    send(sender, "Vote database changed from " + previousDatabase + " to "
                            + replacement.identity().replace('\0', ' ') + ".");
                    if (previousQueueSize > 0) {
                        send(sender, previousQueueSize + " pending rewards are still stored in the previous database.");
                    }
                }
            }
            int parked = intake.size() - queuedFor(storeKey, Long.MAX_VALUE);
            if (parked > 0) getLogger().warning(parked + " inbox votes belong to another configured database and were kept.");
        }, failure -> {
            loading = null;
            maintenanceRunning = false;
            if (sender != null) reloadRequested = false;
            if (!ready) nextRecovery = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(10);
            send(sender, "MineageVoteRewards reload failed. " + firstLine(failure));
        });
    }

    private void applySnapshot(DB.Snapshot snapshot) {
        totals = new ConcurrentHashMap<>(snapshot.totals);
        recentlyReceived.clear();
        Map<String, QueuedVote> previous = new HashMap<>(pending);
        Set<String> inboxRestrictions = new HashSet<>();
        for (Submission submission : intake) {
            if (submission.entry.worldRestricted && submission.entry.store.equals(storeKey)) {
                inboxRestrictions.add(submission.entry.id);
            }
        }
        pending.clear();
        delivery.clear();
        for (DB.PendingVote row : snapshot.pending) {
            QueuedVote before = previous.get(row.id);
            QueuedVote job = new QueuedVote(row, before == null || before.queued);
            job.worldRestricted |= inboxRestrictions.contains(row.id) || (before != null && before.worldRestricted);
            job.restrictionJournaled = inboxRestrictions.contains(row.id);
            delivery.offer(row.id);
            pending.put(row.id, job);
            delivery.index(row.player, row.id);
            if (blockedDuringLoad.contains(DB.key(row.player))) preserveBlockedWorld(job);
        }
        blockedDuringLoad.clear();
        deliveryRequested = true;
    }

    private <T> void storage(String operation, Callable<T> task, Consumer<T> success, Consumer<Throwable> failure) {
        // A reward event or command may synchronously disable the plugin.
        if (stopping) return;
        ExecutorService owner = worker;
        owner.execute(() -> {
            T result;
            try {
                result = task.call();
            } catch (Exception | LinkageError error) {
                getLogger().log(Level.WARNING, "Could not " + operation, error);
                onMain(() -> {
                    if (worker == owner) failure.accept(error);
                });
                return;
            }
            onMain(() -> {
                if (worker == owner) success.accept(result);
            });
        });
    }

    private void onMain(Runnable task) {
        if (stopping || !isEnabled()) return;
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            try {
                getServer().getScheduler().runTask(this, () -> {
                    if (!stopping) task.run();
                });
            } catch (org.bukkit.plugin.IllegalPluginAccessException error) {
                if (!stopping && isEnabled()) throw error;
            }
        }
    }

    private VoteSettings readSettings() throws IOException, org.bukkit.configuration.InvalidConfigurationException {
        return VoteSettings.load(dataPath().resolve("config.yml"));
    }

    private Path dataPath() {
        return getDataFolder().toPath().toAbsolutePath().normalize();
    }

    static String playerName(String raw) {
        if (raw == null) return null;
        String name = raw.trim();
        return name.matches("[A-Za-z0-9_-]{1,16}") ? name : null;
    }

    private static String printable(String value, int limit) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.length() <= limit && trimmed.chars().noneMatch(Character::isISOControl) ? trimmed : null;
    }

    private static Vote deliveryVote(DB.PendingVote row) {
        String service = row.service;
        if (FAKE_ADDRESS.equals(row.address)) {
            int split = service.lastIndexOf('|');
            if (split >= 0) service = service.substring(0, split);
        }
        return newVote(row.player, service, row.timestamp, row.address);
    }

    private static int forcedLucky(DB.PendingVote row) {
        if (!FAKE_ADDRESS.equals(row.address)) return 0;
        int split = row.service.lastIndexOf('|');
        if (split < 0) return 0;
        try {
            return Math.max(0, Integer.parseInt(row.service.substring(split + 1)));
        } catch (NumberFormatException failure) {
            return 0;
        }
    }

    private static Vote newVote(String player, String service, String timestamp, String address) {
        Vote vote = new Vote();
        vote.setUsername(player);
        vote.setServiceName(service);
        vote.setTimeStamp(timestamp);
        vote.setAddress(address);
        return vote;
    }

    public String formatMessage(String message, CommandSender sender) {
        String name = sender.getName();
        return render(message, "", name, ready ? Integer.toString(voteTotal(name)) : "unavailable");
    }

    public String formatMessage(String message, Vote... vote) {
        if (vote == null || vote.length == 0 || vote[0] == null) return render(message, "", "", "0");
        return formatVoteMessage(message, vote[0], voteTotal(vote[0].getUsername()));
    }

    public String formatVoteMessage(String message, Vote vote, int total) {
        if (vote == null) return render(message, "", "", Integer.toString(total));
        return render(message, vote.getServiceName(), vote.getUsername(), Integer.toString(total));
    }

    private static String render(String message, String service, String player, String count) {
        return VoteTemplate.render(message, service, player, count);
    }

    private void sendMessages(CommandSender sender, List<String> lines) {
        for (String line : lines) send(sender, formatMessage(line, sender));
    }

    private static void send(CommandSender sender, String text) {
        if (sender != null) sender.sendMessage(text);
    }

    private void logVote(VoteInbox.Entry submission) {
        String line = Instant.ofEpochMilli(submission.acceptedAt) + " " + submission.player + " voted at "
                + submission.service + System.lineSeparator();
        try {
            Files.write(dataPath().resolve("vote.log"), line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException failure) {
            getLogger().log(Level.WARNING, "The vote was saved, but vote.log could not be written.", failure);
        }
    }

    private static String firstLine(Throwable error) {
        String message = error.getMessage();
        return message == null ? error.getClass().getSimpleName() : message.split("\\r?\\n", 2)[0];
    }

    @FunctionalInterface
    private interface DatabaseChange {
        void apply(DB db) throws SQLException;
    }

    @FunctionalInterface
    private interface DatabaseOperation<T> {
        T apply(DB db) throws SQLException;
    }

    private static final class MaintenanceResult {
        final DB.Snapshot snapshot;
        final String message;

        MaintenanceResult(DB.Snapshot snapshot, String message) {
            this.snapshot = snapshot;
            this.message = message;
        }
    }

    private static final class QueuedVote {
        final DB.PendingVote row;
        final boolean queued;
        String savedPlan;
        DeliveryPlan plan;
        int next;
        boolean uncertain;
        boolean worldRestricted;
        boolean restrictionSaved;
        boolean restrictionJournaled;
        boolean restrictionWriting;
        boolean retryRelease;
        boolean releaseWasMissing;
        boolean refreshNeeded;
        volatile String actionToken;
        volatile boolean reservationOwned;
        boolean dispatched;

        QueuedVote(DB.PendingVote row, boolean queued) {
            this.row = row;
            this.queued = queued;
            this.savedPlan = row.plan;
            this.next = row.nextAction;
            this.actionToken = row.actionToken;
            this.uncertain = row.dispatching;
            this.worldRestricted = row.worldRestricted;
            this.restrictionSaved = row.worldRestricted;
        }
    }

    private static final class Submission {
        VoteInbox.Entry entry;
        final CommandSender sender;
        boolean reported;
        long retryAt;

        Submission(VoteInbox.Entry entry, CommandSender sender) {
            this.entry = entry;
            this.sender = sender;
        }
    }

    private static final class Maintenance {
        final long snapshotAfter;
        final DB replacement;
        final CommandSender sender;
        final Runnable action;

        Maintenance(long snapshotAfter, DB replacement, CommandSender sender, Runnable action) {
            this.snapshotAfter = snapshotAfter;
            this.replacement = replacement;
            this.sender = sender;
            this.action = action;
        }
    }

    private static final class FakeRequest {
        final CommandSender sender;
        final int forcedLucky;

        FakeRequest(CommandSender sender, int forcedLucky) {
            this.sender = sender;
            this.forcedLucky = forcedLucky;
        }
    }
}
