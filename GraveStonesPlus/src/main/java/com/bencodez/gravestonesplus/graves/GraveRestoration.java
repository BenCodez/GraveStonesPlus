package com.bencodez.gravestonesplus.graves;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.storage.*;

/** Serial, bounded admission before any startup marker metadata, navigation or timer exposure. */
public final class GraveRestoration {
    private static final int MAX_BATCH = 128;
    private final GraveStonesPlus plugin;
    private final GraveStorageManager storage;
    private final Map<String, GravesConfig> pending = new LinkedHashMap<>();
    private final Map<String, Grave> admitted = new HashMap<>();
    private final Set<String> published = new HashSet<>();
    private final Set<String> activeRecords = new HashSet<>();
    private final Map<String, Boolean> limitRequests = new HashMap<>();
    private final Set<String> displayRepairs = new HashSet<>();
    private final Set<String> savingDisplays = new HashSet<>();
    private final Set<String> repairingMarkers = new HashSet<>();
    // One bounded-by-records startup pass, independent of records retained for
    // unavailable worlds/chunks. Login summaries must not consume partial lists.
    private final Set<String> initialAdmission = new HashSet<>();
    private final Set<String> conflicts = ConcurrentHashMap.newKeySet();
    private final Map<ChunkKey, Set<String>> chunks = new HashMap<>();
    // Shares pending record ownership and retention; never scans worlds or publishes a live Grave.
    private final Map<PositionKey, Set<String>> positions = new HashMap<>();
    private final Map<PositionKey, Set<WithheldMarker>> withheld = new HashMap<>();
    private record ChunkKey(UUID world, int x, int z) {}
    private record PositionKey(UUID world, int x, int y, int z) {
        ChunkKey chunk() { return new ChunkKey(world, x >> 4, z >> 4); }
    }
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean retired;
    private volatile boolean recordsLoaded;
    private int cursor;
    /** Decided graves which the next pass examines first, even if a running pass already skipped them. */
    private final Set<String> decided = new LinkedHashSet<>();
    private com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask timer;
    public GraveRestoration(GraveStonesPlus plugin, GraveStorageManager storage) { this.plugin = plugin; this.storage = storage; }
    // Unpublished creation reservations share logical capacity but never enter marker restoration.
    private final Set<String> creating = new HashSet<>();
    private final Set<String> protectedCreations = new HashSet<>();
    private static final int MAX_CREATIONS = 4096;
    private final Map<String, String> creationReplacements = new HashMap<>();
    public record CreationAdmission(int priorGraves, Grave replacement) { }
    public synchronized boolean isCreationReplacement(Grave grave) {
        return grave != null && creationReplacements.containsValue(GraveIdentity.of(grave.getGravesConfig()));
    }
    /** Called on the capture owner before scheduler admission. Returns the prior logical count. */
    public synchronized CreationAdmission reserveCreation(GravesConfig record) {
        String identity = GraveIdentity.of(record);
        if (retired || isWaitingForStoredCapacity() || identity == null || creating.size() >= MAX_CREATIONS || pending.containsKey(identity))
            throw new java.util.concurrent.RejectedExecutionException("Grave creation capacity unavailable");
        int prior = plugin.numberOfGraves(record.getUuid());
        // A successfully admitted asynchronous eviction may temporarily retain one extra
        // grave. Do not admit another replacement until that overflow has settled.
        if (plugin.getConfigFile().isDropItemsOnGraveRemoval()
                && (prior > record.creationLimit(plugin.getConfigFile().getGraveLimit())
                    || creationReplacements.keySet().stream().anyMatch(id -> {
                        GravesConfig pendingCreation = pending.get(id);
                        return pendingCreation != null && record.getUuid().equals(pendingCreation.getUuid());
                    })))
            throw new java.util.concurrent.RejectedExecutionException("Previous grave-limit eviction is pending");
        Grave replacement = prior >= record.creationLimit(plugin.getConfigFile().getGraveLimit()) ? plugin.getOldestGrave(record.getUuid()) : null;
        if (replacement != null) creationReplacements.put(identity, GraveIdentity.of(replacement.getGravesConfig()));
        pending.put(identity, record); activeRecords.add(identity); creating.add(identity);
        return new CreationAdmission(prior, replacement);
    }
    /** Preserve the wrapper selected by an intervening limit request. Constructor has no world access. */
    public synchronized Grave creationGrave(GravesConfig record) {
        String identity = GraveIdentity.of(record);
        if (retired || !creating.contains(identity) || pending.get(identity) != record)
            throw new java.util.concurrent.RejectedExecutionException("Grave creation admission retired");
        return admitted.computeIfAbsent(identity, ignored -> new Grave(plugin, record));
    }
    /** Location owner only: protect accepted native work without opening restoration or claims. */
    synchronized void protectCreation(GravesConfig record) {
        String identity = GraveIdentity.of(record);
        if (!retired && creating.contains(identity) && pending.get(identity) == record && !record.isDestroyed()) {
            protectedCreations.add(identity); index(identity, record);
        }
    }
    /** Publication transfers the same identity; only deferred replacement intents remain in restoration. */
    public synchronized void completeCreation(GravesConfig record) {
        String identity = GraveIdentity.of(record);
        if (!creating.remove(identity) || pending.get(identity) != record) return;
        creationReplacements.remove(identity); protectedCreations.remove(identity); unindex(identity);
        if (limitRequests.containsKey(identity)) {
            index(identity, record);
        } else {
            pending.remove(identity); admitted.remove(identity); activeRecords.remove(identity);
        }
    }
    /** Cancelling an unpublished reservation cannot retire any persisted grave or history. */
    public synchronized void releaseCreation(GravesConfig record) {
        String identity = GraveIdentity.of(record);
        if (!creating.contains(identity) || pending.get(identity) != record || protectedCreations.contains(identity)) return;
        unindex(identity);
        creating.remove(identity); creationReplacements.remove(identity); pending.remove(identity); admitted.remove(identity);
        activeRecords.remove(identity); limitRequests.remove(identity);
    }
    /** Coalesce a durable limit request into the existing bounded restoration/chunk retry lane. */
    public synchronized void retainLimit(Grave grave) {
        GravesConfig record = grave.getGravesConfig(); String identity = GraveIdentity.of(record);
        if (retired) return;
        limitRequests.putIfAbsent(identity, true);
        pending.put(identity, record); admitted.put(identity, grave); activeRecords.add(identity);
        if (plugin.isLiveGrave(grave)) published.add(identity);
        index(identity, record);
    }
    /** Logical capacity only: never publishes marker metadata or claim eligibility. */
    public synchronized List<Grave> pendingActiveForLimits() {
        if (retired) return List.of();
        List<Grave> result = new ArrayList<>();
        for (String identity : activeRecords) {
            GravesConfig record = pending.get(identity);
            if (record == null || record.isDestroyed()) continue;
            Grave grave = admitted.get(identity);
            if (grave == null || grave.getGravesConfig() != record) {
                grave = new Grave(plugin, record); admitted.put(identity, grave);
            }
            if (!grave.isRemove()) result.add(grave);
        }
        return result;
    }
    public synchronized boolean canQueuePendingLimit(Grave grave) {
        if (retired || grave == null) return false;
        String identity = GraveIdentity.of(grave.getGravesConfig());
        return activeRecords.contains(identity) && pending.get(identity) == grave.getGravesConfig()
                && admitted.get(identity) == grave && !published.contains(identity)
                && (creating.contains(identity) || limitRequests.containsKey(identity))
                && !grave.isRemove() && !grave.getGravesConfig().isDestroyed();
    }
    public synchronized boolean requestLimitRemoval(Grave grave, boolean drop) {
        if (retired || grave == null) return false;
        String identity = GraveIdentity.of(grave.getGravesConfig());
        if (!activeRecords.contains(identity) || pending.get(identity) != grave.getGravesConfig()
                || admitted.get(identity) != grave || published.contains(identity)
                || grave.isRemove() || grave.getGravesConfig().isDestroyed()) return false;
        // The first admitted intent wins, just like an already queued durable payout.
        // Reloads or duplicate callbacks cannot change that intent. One entry per record.
        limitRequests.putIfAbsent(identity, drop);
        return true;
    }
    /** Acknowledged rollback retires only this object's original payout request.
     * Keep the record indexed for ordinary marker restoration on the next pass. */
    synchronized void cancelLimitRequest(String identity, Grave grave) {
        if (!retired && admitted.get(identity) == grave && pending.get(identity) == grave.getGravesConfig())
            limitRequests.remove(identity, Boolean.TRUE);
    }
    public synchronized boolean hasPendingLimitRemoval(Grave grave) {
        if (retired || grave == null) return false;
        String identity = GraveIdentity.of(grave.getGravesConfig());
        return activeRecords.contains(identity) && pending.get(identity) == grave.getGravesConfig()
                && admitted.get(identity) == grave && limitRequests.containsKey(identity)
                && !grave.isRemove() && !grave.getGravesConfig().isDestroyed();
    }
    /** One stored grave that stays withheld because an earlier server run reserved its payout. */
    public record Held(String id, String identity, GravesConfig grave, String reservation) { }
    /** The same grave can be held again with equal evidence, so ids end with this server run. */
    private final UUID heldRun = UUID.randomUUID();
    public synchronized List<Held> held() {
        if (retired || !recordsLoaded) return List.of();
        List<Held> result = new ArrayList<>();
        for (String identity : activeRecords) {
            GravesConfig record = pending.get(identity);
            if (record == null || record.isDestroyed()) continue;
            String reservation = plugin.getGraveClaimLedger().interrupted(identity);
            if (reservation != null) result.add(new Held(heldId(identity), identity, record, reservation));
        }
        return result;
    }
    private String heldId(String identity) {
        return UUID.nameUUIDFromBytes((heldRun + identity).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "").substring(0, 10);
    }
    /** False when the reservation changed since it was listed or could not be saved. */
    public CompletableFuture<Boolean> resolveHeld(Held held, boolean paid) {
        return plugin.getGraveClaimLedger().resolveInterrupted(held.identity(), held.reservation(), paid).thenApply(saved -> {
            // The ordinary pass publishes the grave, or moves a paid one to the history.
            if (saved) {
                synchronized (this) { decided.add(held.identity()); }
                retry();
            }
            return saved;
        });
    }
    public void start() {
        storage.beginRestoration();
        // Flat-file initialization already decoded the document. Index plain record
        // identity/position fields before listeners open, even on Folia's global
        // startup context. Item cloning/encoding and claim admission stay deferred.
        if (!storage.isMySQL()) {
            try {
                var cached = cachedFlatRecords();
                indexCachedRecords(cached);
                if (org.bukkit.Bukkit.isPrimaryThread()) {
                    running.set(true);
                    acceptRecordsOnOwner(cached, true).whenComplete(this::accepted);
                }
            } catch (RuntimeException failure) {
                plugin.getLogger().warning("Cached grave records remain withheld until owner preparation can retry.");
            }
        }
        // Even an unavailable archive must leave backend records retained for shutdown.
        retry();
        timer = plugin.getBukkitScheduler().getFoliaLib().getImpl().runTimer(this::retry, 20L, 100L);
    }
    public void retry() {
        if (retired || !plugin.isEnabled() || !running.compareAndSet(false, true)) return;
        if (!recordsLoaded) {
            CompletableFuture<GraveStorageManager.RestorationRecords> read = storage.isMySQL()
                    ? storage.loadMySQLForRestoration()
                    : loadCachedFlatOnOwner();
            read.thenCompose(this::acceptRecordsOnOwner).whenComplete(this::accepted);
        } else cycle();
    }
    private void accepted(Void loaded, Throwable error) {
        if (error != null) { running.set(false); plugin.getLogger().warning("Stored graves remain withheld until backend restoration can retry."); }
        else cycle();
    }
    private GraveStorageManager.RestorationRecords cachedFlatRecords() {
        return new GraveStorageManager.RestorationRecords(storage.loadGraves(), storage.loadBrokenGraves(), storage.withheldMarkers());
    }
    private CompletableFuture<GraveStorageManager.RestorationRecords> loadCachedFlatOnOwner() {
        var result = new CompletableFuture<GraveStorageManager.RestorationRecords>();
        try { plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (retired || !plugin.isEnabled()) { result.completeExceptionally(new IllegalStateException("Grave restoration retired")); return; }
            try { result.complete(cachedFlatRecords()); }
            catch (RuntimeException failure) { result.completeExceptionally(failure); }
        }); } catch (RuntimeException rejected) { result.completeExceptionally(rejected); }
        return result;
    }
    private CompletableFuture<Void> acceptRecordsOnOwner(GraveStorageManager.RestorationRecords records) {
        return acceptRecordsOnOwner(records, false);
    }
    private CompletableFuture<Void> acceptRecordsOnOwner(GraveStorageManager.RestorationRecords records, boolean inline) {
        var result = new CompletableFuture<Void>();
        class Accept implements Runnable {
            int activeCursor, brokenCursor, markerCursor, invalid;
            void schedule() {
                try { plugin.getBukkitScheduler().runTask(plugin, this); }
                catch (RuntimeException rejected) { result.completeExceptionally(rejected); }
            }
            public void run() {
                if (retired || !plugin.isEnabled()) { result.completeExceptionally(new IllegalStateException("Grave restoration retired")); return; }
                try {
                    if (markerCursor < records.withheld().size()) {
                        int end = Math.min(markerCursor + MAX_BATCH, records.withheld().size());
                        protect(records.withheld().subList(markerCursor, end));
                        markerCursor = end;
                        if (markerCursor < records.withheld().size()) { schedule(); return; }
                    }
                    int activeEnd = Math.min(records.active().size(), activeCursor + MAX_BATCH);
                    int brokenEnd = Math.min(records.broken().size(), brokenCursor + MAX_BATCH - (activeEnd - activeCursor));
                    invalid = acceptRecordBatch(records.active().subList(activeCursor, activeEnd),
                            records.broken().subList(brokenCursor, brokenEnd), invalid);
                    activeCursor = activeEnd; brokenCursor = brokenEnd;
                    if (activeCursor == records.active().size() && brokenCursor == records.broken().size()) {
                        storage.finishRestorationRetention();
                        synchronized (GraveRestoration.this) { recordsLoaded = true; }
                        result.complete(null);
                    } else schedule();
                } catch (RuntimeException failure) { result.completeExceptionally(failure); }
            }
        }
        Accept accept = new Accept();
        if (inline) accept.run(); else accept.schedule();
        return result;
    }
    private synchronized void protect(List<WithheldMarker> markers) {
        for (WithheldMarker marker : markers) {
            PositionKey key = new PositionKey(marker.world(), marker.x(), marker.y(), marker.z());
            withheld.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(marker);
        }
    }
    private synchronized void indexCachedRecords(GraveStorageManager.RestorationRecords records) {
        protect(records.withheld());
        // Borrow already-loaded records only until owner preparation. Do not construct
        // GravesConfig, resolve worlds, serialize inventories or publish live Graves here.
        for (GravesConfig grave : records.active()) {
            String identity = GraveIdentity.of(grave);
            if (identity != null && !grave.isDestroyed()) activeRecords.add(identity);
        }
        for (GravesConfig grave : concat(records.active(), records.broken())) {
            String identity = GraveIdentity.of(grave);
            if (identity != null) { pending.put(identity, grave); index(identity, grave); }
        }
    }
    private int acceptRecordBatch(List<GravesConfig> active, List<GravesConfig> broken, int invalid) {
        storage.retainRestorationBatch(active, broken);
        synchronized (this) {
            for (GravesConfig grave : active) {
                String identity = GraveIdentity.of(grave);
                if (identity != null && !grave.isDestroyed()) activeRecords.add(identity);
            }
            for (GravesConfig grave : concat(active, broken)) {
                String identity = GraveIdentity.of(grave); String key = identity == null ? "unresolved-" + invalid++ : identity;
                pending.put(key, grave);
                if (!creating.contains(key)) initialAdmission.add(key);
                if (identity != null) index(key, grave);
            }
            return invalid;
        }
    }
    private static List<GravesConfig> concat(List<GravesConfig> active, List<GravesConfig> broken) {
        List<GravesConfig> result = new ArrayList<>(active); result.addAll(broken); return result;
    }
    private synchronized void cycle() {
        List<String> all = new ArrayList<>(pending.keySet());
        if (retired || all.isEmpty()) { decided.clear(); running.set(false); return; }
        Set<String> batch = new LinkedHashSet<>(decided);
        decided.clear();
        int ordinary = Math.min(MAX_BATCH, all.size());
        for (int i = 0; i < ordinary; i++) batch.add(all.get((cursor + i) % all.size()));
        cursor = (cursor + ordinary) % all.size(); process(batch.iterator());
    }
    /** A decision saved during this pass could not start its own, so it must not wait for the timer. */
    private void finishPass() {
        running.set(false);
        boolean waiting;
        synchronized (this) { waiting = !decided.isEmpty(); }
        if (waiting) retry();
    }
    private void process(Iterator<String> batch) {
        if (retired || !plugin.isEnabled() || !batch.hasNext()) { finishPass(); return; }
        String key = batch.next(); GravesConfig record;
        synchronized (this) { record = savingDisplays.contains(key) || creating.contains(key) ? null : pending.get(key); }
        if (record == null) { process(batch); return; }
        plugin.getGraveClaimLedger().restoration(GraveIdentity.of(record)).whenComplete((decision, error) -> {
            if (retired || !plugin.isEnabled()) { running.set(false); return; }
            if (error != null || decision == GraveClaimLedger.Restoration.UNAVAILABLE) { process(batch); return; }
            if (decision == GraveClaimLedger.Restoration.RESERVED) { initiallyExamined(key); process(batch); return; }
            Location loc = record.getLocation();
            if (loc != null && loc.getWorld() == null && record.getWorldId() != null) {
                try {
                    plugin.getBukkitScheduler().runTask(plugin, () -> {
                        if (retired || !plugin.isEnabled()) { running.set(false); return; }
                        try {
                            loc.setWorld(org.bukkit.Bukkit.getWorld(record.getWorldId()));
                            processResolved(batch, key, record, decision, loc);
                        } catch (RuntimeException unavailable) { running.set(false); }
                    });
                } catch (RuntimeException rejected) { running.set(false); }
            } else processResolved(batch, key, record, decision, loc);
        });
    }
    private void processResolved(Iterator<String> batch, String key, GravesConfig record,
            GraveClaimLedger.Restoration decision, Location loc) {
            // Both active and historical records require a resolved world before publication.
            // Keep unavailable worlds pending so menus and recreation never see a null world.
            if (loc == null || loc.getWorld() == null) { initiallyExamined(key); process(batch); return; }
            if (decision == GraveClaimLedger.Restoration.PAID || record.isDestroyed()) {
                plugin.getMarkerCleanup().retain(record).whenComplete((saved, failure) -> {
                    if (retired || !plugin.isEnabled()) { running.set(false); return; }
                    if (!Boolean.TRUE.equals(saved) || failure != null) { process(batch); return; }
                    try { plugin.getBukkitScheduler().runTask(plugin, () -> {
                        if (retired || !plugin.isEnabled()) { running.set(false); return; }
                        try {
                            record.setDestroyed(true); if (record.getDestroyedTime() == 0) record.setDestroyedTime(System.currentTimeMillis());
                            long lifetime = com.bencodez.simpleapi.time.ParsedDuration.parse(plugin.getConfigFile().getBrokenGraveTimeLimit(), TimeUnit.HOURS).getMillis();
                            if (lifetime <= 0 || System.currentTimeMillis() - record.getDestroyedTime() <= lifetime) plugin.restoreBrokenRecord(new Grave(plugin, record));
                            resolved(key, record); persistResolvedRemoval(record);
                        } finally { process(batch); }
                    }); } catch (RuntimeException rejected) { running.set(false); }
                });
                return;
            }
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtLocation(loc, task -> {
                    if (retired || !plugin.isEnabled()) return;
                    // Recheck the process-local reservation fence after the asynchronous archive decision.
                    if (decision != GraveClaimLedger.Restoration.QUEUED_LIMIT && plugin.getGraveClaimLedger().isBlocked(GraveIdentity.of(record))) return;
                    UUID beforeDisplay = record.getDisplayUUID(), beforeInteraction = record.getInteractUUID();
                    Grave grave;
                    synchronized (this) {
                        grave = admitted.get(key);
                        if (grave == null || grave.getGravesConfig() != record) {
                            grave = new Grave(plugin, record); admitted.put(key, grave);
                        }
                    }
                    if (grave.isRemove() || record.isDestroyed()) { resolved(key, record); return; }
                    Boolean limitRequest;
                    synchronized (this) { limitRequest = limitRequests.get(key); }
                    if (limitRequest != null && decision == GraveClaimLedger.Restoration.AVAILABLE) {
                        // Archive checks precede the request. A PAID/RESERVED record
                        // must never become a fresh limit payout or claimable grave.
                        if (limitRequest) grave.queuePendingLimitPayout();
                        else {
                            grave.removePendingForLimit();
                            synchronized (this) { limitRequests.remove(key); }
                            if (grave.isRemove() || record.isDestroyed()) resolved(key, record);
                        }
                        return;
                    }
                    boolean loaded = loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
                    // Material alone cannot prove ownership: a newer grave may occupy this position.
                    // Keep the old record pending without publishing it or changing the successor.
                    if (loaded && GraveMarkerCleanup.hasConflictingIdentity(plugin, loc.getBlock(), GraveIdentity.of(record))) {
                        boolean firstConflict;
                        synchronized (this) { firstConflict = conflicts.add(key); published.remove(key); }
                        plugin.withholdRestoredRecord(grave);
                        grave.removeTimer();
                        if (firstConflict) plugin.getGraveNavigation().invalidate(GraveIdentity.of(record));
                        return;
                    }
                    synchronized (this) {
                        // An unloaded chunk cannot establish that a previously observed successor went away.
                        if (!loaded && conflicts.contains(key)) return;
                        if (loaded) conflicts.remove(key);
                    }
                    if (decision == GraveClaimLedger.Restoration.QUEUED_LIMIT) {
                        grave.markLimitPayoutPending();
                        synchronized (this) {
                            if (!published.contains(key)) {
                                grave.checkTimeLimit(plugin.getConfigFile().getGraveTimeLimit());
                                if (grave.isRemove() || record.isDestroyed()) { resolved(key, record); return; }
                                plugin.restoreActiveRecord(grave); published.add(key);
                            }
                        }
                        if (loaded) grave.resumeLimitPayout();
                        return;
                    }
                    if (loaded && !grave.isValid()) {
                        grave.checkTimeLimit(plugin.getConfigFile().getGraveTimeLimit());
                        if (grave.isRemove() || record.isDestroyed()) { resolved(key, record); return; }
                        var removal = new com.bencodez.gravestonesplus.events.GraveRemoveEvent(grave, com.bencodez.gravestonesplus.events.GraveRemoveReason.INVALID);
                        org.bukkit.Bukkit.getPluginManager().callEvent(removal);
                        if (removal.isCancelled()) return;
                        // The event can repair or cancel. Otherwise retain the exact active
                        // record and reconcile only replaceable air/fluid on its region owner.
                        if (!grave.isValid()) {
                            synchronized (this) { if (!repairingMarkers.add(key)) return; }
                            grave.repairMissingMarkerAsync().whenComplete((repaired, failure) -> {
                                synchronized (GraveRestoration.this) {
                                    repairingMarkers.remove(key);
                                    if (failure == null && Boolean.TRUE.equals(repaired) && pending.get(key) == record)
                                        displayRepairs.add(key);
                                }
                            });
                            return;
                        }
                    }
                    // Set the authoritative deadline before logical publication, without probing an unloaded marker.
                    synchronized (this) {
                        if (!published.contains(key)) {
                            grave.checkTimeLimit(plugin.getConfigFile().getGraveTimeLimit());
                            // Native Bukkit expiration can remove synchronously during this call.
                            if (grave.isRemove() || record.isDestroyed()) { resolved(key, record); return; }
                            plugin.restoreActiveRecord(grave); published.add(key);
                        }
                    }
                    if (!loaded) return;
                    grave.loadBlockMeta(loc.getBlock()); grave.removeHologramsAround(); grave.checkBlockDisplayAndFixIfMissing(); grave.createHologram();
                    synchronized (this) {
                        if (!Objects.equals(beforeDisplay, record.getDisplayUUID()) || !Objects.equals(beforeInteraction, record.getInteractUUID()))
                            displayRepairs.add(key);
                        if (!displayRepairs.contains(key)) { resolved(key, record); return; }
                        if (!savingDisplays.add(key)) return;
                    }
                    // A repaired marker identity must survive a crash, not only graceful shutdown.
                    // Keep this record indexed until the serial storage owner acknowledges it.
                    persistDisplayRepair(key, record, loc);

                }).whenComplete((unused, failure) -> {
                    if (failure == null) initiallyExamined(key);
                    process(batch);
                });
            } catch (RuntimeException rejected) { running.set(false); }
    }
    private void persistDisplayRepair(String key, GravesConfig record, Location loc) {
        UUID display = record.getDisplayUUID(), interaction = record.getInteractUUID();
        CompletableFuture<Boolean> saved;
        try {
            saved = storage.isMySQL() ? storage.saveDisplayIdentity(record)
                    : storage.saveSnapshotFromObjects(plugin.activeGraveSnapshot(), plugin.brokenGraveSnapshot());
        } catch (RuntimeException failure) {
            synchronized (this) { savingDisplays.remove(key); }
            return;
        }
        saved.whenComplete((acknowledged, failure) -> {
            if (failure != null || !Boolean.TRUE.equals(acknowledged) || retired || !plugin.isEnabled()) {
                synchronized (this) { savingDisplays.remove(key); }
                return;
            }
            try { plugin.getBukkitScheduler().runTask(plugin, () -> {
                synchronized (this) {
                    savingDisplays.remove(key);
                    if (retired || !plugin.isEnabled() || pending.get(key) != record) return;
                    if (Objects.equals(display, record.getDisplayUUID()) && Objects.equals(interaction, record.getInteractUUID()))
                        resolved(key, record);
                }
            }, loc); } catch (RuntimeException rejected) {
                synchronized (this) { savingDisplays.remove(key); }
            }
        });
    }
    private void persistResolvedRemoval(GravesConfig record) {
        if (storage.isMySQL()) storage.updateExistingGrave(record, true);
        else { storage.saveBrokenGravesFromObjects(plugin.brokenGraveSnapshot()); storage.saveGravesFromObjects(plugin.activeGraveSnapshot()); }
    }
    private synchronized void resolved(String key, GravesConfig record) {
        initialAdmission.remove(key);
        pending.remove(key); admitted.remove(key); published.remove(key); conflicts.remove(key);
        activeRecords.remove(key); limitRequests.remove(key);
        displayRepairs.remove(key); savingDisplays.remove(key); repairingMarkers.remove(key);
        unindex(key);
        storage.restorationResolved(record);
    }
    private void unindex(String key) {
        // The key retains the original position even if an integration moved its mutable record.
        if (key != null && !key.startsWith("unresolved-")) {
            String[] identity = key.split("/", -1);
            PositionKey position = new PositionKey(UUID.fromString(identity[2]), Integer.parseInt(identity[3]), Integer.parseInt(identity[4]), Integer.parseInt(identity[5]));
            Set<String> exact = positions.get(position); if (exact != null) { exact.remove(key); if (exact.isEmpty()) positions.remove(position); }
            Set<String> values = chunks.get(position.chunk()); if (values != null) { values.remove(key); if (values.isEmpty()) chunks.remove(position.chunk()); }
        }
    }
    private void index(String identity, GravesConfig record) {
        Location loc = record.getLocation();
        if (identity == null || loc == null || record.getWorldId() == null) return;
        PositionKey position = new PositionKey(record.getWorldId(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        if (!record.isDestroyed()) positions.computeIfAbsent(position, ignored -> new LinkedHashSet<>()).add(identity);
        chunks.computeIfAbsent(position.chunk(), ignored -> new LinkedHashSet<>()).add(identity);
    }
    /** Event/region-owner-only read: protect an exact pending marker without admitting claims. */
    public boolean protectsPendingMarker(Block block) {
        return block != null && pendingMarkerIdentity(block, block.getType()) != null;
    }
    /** Expected material also lets a deferred physics repair recheck its original ownership. */
    public synchronized String pendingMarkerIdentity(Block block, Material expected) {
        if (retired || block == null || !plugin.isEnabled()) return null;
        PositionKey position = new PositionKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        Set<WithheldMarker> protectedRows = withheld.get(position);
        if (protectedRows != null && block.getWorld().isChunkLoaded(position.x() >> 4, position.z() >> 4)) {
            for (WithheldMarker marker : protectedRows) {
                if (markerMaterial(marker.displayType()) == expected
                        && !GraveMarkerCleanup.hasConflictingIdentity(plugin, block, marker.identity())) return marker.identity();
            }
        }
        Set<String> candidates = positions.get(position);
        if (candidates == null && !recordsLoaded) return startupTaggedIdentity(block, expected, position);
        if (candidates == null || !block.getWorld().isChunkLoaded(position.x() >> 4, position.z() >> 4)) return null;
        for (String identity : candidates) {
            GravesConfig record = pending.get(identity); Grave grave = admitted.get(identity);
            if (record == null || record.isDestroyed() || grave != null && grave.isRemove()
                    || !identity.equals(GraveIdentity.of(record)) || markerMaterial(record) != expected
                    || GraveMarkerCleanup.hasConflictingIdentity(plugin, block, identity)) continue;
            return identity;
        }
        // A prior batch may have indexed an older grave at this position while
        // the tagged successor still awaits its own record-admission batch.
        return recordsLoaded ? null : startupTaggedIdentity(block, expected, position);
    }
    /**
     * MySQL records are decoded asynchronously. Until that completes, use only
     * the exact marker tag written at creation time; this protects events without
     * admitting a claim or scanning the world. Legacy untagged markers remain
     * intentionally outside this fallback.
     */
    private String startupTaggedIdentity(Block block, Material expected, PositionKey position) {
        if (!block.getWorld().isChunkLoaded(position.x() >> 4, position.z() >> 4)
                || !Set.of(Material.CHEST, Material.PLAYER_HEAD, Material.BARRIER).contains(expected)
                || block.getType() != expected && block.getType() != Material.AIR) return null;
        var chunk = block.getChunk();
        if (chunk == null) return null;
        String chunkId = chunk.getPersistentDataContainer().get(
                GraveMarkerCleanup.positionKey(plugin, block), org.bukkit.persistence.PersistentDataType.STRING);
        String tileId = null;
        var state = block.getState();
        if (state instanceof org.bukkit.block.TileState tile) {
            tileId = tile.getPersistentDataContainer().get(GraveMarkerCleanup.identityKey(plugin),
                    org.bukkit.persistence.PersistentDataType.STRING);
        }
        // Metadata already identifies a live or removed owner. Cleanup can be
        // withheld during startup; its tags must not become a fresh pending marker.
        for (var value : block.getMetadata("Grave")) {
            if (value.getOwningPlugin() == plugin && value.value() instanceof Grave) return null;
        }
        if (block.getType() != Material.AIR && expected != Material.BARRIER && tileId == null) return null;
        if (chunkId == null && tileId == null || chunkId != null && tileId != null && !chunkId.equals(tileId)) return null;
        String identity = chunkId != null ? chunkId : tileId;
        String[] parts = identity.split("/", -1);
        try {
            if (parts.length != 6 || Long.parseLong(parts[1]) < 0 || !position.world().toString().equals(parts[2])
                    || Integer.parseInt(parts[3]) != position.x() || Integer.parseInt(parts[4]) != position.y()
                    || Integer.parseInt(parts[5]) != position.z()) return null;
            UUID.fromString(parts[0]); UUID.fromString(parts[2]);
        } catch (RuntimeException invalid) { return null; }
        GravesConfig record = pending.get(identity); Grave grave = admitted.get(identity);
        if (record != null && (record.isDestroyed() || !identity.equals(GraveIdentity.of(record))
                    || markerMaterial(record) != expected) || grave != null && grave.isRemove()) return null;
        return GraveMarkerCleanup.hasConflictingIdentity(plugin, block, identity) ? null : identity;
    }
    private Material markerMaterial(GravesConfig record) { return markerMaterial(record.getGraveDisplayType()); }
    private Material markerMaterial(String displayType) {
        GraveDisplayType type;
        try { type = GraveDisplayType.valueOf(displayType.trim().toUpperCase(Locale.ROOT)); }
        catch (RuntimeException invalid) { type = plugin.getConfigFile().getGraveDisplayTypeEnum(); }
        if (type == null) return null;
        return switch (type) { case CHEST -> Material.CHEST; case DISPLAY_ENTITY -> Material.BARRIER; case PLAYER_HEAD -> Material.PLAYER_HEAD; };
    }
    public synchronized void onChunk(UUID world, int x, int z) {
        if (retired || !recordsLoaded || !running.compareAndSet(false, true)) return;
        // Immediately completed UNAVAILABLE decisions recurse on this owner. Keep
        // native chunk admission bounded like the timer, leaving the rest indexed.
        process(chunks.getOrDefault(new ChunkKey(world, x, z), Set.of()).stream().limit(MAX_BATCH).toList().iterator());
    }
    /** Withdraw an identified live marker for bounded reconciliation, preserving backend ownership. */
    public synchronized void retainMarkerRepair(Grave grave) {
        if (retired || grave == null || grave.isRemove() || grave.getGravesConfig().isDestroyed()) return;
        GravesConfig record = grave.getGravesConfig(); String identity = GraveIdentity.of(record);
        if (identity == null || plugin.getGraveClaimLedger().isBlocked(identity)) return;
        GravesConfig existing = pending.get(identity);
        if (existing != null && existing != record) return;
        pending.put(identity, record); admitted.put(identity, grave); activeRecords.add(identity);
        published.remove(identity); index(identity, record);
        plugin.withholdRestoredRecord(grave); grave.removeTimer();
    }
    public synchronized boolean isLoading() { return !recordsLoaded; }
    /** SQL capacity is unknown until every decoded record has entered the index. */
    public synchronized boolean isWaitingForStoredCapacity() { return storage.isMySQL() && !recordsLoaded; }
    private synchronized void initiallyExamined(String key) { initialAdmission.remove(key); }
    public synchronized boolean hasPendingInitialAdmission() { return !initialAdmission.isEmpty(); }
    public boolean isConflicted(String identity) { return identity != null && conflicts.contains(identity); }
    public synchronized boolean hasPending(String identity) { return identity != null && pending.containsKey(identity); }
    public void retire() {
        java.util.List<Grave> observed;
        synchronized (this) { retired = true; observed = java.util.List.copyOf(admitted.values()); }
        observed.forEach(Grave::retireAcknowledgments);
        if (timer != null) timer.cancel();
    }
}
