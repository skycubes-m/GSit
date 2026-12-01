package dev.geco.gsit.integration;

import dev.geco.gsit.GSitMain;
import dev.geco.gsit.api.event.EntitySitEvent;
import dev.geco.gsit.api.event.EntityStopSitEvent;
import dev.geco.gsit.api.event.GSitLoadedEvent;
import dev.geco.gsit.api.event.GSitReloadEvent;
import dev.geco.gsit.api.event.PlayerCrawlEvent;
import dev.geco.gsit.api.event.PlayerPlayerSitEvent;
import dev.geco.gsit.api.event.PlayerPoseEvent;
import dev.geco.gsit.api.event.PlayerStopCrawlEvent;
import dev.geco.gsit.api.event.PlayerStopPlayerSitEvent;
import dev.geco.gsit.api.event.PlayerStopPoseEvent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDismountEvent;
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
    private final ConcurrentLinkedQueue<EventRecord> events = new ConcurrentLinkedQueue<>();
    private final ConcurrentMap<String, String> results = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("gsit-probe"), "gsit-probe command is missing").setExecutor(this);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        remember(event.getPlayer());
        record("join", event.getPlayer().getName(), null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        record("quit", player.getName(), null, null);
        String playerKey = key(player.getName());
        if (sessions.remove(playerKey, player)) {
            sessionNames.remove(playerKey, player.getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent event) {
        record("teleport", event.getPlayer().getName(), null, event.getCause().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        record("death", event.getEntity().getName(), null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDismount(EntityDismountEvent event) {
        if (event.getEntity() instanceof Player player) {
            record("dismount", player.getName(), event.getDismounted().getType().name(), null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSit(EntitySitEvent event) {
        if (event.getEntity() instanceof Player player) {
            record("sit_start", player.getName(), event.getSeat().getSeatEntity().getUniqueId().toString(), null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopSit(EntityStopSitEvent event) {
        if (event.getEntity() instanceof Player player) {
            record("sit_stop", player.getName(), event.getSeat().getSeatEntity().getUniqueId().toString(), event.getReason().name());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCrawl(PlayerCrawlEvent event) {
        record("crawl_start", event.getPlayer().getName(), null, null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopCrawl(PlayerStopCrawlEvent event) {
        record("crawl_stop", event.getPlayer().getName(), null, event.getReason().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPose(PlayerPoseEvent event) {
        record("pose_start", event.getPlayer().getName(), null, event.getPose().getPoseType().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopPose(PlayerStopPoseEvent event) {
        record("pose_stop", event.getPlayer().getName(), null, event.getReason().name());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerSit(PlayerPlayerSitEvent event) {
        record("player_sit_start", event.getPlayer().getName(), event.getTarget().getName(), null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onStopPlayerSit(PlayerStopPlayerSitEvent event) {
        record("player_sit_stop", event.getPlayer().getName(), null, event.getReason().name());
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
                    sender.sendMessage("{\"status\":\"reset\"}");
                }
                case "sessions" -> sender.sendMessage(sessionsJson());
                case "events" -> sender.sendMessage(eventsJson());
                case "state" -> {
                    requireArgs(args, 3);
                    requestState(args[1], requirePlayer(args[2]));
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

    private void requestPairState(String id, Player top, Player bottom) {
        runOnEntity(top, id, () -> {
            if (!getServer().isOwnedByCurrentRegion(bottom)) {
                return "{\"status\":\"failed\",\"reason\":\"players are not owned by the same region\"}";
            }

            var service = GSitMain.getInstance().getPlayerSitService();
            boolean topTracked = service.isPlayerInPlayerSitStack(top);
            boolean bottomTracked = service.isPlayerInPlayerSitStack(bottom);
            boolean chainContainsTop = containsPassenger(bottom, top.getUniqueId(), new HashSet<>(), 0);
            Entity topVehicle = top.getVehicle();
            Location topLocation = top.getLocation();
            return "{\"status\":\"complete\",\"top\":" + quote(top.getName())
                    + ",\"bottom\":" + quote(bottom.getName())
                    + ",\"topTracked\":" + topTracked
                    + ",\"bottomTracked\":" + bottomTracked
                    + ",\"topHasVehicle\":" + (topVehicle != null)
                    + ",\"bottomTreeContainsTop\":" + chainContainsTop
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
            boolean left = vehicle != null && player.leaveVehicle();
            return "{\"status\":\"complete\",\"player\":" + quote(player.getName())
                    + ",\"hadVehicle\":" + (vehicle != null)
                    + ",\"leftVehicle\":" + left + "}";
        }, "dismount");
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
                    pingMs), observations, completed, remaining);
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
        EntityScheduler scheduler = player.getScheduler();
        ScheduledTask scheduled = scheduler.run(this, ignored -> {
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
        if (scheduled == null) {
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
        boolean tracked = GSitMain.getInstance().getPlayerSitService().isPlayerInPlayerSitStack(player);
        Entity root = vehicle == null ? player : vehicle;
        return "{\"status\":\"complete\",\"player\":" + quote(player.getName())
                + ",\"uuid\":" + quote(player.getUniqueId().toString())
                + ",\"online\":" + player.isOnline()
                + ",\"vehicle\":" + (vehicle == null ? "null" : quote(vehicle.getUniqueId().toString()))
                + ",\"vehiclePassengerCheck\":" + (vehicle != null && vehicle.getPassengers().contains(player))
                + ",\"playerSitTracked\":" + tracked
                + ",\"onGround\":" + player.isOnGround()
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
        if (depth > 16 || !seen.add(entity.getUniqueId())) {
            return "{\"cycleOrDepthLimit\":true}";
        }
        List<String> passengerJson = new ArrayList<>();
        for (Entity passenger : entity.getPassengers()) {
            passengerJson.add(entityTreeJson(passenger, seen, depth + 1));
        }
        List<String> tags = entity.getScoreboardTags().stream().sorted().map(FoliaProbePlugin::quote).toList();
        return "{\"uuid\":" + quote(entity.getUniqueId().toString())
                + ",\"type\":" + quote(entity.getType().name())
                + ",\"name\":" + nullableQuote(entity.getCustomName())
                + ",\"tags\":[" + String.join(",", tags) + "]"
                + ",\"passengers\":[" + String.join(",", passengerJson) + "]}";
    }

    private boolean containsPassenger(Entity root, UUID wanted, Set<UUID> seen, int depth) {
        if (depth > 16 || !seen.add(root.getUniqueId())) return false;
        if (root.getUniqueId().equals(wanted)) return true;
        for (Entity passenger : root.getPassengers()) {
            if (containsPassenger(passenger, wanted, seen, depth + 1)) return true;
        }
        return false;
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
