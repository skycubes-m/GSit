package dev.geco.gsit.service;

import dev.geco.gsit.GSitMain;
import dev.geco.gsit.api.event.EntitySitEvent;
import dev.geco.gsit.api.event.EntityStopSitEvent;
import dev.geco.gsit.api.event.PreEntitySitEvent;
import dev.geco.gsit.api.event.PreEntityStopSitEvent;
import dev.geco.gsit.model.Seat;
import dev.geco.gsit.model.StopReason;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Stairs;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerMoveEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

public class SitService {

    public static final double STAIR_XZ_OFFSET = 0.123d;
    public static final double STAIR_Y_OFFSET = 0.5d;
    public static final double DIRECTIONAL_XZ_OFFSET = 0.2d;
    public static final String SIT_TAG = GSitMain.NAME + "_sit";

    private final GSitMain gSitMain;
    private final double baseOffset;
    private final Object seatStateLock = new Object();
    private final HashMap<UUID, Seat> seats = new HashMap<>();
    private final HashMap<Block, Set<Seat>> blockSeats = new HashMap<>();
    private final Map<UUID, Object> entitiesBeingCreated = new HashMap<>();
    private final Map<UUID, Object> entitiesBeingRemoved = new HashMap<>();
    private int sitCount = 0;
    private long sitTime = 0;

    public SitService(GSitMain gSitMain) {
        this.gSitMain = gSitMain;
        baseOffset = gSitMain.getVersionManager().isNewerOrVersion(1, 20, 2) ? -0.025d : 0.1975d;
    }

    public double getBaseOffset() { return baseOffset; }

    /** Returns a detached snapshot while preserving the public HashMap return type. */
    public HashMap<UUID, Seat> getAllSeats() {
        synchronized(seatStateLock) { return new HashMap<>(seats); }
    }

    public boolean isEntitySitting(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        synchronized(seatStateLock) { return seats.containsKey(entityId); }
    }

    public Seat getSeatByEntity(LivingEntity entity) {
        UUID entityId = entity.getUniqueId();
        synchronized(seatStateLock) { return seats.get(entityId); }
    }

    public void removeAllSeats() {
        ArrayList<Seat> seatSnapshot;
        synchronized(seatStateLock) { seatSnapshot = new ArrayList<>(seats.values()); }
        for(Seat seat : seatSnapshot) removeSeat(seat, StopReason.PLUGIN);
    }

    public boolean isBlockWithSeat(Block block) {
        synchronized(seatStateLock) { return blockSeats.containsKey(block); }
    }

    public Set<Seat> getSeatsByBlock(Block block) {
        synchronized(seatStateLock) {
            Set<Seat> blockSeatList = blockSeats.get(block);
            return blockSeatList == null ? Collections.emptySet() : new HashSet<>(blockSeatList);
        }
    }

    public boolean kickSeatEntitiesFromBlock(Block block, LivingEntity entity) {
        if(!isBlockWithSeat(block)) return true;
        if(!gSitMain.getPermissionService().hasPermission(entity, "Kick.Sit", "Kick.*")) return false;
        for(Seat seat : getSeatsByBlock(block)) if(!removeSeat(seat, StopReason.KICKED)) return false;
        return true;
    }

    public boolean isValidSitBlockData(BlockData blockData) {
        if(gSitMain.getConfigService().S_SITMATERIALS.containsKey(blockData.getMaterial())) return true;
        for(BlockData sitBlockData : gSitMain.getConfigService().S_SITBLOCKDATA.keySet()) if(sitBlockData.matches(blockData)) return true;
        return false;
    }

    public double getSitBlockDataHeightOffset(BlockData blockData) {
        for(Map.Entry<BlockData, Double> sitBlockData : gSitMain.getConfigService().S_SITBLOCKDATA.entrySet()) if(sitBlockData.getKey().matches(blockData)) return sitBlockData.getValue();
        return gSitMain.getConfigService().S_SITMATERIALS.getOrDefault(blockData.getMaterial(), 0d);
    }

    public boolean isBlacklistedSitBlockData(BlockData blockData) {
        for(BlockData sitBlockData : gSitMain.getConfigService().BLOCKDATABLACKLIST) if(sitBlockData.matches(blockData)) return true;
        return gSitMain.getConfigService().MATERIALBLACKLIST.contains(blockData.getMaterial());
    }

