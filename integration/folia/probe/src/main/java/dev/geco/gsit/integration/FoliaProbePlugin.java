package dev.geco.gsit.integration;

import dev.geco.gsit.GSitMain;
import dev.geco.gsit.api.GSitAPI;
import dev.geco.gsit.api.event.EntitySitEvent;
import dev.geco.gsit.api.event.EntityStopSitEvent;
import dev.geco.gsit.api.event.GSitLoadedEvent;
import dev.geco.gsit.api.event.GSitReloadEvent;
import dev.geco.gsit.api.event.PreEntitySitEvent;
import dev.geco.gsit.api.event.PreEntityStopSitEvent;
import dev.geco.gsit.api.event.PlayerCrawlEvent;
import dev.geco.gsit.api.event.PlayerPlayerSitEvent;
import dev.geco.gsit.api.event.PlayerPoseEvent;
import dev.geco.gsit.api.event.PlayerStopCrawlEvent;
import dev.geco.gsit.api.event.PlayerStopPlayerSitEvent;
import dev.geco.gsit.api.event.PlayerStopPoseEvent;
import dev.geco.gsit.model.Seat;
import dev.geco.gsit.service.PlayerSitService;
import dev.geco.gsit.service.SitService;
import dev.geco.gsit.service.TaskService;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import io.papermc.paper.ServerBuildInfo;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/** Test-only observations and controls for real server player sessions. */
public final class FoliaProbePlugin extends JavaPlugin implements Listener, CommandExecutor {

    private static final long REGION_BARRIER_TIMEOUT_MILLIS = 1_000;

