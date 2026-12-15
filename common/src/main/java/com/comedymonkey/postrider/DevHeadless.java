package com.comedymonkey.postrider;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.jetbrains.annotations.Nullable;

import com.comedymonkey.postrider.content.mailbox.MailboxBlock;
import com.comedymonkey.postrider.content.mailbox.MailboxBlockEntity;
import com.comedymonkey.postrider.content.postman.PostmanEntity;
import com.comedymonkey.postrider.content.postman.route.TerrainSurvey;
import com.comedymonkey.postrider.post.PendingDelivery;
import com.comedymonkey.postrider.post.PostOffice;
import com.comedymonkey.postrider.post.MailboxDirectory;
import com.comedymonkey.postrider.post.Posting;
import com.comedymonkey.postrider.registry.ModBlocks;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * For development only: started with the system property {@code postrider.post} set to {@code "<from>|<to>"}
 * (the {@code runHeadless} Gradle task, on a copy of one of the client's worlds), the server sets the clock to
 * morning, posts a parcel from the one mailbox to the other, logs how the rider is getting on every quarter minute,
 * and stops once it's delivered or lost (or after an hour of game time), so a trip across a real world can be run and read
 * without anyone at the keyboard. The box to post to can be one put down for the run: {@code random:<blocks>} puts a
 * box called "Far Post" on dry land about that far from the first box, any way round; {@code at:<x>,<z>} puts it
 * there (the ground height is found), so a spot can be tried again.
 */
public final class DevHeadless {
	public static final String PROPERTY = "postrider.post";
	/** Unless this is false, the server runs the trip as fast as it can (a tick sprint) rather than at twenty a second. */
	public static final String SPRINT_PROPERTY = "postrider.sprint";
	/** False to let go of the first box's chunks once he's on his way, so only the riders' own tickets keep the world going. */
	public static final String FORCELOAD_PROPERTY = "postrider.forceload";
	/** The server stops after this long whatever has happened (an hour of game time, unless {@code postrider.timeout} says otherwise, in minutes). */
	public static final int TIMEOUT_TICKS = 20 * 60 * Integer.getInteger("postrider.timeout", 60);
	private static final int STATUS_INTERVAL = 20 * 15;
	private static final long MORNING = 1000;

	@Nullable
	private static PendingDelivery delivery;
	/** The first box's chunks, forced so the rider can set out from them with nobody about. */
	@Nullable
	private static ServerLevel forcedLevel;
	@Nullable
	private static ChunkPos forcedBox;
	/** With -Pforceload=false, the box's chunks are let go this long after posting, once he's well on his way. */
	static final int RELEASE_TICKS = 60 * 20;
	private static long startedAt;
	private static boolean done;

	private DevHeadless() {}

	/** The two names in the property, from and to; null if it isn't two names with a bar between. */
	@Nullable
	public static String[] parse(@Nullable String property) {
		if (property == null)
			return null;
		String[] names = property.split("\\|", -1);
		if (names.length != 2 || names[0].isBlank() || names[1].isBlank())
			return null;
		return new String[] {names[0].trim(), names[1].trim()};
	}

	/** Whether the server was started for the run (then its hooks are called; see PostRiderEvents). */
	public static boolean wanted() {
		if (System.getProperty(PROPERTY) == null)
			return false;
		PostRider.LOGGER.info("Post Rider headless run: the server will post {} and stop once it's delivered", System.getProperty(PROPERTY));
		return true;
	}

	public static void onStarted(MinecraftServer server) {
		String[] names = parse(System.getProperty(PROPERTY));
		if (names == null) {
			PostRider.LOGGER.error("Post Rider headless run: {} should be \"<from box>|<to box>\", not {}", PROPERTY, System.getProperty(PROPERTY));
			server.halt(false);
			return;
		}
		server.overworld().setDayTime(MORNING);
		try {
			delivery = postNamed(server, names);
		} catch (IllegalArgumentException e) {
			PostRider.LOGGER.error("Post Rider headless run: {}", e.getMessage());
			server.halt(false);
			return;
		}
		startedAt = server.getTickCount();
		if (Boolean.parseBoolean(System.getProperty(SPRINT_PROPERTY, "true")))
			server.tickRateManager().requestGameToSprint(TIMEOUT_TICKS);
		PostRider.LOGGER.info("Post Rider headless run: posted from {} at {} to {}{}", delivery.fromName(), delivery.from().pos().toShortString(), delivery.toName(),
			server.tickRateManager().isSprinting() ? ", sprinting" : "");
	}

	/**
	 * Posts from one box to another as a run asks: {@code spawn} for the first puts a "Spawn Post" down by the world's
	 * spawn, {@code random:<blocks>} or {@code at:<x>,<z>} for the second puts a "Far Post" down there; and the first
	 * box's chunk and the ring round it are kept loaded and ticking for the rider to set out from (with nobody about,
	 * or a player elsewhere). Throws IllegalArgumentException with the reason if it can't.
	 */
	public static PendingDelivery postNamed(MinecraftServer server, String[] names) {
		if (names[0].equals("spawn"))
			names[0] = putDownSpawnBox(server);
		if (names[1].startsWith("random:") || names[1].startsWith("at:"))
			names[1] = putDownFarBox(server, names[0], names[1]);
		PendingDelivery posted = Posting.post(server, names[0], names[1]);
		ChunkPos box = new ChunkPos(posted.from().pos());
		ServerLevel level = server.getLevel(posted.from().dimension());
		forcedLevel = level != null ? level : server.overworld();
		forcedBox = box;
		for (int dx = -1; dx <= 1; dx++)
			for (int dz = -1; dz <= 1; dz++)
				forcedLevel.setChunkForced(box.x + dx, box.z + dz, true);
		return posted;
	}

	public static final String FAR_BOX = "Far Post";
	public static final String SPAWN_BOX = "Spawn Post";
	/** Whose the boxes put down for a run are, with no player about. */
	public static final UUID TESTER = UUID.nameUUIDFromBytes("postrider headless tester".getBytes(java.nio.charset.StandardCharsets.UTF_8));

	/** Puts a box down on dry land as near the world's spawn as can be found (a fresh world: {@code -Pfrom=spawn}). The box's name. */
	static String putDownSpawnBox(MinecraftServer server) {
		ServerLevel level = server.overworld();
		BlockPos spawn = level.getSharedSpawnPos();
		BlockPos spot = null;
		for (int radius = 0; radius <= 64 && spot == null; radius += 4)
			for (int dx = -radius; dx <= radius && spot == null; dx += 4)
				for (int dz = -radius; dz <= radius && spot == null; dz += 4)
					if (Math.max(Math.abs(dx), Math.abs(dz)) == radius)
						spot = dryLandAt(level, spawn.getX() + dx, spawn.getZ() + dz);
		if (spot == null)
			throw new IllegalArgumentException("No dry land near the spawn at " + spawn.toShortString());
		putDownBox(level, spot, SPAWN_BOX, TESTER);
		PostRider.LOGGER.info("Post Rider headless run: put the box {} down at {}", SPAWN_BOX, spot.toShortString());
		return SPAWN_BOX;
	}

	/** How far round a spot asked for (-Pto=at:x,z) the far box may go when the spot itself won't do. */
	static final int AT_REACH = 16;

	/** The spot (x, z) first, then the spots round it in rings two blocks apart out to {@link #AT_REACH}, nearest first. */
	static List<int[]> spotsRound(int x, int z) {
		List<int[]> spots = new ArrayList<>();
		spots.add(new int[] {x, z});
		for (int radius = 2; radius <= AT_REACH; radius += 2)
			for (int dx = -radius; dx <= radius; dx += 2)
				for (int dz = -radius; dz <= radius; dz += 2)
					if (Math.max(Math.abs(dx), Math.abs(dz)) == radius)
						spots.add(new int[] {x + dx, z + dz});
		spots.sort(Comparator.comparingDouble(spot -> Math.hypot(spot[0] - x, spot[1] - z)));
		return spots;
	}

	/** Puts the box down if one can stand at the spot; if not, takes away what was put there and says so. */
	static boolean tryPutDownBox(ServerLevel level, BlockPos spot, String name, UUID owner) {
		try {
			putDownBox(level, spot, name, owner);
			return true;
		} catch (IllegalArgumentException cantStand) {
			level.removeBlock(spot.above(), false);
			level.removeBlock(spot, false);
			return false;
		}
	}

	/** A mailbox (facing west) in the directory under this name and owner, at a spot on dry land. */
	static void putDownBox(ServerLevel level, BlockPos spot, String name, UUID owner) {
		BlockState lower = ModBlocks.mailbox(DyeColor.RED).get().defaultBlockState().setValue(MailboxBlock.FACING, Direction.WEST);
		level.setBlockAndUpdate(spot, lower);
		level.setBlockAndUpdate(spot.above(), lower.setValue(MailboxBlock.HALF, DoubleBlockHalf.UPPER));
		if (!(level.getBlockEntity(spot) instanceof MailboxBlockEntity box))
			throw new IllegalArgumentException("No mailbox could be put down at " + spot.toShortString());
		MailboxDirectory.Result named = box.claim(name, owner);
		if (named != MailboxDirectory.Result.OK)
			throw new IllegalArgumentException("Couldn't name the box " + name + ": " + named);
	}
	/** Looking for dry land for the far box, the direction is turned this much at a time. */
	private static final double TURN_DEGREES = 10;

	/**
	 * Puts a mailbox down for the run: {@code random:<blocks>} about that far from the first box on dry land, any
	 * way round (turning until land is found), or {@code at:<x>,<z>} just there. The box's name.
	 */
	static String putDownFarBox(MinecraftServer server, String fromName, String where) {
		MailboxDirectory.Entry from = MailboxDirectory.get(server).find(fromName);
		if (from == null)
			throw new IllegalArgumentException("No mailbox called '" + fromName + "'");
		ServerLevel level = server.getLevel(from.pos().dimension());
		if (level == null)
			throw new IllegalArgumentException("The first box's world is gone");
		BlockPos spot;
		if (where.startsWith("at:")) {
			String[] xz = where.substring(3).split(",");
			int x = Integer.parseInt(xz[0].trim()), z = Integer.parseInt(xz[1].trim());
			// The spot itself if a box can stand there; the world's generated a little differently from run to run (a
			// tree or a boulder over a chunk's edge comes out one way or the other), so failing that the nearest that will do
			spot = null;
			for (int[] round : spotsRound(x, z)) {
				BlockPos dry = dryLandAt(level, round[0], round[1]);
				if (dry != null && tryPutDownBox(level, dry, FAR_BOX, from.owner())) {
					spot = dry;
					break;
				}
			}
			if (spot == null)
				throw new IllegalArgumentException("No dry land within " + AT_REACH + " blocks of " + where);
			if (spot.getX() != x || spot.getZ() != z)
				PostRider.LOGGER.info("Post Rider headless run: no box could stand at {}, {}: the nearest spot that would do is {} blocks off", x, z,
					Math.round(Math.hypot(spot.getX() - x, spot.getZ() - z)));
			PostRider.LOGGER.info("Post Rider headless run: put the box {} down at {} (-Pto=at:{},{} tries this spot again)", FAR_BOX, spot.toShortString(), spot.getX(), spot.getZ());
			return FAR_BOX;
		} else {
			double distance = Double.parseDouble(where.substring("random:".length()));
			double angle = level.getRandom().nextDouble() * 360;
			spot = null;
			for (int turn = 0; turn < 360 / TURN_DEGREES && spot == null; turn++) {
				double radians = Math.toRadians(angle + turn * TURN_DEGREES);
				spot = dryLandAt(level, (int) Math.round(from.pos().pos().getX() + Math.cos(radians) * distance),
					(int) Math.round(from.pos().pos().getZ() + Math.sin(radians) * distance));
			}
			if (spot == null)
				throw new IllegalArgumentException("No dry land " + distance + " blocks from " + fromName + " any way round");
		}
		putDownBox(level, spot, FAR_BOX, from.owner());
		PostRider.LOGGER.info("Post Rider headless run: put the box {} down at {} (-Pto=at:{},{} tries this spot again)", FAR_BOX, spot.toShortString(), spot.getX(), spot.getZ());
		return FAR_BOX;
	}

	/** The block a box would stand in at (x, z): on the ground there if it's dry, solid and open to the sky; null if not. */
	@Nullable
	static BlockPos dryLandAt(ServerLevel level, int x, int z) {
		level.getChunk(x >> 4, z >> 4);
		int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		BlockPos ground = new BlockPos(x, y - 1, z), feet = new BlockPos(x, y, z);
		BlockState under = level.getBlockState(ground);
		if (!under.getFluidState().isEmpty() || !under.isFaceSturdy(level, ground, Direction.UP) || !level.getFluidState(feet).isEmpty()
				|| !level.getBlockState(feet).getCollisionShape(level, feet).isEmpty() || !level.getBlockState(feet.above()).getCollisionShape(level, feet.above()).isEmpty())
			return null;
		return feet;
	}

	public static void onTick(MinecraftServer server) {
		if (stopTick >= 0 && server.getTickCount() >= stopTick) {
			stopTick = -1;
			server.halt(false);
			return;
		}
		if (delivery == null || done)
			return;
		PostOffice office = PostOffice.get(server);
		boolean waiting = office.waiting().stream().anyMatch(d -> d.id().equals(delivery.id()));
		boolean active = office.isActive(delivery.id());
		long ticks = server.getTickCount() - startedAt;
		// -Pforceload=false: once he's on his way, nothing but his own chunk tickets keeps his world awake with no
		// player in it (as when the only player is in another dimension)
		if (forcedBox != null && ticks >= RELEASE_TICKS && !Boolean.parseBoolean(System.getProperty(FORCELOAD_PROPERTY, "true"))) {
			for (int dx = -1; dx <= 1; dx++)
				for (int dz = -1; dz <= 1; dz++)
					forcedLevel.setChunkForced(forcedBox.x + dx, forcedBox.z + dz, false);
			forcedBox = null;
			PostRider.LOGGER.info("Post Rider headless run: let go of the first box's chunks: only the rider's own tickets keep the world going now");
		}
		if (!waiting && !active) {
			done = true;
			server.tickRateManager().stopSprinting();
			PostRider.LOGGER.info("Post Rider headless run: finished after {} ticks ({} s): the parcel is delivered or lost (see the rider's lines above)", ticks, ticks / 20);
			stopIn(server, STOP_DELAY_TICKS);
			return;
		}
		if (ticks >= TIMEOUT_TICKS) {
			done = true;
			PostRider.LOGGER.warn("Post Rider headless run: giving up after {} ticks: {}", ticks, waiting ? "still waiting for a rider" : "the rider never got there");
			stopIn(server, STOP_DELAY_TICKS);
			return;
		}
		if (ticks % STATUS_INTERVAL == 0)
			for (PostOffice.Active out : office.active())
				if (out.delivery().id().equals(delivery.id()))
					for (ServerLevel level : server.getAllLevels())
						if (level.getEntity(out.rider()) instanceof PostmanEntity rider && rider.getRun() != null)
							PostRider.LOGGER.info("Post Rider headless run, {} s in: {} (at {}; survey: {})", ticks / 20,
								rider.getRun().describe(rider, level), rider.blockPosition().toShortString(), TerrainSurvey.of(level).describe());
	}

	/** The size of a collection or map field of the chunk map, for the shutdown watch. */
	private static String sizeOf(Object owner, String name) {
		try {
			java.lang.reflect.Field field = owner.getClass().getDeclaredField(name);
			field.setAccessible(true);
			Object value = field.get(owner);
			if (value instanceof java.util.Map<?, ?> map)
				return String.valueOf(map.size());
			if (value instanceof java.util.Collection<?> collection)
				return String.valueOf(collection.size());
			return String.valueOf(value);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return "?";
		}
	}

	/**
	 * How long the server keeps ticking once the run is over before it's stopped (two seconds). Stopped in the tick a
	 * chunk was loaded (the rider holding the ground ahead loads it there and then), Minecraft 1.21.1's stopping server
	 * spins for ever: the chunks round it are still being generated, their unloads are put back on the queue as fast as
	 * they're taken off, and the one-tick tickets that hold them are never let go (seen on NeoForge and Forge). A few
	 * more ticks and the generating is done.
	 */
	private static final int STOP_DELAY_TICKS = 40;

	/** Stops the server after this many more ticks, with the watch on its stopping. */
	private static void stopIn(MinecraftServer server, int delayTicks) {
		int stopAt = server.getTickCount() + delayTicks;
		watchShutdown(server, delayTicks * 50L);
		stopTick = stopAt;
	}

	/** The server tick at which a finished run stops the server, or -1. */
	private static int stopTick = -1;

	/** How long the server is given to stop once the run is over before the watch says what it's stuck on. */
	private static final long SHUTDOWN_WAIT_MILLIS = 120_000;

	/**
	 * Once the run is over, a watch on the server's stopping: if it hasn't stopped two minutes later, the chunks still
	 * waiting to be unloaded (with what holds each), and the threads that matter, go in the log, and the game is ended so
	 * the run doesn't hang (once on Forge 1.21.1, after a long trip, it saved its worlds for ever). A daemon thread, so a
	 * server that stops as it should never waits on it.
	 */
	private static void watchShutdown(MinecraftServer server, long extraMillis) {
		Thread watch = new Thread(() -> {
			try {
				Thread.sleep(SHUTDOWN_WAIT_MILLIS + extraMillis);
			} catch (InterruptedException e) {
				return;
			}
			PostRider.LOGGER.error("Post Rider headless run: the server hasn't stopped {} s after the run ended; what it's waiting on:", SHUTDOWN_WAIT_MILLIS / 1000);
			for (ServerLevel level : server.getAllLevels()) {
				try {
					java.lang.reflect.Field field = net.minecraft.server.level.ChunkMap.class.getDeclaredField("pendingUnloads");
					field.setAccessible(true);
					@SuppressWarnings("unchecked")
					var pending = new java.util.ArrayList<>(((java.util.Map<Long, net.minecraft.server.level.ChunkHolder>) field.get(level.getChunkSource().chunkMap)).values());
					PostRider.LOGGER.error("  {}: {} chunks waiting to unload", level.dimension().location(), pending.size());
					pending.stream().limit(20).forEach(holder -> PostRider.LOGGER.error("    chunk {}: generation refs {}, ready to save {}, ticket level {}",
						holder.getPos(), holder.getGenerationRefCount(), holder.isReadyForSaving(), holder.getTicketLevel()));
					// Each part of ChunkMap.hasWork, which the stopping server waits on
					net.minecraft.server.level.ChunkMap map = level.getChunkSource().chunkMap;
					PostRider.LOGGER.error("    light work {}, chunks held {}, to drop {}, unload queue {}",
						level.getChunkSource().getLightEngine().hasLightWork(), sizeOf(map, "updatingChunkMap"), sizeOf(map, "toDrop"), sizeOf(map, "unloadQueue"));
					java.lang.reflect.Field managerField = net.minecraft.server.level.ChunkMap.class.getDeclaredField("distanceManager");
					managerField.setAccessible(true);
					Object manager = managerField.get(map);
					java.lang.reflect.Field ticketsField = net.minecraft.server.level.DistanceManager.class.getDeclaredField("tickets");
					ticketsField.setAccessible(true);
					@SuppressWarnings("unchecked")
					var tickets = new java.util.HashMap<>((java.util.Map<Long, Iterable<?>>) ticketsField.get(manager));
					java.util.Map<String, Integer> byType = new java.util.TreeMap<>();
					java.util.List<String> some = new java.util.ArrayList<>();
					tickets.forEach((pos, set) -> {
						for (Object ticket : set) {
							byType.merge(ticket.toString().replaceAll(" at .*|, level.*", ""), 1, Integer::sum);
							if (some.size() < 10)
								some.add(new net.minecraft.world.level.ChunkPos(pos) + " " + ticket);
						}
					});
					PostRider.LOGGER.error("    tickets on {} chunks: {}; for example {}", tickets.size(), byType, some);
				} catch (ReflectiveOperationException | RuntimeException e) {
					PostRider.LOGGER.error("  {}: couldn't look ({})", level.dimension().location(), e.toString());
				}
			}
			Thread.getAllStackTraces().forEach((thread, stack) -> {
				String name = thread.getName();
				if (name.startsWith("Server thread") || name.startsWith("Worker") || name.startsWith("IO") || name.contains("Chunk"))
					PostRider.LOGGER.error("  thread {} ({}): {}", name, thread.getState(), java.util.Arrays.toString(java.util.Arrays.copyOf(stack, Math.min(stack.length, 25))));
			});
			Runtime.getRuntime().halt(3);
		}, "Post Rider shutdown watch");
		watch.setDaemon(true);
		watch.start();
	}
}