    public Seat createSeat(Block block, LivingEntity entity) { return createSeat(block, entity, true, 0d, 0d, 0d, entity.getLocation().getYaw(), gSitMain.getConfigService().CENTER_BLOCK); }

    public Seat createSeat(Block block, LivingEntity entity, boolean canRotate, double xOffset, double yOffset, double zOffset, float seatRotation, boolean sitInBlockCenter) {
        UUID entityId = entity.getUniqueId();
        Object creationReservation = new Object();
        synchronized(seatStateLock) {
            if(seats.containsKey(entityId) || entitiesBeingCreated.containsKey(entityId) || entitiesBeingRemoved.containsKey(entityId)) return null;
            entitiesBeingCreated.put(entityId, creationReservation);
        }

        try {
            Location returnLocation = entity.getLocation();
            Location seatLocation = getSeatLocation(block, returnLocation, xOffset, yOffset, zOffset, sitInBlockCenter);
            if(!gSitMain.getEntityUtil().isSitLocationValid(seatLocation)) return null;

            PreEntitySitEvent preEntitySitEvent = new PreEntitySitEvent(entity, block);
            Bukkit.getPluginManager().callEvent(preEntitySitEvent);
            if(preEntitySitEvent.isCancelled()) return null;

            seatLocation.setYaw(seatRotation);
            Entity seatEntity = gSitMain.getEntityUtil().createSeatEntity(seatLocation, entity, canRotate);
            if(seatEntity == null) return null;

            Seat seat = new Seat(block, seatLocation, entity, seatEntity, returnLocation);
            try {
                if(gSitMain.getConfigService().CUSTOM_MESSAGE && entity instanceof Player) gSitMain.getMessageService().sendActionBarMessage((Player) entity, "Messages.action-sit-info");
            } catch(RuntimeException | Error failure) {
                removeFailedSeatEntity(seatEntity, failure);
                throw failure;
            }

            boolean indexed;
            try {
                synchronized(seatStateLock) { indexed = indexSeatLocked(seat, entityId, creationReservation); }
            } catch(RuntimeException | Error failure) {
                removeFailedSeatEntity(seatEntity, failure);
                throw failure;
            }
            if(!indexed) {
                gSitMain.getTaskService().removeEntity(seatEntity);
                return null;
            }

            releaseCreationReservation(entityId, creationReservation);
            Bukkit.getPluginManager().callEvent(new EntitySitEvent(seat));

            return seat;
        } finally {
            releaseCreationReservation(entityId, creationReservation);
        }
    }

    private void releaseCreationReservation(UUID entityId, Object creationReservation) {
        synchronized(seatStateLock) {
            if(entitiesBeingCreated.get(entityId) == creationReservation) entitiesBeingCreated.remove(entityId);
        }
    }

    private boolean indexSeatLocked(Seat seat, UUID entityId, Object creationReservation) {
        if(entitiesBeingCreated.get(entityId) != creationReservation || seats.containsKey(entityId) || entitiesBeingRemoved.containsKey(entityId)) return false;

        Block block = seat.getBlock();
        Set<Seat> blockSeatList = blockSeats.get(block);
        boolean newBlockEntry = blockSeatList == null;
        if(newBlockEntry) {
            blockSeatList = new HashSet<>();
            blockSeats.put(block, blockSeatList);
        }

        boolean addedToBlock = false;
        try {
            addedToBlock = blockSeatList.add(seat);
            seats.put(entityId, seat);
            sitCount++;
            return true;
        } catch(RuntimeException | Error failure) {
            seats.remove(entityId, seat);
            if(addedToBlock) blockSeatList.remove(seat);
            if(newBlockEntry && blockSeatList.isEmpty()) blockSeats.remove(block, blockSeatList);
            throw failure;
        }
    }