    private final ConcurrentMap<String, Player> sessions = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> sessionNames = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, HelperLocation> helperLocations = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, UUID> playerSeatHelpers = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, PlayerSitHelperGroup> playerSitHelperGroups = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, String> helperRemovalCauses = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<EventRecord> events = new ConcurrentLinkedQueue<>();
    private final ConcurrentMap<String, String> results = new ConcurrentHashMap<>();
    private final AtomicReference<SitOverlap> sitOverlap = new AtomicReference<>();
    private final ConcurrentMap<UUID, SeatCreationAttempt> seatCreationAttempts = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID, SeatReplacementAttempt> seatReplacementAttempts = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("gsit-probe"), "gsit-probe command is missing").setExecutor(this);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!getServer().isOwnedByCurrentRegion(player)) {
            record("join", "<unobserved>", null, "player is not owned by event region");
            return;
        }
        remember(player);
        record("join", player.getName(), null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (!getServer().isOwnedByCurrentRegion(player)) {
            record("quit", "<unobserved>", null, "player is not owned by event region");
            sessions.entrySet().removeIf(entry -> {
                if (entry.getValue() != player) return false;
                sessionNames.remove(entry.getKey());
                return true;
            });
            return;
        }
        record("quit", player.getName(), null, null);
        String playerKey = key(player.getName());
        if (sessions.remove(playerKey, player)) {
            sessionNames.remove(playerKey, player.getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        Player player = event.getPlayer();
        if (!getServer().isOwnedByCurrentRegion(player)) {
            record("teleport", "<unobserved>", null, "player is not owned by event region");
            return;
        }
        record("teleport", player.getName(), null, event.getCause().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        recordPlayerEvent("death", player, null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDismount(EntityDismountEvent event) {
        if (event.getEntity() instanceof Player player) {
            if (!getServer().isOwnedByCurrentRegion(player)) {
                record("dismount", "<unobserved>", null, "player is not owned by event region");
                return;
            }
            Entity dismounted = event.getDismounted();
            if (!getServer().isOwnedByCurrentRegion(dismounted)) {
                record("dismount", player.getName(), null, "dismounted entity is owned by another region");
                return;
            }
            record("dismount", player.getName(), dismounted.getType().name(), null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityRemove(EntityRemoveEvent event) {
        Entity entity = event.getEntity();
        if (!getServer().isOwnedByCurrentRegion(entity)) return;
        UUID uuid = entity.getUniqueId();
        if (helperLocations.containsKey(uuid)) {
            helperRemovalCauses.put(uuid, event.getCause().name());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreEntitySit(PreEntitySitEvent event) {
        if (event.getEntity() instanceof Player player) {
            SeatCreationAttempt attempt = seatCreationAttempts.get(player.getUniqueId());
            if (attempt != null) {
                attempt.preEventCount++;
                attempt.owner = getServer().isOwnedByCurrentRegion(player);
                if (attempt.owner && !attempt.reentryAttempted) {
                    attempt.reentryAttempted = true;
                    attempt.reentrantCreateReturnedNull = GSitAPI.createSeat(event.getBlock(), player) == null;
                    if ("cancel".equals(attempt.mode)) {
                        event.setCancelled(true);
                        attempt.cancelled = true;
                    }
                }
            }
        }

        SitOverlap overlap = sitOverlap.get();
        if (overlap == null || !(event.getEntity() instanceof Player player)) return;
        if (!getServer().isOwnedByCurrentRegion(player)) {
            overlap.unavailable("PreEntitySitEvent player ownership could not be confirmed");
            return;
        }
        overlap.arriveBefore(player.getName(), Thread.currentThread().getName(), Thread.currentThread().getId());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPreEntityStopSit(PreEntityStopSitEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        SeatReplacementAttempt attempt = seatReplacementAttempts.get(player.getUniqueId());
        if (attempt == null || attempt.oldSeat != event.getSeat()) return;
        if (!getServer().isOwnedByCurrentRegion(player)) return;

        Seat indexedSeat = GSitAPI.getSeatByEntity(player);
        boolean oldBlockIndex = GSitAPI.getSeatsByBlock(attempt.oldSeat.getBlock()).contains(attempt.oldSeat);
        Entity vehicleBefore = player.getVehicle();
        Seat duplicate = GSitAPI.createSeat(attempt.oldSeat.getBlock(), player);
        Entity vehicleAfter = player.getVehicle();
        attempt.preOwner = true;
        attempt.preThreadId = Thread.currentThread().getId();
        attempt.preCreateReturnedNull = duplicate == null;
        attempt.preOldEntityIndex = indexedSeat == attempt.oldSeat;
        attempt.preOldBlockIndex = oldBlockIndex;
        attempt.preVehiclePreserved = vehicleBefore == vehicleAfter;
        attempt.preObserved = true;
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onReplacementStopSit(EntityStopSitEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        SeatReplacementAttempt attempt = seatReplacementAttempts.get(player.getUniqueId());
        if (attempt == null || attempt.oldSeat != event.getSeat() || attempt.postObserved) return;
        attempt.postObserved = true;
        attempt.postOwner = getServer().isOwnedByCurrentRegion(player);
        attempt.postThreadId = Thread.currentThread().getId();
        attempt.oldIndexesRemovedBeforeReplacement = GSitAPI.getSeatByEntity(player) != attempt.oldSeat
                && GSitAPI.getAllSeats().get(player.getUniqueId()) != attempt.oldSeat
                && !GSitAPI.getSeatsByBlock(attempt.oldSeat.getBlock()).contains(attempt.oldSeat);

        Seat replacement = GSitAPI.createSeat(attempt.oldSeat.getBlock(), player);
        attempt.replacement = replacement;
        attempt.replacementCreated = replacement != null;
        if (replacement != null) {
            Entity replacementHelper = replacement.getSeatEntity();
            boolean replacementHelperOwned = getServer().isOwnedByCurrentRegion(replacementHelper);
            if (replacementHelperOwned) attempt.replacementHelperId = replacementHelper.getUniqueId();
            attempt.replacementEntityIndex = GSitAPI.getSeatByEntity(player) == replacement
                    && GSitAPI.getAllSeats().get(player.getUniqueId()) == replacement;
            attempt.replacementBlockIndex = GSitAPI.getSeatsByBlock(replacement.getBlock()).contains(replacement);
            Entity vehicle = player.getVehicle();
            boolean vehicleOwned = vehicle != null && getServer().isOwnedByCurrentRegion(vehicle);
            attempt.replacementVehicleLinked = replacementHelperOwned && vehicleOwned && vehicle == replacementHelper
                    && vehicle.getPassengers().contains(player);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSit(EntitySitEvent event) {
        if (event.getEntity() instanceof Player player) {
            if (!getServer().isOwnedByCurrentRegion(player)) {
                record("sit_start", "<unobserved>", null, "player is not owned by event region");
                return;
            }
            Seat seat = event.getSeat();
            SeatCreationAttempt creationAttempt = seatCreationAttempts.get(player.getUniqueId());
            if (creationAttempt != null) creationAttempt.sitEventCount++;
            UUID playerId = player.getUniqueId();
            boolean entityIndex = GSitAPI.getSeatByEntity(player) == seat;
            Map<UUID, Seat> allSeatsSnapshot = GSitAPI.getAllSeats();
            boolean allSeatsIndex = allSeatsSnapshot.get(playerId) == seat;
            allSeatsSnapshot.remove(playerId);
            boolean allSeatsSnapshotDetached = GSitAPI.getAllSeats().get(playerId) == seat;
            Set<Seat> blockSeatsSnapshot = GSitAPI.getSeatsByBlock(seat.getBlock());
            boolean blockIndex = blockSeatsSnapshot.contains(seat);
            blockSeatsSnapshot.remove(seat);
            boolean blockSnapshotDetached = GSitAPI.getSeatsByBlock(seat.getBlock()).contains(seat);
            boolean indexesConsistent = entityIndex && allSeatsIndex && allSeatsSnapshotDetached
                    && blockIndex && blockSnapshotDetached;
            String playerName = player.getName();
            record("seat_index_start", playerName, null, indexesConsistent ? null : "seat indexes or detached snapshots disagreed");

            Entity seatEntity = seat.getSeatEntity();
            boolean owned = getServer().isOwnedByCurrentRegion(seatEntity);
            String helperId = null;
            if (owned) {
                UUID uuid = seatEntity.getUniqueId();
                if (creationAttempt != null) creationAttempt.sitHelperId = uuid;
                rememberHelperLocation(uuid, seatEntity.getLocation());
                playerSeatHelpers.put(player.getUniqueId(), uuid);
                helperId = uuid.toString();
            }
            record("sit_start", playerName, helperId, owned ? null : "seat entity is not owned by event region");
            SitOverlap overlap = sitOverlap.get();
            if (overlap != null) {
                overlap.arrive(playerName, owned, Thread.currentThread().getName(), Thread.currentThread().getId(), helperId);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopSit(EntityStopSitEvent event) {
        if (event.getEntity() instanceof Player player) {
            if (!getServer().isOwnedByCurrentRegion(player)) {
                record("sit_stop", "<unobserved>", null, "player is not owned by event region");
                return;
            }
            Seat seat = event.getSeat();
            UUID playerId = player.getUniqueId();
            boolean indexesCleared = GSitAPI.getSeatByEntity(player) != seat
                    && GSitAPI.getAllSeats().get(playerId) != seat
                    && !GSitAPI.getSeatsByBlock(seat.getBlock()).contains(seat);
            record("seat_index_stop", player.getName(), null, indexesCleared ? null : "seat remained in an index after removal");
            SeatReplacementAttempt attempt = seatReplacementAttempts.get(playerId);
            UUID helperId = attempt != null && attempt.oldSeat == seat
                    ? attempt.oldHelperId
                    : playerSeatHelpers.get(playerId);
            if (helperId != null) {
                playerSeatHelpers.remove(playerId, helperId);
                markHelperStopped(helperId);
            }
            record("sit_stop", player.getName(), helperId == null ? null : helperId.toString(), event.getReason().name());
            if (attempt != null && attempt.oldSeat == seat) {
                boolean replacementStillIndexed = attempt.replacement != null
                        && GSitAPI.getSeatByEntity(player) == attempt.replacement
                        && GSitAPI.getAllSeats().get(playerId) == attempt.replacement
                        && GSitAPI.getSeatsByBlock(attempt.replacement.getBlock()).contains(attempt.replacement);
                UUID trackedHelperId = playerSeatHelpers.get(playerId);
                boolean replacementTrackingPreserved = attempt.replacementHelperId != null
                        && attempt.replacementHelperId.equals(trackedHelperId);
                boolean ok = attempt.preOwner && attempt.preObserved && attempt.preCreateReturnedNull
                        && attempt.preOldEntityIndex && attempt.preOldBlockIndex && attempt.preVehiclePreserved
                        && attempt.postOwner && attempt.postObserved && attempt.oldIndexesRemovedBeforeReplacement
                        && attempt.replacementCreated && attempt.replacementEntityIndex
                        && attempt.replacementBlockIndex && attempt.replacementVehicleLinked
                        && indexesCleared && replacementStillIndexed && replacementTrackingPreserved;
                results.put(attempt.id, "{\"status\":\"complete\",\"ok\":" + ok
                        + ",\"preOwner\":" + attempt.preOwner
                        + ",\"preObserved\":" + attempt.preObserved
                        + ",\"preCreateReturnedNull\":" + attempt.preCreateReturnedNull
                        + ",\"preOldEntityIndex\":" + attempt.preOldEntityIndex
                        + ",\"preOldBlockIndex\":" + attempt.preOldBlockIndex
                        + ",\"preVehiclePreserved\":" + attempt.preVehiclePreserved
                        + ",\"postOwner\":" + attempt.postOwner
                        + ",\"postObserved\":" + attempt.postObserved
                        + ",\"oldIndexesRemovedBeforeReplacement\":" + attempt.oldIndexesRemovedBeforeReplacement
                        + ",\"replacementCreated\":" + attempt.replacementCreated
                        + ",\"replacementEntityIndex\":" + attempt.replacementEntityIndex
                        + ",\"replacementBlockIndex\":" + attempt.replacementBlockIndex
                        + ",\"replacementVehicleLinked\":" + attempt.replacementVehicleLinked
                        + ",\"replacementStillIndexed\":" + replacementStillIndexed
                        + ",\"replacementTrackingPreserved\":" + replacementTrackingPreserved
                        + ",\"oldHelperId\":" + quote(attempt.oldHelperId.toString())
                        + ",\"replacementHelperId\":" + nullableQuote(attempt.replacementHelperId == null ? null : attempt.replacementHelperId.toString())
                        + ",\"preThreadId\":" + attempt.preThreadId
                        + ",\"postThreadId\":" + attempt.postThreadId + "}");
                seatReplacementAttempts.remove(playerId, attempt);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCrawl(PlayerCrawlEvent event) {
        recordPlayerEvent("crawl_start", event.getPlayer(), null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopCrawl(PlayerStopCrawlEvent event) {
        Player player = event.getPlayer();
        recordPlayerEvent("crawl_stop", player, null, event.getReason().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPose(PlayerPoseEvent event) {
        Player player = event.getPlayer();
        recordPlayerEvent("pose_start", player, null, event.getPose().getPoseType().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopPose(PlayerStopPoseEvent event) {
        Player player = event.getPlayer();
        recordPlayerEvent("pose_stop", player, null, event.getReason().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerSit(PlayerPlayerSitEvent event) {
        Player player = event.getPlayer();
        Player target = event.getTarget();
        if (!getServer().isOwnedByCurrentRegion(player) || !getServer().isOwnedByCurrentRegion(target)) {
            record("player_sit_start", "<unobserved>", null, "participants are not owned by event region");
            return;
        }
        HelperCapture capture = capturePlayerSitHelpers(target);
        Set<UUID> participantIds = Set.of(player.getUniqueId(), target.getUniqueId());
        PlayerSitHelperGroup group = new PlayerSitHelperGroup(participantIds, capture.helperIds());
        for (UUID participantId : participantIds) playerSitHelperGroups.put(participantId, group);
        for (UUID helperId : capture.helperIds()) {
            record("player_sit_helper_start", player.getName(), helperId.toString(), null);
        }
        record("player_sit_start", player.getName(), target.getName(), capture.unavailableReason());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopPlayerSit(PlayerStopPlayerSitEvent event) {
        Player player = event.getPlayer();
        if (!getServer().isOwnedByCurrentRegion(player)) {
            record("player_sit_stop", "<unobserved>", null, "player is not owned by event region");
            return;
        }
        record("player_sit_stop", player.getName(), null, event.getReason().name());
        PlayerSitHelperGroup group = playerSitHelperGroups.remove(player.getUniqueId());
        if (group == null) return;
        for (UUID participantId : group.participants()) playerSitHelperGroups.remove(participantId, group);
        for (UUID helperId : group.helperIds()) markHelperStopped(helperId);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGSitReload(GSitReloadEvent event) {
        record("gsit_reload", "GSit", null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onGSitLoaded(GSitLoadedEvent event) {
        record("gsit_loaded", "GSit", null, null);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sender.sendMessage("{\"error\":\"action required\"}");
            return true;
        }

        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "status" -> sender.sendMessage(statusJson());
                case "reset" -> {
                    events.clear();
                    results.clear();
                    sitOverlap.set(null);
                    seatCreationAttempts.clear();
                    seatReplacementAttempts.clear();
                    sender.sendMessage("{\"status\":\"reset\"}");
                }
                case "sessions" -> sender.sendMessage(sessionsJson());
                case "events" -> sender.sendMessage(eventsJson());
                case "state" -> {
                    requireArgs(args, 3);
                    requestState(args[1], requirePlayer(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "sit-count" -> sender.sendMessage("{\"status\":\"complete\",\"sitCount\":" + gsitMain().getSitService().getSitCount() + "}");
                case "attempt-duplicate-seat" -> {
                    requireArgs(args, 3);
                    requestDuplicateSeat(args[1], requirePlayer(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "seat-replacement" -> {
                    requireArgs(args, 3);
                    requestSeatReplacement(args[1], requirePlayer(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "seat-creation-contract" -> {
                    requireArgs(args, 4);
                    requestSeatCreationContract(args[1], args[2], requirePlayer(args[3]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "scheduler-contract" -> {
                    requireArgs(args, 4);
                    requestSchedulerContract(args[1], requirePlayer(args[2]), requirePlayer(args[3]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "legacy-scheduler-contract" -> {
                    requireArgs(args, 3);
                    requestLegacySchedulerContract(args[1], requirePlayer(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "disable-gsit" -> {
                    requireArgs(args, 2);
                    requestDisabledScheduling(args[1]);
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "pair-state" -> {
                    requireArgs(args, 4);
                    requestPairState(args[1], requirePlayer(args[2]), requirePlayer(args[3]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "player-sit" -> {
                    requireArgs(args, 4);
                    requestPlayerSit(args[1], requirePlayer(args[2]), requirePlayer(args[3]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "dismount" -> {
                    requireArgs(args, 3);
                    requestDismount(args[1], requirePlayer(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "helper-status" -> {
                    requireArgs(args, 3);
                    requestHelperStatus(args[1], UUID.fromString(args[2]));
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "sit-overlap" -> {
                    requireArgs(args, 4);
                    armSitOverlap(args[1], args[2], args[3]);
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "regions" -> {
                    requireArgs(args, 4);
                    requestRegions(args[1], requirePlayer(args[2]), args[2], requirePlayer(args[3]), args[3]);
                    sender.sendMessage(acceptedJson(args[1]));
                }
                case "result" -> {
                    requireArgs(args, 2);
                    sender.sendMessage(results.getOrDefault(args[1], pendingJson(args[1])));
                }
                default -> sender.sendMessage("{\"error\":\"unknown action\"}");
            }
        } catch (IllegalArgumentException | IllegalStateException exception) {
            sender.sendMessage("{\"error\":" + quote(exception.getMessage()) + "}");
        }
        return true;
    }

    private void requestState(String id, Player player) {
        runOnEntity(player, id, () -> stateJson(player), "state");
    }

    private void requestDuplicateSeat(String id, Player player) {
        results.put(id, pendingJson(id));
        runOnEntity(player, id, () -> {
            Seat currentSeat = GSitAPI.getSeatByEntity(player);
            if (currentSeat == null) return "{\"status\":\"failed\",\"reason\":\"player has no indexed seat\"}";

            int sitCountBefore = gsitMain().getSitService().getSitCount();
            Entity vehicleBefore = player.getVehicle();
            UUID vehicleBeforeId = vehicleBefore == null ? null : vehicleBefore.getUniqueId();
            Seat duplicateSeat = GSitAPI.createSeat(currentSeat.getBlock(), player);
            Entity vehicleAfter = player.getVehicle();
            UUID vehicleAfterId = vehicleAfter == null ? null : vehicleAfter.getUniqueId();
            boolean seatPreserved = GSitAPI.getSeatByEntity(player) == currentSeat
                    && GSitAPI.getAllSeats().get(player.getUniqueId()) == currentSeat
                    && GSitAPI.getSeatsByBlock(currentSeat.getBlock()).contains(currentSeat);
            boolean vehiclePreserved = Objects.equals(vehicleBeforeId, vehicleAfterId);
            boolean sitCountPreserved = gsitMain().getSitService().getSitCount() == sitCountBefore;
            return "{\"status\":\"complete\",\"createReturnedNull\":" + (duplicateSeat == null)
                    + ",\"existingSeatPreserved\":" + seatPreserved
                    + ",\"vehiclePreserved\":" + vehiclePreserved
                    + ",\"sitCountPreserved\":" + sitCountPreserved + "}";
        }, "duplicate-seat");
    }

    private void requestSeatReplacement(String id, Player player) {
        results.put(id, pendingJson(id));
        runOnEntity(player, id, () -> {
            Seat oldSeat = GSitAPI.getSeatByEntity(player);
            if (oldSeat == null) return "{\"status\":\"failed\",\"reason\":\"player has no indexed seat\"}";
            Entity oldHelper = oldSeat.getSeatEntity();
            if (!getServer().isOwnedByCurrentRegion(oldHelper)) {
                return "{\"status\":\"failed\",\"reason\":\"old seat helper is not owned by player region\"}";
            }
            SeatReplacementAttempt attempt = new SeatReplacementAttempt(id, oldSeat, oldHelper.getUniqueId());
            if (seatReplacementAttempts.putIfAbsent(player.getUniqueId(), attempt) != null) {
                return "{\"status\":\"failed\",\"reason\":\"player already has an armed seat replacement\"}";
            }
            return "{\"status\":\"armed\",\"oldHelperId\":" + quote(attempt.oldHelperId.toString()) + "}";
        }, "seat-replacement");
    }

    private void requestSeatCreationContract(String id, String mode, Player player) {
        if (!Set.of("reentrant", "cancel", "failure").contains(mode)) {
            throw new IllegalArgumentException("unknown seat creation contract mode: " + mode);
        }
        results.put(id, pendingJson(id));
        runOnEntity(player, id, () -> {
            if (GSitAPI.getSeatByEntity(player) != null || player.getVehicle() != null) {
                return "{\"status\":\"failed\",\"reason\":\"player was not in a clean seat state\"}";
            }

            Block block = player.getLocation().getBlock();
            int sitCountBefore = gsitMain().getSitService().getSitCount();
            if ("failure".equals(mode)) {
                boolean failureObserved = false;
                try {
                    GSitAPI.createSeat(null, player);
                } catch (NullPointerException expected) {
                    failureObserved = true;
                }
                SeatHelperObservation afterFailureHelpers = observeSeatHelpers(player);
                boolean cleanAfterFailure = GSitAPI.getSeatByEntity(player) == null
                        && !GSitAPI.getAllSeats().containsKey(player.getUniqueId())
                        && GSitAPI.getSeatsByBlock(block).isEmpty()
                        && player.getVehicle() == null
                        && afterFailureHelpers.allEntitiesOwned && afterFailureHelpers.count == 0;
                Seat retry = GSitAPI.createSeat(block, player);
                SeatHelperObservation retryHelpers = observeSeatHelpers(player);
                return "{\"status\":\"complete\",\"mode\":" + quote(mode)
                        + ",\"owner\":" + getServer().isOwnedByCurrentRegion(player)
                        + ",\"failureObserved\":" + failureObserved
                        + ",\"cleanAfterFailure\":" + cleanAfterFailure
                        + ",\"helperCountAfterFailure\":" + afterFailureHelpers.count
                        + ",\"failureHelpersOwned\":" + afterFailureHelpers.allEntitiesOwned
                        + ",\"retryCreated\":" + (retry != null)
                        + ",\"retryEntityIndex\":" + (retry != null && GSitAPI.getSeatByEntity(player) == retry
                        && GSitAPI.getAllSeats().get(player.getUniqueId()) == retry)
                        + ",\"retryBlockIndex\":" + (retry != null && GSitAPI.getSeatsByBlock(block).contains(retry))
                        + ",\"retryPassengerLinked\":" + isPlayerMountedOnSeat(player, retry)
                        + ",\"retryHelperCount\":" + retryHelpers.count
                        + ",\"retryHelpersOwned\":" + retryHelpers.allEntitiesOwned
                        + ",\"sitCountDelta\":" + (gsitMain().getSitService().getSitCount() - sitCountBefore) + "}";
            }

            SeatCreationAttempt attempt = new SeatCreationAttempt(mode);
            UUID playerId = player.getUniqueId();
            if (seatCreationAttempts.putIfAbsent(playerId, attempt) != null) {
                return "{\"status\":\"failed\",\"reason\":\"player already has an armed seat creation attempt\"}";
            }

            Seat created;
            try {
                created = GSitAPI.createSeat(block, player);
            } finally {
                seatCreationAttempts.remove(playerId, attempt);
            }

            if ("cancel".equals(mode)) {
                SeatHelperObservation afterCancelHelpers = observeSeatHelpers(player);
                boolean cleanAfterCancel = created == null
                        && GSitAPI.getSeatByEntity(player) == null
                        && !GSitAPI.getAllSeats().containsKey(playerId)
                        && GSitAPI.getSeatsByBlock(block).isEmpty()
                        && player.getVehicle() == null
                        && afterCancelHelpers.allEntitiesOwned && afterCancelHelpers.count == 0;
                Seat retry = GSitAPI.createSeat(block, player);
                SeatHelperObservation retryHelpers = observeSeatHelpers(player);
                return "{\"status\":\"complete\",\"mode\":" + quote(mode)
                        + ",\"owner\":" + attempt.owner
                        + ",\"preEventCount\":" + attempt.preEventCount
                        + ",\"reentrantCreateReturnedNull\":" + attempt.reentrantCreateReturnedNull
                        + ",\"cancelled\":" + attempt.cancelled
                        + ",\"sitEventsBeforeRetry\":" + attempt.sitEventCount
                        + ",\"cleanAfterCancel\":" + cleanAfterCancel
                        + ",\"helperCountAfterCancel\":" + afterCancelHelpers.count
                        + ",\"cancelHelpersOwned\":" + afterCancelHelpers.allEntitiesOwned
                        + ",\"retryCreated\":" + (retry != null)
                        + ",\"retryEntityIndex\":" + (retry != null && GSitAPI.getSeatByEntity(player) == retry
                        && GSitAPI.getAllSeats().get(playerId) == retry)
                        + ",\"retryBlockIndex\":" + (retry != null && GSitAPI.getSeatsByBlock(block).contains(retry))
                        + ",\"retryPassengerLinked\":" + isPlayerMountedOnSeat(player, retry)
                        + ",\"retryHelperCount\":" + retryHelpers.count
                        + ",\"retryHelpersOwned\":" + retryHelpers.allEntitiesOwned
                        + ",\"sitCountDelta\":" + (gsitMain().getSitService().getSitCount() - sitCountBefore) + "}";
            }

            SeatHelperObservation helpers = observeSeatHelpers(player);
            return "{\"status\":\"complete\",\"mode\":" + quote(mode)
                    + ",\"owner\":" + attempt.owner
                    + ",\"preEventCount\":" + attempt.preEventCount
                    + ",\"reentrantCreateReturnedNull\":" + attempt.reentrantCreateReturnedNull
                    + ",\"outerCreated\":" + (created != null)
                    + ",\"outerEntityIndex\":" + (created != null && GSitAPI.getSeatByEntity(player) == created
                    && GSitAPI.getAllSeats().get(playerId) == created)
                    + ",\"outerBlockIndex\":" + (created != null && GSitAPI.getSeatsByBlock(block).contains(created))
                    + ",\"passengerLinked\":" + isPlayerMountedOnSeat(player, created)
                    + ",\"sitEventCount\":" + attempt.sitEventCount
                    + ",\"sitHelperId\":" + nullableQuote(attempt.sitHelperId == null ? null : attempt.sitHelperId.toString())
                    + ",\"helperCount\":" + helpers.count
                    + ",\"helpersOwned\":" + helpers.allEntitiesOwned
                    + ",\"sitCountDelta\":" + (gsitMain().getSitService().getSitCount() - sitCountBefore) + "}";
        }, "seat-creation-contract");
    }

    private boolean isPlayerMountedOnSeat(Player player, Seat seat) {
        if (seat == null || !getServer().isOwnedByCurrentRegion(player)) return false;
        Entity helper = seat.getSeatEntity();
        if (!getServer().isOwnedByCurrentRegion(helper)) return false;
        Entity vehicle = player.getVehicle();
        return vehicle == helper && vehicle.getPassengers().contains(player);
    }

    private SeatHelperObservation observeSeatHelpers(Player player) {
        int count = 0;
        boolean allEntitiesOwned = true;
        for (Entity nearby : player.getNearbyEntities(2d, 2d, 2d)) {
            if (!getServer().isOwnedByCurrentRegion(nearby)) {
                allEntitiesOwned = false;
                continue;
            }
            if (nearby.getScoreboardTags().contains(SitService.SIT_TAG)) count++;
        }
        return new SeatHelperObservation(count, allEntitiesOwned);
    }

    private void requestSchedulerContract(String id, Player player, Player otherPlayer) {
        TaskService taskService = taskService();
        GSitMain gsit = gsitMain();
        boolean folia = gsit.isFoliaServer();
        SchedulerContractRun contract = new SchedulerContractRun(id, folia ? 27 : 26);
        results.put(id, pendingJson(id));

        TaskService.ScheduleResult entitySubmission = taskService.runForEntity(player, () -> {
            contract.check("platformDetection", folia == ServerBuildInfo.buildInfo()
                    .isBrandCompatible(Key.key("papermc", "folia")));
            try {
                FoliaIdentityProbe.run().forEach(contract::check);
            } catch (RuntimeException exception) {
                for (String check : List.of("legacyBrandlessFoliaIdentity", "legacyPaperGlobalApiNegative",
                        "legacyBukkitNegative")) contract.check(check, false);
            }
            contract.check("taskFeatureDetection", gsit.supportsTaskFeature()
                    && Bukkit.getServer().getGlobalRegionScheduler() != null
                    && Bukkit.getServer().getRegionScheduler() != null
                    && Bukkit.getServer().getAsyncScheduler() != null);
            boolean expectedGlobalOwner = !folia;
            boolean entityOwned = taskService.owns(player);
            contract.check("entity", entityOwned
                    && entityOwned == getServer().isOwnedByCurrentRegion(player)
                    && taskService.ownsGlobal() == expectedGlobalOwner
                    && !taskService.isAsyncContext());

            Location location = player.getLocation().clone();
            AtomicBoolean entitySubmissionOpen = new AtomicBoolean(true);
            TaskService.ScheduleResult entityDeferredSubmission = taskService.runForEntity(player, () ->
                    contract.check("entityDeferred", !entitySubmissionOpen.get() && taskService.owns(player)), null);
            entitySubmissionOpen.set(false);
            if (entityDeferredSubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("entityDeferred", false);

            TaskService.ScheduleResult locationSubmission = taskService.runAtLocation(location, () -> {
                boolean owned = taskService.owns(location);
                contract.check("location", owned
                        && owned == getServer().isOwnedByCurrentRegion(location)
                        && taskService.ownsGlobal() == expectedGlobalOwner
                        && !taskService.isAsyncContext());

                AtomicBoolean locationSubmissionOpen = new AtomicBoolean(true);
                TaskService.ScheduleResult deferred = taskService.runAtLocation(location, () ->
                        contract.check("locationDeferred", !locationSubmissionOpen.get() && taskService.owns(location)));
                locationSubmissionOpen.set(false);
                if (deferred != TaskService.ScheduleResult.ACCEPTED) contract.check("locationDeferred", false);
            });
            if (locationSubmission != TaskService.ScheduleResult.ACCEPTED) {
                contract.check("location", false);
                contract.check("locationDeferred", false);
            }

            int schedulerTickAtSubmission = schedulerTickFor(player, folia);
            TaskService.ScheduleResult delayedSubmission = taskService.runForEntityDelayed(player, () -> {
                boolean owned = taskService.owns(player);
                contract.check("delayed", owned
                        && owned == getServer().isOwnedByCurrentRegion(player)
                        && taskService.ownsGlobal() == expectedGlobalOwner
                        && !taskService.isAsyncContext()
                        && schedulerTickFor(player, folia) - schedulerTickAtSubmission >= 2);
            }, null, 2);
            if (delayedSubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("delayed", false);

            requestRepeatingContract(taskService, player, contract, folia);
            requestRetirementContract(taskService, player, contract);
            requestSelfRemovalContract(taskService, player, location, contract);
            if (folia) requestOffOwnerRemoval(taskService, player, contract);

            TaskService.ScheduleResult peerSubmission = taskService.runForEntity(otherPlayer, () -> {
                Location otherLocation = otherPlayer.getLocation().clone();
                boolean expectedRegionOwnership = !folia;
                contract.check("peerOwnership", otherPlayer != player && taskService.owns(otherPlayer)
                        && taskService.owns(otherLocation)
                        && taskService.owns(player) == expectedRegionOwnership
                        && taskService.owns(location) == expectedRegionOwnership
                        && taskService.owns(otherPlayer) == getServer().isOwnedByCurrentRegion(otherPlayer)
                        && taskService.owns(otherLocation) == getServer().isOwnedByCurrentRegion(otherLocation)
                        && taskService.owns(player) == getServer().isOwnedByCurrentRegion(player)
                        && taskService.owns(location) == getServer().isOwnedByCurrentRegion(location));

                TaskService.ScheduleResult globalSubmission = taskService.runGlobal(() -> {
                    boolean expectedRegionOwner = !folia;
                    boolean global = taskService.ownsGlobal();
                    contract.check("global", global && global == getServer().isGlobalTickThread()
                            && taskService.owns(player) == expectedRegionOwner
                            && taskService.owns(location) == expectedRegionOwner
                            && taskService.owns(otherPlayer) == expectedRegionOwner
                            && taskService.owns(otherLocation) == expectedRegionOwner
                            && taskService.owns(player) == getServer().isOwnedByCurrentRegion(player)
                            && taskService.owns(location) == getServer().isOwnedByCurrentRegion(location)
                            && taskService.owns(otherPlayer) == getServer().isOwnedByCurrentRegion(otherPlayer)
                            && taskService.owns(otherLocation) == getServer().isOwnedByCurrentRegion(otherLocation)
                            && !taskService.isAsyncContext());

                    AtomicBoolean nestedGlobalOpen = new AtomicBoolean(true);
                    TaskService.ScheduleResult nestedGlobal = taskService.runGlobal(() ->
                            contract.check("globalDeferred", !nestedGlobalOpen.get() && taskService.ownsGlobal()));
                    nestedGlobalOpen.set(false);
                    if (nestedGlobal != TaskService.ScheduleResult.ACCEPTED) contract.check("globalDeferred", false);
                });
                if (globalSubmission != TaskService.ScheduleResult.ACCEPTED) {
                    contract.check("global", false);
                    contract.check("globalDeferred", false);
                }

                long asyncSubmitThread = Thread.currentThread().getId();
                TaskService.ScheduleResult asyncSubmission = taskService.runAsync(() ->
                        contract.check("async", taskService.isAsyncContext()
                                && Thread.currentThread().getId() != asyncSubmitThread
                                && !taskService.ownsGlobal()
                                && !getServer().isGlobalTickThread()
                                && !taskService.owns(player)
                                && !taskService.owns(location)
                                && !taskService.owns(otherPlayer)
                                && !taskService.owns(otherLocation)
                                && !getServer().isOwnedByCurrentRegion(player)
                                && !getServer().isOwnedByCurrentRegion(location)
                                && !getServer().isOwnedByCurrentRegion(otherPlayer)
                                && !getServer().isOwnedByCurrentRegion(otherLocation)));
                if (asyncSubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("async", false);
            }, () -> {
                contract.check("peerOwnership", false);
                contract.check("global", false);
                contract.check("globalDeferred", false);
                contract.check("async", false);
            });
            if (peerSubmission != TaskService.ScheduleResult.ACCEPTED) {
                contract.check("peerOwnership", false);
                contract.check("global", false);
                contract.check("globalDeferred", false);
                contract.check("async", false);
            }

            try {
                TaskServiceBookkeepingProbe.run(taskService).forEach((name, passed) ->
                        contract.check("bookkeeping." + name, passed));
            } catch (RuntimeException exception) {
                for (String name : List.of("retirementBeforeInstall", "callbackFailureBeforeInstall", "cancelBeforeInstall",
                        "concurrentDoubleCancel",
                        "cancelRetirementRace",
                        "retirementAfterRuns", "platformCancellation", "rejectedSubmission", "throwingSubmission")) {
                    contract.check("bookkeeping." + name, false);
                }
            }
        }, () -> results.put(id, "{\"status\":\"failed\",\"reason\":\"player retired before TaskService callback\"}"));

        if (entitySubmission != TaskService.ScheduleResult.ACCEPTED) {
            results.put(id, "{\"status\":\"failed\",\"reason\":\"TaskService rejected entity callback\",\"submission\":"
                    + quote(entitySubmission.name()) + "}");
        }
    }

    private void requestRepeatingContract(TaskService taskService, Player player, SchedulerContractRun contract, boolean folia) {
        List<UUID> beforeScheduling = taskService.getTasks();
        UUID snapshotSentinel = UUID.randomUUID();
        beforeScheduling.add(snapshotSentinel);
        boolean snapshotDetached = !taskService.getTasks().contains(snapshotSentinel);
        AtomicBoolean repeatingOwnerValid = new AtomicBoolean(true);
        AtomicBoolean repeatingCadenceValid = new AtomicBoolean(true);
        AtomicInteger repeatingRuns = new AtomicInteger();
        AtomicInteger previousSchedulerTick = new AtomicInteger(schedulerTickFor(player, folia));
        UUID taskId = taskService.runAtFixedRateForEntity(player, () -> {
            if (!taskService.owns(player)) repeatingOwnerValid.set(false);
            int currentSchedulerTick = schedulerTickFor(player, folia);
            int previous = previousSchedulerTick.getAndSet(currentSchedulerTick);
            int run = repeatingRuns.incrementAndGet();
            if (currentSchedulerTick - previous < (run == 1 ? 1 : 2)) repeatingCadenceValid.set(false);
        }, null, 1, 2);
        if (taskId == null) {
            contract.check("repeating", false);
            return;
        }

        snapshotDetached &= !beforeScheduling.contains(taskId);
        boolean taskSnapshotDetached = snapshotDetached;
        boolean registered = taskService.getTasks().contains(taskId);
        TaskService.ScheduleResult cancelSubmission = taskService.runForEntityDelayed(player, () -> {
            int countAtCancel = repeatingRuns.get();
            taskService.cancel(taskId);
            taskService.cancel(taskId);
            taskService.cancel(null);
            boolean removed = !taskService.getTasks().contains(taskId);
            TaskService.ScheduleResult stoppedSubmission = taskService.runForEntityDelayed(player, () -> {
                contract.check("repeating", taskSnapshotDetached && registered && removed
                        && countAtCancel > 1 && repeatingRuns.get() == countAtCancel
                        && repeatingOwnerValid.get() && repeatingCadenceValid.get());
            }, null, 2);
            if (stoppedSubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("repeating", false);
        }, null, 8);
        if (cancelSubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("repeating", false);
    }

    private int schedulerTickFor(Player player, boolean folia) {
        return folia ? player.getTicksLived() : Bukkit.getCurrentTick();
    }

    private void requestSelfRemovalContract(TaskService taskService, Player player, Location location, SchedulerContractRun contract) {
        try {
            Entity selfRemoving = player.getWorld().spawnEntity(location, EntityType.ARMOR_STAND);
            AtomicInteger runs = new AtomicInteger();
            AtomicInteger retired = new AtomicInteger();
            UUID taskId = taskService.runAtFixedRateForEntity(selfRemoving, () -> {
                runs.incrementAndGet();
                selfRemoving.remove();
            }, retired::incrementAndGet, 1, 1);
            if (taskId == null) {
                contract.check("selfRemoval", false);
                return;
            }
            TaskService.ScheduleResult verify = taskService.runForEntityDelayed(player, () -> {
                boolean registryReleased = !taskService.getTasks().contains(taskId);
                contract.check("selfRemoval", runs.get() == 1 && retired.get() == 0 && registryReleased);
            }, null, 10);
            if (verify != TaskService.ScheduleResult.ACCEPTED) contract.check("selfRemoval", false);
        } catch (RuntimeException exception) {
            contract.check("selfRemoval", false);
        }
    }

    private void requestOffOwnerRemoval(TaskService taskService, Player player, SchedulerContractRun contract) {
        try {
            Location ownerLocation = player.getLocation().clone();
            Entity target = player.getWorld().spawnEntity(ownerLocation, EntityType.ARMOR_STAND);
            AtomicBoolean removalReturned = new AtomicBoolean();
            TaskService.ScheduleResult global = taskService.runGlobal(() -> {
                boolean offOwner = taskService.ownsGlobal() && !taskService.owns(target);
                if (!offOwner) {
                    contract.check("offOwnerEntityRemoval", false);
                    return;
                }

                try {
                    taskService.removeEntity(target);
                    removalReturned.set(true);
                } catch (RuntimeException exception) {
                    contract.check("offOwnerEntityRemoval", false);
                    return;
                }

                TaskService.ScheduleResult verify = taskService.runForEntityDelayed(target,
                        () -> contract.check("offOwnerEntityRemoval", removalReturned.get()
                                && taskService.owns(target) && !taskService.ownsGlobal() && !target.isValid()),
                        () -> contract.check("offOwnerEntityRemoval", removalReturned.get()), 2);
                if (verify == TaskService.ScheduleResult.REJECTED) {
                    contract.check("offOwnerEntityRemoval", removalReturned.get());
                } else if (verify != TaskService.ScheduleResult.ACCEPTED) {
                    contract.check("offOwnerEntityRemoval", false);
                }
            });
            if (global != TaskService.ScheduleResult.ACCEPTED) contract.check("offOwnerEntityRemoval", false);
        } catch (RuntimeException exception) {
            contract.check("offOwnerEntityRemoval", false);
        }
    }

    private void requestRetirementContract(TaskService taskService, Player player, SchedulerContractRun contract) {
        try {
            Location location = player.getLocation().clone();
            Entity retiredEntity = player.getWorld().spawnEntity(location, EntityType.ARMOR_STAND);
            contract.retiredEntity.set(retiredEntity);

            TaskService.ScheduleResult oneShotSubmission = taskService.runForEntity(retiredEntity,
                    contract.oneShotRuns::incrementAndGet,
                    contract.oneShotRetirements::incrementAndGet);
            UUID repeatingTaskId = taskService.runAtFixedRateForEntity(retiredEntity,
                    contract.retiredRepeatingRuns::incrementAndGet,
                    contract.repeatingRetirements::incrementAndGet,
                    1,
                    1);
            contract.retirementSchedulesAccepted = oneShotSubmission == TaskService.ScheduleResult.ACCEPTED
                    && repeatingTaskId != null;
            contract.retiredRepeatingTaskId.set(repeatingTaskId);
            retiredEntity.remove();

            TaskService.ScheduleResult verifySubmission = taskService.runForEntityDelayed(player, () -> {
                Entity staleEntity = contract.retiredEntity.get();
                AtomicInteger rejectedRun = new AtomicInteger();
                AtomicInteger rejectedRetired = new AtomicInteger();
                TaskService.ScheduleResult rejectedSubmission = taskService.runForEntity(staleEntity,
                        rejectedRun::incrementAndGet,
                        rejectedRetired::incrementAndGet);
                UUID retiredTaskId = contract.retiredRepeatingTaskId.get();
                boolean retiredRegistryEntryRemoved = retiredTaskId != null && !taskService.getTasks().contains(retiredTaskId);
                contract.check("retirement", contract.retirementSchedulesAccepted
                        && rejectedSubmission == TaskService.ScheduleResult.REJECTED
                        && rejectedRun.get() == 0
                        && rejectedRetired.get() == 0
                        && contract.oneShotRuns.get() == 0
                        && contract.oneShotRetirements.get() == 1
                        && contract.oneShotRuns.get() + contract.oneShotRetirements.get() == 1
                        && contract.retiredRepeatingRuns.get() == 0
                        && contract.repeatingRetirements.get() == 1
                        && retiredRegistryEntryRemoved);
            }, null, 10);
            if (verifySubmission != TaskService.ScheduleResult.ACCEPTED) contract.check("retirement", false);
        } catch (RuntimeException exception) {
            contract.check("retirement", false);
        }
    }

    private void requestDisabledScheduling(String id) {
        GSitMain gsit = gsitMain();
        TaskService taskService = taskService();
        Player player = sessions.values().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("no tracked player is available for disabled scheduling proof"));
        AtomicInteger callbacks = new AtomicInteger();
        AtomicInteger preDisableRuns = new AtomicInteger();
        results.put(id, pendingJson(id));
        TaskService.ScheduleResult preparation = taskService.runForEntity(player, () -> {
            Location location = player.getLocation().clone();
            UUID platformCancelledTask = taskService.runAtFixedRateGlobal(preDisableRuns::incrementAndGet, 100, 20);
            Bukkit.getGlobalRegionScheduler().run(this, ignored -> {
                boolean wasRegistered = platformCancelledTask != null && taskService.getTasks().contains(platformCancelledTask);
                getServer().getPluginManager().disablePlugin(gsit);

                TaskService.ScheduleResult global = taskService.runGlobal(callbacks::incrementAndGet);
                TaskService.ScheduleResult entity = taskService.runForEntity(player, callbacks::incrementAndGet, callbacks::incrementAndGet);
                TaskService.ScheduleResult atLocation = taskService.runAtLocation(location, callbacks::incrementAndGet);
                TaskService.ScheduleResult delayed = taskService.runForEntityDelayed(player, callbacks::incrementAndGet, callbacks::incrementAndGet, 1);
                TaskService.ScheduleResult async = taskService.runAsync(callbacks::incrementAndGet);
                UUID repeating = taskService.runAtFixedRateForEntity(player, callbacks::incrementAndGet,
                        callbacks::incrementAndGet, 1, 1);
                boolean platformTerminalRemoved = platformCancelledTask != null
                        && !taskService.getTasks().contains(platformCancelledTask);
                boolean ok = global == TaskService.ScheduleResult.DISABLED
                        && entity == TaskService.ScheduleResult.DISABLED
                        && atLocation == TaskService.ScheduleResult.DISABLED
                        && delayed == TaskService.ScheduleResult.DISABLED
                        && async == TaskService.ScheduleResult.DISABLED
                        && repeating == null
                        && callbacks.get() == 0
                        && wasRegistered
                        && platformTerminalRemoved
                        && preDisableRuns.get() == 0;
                results.put(id, "{\"status\":\"complete\",\"ok\":" + ok
                        + ",\"global\":" + quote(global.name())
                        + ",\"entity\":" + quote(entity.name())
                        + ",\"location\":" + quote(atLocation.name())
                        + ",\"delayed\":" + quote(delayed.name())
                        + ",\"async\":" + quote(async.name())
                        + ",\"repeatingAccepted\":" + (repeating != null)
                        + ",\"platformTerminalRemoved\":" + platformTerminalRemoved
                        + ",\"preDisableRuns\":" + preDisableRuns.get()
                        + ",\"callbacks\":" + callbacks.get() + "}");
            });
        }, () -> results.put(id, "{\"status\":\"failed\",\"reason\":\"player retired before disabled-scheduling preparation\"}"));
        if (preparation != TaskService.ScheduleResult.ACCEPTED) {
            results.put(id, "{\"status\":\"failed\",\"reason\":\"disabled-scheduling preparation was not accepted\",\"submission\":"
                    + quote(preparation.name()) + "}");
        }
    }

    private void requestLegacySchedulerContract(String id, Player player) {
        GSitMain gsit = gsitMain();
        if (gsit.isFoliaServer()) throw new IllegalStateException("legacy scheduler contract is Paper-only");
        TaskService taskService = taskService();
        VarHandle featureField;
        boolean featureWasSupported;
        try {
            featureField = MethodHandles.privateLookupIn(GSitMain.class, MethodHandles.lookup())
                    .findVarHandle(GSitMain.class, "supportsTaskFeature", boolean.class);
            featureWasSupported = (boolean) featureField.get(gsit);
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("TaskService fallback selector could not be inspected", exception);
        }

        SchedulerContractRun contract = new SchedulerContractRun(id, 9);
        results.put(id, pendingJson(id));
        Location location = player.getLocation().clone();
        try {
            try {
                featureField.set(gsit, false);
            } catch (RuntimeException exception) {
                throw new IllegalStateException("TaskService fallback selector could not be changed", exception);
            }
            boolean mainThread = Bukkit.isPrimaryThread();
            contract.check("legacyOwnership", !gsit.supportsTaskFeature()
                    && taskService.owns(player) == mainThread
                    && taskService.owns(location) == mainThread
                    && taskService.ownsGlobal() == mainThread);

            TaskService.ScheduleResult entity = taskService.runForEntity(player,
                    () -> contract.check("legacyEntity", Bukkit.isPrimaryThread()
                            && getServer().isOwnedByCurrentRegion(player)), null);
            if (entity != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyEntity", false);

            TaskService.ScheduleResult atLocation = taskService.runAtLocation(location,
                    () -> contract.check("legacyLocation", Bukkit.isPrimaryThread()
                            && getServer().isOwnedByCurrentRegion(location)));
            if (atLocation != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyLocation", false);

            TaskService.ScheduleResult global = taskService.runGlobal(() -> contract.check("legacyGlobal",
                    Bukkit.isPrimaryThread() && getServer().isGlobalTickThread()));
            if (global != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyGlobal", false);

            TaskService.ScheduleResult async = taskService.runAsync(() -> contract.check("legacyAsync",
                    taskService.isAsyncContext() && !Bukkit.isPrimaryThread() && !getServer().isGlobalTickThread()));
            if (async != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyAsync", false);

            int schedulerTickAtSubmission = schedulerTickFor(player, false);
            TaskService.ScheduleResult delayed = taskService.runForEntityDelayed(player, () ->
                    contract.check("legacyDelayed", Bukkit.isPrimaryThread()
                            && getServer().isOwnedByCurrentRegion(player)
                            && schedulerTickFor(player, false) - schedulerTickAtSubmission >= 2), null, 2);
            if (delayed != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyDelayed", false);

            AtomicInteger repeatingRuns = new AtomicInteger();
            AtomicBoolean repeatingOwnerValid = new AtomicBoolean(true);
            AtomicBoolean repeatingCadenceValid = new AtomicBoolean(true);
            AtomicInteger previousSchedulerTick = new AtomicInteger(schedulerTickFor(player, false));
            UUID taskId = taskService.runAtFixedRateForEntity(player, () -> {
                if (!Bukkit.isPrimaryThread()) repeatingOwnerValid.set(false);
                int currentSchedulerTick = schedulerTickFor(player, false);
                int previous = previousSchedulerTick.getAndSet(currentSchedulerTick);
                int run = repeatingRuns.incrementAndGet();
                if (currentSchedulerTick - previous < (run == 1 ? 1 : 2)) repeatingCadenceValid.set(false);
            }, null, 1, 2);
            if (taskId == null) {
                contract.check("legacyRepeating", false);
            } else {
                TaskService.ScheduleResult cancel = taskService.runForEntityDelayed(player, () -> {
                    int runsAtCancel = repeatingRuns.get();
                    taskService.cancel(taskId);
                    taskService.cancel(taskId);
                    taskService.cancel(null);
                    boolean removed = !taskService.getTasks().contains(taskId);
                    TaskService.ScheduleResult verify = taskService.runForEntityDelayed(player, () ->
                            contract.check("legacyRepeating", runsAtCancel > 0
                                    && repeatingRuns.get() == runsAtCancel
                                    && repeatingOwnerValid.get() && repeatingCadenceValid.get() && removed), null, 2);
                    if (verify != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyRepeating", false);
                }, null, 8);
                if (cancel != TaskService.ScheduleResult.ACCEPTED) contract.check("legacyRepeating", false);
            }

            Entity retiredEntity = player.getWorld().spawnEntity(location, EntityType.ARMOR_STAND);
            contract.retiredEntity.set(retiredEntity);
            TaskService.ScheduleResult oneShot = taskService.runForEntity(retiredEntity,
                    contract.oneShotRuns::incrementAndGet,
                    contract.oneShotRetirements::incrementAndGet);
            UUID retiredTaskId = taskService.runAtFixedRateForEntity(retiredEntity,
                    contract.retiredRepeatingRuns::incrementAndGet,
                    contract.repeatingRetirements::incrementAndGet,
                    1,
                    1);
            contract.retirementSchedulesAccepted = oneShot == TaskService.ScheduleResult.ACCEPTED
                    && retiredTaskId != null;
            contract.retiredRepeatingTaskId.set(retiredTaskId);
            retiredEntity.remove();
            TaskService.ScheduleResult retirementVerification = taskService.runForEntityDelayed(player, () -> {
                boolean retiredEntryRemoved = retiredTaskId != null && !taskService.getTasks().contains(retiredTaskId);
                contract.check("legacyRetirement", contract.retirementSchedulesAccepted
                        && contract.oneShotRuns.get() == 0
                        && contract.oneShotRetirements.get() == 1
                        && contract.oneShotRuns.get() + contract.oneShotRetirements.get() == 1
                        && contract.retiredRepeatingRuns.get() == 0
                        && contract.repeatingRetirements.get() == 1
                        && retiredEntryRemoved);
            }, null, 10);
            if (retirementVerification != TaskService.ScheduleResult.ACCEPTED) {
                contract.check("legacyRetirement", false);
            }

            Entity selfRemoving = player.getWorld().spawnEntity(location, EntityType.ARMOR_STAND);
            AtomicInteger selfRemovalRuns = new AtomicInteger();
            AtomicInteger selfRemovalRetirements = new AtomicInteger();
            UUID selfRemovalTaskId = taskService.runAtFixedRateForEntity(selfRemoving, () -> {
                selfRemovalRuns.incrementAndGet();
                selfRemoving.remove();
            }, selfRemovalRetirements::incrementAndGet, 1, 1);
            if (selfRemovalTaskId == null) {
                contract.check("legacySelfRemoval", false);
            } else {
                TaskService.ScheduleResult selfRemovalVerification = taskService.runForEntityDelayed(player, () ->
                        contract.check("legacySelfRemoval", selfRemovalRuns.get() == 1
                                && selfRemovalRetirements.get() == 0
                                && !taskService.getTasks().contains(selfRemovalTaskId)), null, 10);
                if (selfRemovalVerification != TaskService.ScheduleResult.ACCEPTED) {
                    contract.check("legacySelfRemoval", false);
                }
            }
        } finally {
            try {
                featureField.set(gsit, featureWasSupported);
            } catch (RuntimeException exception) {
                throw new IllegalStateException("TaskService feature detection could not be restored", exception);
            }
        }
    }

    private TaskService taskService() {
        TaskService taskService = gsitMain().getTaskService();
        if (taskService == null) throw new IllegalStateException("GSit TaskService is unavailable");
        return taskService;
    }

    private GSitMain gsitMain() {
        Plugin plugin = getServer().getPluginManager().getPlugin("GSit");
        if (!(plugin instanceof GSitMain gsit)) throw new IllegalStateException("GSit plugin instance is unavailable");
        return gsit;
    }

    private void requestPairState(String id, Player top, Player bottom) {
        runOnEntity(top, id, () -> {
            if (!getServer().isOwnedByCurrentRegion(bottom)) {
                return "{\"status\":\"failed\",\"reason\":\"players are not owned by the same region\"}";
            }

            var service = GSitMain.getInstance().getPlayerSitService();
            boolean topTracked = service.isPlayerInPlayerSitStack(top);
            boolean bottomTracked = service.isPlayerInPlayerSitStack(bottom);
            Boolean chainContainsTop = containsPassenger(bottom, top.getUniqueId(), new HashSet<>(), 0);
            Entity topVehicle = top.getVehicle();
            boolean topVehicleOwned = topVehicle != null && getServer().isOwnedByCurrentRegion(topVehicle);
            Location topLocation = top.getLocation();
            return "{\"status\":\"complete\",\"top\":" + quote(top.getName())
                    + ",\"bottom\":" + quote(bottom.getName())
                    + ",\"topTracked\":" + topTracked
                    + ",\"bottomTracked\":" + bottomTracked
                    + ",\"topHasVehicle\":" + (topVehicle != null)
                    + ",\"topVehicleOwnedByCurrentRegion\":" + topVehicleOwned
                    + ",\"bottomTreeContainsTop\":" + nullableBoolean(chainContainsTop)
                    + ",\"topPingMs\":" + top.getPing()
                    + ",\"bottomPingMs\":" + bottom.getPing()
                    + ",\"owner\":" + quote(Thread.currentThread().getName())
                    + ",\"x\":" + topLocation.getX()
                    + ",\"z\":" + topLocation.getZ() + "}";
        }, "pair-state");
    }

    private void requestPlayerSit(String id, Player top, Player bottom) {
        runOnEntity(top, id, () -> {
            if (!getServer().isOwnedByCurrentRegion(bottom)) {
                return "{\"status\":\"failed\",\"reason\":\"players are not owned by the same region\"}";
            }
            boolean started = GSitMain.getInstance().getPlayerSitService().sitOnPlayer(top, bottom);
            return "{\"status\":\"complete\",\"started\":" + started
                    + ",\"top\":" + quote(top.getName())
                    + ",\"bottom\":" + quote(bottom.getName()) + "}";
        }, "player-sit");
    }

    private void requestDismount(String id, Player player) {
        runOnEntity(player, id, () -> {
            Entity vehicle = player.getVehicle();
            if (vehicle != null && !getServer().isOwnedByCurrentRegion(vehicle)) {
                return "{\"status\":\"unavailable\",\"reason\":\"vehicle is owned by another region\"}";
            }
            boolean left = vehicle != null && player.leaveVehicle();
            return "{\"status\":\"complete\",\"player\":" + quote(player.getName())
                    + ",\"hadVehicle\":" + (vehicle != null)
                    + ",\"leftVehicle\":" + left + "}";
        }, "dismount");
    }

    private void requestHelperStatus(String id, UUID uuid) {
        HelperLocation helper = helperLocations.get(uuid);
        if (helper == null) {
            results.put(id, "{\"status\":\"unavailable\",\"reason\":\"helper UUID was not captured\",\"uuid\":" + quote(uuid.toString()) + "}");
            return;
        }
        if (!helper.stopObserved()) {
            results.put(id, "{\"status\":\"unavailable\",\"reason\":\"no owning-region stop observation was recorded\",\"uuid\":" + quote(uuid.toString()) + "}");
            return;
        }

        getServer().getRegionScheduler().run(this, helper.world(), helper.chunkX(), helper.chunkZ(), ignored -> {
            if (!getServer().isOwnedByCurrentRegion(helper.world(), helper.chunkX(), helper.chunkZ())) {
                results.put(id, "{\"status\":\"unavailable\",\"reason\":\"probe does not own helper lookup region\",\"uuid\":" + quote(uuid.toString()) + "}");
                return;
            }
            if (!helper.world().isChunkLoaded(helper.chunkX(), helper.chunkZ())) {
                results.put(id, "{\"status\":\"unavailable\",\"reason\":\"helper chunk is unloaded\",\"uuid\":" + quote(uuid.toString()) + "}");
                return;
            }

            String removalCause = helperRemovalCauses.get(uuid);
            if ("UNLOAD".equals(removalCause)) {
                results.put(id, "{\"status\":\"unavailable\",\"reason\":\"helper entity left the world during chunk unload\",\"uuid\":" + quote(uuid.toString()) + "}");
                return;
            }

            Entity entity = helper.world().getEntity(uuid);
            if (entity == null) {
                if (removalCause == null) {
                    results.put(id, "{\"status\":\"unavailable\",\"reason\":\"UUID is absent from the loaded chunk without a confirmed removal event\",\"uuid\":" + quote(uuid.toString()) + "}");
                    return;
                }
                results.put(id, "{\"status\":\"removed\",\"evidence\":\"UUID absent from loaded helper chunk after EntityRemoveEvent\",\"removalCause\":" + quote(removalCause)
                        + ",\"uuid\":" + quote(uuid.toString()) + "}");
                helperLocations.remove(uuid);
                helperRemovalCauses.remove(uuid);
                return;
            }
            if (!getServer().isOwnedByCurrentRegion(entity)) {
                results.put(id, "{\"status\":\"unavailable\",\"reason\":\"helper entity is owned by another region\",\"uuid\":" + quote(uuid.toString()) + "}");
                return;
            }
            results.put(id, "{\"status\":\"present\",\"uuid\":" + quote(uuid.toString())
                    + ",\"removalCause\":" + nullableQuote(removalCause)
                    + ",\"valid\":" + entity.isValid() + ",\"dead\":" + entity.isDead() + "}");
        });
    }

    private void armSitOverlap(String id, String firstPlayer, String secondPlayer) {
        if (key(firstPlayer).equals(key(secondPlayer))) {
            throw new IllegalArgumentException("sit overlap requires two distinct players");
        }
        SitOverlap overlap = new SitOverlap(id, firstPlayer, secondPlayer);
        if (!sitOverlap.compareAndSet(null, overlap)) {
            throw new IllegalStateException("a sit overlap observation is already armed");
        }
    }

    private void rememberHelperLocation(UUID uuid, Location location) {
        helperLocations.put(uuid, new HelperLocation(location.getWorld(), location.getBlockX() >> 4,
                location.getBlockZ() >> 4, false));
    }

    private void markHelperStopped(UUID uuid) {
        helperLocations.computeIfPresent(uuid, (ignored, prior) ->
                new HelperLocation(prior.world(), prior.chunkX(), prior.chunkZ(), true));
    }

    private HelperCapture capturePlayerSitHelpers(Entity root) {
        List<UUID> helperIds = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        AtomicReference<String> unavailableReason = new AtomicReference<>();
        collectPlayerSitHelpers(root, seen, 0, helperIds, unavailableReason);
        return new HelperCapture(List.copyOf(helperIds), unavailableReason.get());
    }

    private void collectPlayerSitHelpers(
            Entity entity,
            Set<UUID> seen,
            int depth,
            List<UUID> helperIds,
            AtomicReference<String> unavailableReason) {
        if (!getServer().isOwnedByCurrentRegion(entity)) {
            unavailableReason.compareAndSet(null, "passenger tree includes an entity owned by another region");
            return;
        }
        if (depth > 16) {
            unavailableReason.compareAndSet(null, "passenger tree exceeded the probe depth limit");
            return;
        }
        UUID uuid = entity.getUniqueId();
        if (!seen.add(uuid)) return;
        if (entity.getScoreboardTags().contains(PlayerSitService.PLAYERSIT_ENTITY_TAG)) {
            rememberHelperLocation(uuid, entity.getLocation());
            helperIds.add(uuid);
        }
        for (Entity passenger : entity.getPassengers()) {
            collectPlayerSitHelpers(passenger, seen, depth + 1, helperIds, unavailableReason);
        }
    }

    private void requestRegions(String id, Player first, String firstName, Player second, String secondName) {
        if (first == second) {
            throw new IllegalArgumentException("two distinct player sessions are required");
        }

        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicReferenceArray<RegionObservation> observations = new AtomicReferenceArray<>(2);
        AtomicIntegerArray completed = new AtomicIntegerArray(2);
        AtomicInteger remaining = new AtomicInteger(2);
        scheduleRegionObservation(id, first, firstName, 0, barrier, observations, completed, remaining);
        scheduleRegionObservation(id, second, secondName, 1, barrier, observations, completed, remaining);
    }

    private void scheduleRegionObservation(
            String id,
            Player player,
            String playerName,
            int index,
            CyclicBarrier barrier,
            AtomicReferenceArray<RegionObservation> observations,
            AtomicIntegerArray completed,
            AtomicInteger remaining) {
        EntityScheduler scheduler = player.getScheduler();
        ScheduledTask scheduled = scheduler.run(this, ignored -> {
            boolean owned = getServer().isOwnedByCurrentRegion(player);
            int chunkX = 0;
            int chunkZ = 0;
            int pingMs = -1;
            if (owned) {
                Location location = player.getLocation();
                chunkX = location.getBlockX() >> 4;
                chunkZ = location.getBlockZ() >> 4;
                pingMs = player.getPing();
            }
            boolean barrierPassed = false;
            try {
                barrier.await(REGION_BARRIER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                barrierPassed = true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (BrokenBarrierException | TimeoutException ignoredBarrier) {
                // A failed barrier is recorded as a failed assertion in the result.
            }
            finishRegionObservation(id, index, new RegionObservation(
                    playerName,
                    Thread.currentThread().getName(),
                    Thread.currentThread().getId(),
                    owned,
                    barrierPassed,
                    chunkX,
                    chunkZ,
                    pingMs,
                    false), observations, completed, remaining);
        }, () -> finishRegionObservation(id, index, RegionObservation.retired(playerName), observations, completed, remaining));

        if (scheduled == null) {
            finishRegionObservation(id, index, RegionObservation.retired(playerName), observations, completed, remaining);
        }
    }

    private void finishRegionObservation(
            String id,
            int index,
            RegionObservation observation,
            AtomicReferenceArray<RegionObservation> observations,
            AtomicIntegerArray completed,
            AtomicInteger remaining) {
        if (!completed.compareAndSet(index, 0, 1)) {
            return;
        }
        observations.set(index, observation);
        if (remaining.decrementAndGet() == 0) {
            results.put(id, regionResultJson(observations.get(0), observations.get(1)));
        }
    }

    private void runOnEntity(Player player, String id, ResultSupplier supplier, String action) {
        TaskService.ScheduleResult scheduled = taskService().runForEntity(player, () -> {
            try {
                if (!getServer().isOwnedByCurrentRegion(player)) {
                    results.put(id, "{\"status\":\"failed\",\"reason\":\"entity scheduler did not own player\"}");
                    return;
                }
                results.put(id, supplier.get());
            } catch (Throwable throwable) {
                results.put(id, failureJson(action, throwable));
            }
        }, () -> results.put(id, "{\"status\":\"failed\",\"reason\":\"entity retired\"}"));
        if (scheduled != TaskService.ScheduleResult.ACCEPTED) {
            results.put(id, "{\"status\":\"failed\",\"reason\":\"entity retired before scheduling\"}");
        }
    }

    private Player requirePlayer(String name) {
        Player player = sessions.get(key(name));
        if (player == null) {
            throw new IllegalArgumentException("player is not in a tracked session: " + name);
        }
        return player;
    }

    private String statusJson() {
        Plugin gsit = getServer().getPluginManager().getPlugin("GSit");
        return "{\"status\":\"ready\",\"server\":" + quote(getServer().getName())
                + ",\"gsitEnabled\":" + (gsit != null && gsit.isEnabled())
                + ",\"players\":" + sessions.size() + "}";
    }

    private String sessionsJson() {
        List<String> names = new ArrayList<>();
        names.addAll(sessionNames.values());
        names.sort(String.CASE_INSENSITIVE_ORDER);
        StringBuilder json = new StringBuilder("{\"status\":\"complete\",\"players\":[");
        for (int index = 0; index < names.size(); index++) {
            if (index > 0) json.append(',');
            json.append(quote(names.get(index)));
        }
        return json.append("]}").toString();
    }

    private String eventsJson() {
        List<EventRecord> ordered = events.stream()
                .sorted(Comparator.comparingLong(EventRecord::atNanos))
                .toList();
        StringBuilder json = new StringBuilder("{\"status\":\"complete\",\"events\":[");
        for (int index = 0; index < ordered.size(); index++) {
            if (index > 0) json.append(',');
            EventRecord event = ordered.get(index);
            json.append("{\"type\":").append(quote(event.type()))
                    .append(",\"subject\":").append(quote(event.subject()))
                    .append(",\"related\":").append(nullableQuote(event.related()))
                    .append(",\"reason\":").append(nullableQuote(event.reason()))
                    .append(",\"atNanos\":").append(event.atNanos())
                    .append(",\"thread\":").append(quote(event.thread()))
                    .append(",\"threadId\":").append(event.threadId()).append('}');
        }
        return json.append("]}").toString();
    }

    private String stateJson(Player player) {
        Location location = player.getLocation();
        Entity vehicle = player.getVehicle();
        boolean vehicleOwned = vehicle != null && getServer().isOwnedByCurrentRegion(vehicle);
        Seat seat = GSitAPI.getSeatByEntity(player);
        Map<UUID, Seat> allSeats = GSitAPI.getAllSeats();
        boolean seatIndexConsistent = seat == null
                ? !allSeats.containsKey(player.getUniqueId())
                : allSeats.get(player.getUniqueId()) == seat
                        && GSitAPI.getSeatsByBlock(seat.getBlock()).contains(seat);
        Entity seatHelper = seat == null ? null : seat.getSeatEntity();
        boolean seatHelperOwned = seatHelper != null && getServer().isOwnedByCurrentRegion(seatHelper);
        boolean seatVehicleLinked = seatHelperOwned && vehicleOwned && vehicle == seatHelper
                && vehicle.getPassengers().contains(player);
        boolean tracked = GSitMain.getInstance().getPlayerSitService().isPlayerInPlayerSitStack(player);
        Entity root = vehicleOwned ? vehicle : player;
        return "{\"status\":\"complete\",\"player\":" + quote(player.getName())
                + ",\"uuid\":" + quote(player.getUniqueId().toString())
                + ",\"online\":" + player.isOnline()
                + ",\"vehicle\":" + (vehicleOwned ? quote(vehicle.getUniqueId().toString()) : "null")
                + ",\"vehicleObservation\":" + quote(vehicle == null ? "none" : vehicleOwned ? "owned" : "unavailable-cross-region")
                + ",\"vehiclePassengerCheck\":" + (vehicleOwned ? Boolean.toString(vehicle.getPassengers().contains(player)) : "null")
                + ",\"seatTracked\":" + (seat != null)
                + ",\"seatIndexConsistent\":" + seatIndexConsistent
                + ",\"seatHelper\":" + (seatHelperOwned ? quote(seatHelper.getUniqueId().toString()) : "null")
                + ",\"seatVehicleLinked\":" + seatVehicleLinked
                + ",\"playerSitTracked\":" + tracked
                + ",\"onGround\":" + player.isOnGround()
                + ",\"gliding\":" + player.isGliding()
                + ",\"ownedByCurrentRegion\":" + getServer().isOwnedByCurrentRegion(player)
                + ",\"pingMs\":" + player.getPing()
                + ",\"thread\":" + quote(Thread.currentThread().getName())
                + ",\"threadId\":" + Thread.currentThread().getId()
                + ",\"location\":{\"world\":" + quote(location.getWorld().getName())
                + ",\"x\":" + location.getX() + ",\"y\":" + location.getY()
                + ",\"z\":" + location.getZ()
                + ",\"chunkX\":" + (location.getBlockX() >> 4)
                + ",\"chunkZ\":" + (location.getBlockZ() >> 4) + "}"
                + ",\"passengerTree\":" + entityTreeJson(root, new HashSet<>(), 0) + "}";
    }

    private String entityTreeJson(Entity entity, Set<UUID> seen, int depth) {
        if (!getServer().isOwnedByCurrentRegion(entity)) {
            return "{\"observation\":\"unavailable-cross-region\",\"passengers\":[]}";
        }
        UUID uuid = entity.getUniqueId();
        if (depth > 16 || !seen.add(uuid)) {
            return "{\"cycleOrDepthLimit\":true}";
        }
        List<String> passengerJson = new ArrayList<>();
        for (Entity passenger : entity.getPassengers()) {
            passengerJson.add(entityTreeJson(passenger, seen, depth + 1));
        }
        List<String> tags = entity.getScoreboardTags().stream().sorted().map(FoliaProbePlugin::quote).toList();
        return "{\"uuid\":" + quote(uuid.toString())
                + ",\"type\":" + quote(entity.getType().name())
                + ",\"name\":" + nullableQuote(entity.getCustomName())
                + ",\"tags\":[" + String.join(",", tags) + "]"
                + ",\"passengers\":[" + String.join(",", passengerJson) + "]}";
    }

    private Boolean containsPassenger(Entity root, UUID wanted, Set<UUID> seen, int depth) {
        if (!getServer().isOwnedByCurrentRegion(root)) return null;
        UUID uuid = root.getUniqueId();
        if (depth > 16 || !seen.add(uuid)) return false;
        if (uuid.equals(wanted)) return true;
        boolean unavailable = false;
        for (Entity passenger : root.getPassengers()) {
            Boolean found = containsPassenger(passenger, wanted, seen, depth + 1);
            if (Boolean.TRUE.equals(found)) return true;
            unavailable |= found == null;
        }
        return unavailable ? null : false;
    }

    private static String nullableBoolean(Boolean value) {
        return value == null ? "null" : value.toString();
    }

    private String regionResultJson(RegionObservation first, RegionObservation second) {
        int chunkDistance = first == null || second == null ? 0
                : Math.max(Math.abs(first.chunkX() - second.chunkX()), Math.abs(first.chunkZ() - second.chunkZ()));
        boolean ok = first != null && second != null
                && first.owned() && second.owned()
                && first.barrierPassed() && second.barrierPassed()
                && first.threadId() != second.threadId()
                && chunkDistance >= 128;
        return "{\"status\":\"complete\",\"ok\":" + ok
                + ",\"chunkDistance\":" + chunkDistance
                + ",\"first\":" + first.json()
                + ",\"second\":" + second.json() + "}";
    }

    private static String acceptedJson(String id) {
        return "{\"status\":\"scheduled\",\"id\":" + quote(id) + "}";
    }

    private static String pendingJson(String id) {
        return "{\"status\":\"pending\",\"id\":" + quote(id) + "}";
    }

    private static String failureJson(String action, Throwable throwable) {
        String message = throwable.getMessage() == null ? throwable.getClass().getName() : throwable.getMessage();
        return "{\"status\":\"failed\",\"action\":" + quote(action)
                + ",\"exception\":" + quote(throwable.getClass().getName())
                + ",\"message\":" + quote(message) + "}";
    }

    private void record(String type, String subject, String related, String reason) {
        Thread thread = Thread.currentThread();
        events.add(new EventRecord(type, subject, related, reason, System.nanoTime(), thread.getName(), thread.getId()));
    }

    private void recordPlayerEvent(String type, Player player, String related, String reason) {
        if (!getServer().isOwnedByCurrentRegion(player)) {
            record(type, "<unobserved>", null, "player is not owned by event region");
            return;
        }
        record(type, player.getName(), related, reason);
    }

    private void remember(Player player) {
        sessions.put(key(player.getName()), player);
        sessionNames.put(key(player.getName()), player.getName());
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private static void requireArgs(String[] args, int count) {
        if (args.length != count) throw new IllegalArgumentException("wrong argument count");
    }

    private static String nullableQuote(String value) {
        return value == null ? "null" : quote(value);
    }

    private static String quote(String value) {
        if (value == null) return "null";
        StringBuilder escaped = new StringBuilder(value.length() + 2).append('"');
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    @FunctionalInterface
    private interface ResultSupplier {
        String get() throws Exception;
    }

    private record EventRecord(String type, String subject, String related, String reason, long atNanos, String thread, long threadId) { }

    private static final class SeatCreationAttempt {
        private final String mode;
        private int preEventCount;
        private int sitEventCount;
        private boolean owner;
        private boolean reentryAttempted;
        private boolean reentrantCreateReturnedNull;
        private boolean cancelled;
        private UUID sitHelperId;

        private SeatCreationAttempt(String mode) {
            this.mode = mode;
        }
    }

    private record SeatHelperObservation(int count, boolean allEntitiesOwned) { }

    private static final class SeatReplacementAttempt {
        private final String id;
        private final Seat oldSeat;
        private final UUID oldHelperId;
        private volatile boolean preObserved;
        private volatile boolean preOwner;
        private volatile boolean preCreateReturnedNull;
        private volatile boolean preOldEntityIndex;
        private volatile boolean preOldBlockIndex;
        private volatile boolean preVehiclePreserved;
        private volatile long preThreadId = -1;
        private volatile boolean postObserved;
        private volatile boolean postOwner;
        private volatile boolean oldIndexesRemovedBeforeReplacement;
        private volatile boolean replacementCreated;
        private volatile boolean replacementEntityIndex;
        private volatile boolean replacementBlockIndex;
        private volatile boolean replacementVehicleLinked;
        private volatile long postThreadId = -1;
        private volatile Seat replacement;
        private volatile UUID replacementHelperId;

        private SeatReplacementAttempt(String id, Seat oldSeat, UUID oldHelperId) {
            this.id = id;
            this.oldSeat = oldSeat;
            this.oldHelperId = oldHelperId;
        }
    }

    private final class SchedulerContractRun {
        private final String id;
        private final int expectedChecks;
        private final ConcurrentMap<String, Boolean> checks = new ConcurrentHashMap<>();
        private final AtomicInteger completedChecks = new AtomicInteger();
        private final AtomicReference<Entity> retiredEntity = new AtomicReference<>();
        private final AtomicReference<UUID> retiredRepeatingTaskId = new AtomicReference<>();
        private final AtomicInteger oneShotRuns = new AtomicInteger();
        private final AtomicInteger oneShotRetirements = new AtomicInteger();
        private final AtomicInteger retiredRepeatingRuns = new AtomicInteger();
        private final AtomicInteger repeatingRetirements = new AtomicInteger();
        private volatile boolean retirementSchedulesAccepted;

        private SchedulerContractRun(String id) {
            this(id, 7);
        }

        private SchedulerContractRun(String id, int expectedChecks) {
            this.id = id;
            this.expectedChecks = expectedChecks;
        }

        private void check(String name, boolean passed) {
            if (checks.putIfAbsent(name, passed) != null) return;
            if (completedChecks.incrementAndGet() != expectedChecks) return;

            List<String> names = new ArrayList<>(checks.keySet());
            names.sort(String::compareTo);
            boolean ok = checks.values().stream().allMatch(Boolean.TRUE::equals);
            StringBuilder result = new StringBuilder("{\"status\":\"complete\",\"ok\":")
                    .append(ok).append(",\"checks\":{");
            for (int index = 0; index < names.size(); index++) {
                if (index > 0) result.append(',');
                String check = names.get(index);
                result.append(quote(check)).append(':').append(checks.get(check));
            }
            results.put(id, result.append("}}").toString());
        }
    }

    private record HelperLocation(World world, int chunkX, int chunkZ, boolean stopObserved) { }

    private record HelperCapture(List<UUID> helperIds, String unavailableReason) { }

    private record PlayerSitHelperGroup(Set<UUID> participants, List<UUID> helperIds) { }

    private final class SitOverlap {
        private final String id;
        private final String first;
        private final String second;
        private final CyclicBarrier creationEntryBarrier = new CyclicBarrier(2);
        private final CyclicBarrier postEventBarrier = new CyclicBarrier(2);
        private final AtomicReferenceArray<OperationEntry> entries = new AtomicReferenceArray<>(2);
        private final AtomicReferenceArray<SitObservation> observations = new AtomicReferenceArray<>(2);
        private final AtomicInteger remaining = new AtomicInteger(2);
        private final AtomicBoolean resultWritten = new AtomicBoolean();

        private SitOverlap(String id, String first, String second) {
            this.id = id;
            this.first = key(first);
            this.second = key(second);
        }

        private int indexFor(String player) {
            String playerKey = key(player);
            return playerKey.equals(first) ? 0 : playerKey.equals(second) ? 1 : -1;
        }

        private void arriveBefore(String player, String thread, long threadId) {
            int index = indexFor(player);
            if (index < 0 || entries.get(index) != null || resultWritten.get()) return;

            long enteredAt = System.nanoTime();
            boolean barrierPassed = await(creationEntryBarrier);
            long releasedAt = System.nanoTime();
            OperationEntry entry = new OperationEntry(player, thread, threadId, enteredAt, releasedAt, barrierPassed);
            if (!entries.compareAndSet(index, null, entry)) return;
            publishProgress();
            if (!barrierPassed) unavailable("real sit creation paths did not reach PreEntitySitEvent together within the bounded proof");
        }

        private boolean await(CyclicBarrier barrier) {
            try {
                barrier.await(REGION_BARRIER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
                return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (BrokenBarrierException | TimeoutException ignoredBarrier) {
                // This bounded wait is armed only around the two real test commands.
            }
            return false;
        }

        private void unavailable(String reason) {
            if (resultWritten.compareAndSet(false, true)) {
                results.put(id, "{\"status\":\"blocked\",\"reason\":" + quote(reason)
                        + ",\"firstEntry\":" + entryJson(0)
                        + ",\"secondEntry\":" + entryJson(1)
                        + ",\"first\":" + observationJson(0)
                        + ",\"second\":" + observationJson(1) + "}");
            }
            sitOverlap.compareAndSet(this, null);
        }

        private String entryJson(int index) {
            OperationEntry entry = entries.get(index);
            return entry == null ? "null" : entry.json();
        }

        private String observationJson(int index) {
            SitObservation observation = observations.get(index);
            return observation == null ? "null" : observation.json();
        }

        private void publishProgress() {
            String progress = "{\"status\":\"pending\",\"firstEntry\":" + entryJson(0)
                    + ",\"secondEntry\":" + entryJson(1)
                    + ",\"first\":" + observationJson(0)
                    + ",\"second\":" + observationJson(1) + "}";
            results.compute(id, (ignored, prior) -> resultWritten.get() ? prior : progress);
        }

        private void arrive(String player, boolean owned, String thread, long threadId, String helperId) {
            int index = indexFor(player);
            if (index < 0 || observations.get(index) != null || resultWritten.get()) return;

            long enteredAt = System.nanoTime();
            boolean barrierPassed = await(postEventBarrier);
            long exitedAt = System.nanoTime();
            SitObservation observation = new SitObservation(player, thread, threadId, owned, helperId, enteredAt, exitedAt, barrierPassed);
            if (!observations.compareAndSet(index, null, observation)) return;

            if (!barrierPassed) {
                unavailable("both GSit post-event callbacks did not overlap within the bounded proof");
                return;
            }

            if (remaining.decrementAndGet() == 0 && resultWritten.compareAndSet(false, true)) {
                OperationEntry firstEntry = entries.get(0);
                OperationEntry secondEntry = entries.get(1);
                SitObservation firstObservation = observations.get(0);
                SitObservation secondObservation = observations.get(1);
                if (firstEntry == null || secondEntry == null || !firstEntry.barrierPassed() || !secondEntry.barrierPassed()) {
                    results.put(id, "{\"status\":\"blocked\",\"reason\":\"pre-creation ownership or bounded entry proof was incomplete\"}");
                    sitOverlap.compareAndSet(this, null);
                    return;
                }
                long entryOverlapNanos = Math.min(firstEntry.releasedAt(), secondEntry.releasedAt())
                        - Math.max(firstEntry.enteredAt(), secondEntry.enteredAt());
                long postEventOverlapNanos = Math.min(firstObservation.exitedAt(), secondObservation.exitedAt())
                        - Math.max(firstObservation.enteredAt(), secondObservation.enteredAt());
                long operationLifetimeOverlapNanos = Math.min(firstObservation.exitedAt(), secondObservation.exitedAt())
                        - Math.max(firstEntry.enteredAt(), secondEntry.enteredAt());
                boolean ok = entryOverlapNanos > 0 && operationLifetimeOverlapNanos > 0 && postEventOverlapNanos > 0
                        && firstEntry.threadId() != secondEntry.threadId()
                        && firstObservation.owned() && secondObservation.owned()
                        && firstObservation.threadId() != secondObservation.threadId();
                results.put(id, "{\"status\":\"complete\",\"ok\":" + ok
                        + ",\"preCreationEntryOverlapNanos\":" + entryOverlapNanos
                        + ",\"creationPathLifetimeOverlapNanos\":" + operationLifetimeOverlapNanos
                        + ",\"postEventCallbackOverlapNanos\":" + postEventOverlapNanos
                        + ",\"criticalWritesObserved\":false"
                        + ",\"firstEntry\":" + firstEntry.json()
                        + ",\"secondEntry\":" + secondEntry.json()
                        + ",\"first\":" + firstObservation.json()
                        + ",\"second\":" + secondObservation.json() + "}");
                sitOverlap.compareAndSet(this, null);
            } else {
                publishProgress();
            }
        }
    }

    private record OperationEntry(String player, String thread, long threadId, long enteredAt, long releasedAt,
                                  boolean barrierPassed) {
        String json() {
            return "{\"player\":" + quote(player)
                    + ",\"thread\":" + quote(thread)
                    + ",\"threadId\":" + threadId
                    + ",\"enteredAtNanos\":" + enteredAt
                    + ",\"releasedAtNanos\":" + releasedAt
                    + ",\"barrierPassed\":" + barrierPassed + "}";
        }
    }

    private record SitObservation(String player, String thread, long threadId, boolean owned, String helperId,
                                  long enteredAt, long exitedAt, boolean barrierPassed) {
        String json() {
            return "{\"player\":" + quote(player)
                    + ",\"thread\":" + quote(thread)
                    + ",\"threadId\":" + threadId
                    + ",\"ownedByCurrentRegion\":" + owned
                    + ",\"helperUuid\":" + nullableQuote(helperId)
                    + ",\"enteredAtNanos\":" + enteredAt
                    + ",\"exitedAtNanos\":" + exitedAt
                    + ",\"barrierPassed\":" + barrierPassed + "}";
        }
    }

    private record RegionObservation(
            String player,
            String thread,
            long threadId,
            boolean owned,
            boolean barrierPassed,
            int chunkX,
            int chunkZ,
            int pingMs,
            boolean retired) {

        static RegionObservation retired(String player) {
            return new RegionObservation(player, "", -1, false, false, 0, 0, -1, true);
        }

        String json() {
            return "{\"player\":" + quote(player)
                    + ",\"thread\":" + quote(thread)
                    + ",\"threadId\":" + threadId
                    + ",\"ownedByCurrentRegion\":" + owned
                    + ",\"barrierPassed\":" + barrierPassed
                    + ",\"chunkX\":" + chunkX
                    + ",\"chunkZ\":" + chunkZ
                    + ",\"pingMs\":" + pingMs
                    + ",\"retired\":" + retired + "}";
        }
    }
}