    private void removeFailedSeatEntity(Entity seatEntity, Throwable failure) {
        try {
            gSitMain.getTaskService().removeEntity(seatEntity);
        } catch(RuntimeException | Error cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private boolean removeSeatFromBlockIndexLocked(Block block, Seat seat) {
        Set<Seat> blockSeatList = blockSeats.get(block);
        if(blockSeatList == null) return false;
        boolean removed = blockSeatList.remove(seat);
        if(blockSeatList.isEmpty()) blockSeats.remove(block, blockSeatList);
        return removed;
    }

    public Location getSeatLocation(Block block, Location location, double xOffset, double yOffset, double zOffset, boolean sitInBlockCenter) {
        double additionalOffset = sitInBlockCenter ? block.getBoundingBox().getMinY() + block.getBoundingBox().getHeight() : 0d;
        double sitBlockDataHeightOffset = getSitBlockDataHeightOffset(block.getBlockData());
        additionalOffset = (sitInBlockCenter ? additionalOffset == 0d ? 1d : additionalOffset - block.getY() : additionalOffset) + sitBlockDataHeightOffset;
        if(sitInBlockCenter) return block.getLocation().add(0.5d + xOffset, yOffset - baseOffset + additionalOffset, 0.5d + zOffset);
        return location.add(xOffset, yOffset - baseOffset + sitBlockDataHeightOffset, zOffset);
    }

    public void moveSeat(Seat seat, BlockFace blockDirection) {
        UUID entityId = seat.getEntity().getUniqueId();
        if(seat.getEntity() instanceof Player player) {
            PlayerMoveEvent playerMoveEvent = new PlayerMoveEvent(player, player.getLocation(), player.getLocation().add(blockDirection.getModX(), blockDirection.getModY(), blockDirection.getModZ()));
            Bukkit.getPluginManager().callEvent(playerMoveEvent);
            if(playerMoveEvent.isCancelled()) return;
        }

        Block oldBlock;
        Location oldLocation;
        synchronized(seatStateLock) {
            if(seats.get(entityId) != seat || entitiesBeingRemoved.containsKey(entityId)) return;
            oldBlock = seat.getBlock();
            oldLocation = seat.getLocation();
        }

        Block newBlock = oldBlock.getRelative(blockDirection);
        boolean sameBlock = oldBlock.equals(newBlock);
        Location newLocation = oldLocation.add(blockDirection.getModX(), blockDirection.getModY(), blockDirection.getModZ());
        synchronized(seatStateLock) {
            if(seats.get(entityId) != seat || entitiesBeingRemoved.containsKey(entityId) || seat.getBlock() != oldBlock) return;
            if(!sameBlock) {
                Set<Seat> newBlockSeatList = blockSeats.get(newBlock);
                boolean newBlockEntry = newBlockSeatList == null;
                if(newBlockEntry) {
                    newBlockSeatList = new HashSet<>();
                    blockSeats.put(newBlock, newBlockSeatList);
                }
                boolean addedToNewBlock = false;
                try {
                    addedToNewBlock = newBlockSeatList.add(seat);
                    removeSeatFromBlockIndexLocked(oldBlock, seat);
                    seat.setBlock(newBlock);
                    seat.setLocation(newLocation);
                } catch(RuntimeException | Error failure) {
                    if(addedToNewBlock) newBlockSeatList.remove(seat);
                    if(newBlockEntry && newBlockSeatList.isEmpty()) blockSeats.remove(newBlock, newBlockSeatList);
                    throw failure;
                }
            } else {
                seat.setLocation(newLocation);
            }
        }
        gSitMain.getEntityUtil().setEntityLocation(seat.getSeatEntity(), newLocation);
    }

    public boolean removeSeat(Seat seat, StopReason stopReason) { return removeSeat(seat, stopReason, true); }

    public boolean removeSeat(Seat seat, StopReason stopReason, boolean useSafeDismount) {
        Entity entity = seat.getEntity();
        UUID entityId = entity.getUniqueId();
        Object removalReservation = new Object();
        Block indexedBlock;
        synchronized(seatStateLock) {
            if(entitiesBeingRemoved.containsKey(entityId)) return false;
            indexedBlock = seat.getBlock();
            Set<Seat> blockSeatList = blockSeats.get(indexedBlock);
            if(seats.get(entityId) != seat && (blockSeatList == null || !blockSeatList.contains(seat))) return false;
            entitiesBeingRemoved.put(entityId, removalReservation);
        }

        try {
            PreEntityStopSitEvent preEntityStopSitEvent = new PreEntityStopSitEvent(seat, stopReason);
            Bukkit.getPluginManager().callEvent(preEntityStopSitEvent);
            if(preEntityStopSitEvent.isCancelled() && stopReason.isCancellable()) return false;

            boolean removedEntityIndex;
            boolean removed;
            synchronized(seatStateLock) {
                removedEntityIndex = seats.remove(entityId, seat);
                boolean removedBlockIndex = removeSeatFromBlockIndexLocked(indexedBlock, seat);
                removed = removedEntityIndex || removedBlockIndex;
            }
            if(!removed) return false;

            try {
                if(useSafeDismount) handleSafeSeatDismount(seat, stopReason == StopReason.DISCONNECT);
            } catch(RuntimeException | Error failure) {
                removeFailedSeatEntity(seat.getSeatEntity(), failure);
                throw failure;
            }
            gSitMain.getTaskService().removeEntity(seat.getSeatEntity());
            if(removedEntityIndex) {
                synchronized(seatStateLock) { sitTime += seat.getLifetimeInNanoSeconds(); }
            }
            synchronized(seatStateLock) { entitiesBeingRemoved.remove(entityId, removalReservation); }
            Bukkit.getPluginManager().callEvent(new EntityStopSitEvent(seat, stopReason));
            return true;
        } finally {
            synchronized(seatStateLock) { entitiesBeingRemoved.remove(entityId, removalReservation); }
        }
    }

    public void handleSafeSeatDismount(Seat seat) { handleSafeSeatDismount(seat, false); }

    public void handleSafeSeatDismount(Seat seat, boolean sync) {
        Location returnLocation;
        if(gSitMain.getConfigService().GET_UP_RETURN) returnLocation = seat.getReturnLocation();
        else {
            BlockData blockData = seat.getBlock().getBlockData();
            double sitBlockDataHeightOffset = getSitBlockDataHeightOffset(blockData);
            returnLocation = seat.getLocation().add(0d, baseOffset + (blockData instanceof Stairs ? STAIR_Y_OFFSET : 0d) - sitBlockDataHeightOffset, 0d);
        }

        Entity entity = seat.getEntity();
        Location entityLocation = entity.getLocation();

        returnLocation.setYaw(entityLocation.getYaw());
        returnLocation.setPitch(entityLocation.getPitch());

        try {
            if(entity.isValid()) gSitMain.getEntityUtil().setEntityLocation(entity, returnLocation, sync);
            if(seat.getSeatEntity().isValid() && !gSitMain.getVersionManager().isNewerOrVersion(1, 17)) gSitMain.getEntityUtil().setEntityLocation(seat.getSeatEntity(), returnLocation);
        } catch(IllegalStateException e) {
            if(!gSitMain.isFoliaServer()) gSitMain.getLogger().log(Level.WARNING, "Failed to set entity location", e);
        }
    }

    public Seat createCustomSeat(Block block, LivingEntity entity, boolean force) { return createCustomSeat(block, entity, force, true, 0d, 0d, 0d, entity.getLocation().getYaw(), gSitMain.getConfigService().CENTER_BLOCK); }

    public Seat createCustomSeat(Block block, LivingEntity entity, boolean force, boolean canRotate, double xOffset, double yOffset, double zOffset, float seatRotation, boolean sitInBlockCenter) {
        BlockData blockData = block.getBlockData();

        if(!force && blockData instanceof Slab slab && (slab.getType() != Slab.Type.BOTTOM && gSitMain.getConfigService().S_BOTTOM_PART_ONLY)) return null;

        if(blockData instanceof Stairs stair) {
            if(stair.getHalf() == Bisected.Half.BOTTOM) {
                return gSitMain.getSitService().createStairSeat(block, stair, entity);
            } else if(!force && gSitMain.getConfigService().S_BOTTOM_PART_ONLY) return null;
        }

        if(block.getType().name().equals("SHELF_MUSHROOM") && blockData instanceof Directional directional) {
            return createDirectionalSeat(block, directional, entity);
        }

        return createSeat(block, entity, canRotate, xOffset, yOffset, zOffset, seatRotation, sitInBlockCenter);
    }

    private Seat createStairSeat(Block block, Stairs blockData, LivingEntity entity) {
        if(blockData.getHalf() != Bisected.Half.BOTTOM) return createSeat(block, entity);

        BlockFace blockFace = blockData.getFacing().getOppositeFace();
        if(blockData.getShape() == Stairs.Shape.STRAIGHT) {
            return switch(blockFace) {
                case EAST -> createSeat(block, entity, false, STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, 0d, -90f, true);
                case SOUTH -> createSeat(block, entity, false, 0d, -STAIR_Y_OFFSET, STAIR_XZ_OFFSET, 0f, true);
                case WEST -> createSeat(block, entity, false, -STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, 0d, 90f, true);
                case NORTH -> createSeat(block, entity, false, 0d, -STAIR_Y_OFFSET, -STAIR_XZ_OFFSET, 180f, true);
                default -> null;
            };
        }

        Stairs.Shape stairShape = blockData.getShape();
        if(blockFace == BlockFace.NORTH && stairShape == Stairs.Shape.OUTER_RIGHT || blockFace == BlockFace.EAST && stairShape == Stairs.Shape.OUTER_LEFT || blockFace == BlockFace.NORTH && stairShape == Stairs.Shape.INNER_RIGHT || blockFace == BlockFace.EAST && stairShape == Stairs.Shape.INNER_LEFT) {
            return createSeat(block, entity, false, STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, -STAIR_XZ_OFFSET, -135f, true);
        } else if(blockFace == BlockFace.NORTH && stairShape == Stairs.Shape.OUTER_LEFT || blockFace == BlockFace.WEST && stairShape == Stairs.Shape.OUTER_RIGHT || blockFace == BlockFace.NORTH && stairShape == Stairs.Shape.INNER_LEFT || blockFace == BlockFace.WEST && stairShape == Stairs.Shape.INNER_RIGHT) {
            return createSeat(block, entity, false, -STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, -STAIR_XZ_OFFSET, 135f, true);
        } else if(blockFace == BlockFace.SOUTH && stairShape == Stairs.Shape.OUTER_RIGHT || blockFace == BlockFace.WEST && stairShape == Stairs.Shape.OUTER_LEFT || blockFace == BlockFace.SOUTH && stairShape == Stairs.Shape.INNER_RIGHT || blockFace == BlockFace.WEST && stairShape == Stairs.Shape.INNER_LEFT) {
            return createSeat(block, entity, false, -STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, STAIR_XZ_OFFSET, 45f, true);
        } else if(blockFace == BlockFace.SOUTH && stairShape == Stairs.Shape.OUTER_LEFT || blockFace == BlockFace.EAST && stairShape == Stairs.Shape.OUTER_RIGHT || blockFace == BlockFace.SOUTH && stairShape == Stairs.Shape.INNER_LEFT || blockFace == BlockFace.EAST && stairShape == Stairs.Shape.INNER_RIGHT) {
            return createSeat(block, entity, false, STAIR_XZ_OFFSET, -STAIR_Y_OFFSET, STAIR_XZ_OFFSET, -45f, true);
        }

        return null;
    }

    private Seat createDirectionalSeat(Block block, Directional blockData, LivingEntity entity) {
        BlockFace blockFace = blockData.getFacing().getOppositeFace();

        return switch(blockFace) {
            case EAST -> createSeat(block, entity, false, DIRECTIONAL_XZ_OFFSET, 0d, 0d, 90f, true);
            case SOUTH -> createSeat(block, entity, false, 0d, 0d, DIRECTIONAL_XZ_OFFSET, 180f, true);
            case WEST -> createSeat(block, entity, false, -DIRECTIONAL_XZ_OFFSET, 0d, 0d, -90f, true);
            case NORTH -> createSeat(block, entity, false, 0d, 0d, -DIRECTIONAL_XZ_OFFSET, 0f, true);
            default -> null;
        };
    }

    public int getSitCount() {
        synchronized(seatStateLock) { return sitCount; }
    }

    public int getSitTime() {
        synchronized(seatStateLock) { return Math.toIntExact(sitTime / 1_000_000_000); }
    }

    public void resetSitStats() {
        synchronized(seatStateLock) {
            sitCount = 0;
            sitTime = 0;
        }
    }

}
