package madoku.craft.java.quests;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import madoku.craft.java.core.data.DataSaveParticipant;
import madoku.craft.java.core.data.DataSaveParticipantAPIManager;
import madoku.craft.java.core.data.ChunkDataAPIManager;
import madoku.craft.java.core.farming.CropHarvestAPIManager;
import madoku.craft.java.core.data.PlayerDataAPIManager;
import madoku.craft.java.core.module.MadokuModuleIds;
import madoku.craft.java.core.module.MadokuModuleLifecycleManager;
import madoku.craft.java.core.essence.EssenceManager;
import madoku.craft.java.core.loot.LootTableAPIManager;
import madoku.craft.java.core.loot.LootFeatureAPIManager;
import madoku.craft.java.core.entityvariant.EntityVariantAPIManager;
import madoku.craft.java.core.quest.QuestRewardAPIManager;
import madoku.craft.java.core.sync.SyncPlayerAPIManager;
import madoku.craft.java.core.time.TimeAPIManager;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.TagKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Owns persisted player quest inventories, assignment, and server-authoritative progress. */
final class QuestsStateManager {
	private static final Logger LOGGER = LoggerFactory.getLogger(QuestsStateManager.class);
	private static final String SYSTEM_ID = "quests";
	private static final String LAST_ASSIGNED_WORLD_TIME = "last-assigned-world-time";
	private static final String QUESTS = "quests";
	private static final String ID = "id";
	private static final String CATEGORY = "category";
	private static final String DIFFICULTY = "difficulty";
	private static final String RARITY = "rarity";
	private static final String TITLE_KEY = "title-key";
	private static final String DESCRIPTION_KEY = "description-key";
	private static final String OBJECTIVES = "objectives";
	private static final String SUBCATEGORY = "subcategory";
	private static final String OBJECTIVE_DESCRIPTION_KEY = "description-key";
	private static final String TARGET_KIND = "target-kind";
	private static final String TARGET_ID = "target-id";
	private static final String TARGET_IDS = "target-ids";
	private static final String DISPLAY_TARGET_IDS = "display-target-ids";
	private static final String PROGRESS_VALUE = "progress";
	private static final String REQUIRED_VALUE = "required";
	private static final String PROGRESS = "progress";
	private static final int MAX_QUESTS_PER_CATEGORY = 7;
	private static final long QUEST_INTERVAL_WORLD_TICKS = TimeAPIManager.MINECRAFT_TICKS_PER_CYCLE;
	private static final long PROGRESS_SYNC_INTERVAL_TICKS = 5L;
	private static final long KILL_ATTRIBUTION_WINDOW_TICKS = 100L;
	private static final long KILL_ATTRIBUTION_REFRESH_THRESHOLD_TICKS = 20L;
	private static final List<CategoryDefinition> CATEGORY_DEFINITIONS = List.of(
		new CategoryDefinition(QuestRegistry.CORE_CATEGORY, MadokuModuleIds.CORE),
		new CategoryDefinition(QuestRegistry.FARMING_CATEGORY, MadokuModuleIds.FARMING),
		new CategoryDefinition(QuestRegistry.MOBS_CATEGORY, MadokuModuleIds.MOBS),
		new CategoryDefinition(QuestRegistry.COMPAT_CATEGORY, MadokuModuleIds.COMPAT)
	);
	private static final Map<UUID, PlayerQuestState> STATES_BY_PLAYER = new HashMap<>();
	private static final Set<UUID> DIRTY_SYNCS = new HashSet<>();
	private static final Set<UUID> DIRTY_PERSISTENCE = new HashSet<>();
	private static final PriorityQueue<QuestScheduleEntry> ASSIGNMENT_SCHEDULE = new PriorityQueue<>(
		Comparator.comparingLong(QuestScheduleEntry::dueWorldTime)
	);
	private static final Map<UUID, QuestScheduleEntry> SCHEDULE_BY_PLAYER = new HashMap<>();
	private static final Map<UUID, Long> NEXT_PROGRESS_SYNC_TICKS = new HashMap<>();
	private static final Map<UUID, KillAttribution> KILL_ATTRIBUTIONS = new HashMap<>();
	private static final Map<String, ResourceLocation> TARGET_IDENTIFIERS = new ConcurrentHashMap<>();
	private static final PriorityQueue<KillAttribution> KILL_ATTRIBUTION_EXPIRIES = new PriorityQueue<>(
		Comparator.comparingLong(KillAttribution::expiresAtTick)
	);
	private static long lastObservedWorldTime = Long.MIN_VALUE;
	private static boolean initialized;
	private static final DataSaveParticipant DATA_SAVE_PARTICIPANT = new DataSaveParticipant() {
		@Override public String id() { return "quests.players"; }
		@Override public void autosavePersistedData(MinecraftServer server) { QuestsStateManager.autosavePersistedData(server); }
		@Override public void savePersistedData(MinecraftServer server) { QuestsStateManager.savePersistedData(server); }
	};
	private static long lastAutosaveBucket = Long.MIN_VALUE;

	private QuestsStateManager() {
	}

	static void initialize() {
		if (initialized) return;
		PayloadTypeRegistry.playS2C().register(
			QuestsPayloadAPIManager.TYPE,
			QuestsPayloadAPIManager.CODEC
		);
		PayloadTypeRegistry.playC2S().register(
			QuestsPayloadAPIManager.TurnInPayload.TYPE,
			QuestsPayloadAPIManager.TurnInPayload.CODEC
		);
		DataSaveParticipantAPIManager.register(DATA_SAVE_PARTICIPANT);
		ServerPlayNetworking.registerGlobalReceiver(
			QuestsPayloadAPIManager.TurnInPayload.TYPE,
			(payload, context) -> handleTurnIn(context.player(), payload.questId())
		);
		CropHarvestAPIManager.registerListener(QuestsStateManager::onCropHarvested);
		ServerLivingEntityEvents.AFTER_DEATH.register(QuestsStateManager::onEntityKilled);
		PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
			if (world instanceof ServerLevel level && player instanceof ServerPlayer serverPlayer) {
				onBlockBroken(serverPlayer, level, pos, state);
			}
		});
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> prepareAndSync(handler.player, server));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			if (handler != null && handler.player != null) {
				UUID playerId = handler.player.getUUID();
				PlayerQuestState state = STATES_BY_PLAYER.get(playerId);
				if (state != null && DIRTY_PERSISTENCE.remove(playerId)) persistState(handler.player, state);
				STATES_BY_PLAYER.remove(playerId);
				DIRTY_SYNCS.remove(playerId);
				removeScheduledAssignment(playerId);
				NEXT_PROGRESS_SYNC_TICKS.remove(playerId);
			}
		});
		initialized = true;
	}

	static void reset() {
		STATES_BY_PLAYER.clear();
		DIRTY_SYNCS.clear();
		DIRTY_PERSISTENCE.clear();
		ASSIGNMENT_SCHEDULE.clear();
		SCHEDULE_BY_PLAYER.clear();
		NEXT_PROGRESS_SYNC_TICKS.clear();
		KILL_ATTRIBUTIONS.clear();
		KILL_ATTRIBUTION_EXPIRIES.clear();
		lastObservedWorldTime = Long.MIN_VALUE;
		lastAutosaveBucket = Long.MIN_VALUE;
	}

	static void loadPersistedData(MinecraftServer server) {
		lastAutosaveBucket = server == null || server.overworld() == null
			? Long.MIN_VALUE
			: autosaveBucket(server);
	}

	static void autosavePersistedData(MinecraftServer server) {
		if (server == null || server.overworld() == null) return;
		long bucket = autosaveBucket(server);
		if (bucket == lastAutosaveBucket) return;
		lastAutosaveBucket = bucket;
		flushDirtyPlayerStates(server);
	}

	static void savePersistedData(MinecraftServer server) {
		if (server == null) return;
		flushDirtyPlayerStates(server);
	}

	static void onServerStarted(MinecraftServer server) {
		STATES_BY_PLAYER.clear();
		DIRTY_SYNCS.clear();
		DIRTY_PERSISTENCE.clear();
		ASSIGNMENT_SCHEDULE.clear();
		SCHEDULE_BY_PLAYER.clear();
		NEXT_PROGRESS_SYNC_TICKS.clear();
		KILL_ATTRIBUTIONS.clear();
		KILL_ATTRIBUTION_EXPIRIES.clear();
		lastObservedWorldTime = server == null || server.overworld() == null ? Long.MIN_VALUE : currentWorldTime(server);
		lastAutosaveBucket = server == null || server.overworld() == null ? Long.MIN_VALUE : autosaveBucket(server);
		if (server == null) return;
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			prepareAndSync(player, server);
		}
	}

	static void onServerTick(MinecraftServer server) {
		if (server == null || server.overworld() == null) return;
		pruneKillAttributions(server.overworld().getGameTime());
		long currentWorldTime = currentWorldTime(server);
		boolean worldTimeRolledBack = lastObservedWorldTime != Long.MIN_VALUE && currentWorldTime < lastObservedWorldTime;
		lastObservedWorldTime = currentWorldTime;
		if (worldTimeRolledBack) {
			rebaseForWorldTimeRollback(server, currentWorldTime);
		}
		processDueAssignments(server, currentWorldTime);
		flushDirtySyncs(server);
	}

	static void onServerStopped(MinecraftServer server) {
		flushDirtyPlayerStates(server);
		STATES_BY_PLAYER.clear();
		DIRTY_SYNCS.clear();
		DIRTY_PERSISTENCE.clear();
		ASSIGNMENT_SCHEDULE.clear();
		SCHEDULE_BY_PLAYER.clear();
		NEXT_PROGRESS_SYNC_TICKS.clear();
		KILL_ATTRIBUTIONS.clear();
		KILL_ATTRIBUTION_EXPIRIES.clear();
		lastObservedWorldTime = Long.MIN_VALUE;
		lastAutosaveBucket = Long.MIN_VALUE;
	}

	static void onItemCollected(ServerPlayer player, Item item, int amount) {
		if (player == null || item == null || amount <= 0) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addCollected(item, amount);
		if (changed) markProgressChanged(player);
	}

	static void onItemCrafted(ServerPlayer player, Item item, int amount) {
		if (player == null || item == null || amount <= 0) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addCrafted(item, amount);
		if (changed) markProgressChanged(player);
	}

	static void onItemEnchanted(ServerPlayer player, Item item, int amount) {
		if (player == null || item == null || amount <= 0) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addEnchanted(item, amount);
		if (changed) markProgressChanged(player);
	}

	static void onItemSmelted(ServerPlayer player, Item item, int amount) {
		if (player == null || item == null || amount <= 0) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addSmelted(item, amount);
		if (changed) markProgressChanged(player);
	}

	static void onItemUsed(ServerPlayer player, Item item, int amount) {
		if (player == null || item == null || amount <= 0) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addUsed(item, amount);
		if (changed) markProgressChanged(player);
	}

	private static void onCropHarvested(ServerPlayer player, List<ItemStack> drops) {
		if (player == null || drops == null || drops.isEmpty()) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = false;
		for (ItemStack drop : drops) {
			if (drop == null || drop.isEmpty()) continue;
			changed |= state.addHarvested(drop.getItem(), drop.getCount());
		}
		if (changed) markProgressChanged(player);
	}

	static void onEntityDamaged(LivingEntity entity, DamageSource damageSource) {
		if (entity == null || damageSource == null || !(entity.level() instanceof ServerLevel)) return;
		ServerPlayer player = LootFeatureAPIManager.resolvePlayerDamageSource(damageSource);
		if (player == null) return;
		PlayerQuestState state = STATES_BY_PLAYER.get(player.getUUID());
		if (state == null || !state.hasMatchingKillObjective(entity)) return;

		long currentGameTime = entity.level().getGameTime();
		UUID entityId = entity.getUUID();
		KillAttribution previous = KILL_ATTRIBUTIONS.get(entityId);
		if (previous != null
			&& previous.playerId().equals(player.getUUID())
			&& previous.expiresAtTick() > safeAdd(currentGameTime, KILL_ATTRIBUTION_REFRESH_THRESHOLD_TICKS)) {
			return;
		}

		KillAttribution attribution = new KillAttribution(
			entityId,
			player.getUUID(),
			safeAdd(currentGameTime, KILL_ATTRIBUTION_WINDOW_TICKS)
		);
		KILL_ATTRIBUTIONS.put(entityId, attribution);
		KILL_ATTRIBUTION_EXPIRIES.add(attribution);
	}

	private static void onEntityKilled(LivingEntity entity, DamageSource damageSource) {
		if (entity == null || damageSource == null) return;
		KillAttribution attribution = KILL_ATTRIBUTIONS.remove(entity.getUUID());
		ServerPlayer player = LootFeatureAPIManager.resolvePlayerDamageSource(damageSource);
		if (player == null && attribution != null && attribution.expiresAtTick() > entity.level().getGameTime()) {
			MinecraftServer server = entity.level().getServer();
			player = server == null ? null : server.getPlayerList().getPlayer(attribution.playerId());
		}
		if (player == null) return;
		PlayerQuestState state = stateFor(player);
		boolean changed = state.addKilled(entity);
		if (changed) markProgressChanged(player);
	}

	static void onBlockStripped(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state) {
		if (player == null || level == null || pos == null || state == null) return;
		if (player.isCreative()) return;
		PlayerQuestState questState = stateFor(player);
		boolean changed = questState.addStripped(state);
		if (changed) markProgressChanged(player);
	}

	private static void onBlockBroken(ServerPlayer player, ServerLevel level, BlockPos pos, BlockState state) {
		if (player == null || level == null || pos == null || state == null) return;
		if (player.isCreative()) {
			return;
		}
		if (ChunkDataAPIManager.isPlayerPlacedBlock(level, pos)) return;
		PlayerQuestState questState = stateFor(player);
		boolean changed = questState.addBroken(state);
		if (changed) markProgressChanged(player);
	}

	private static void handleTurnIn(ServerPlayer player, String questId) {
		String normalizedQuestId = questId == null ? "" : questId.trim().toLowerCase(Locale.ROOT);
		if (player == null || normalizedQuestId.isBlank()) return;
		PlayerQuestState state = stateFor(player);
		QuestRecord quest = state.quest(normalizedQuestId);
		if (quest == null || !quest.isComplete()) return;
		awardRewards(player, quest);
		player.level().playSound(
			null,
			player.getX(),
			player.getY(),
			player.getZ(),
			SoundEvents.PLAYER_LEVELUP,
			SoundSource.PLAYERS,
			1.0F,
			1.0F
		);
		state.removeQuest(quest.definitionId());
		markProgressChanged(player);
		sendImmediately(player, state);
	}

	private static void awardRewards(ServerPlayer player, QuestRecord quest) {
		if (player == null || quest == null) return;
		QuestDifficulty difficulty = quest.difficulty();
		double rewardMultiplier = quest.rewardMultiplier();
		int vanillaExperience = scaleDiscreteReward(difficulty.experienceReward(), rewardMultiplier);
		int madokuLevelsExperience = scaleDiscreteReward(difficulty.levelsXpReward(), rewardMultiplier);
		int essence = scaleDiscreteReward(difficulty.essenceReward(), rewardMultiplier);
		player.giveExperiencePoints(vanillaExperience);
		QuestRewardAPIManager.addMadokuLevelsXp(player, madokuLevelsExperience);
		if (essence > 0) {
			giveItemOrDrop(player, new ItemStack(EssenceManager.ESSENCE, essence));
		}

		String tableId = "quest-" + difficulty.id() + "-difficulty";
		List<ItemStack> itemRewards = LootTableAPIManager.generateManagedLootForTable(
			tableId,
			RandomSource.create(),
			rewardMultiplier
		);
		for (ItemStack reward : itemRewards) {
			if (reward != null && !reward.isEmpty()) {
				giveItemOrDrop(player, reward);
			}
		}
	}

	private static int scaleDiscreteReward(int value, double multiplier) {
		if (value <= 0) return 0;
		if (!Double.isFinite(multiplier) || multiplier <= 0.0D) return 0;
		long scaled = Math.round(value * multiplier);
		return scaled >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) scaled;
	}

	private static void giveItemOrDrop(ServerPlayer player, ItemStack reward) {
		if (player == null || reward == null || reward.isEmpty()) return;
		ItemStack remaining = reward.copy();
		if (!player.getInventory().add(remaining) && !remaining.isEmpty()) {
			player.drop(remaining, false);
		}
	}

	private static void prepareAndSync(ServerPlayer player, MinecraftServer server) {
		if (player == null || server == null || server.overworld() == null) return;
		long currentWorldTime = currentWorldTime(server);
		PlayerQuestState state = stateFor(player);
		if (updateForCurrentWorldTime(player, state, currentWorldTime, server)) {
			persistState(player, state);
			DIRTY_PERSISTENCE.remove(player.getUUID());
		}
		DIRTY_SYNCS.remove(player.getUUID());
		scheduleNextAssignment(player, state);
		send(player, state);
	}

	private static PlayerQuestState stateFor(ServerPlayer player) {
		return STATES_BY_PLAYER.computeIfAbsent(player.getUUID(), ignored -> loadState(player));
	}

	private static void flushDirtySyncs(MinecraftServer server) {
		if (DIRTY_SYNCS.isEmpty()) return;
		long currentGameTime = server.overworld().getGameTime();
		for (UUID playerId : List.copyOf(DIRTY_SYNCS)) {
			ServerPlayer player = server.getPlayerList().getPlayer(playerId);
			if (player == null) {
				DIRTY_SYNCS.remove(playerId);
				continue;
			}
			long nextSyncTick = NEXT_PROGRESS_SYNC_TICKS.getOrDefault(playerId, Long.MIN_VALUE);
			if (currentGameTime < nextSyncTick) continue;
			PlayerQuestState state = STATES_BY_PLAYER.get(playerId);
			if (state != null) {
				send(player, state);
				NEXT_PROGRESS_SYNC_TICKS.put(playerId, currentGameTime + PROGRESS_SYNC_INTERVAL_TICKS);
			}
			DIRTY_SYNCS.remove(playerId);
		}
	}

	private static void rebaseForWorldTimeRollback(MinecraftServer server, long currentWorldTime) {
		ASSIGNMENT_SCHEDULE.clear();
		SCHEDULE_BY_PLAYER.clear();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			PlayerQuestState state = stateFor(player);
			if (updateForCurrentWorldTime(player, state, currentWorldTime, server)) {
				persistState(player, state);
				DIRTY_PERSISTENCE.remove(player.getUUID());
				send(player, state);
				DIRTY_SYNCS.remove(player.getUUID());
			}
			scheduleNextAssignment(player, state);
		}
	}

	private static void processDueAssignments(MinecraftServer server, long currentWorldTime) {
		while (!ASSIGNMENT_SCHEDULE.isEmpty()
			&& ASSIGNMENT_SCHEDULE.peek().dueWorldTime() <= currentWorldTime) {
			QuestScheduleEntry schedule = ASSIGNMENT_SCHEDULE.poll();
			if (!schedule.equals(SCHEDULE_BY_PLAYER.get(schedule.playerId()))) continue;
			SCHEDULE_BY_PLAYER.remove(schedule.playerId());
			ServerPlayer player = server.getPlayerList().getPlayer(schedule.playerId());
			if (player == null) continue;
			PlayerQuestState state = STATES_BY_PLAYER.get(schedule.playerId());
			if (state == null || state.lastAssignedWorldTime() == Long.MIN_VALUE) continue;
			if (schedule.cursorWorldTime() != state.lastAssignedWorldTime()
				|| schedule.dueWorldTime() != nextAssignmentWorldTime(state.lastAssignedWorldTime())) {
				continue;
			}
			if (updateForCurrentWorldTime(player, state, currentWorldTime, server)) {
				persistState(player, state);
				DIRTY_PERSISTENCE.remove(player.getUUID());
				send(player, state);
				DIRTY_SYNCS.remove(player.getUUID());
			}
			scheduleNextAssignment(player, state);
		}
	}

	private static boolean updateForCurrentWorldTime(
		ServerPlayer player,
		PlayerQuestState state,
		long currentWorldTime,
		MinecraftServer server
	) {
		if (state.lastAssignedWorldTime() == Long.MIN_VALUE) {
			if (state.quests().isEmpty()) awardInitialMainQuest(player, state);
			state.lastAssignedWorldTime(currentWorldTime);
			return true;
		}
		if (currentWorldTime < state.lastAssignedWorldTime()) {
			state.lastAssignedWorldTime(currentWorldTime);
			return true;
		}
		long elapsedWorldTime = currentWorldTime - state.lastAssignedWorldTime();
		long completedWorldDays = elapsedWorldTime / QUEST_INTERVAL_WORLD_TICKS;
		if (completedWorldDays <= 0L) return false;
		for (long day = 1L; day <= completedWorldDays && !isFull(state); day++) {
			long assignmentWorldTime = state.lastAssignedWorldTime() + day * QUEST_INTERVAL_WORLD_TICKS;
			if (!awardQuest(state, assignmentWorldTime, server, player)) break;
		}
		state.lastAssignedWorldTime(currentWorldTime - elapsedWorldTime % QUEST_INTERVAL_WORLD_TICKS);
		return true;
	}

	private static boolean awardInitialMainQuest(ServerPlayer player, PlayerQuestState state) {
		CategoryDefinition core = CATEGORY_DEFINITIONS.get(0);
		QuestDefinition firstMainQuest = QuestRegistry.firstMainQuest();
		if (!MadokuModuleLifecycleManager.server().isRunning(core.moduleId())
			|| firstMainQuest == null
			|| firstMainQuest.rarity() != QuestRarity.COMMON
			|| count(state, core.id()) >= MAX_QUESTS_PER_CATEGORY) {
			return false;
		}
		if (state.containsDefinition(firstMainQuest.id())) return false;
		state.addQuest(QuestRecord.create(firstMainQuest, QuestDifficulty.EASY));
		return true;
	}

	private static boolean awardQuest(PlayerQuestState state, long assignmentWorldTime, MinecraftServer server, ServerPlayer player) {
		Set<String> assignedQuestIds = state.definitionIds();
		List<CategoryDefinition> available = activeCategoriesWithRoom(state, assignedQuestIds);
		if (available.isEmpty()) return false;
		Random random = new Random(questSeed(player, assignmentWorldTime, server, 0L));
		CategoryDefinition category = available.get(random.nextInt(available.size()));
		QuestAssignment assignment = QuestRegistry.choose(random, category.id(), assignedQuestIds);
		if (assignment == null) return false;
		state.addQuest(QuestRecord.create(assignment.definition(), assignment.difficulty()));
		return true;
	}

	private static long questSeed(ServerPlayer player, long assignmentWorldTime, MinecraftServer server, long salt) {
		return player.getUUID().getMostSignificantBits()
			^ Long.rotateLeft(player.getUUID().getLeastSignificantBits(), 17)
			^ Long.rotateLeft(server.overworld().getSeed(), 29)
			^ assignmentWorldTime * 0x9E3779B97F4A7C15L
			^ salt;
	}

	private static List<CategoryDefinition> activeCategoriesWithRoom(PlayerQuestState state, Set<String> assignedQuestIds) {
		MadokuModuleLifecycleManager lifecycle = MadokuModuleLifecycleManager.server();
		List<CategoryDefinition> available = new ArrayList<>();
		for (CategoryDefinition definition : CATEGORY_DEFINITIONS) {
			if (lifecycle.isRunning(definition.moduleId())
				&& QuestRegistry.hasAvailable(definition.id(), assignedQuestIds)
				&& count(state, definition.id()) < MAX_QUESTS_PER_CATEGORY) {
				available.add(definition);
			}
		}
		return available;
	}

	private static int count(PlayerQuestState state, String categoryId) {
		int count = 0;
		for (QuestRecord quest : state.quests()) {
			QuestDefinition definition = quest.definition();
			if (definition != null && categoryId.equals(definition.categoryId())) count++;
		}
		return count;
	}

	private static int count(List<QuestRecord> quests, String categoryId) {
		int count = 0;
		for (QuestRecord quest : quests) {
			QuestDefinition definition = quest.definition();
			if (definition != null && categoryId.equals(definition.categoryId())) count++;
		}
		return count;
	}

	private static boolean isFull(PlayerQuestState state) {
		return activeCategoriesWithRoom(state, state.definitionIds()).isEmpty();
	}

	private static PlayerQuestState loadState(ServerPlayer player) {
		long lastAssignedWorldTime = Long.MIN_VALUE;
		List<QuestRecord> quests = new ArrayList<>();
		try {
			JsonObject aggregate = PlayerDataAPIManager.getSystemDataForPlayer(player, SYSTEM_ID, "players", "uuid");
			JsonArray entries = aggregate.getAsJsonArray("players");
			if (entries != null && !entries.isEmpty() && entries.get(0).isJsonObject()) {
				JsonObject data = entries.get(0).getAsJsonObject();
				lastAssignedWorldTime = readLong(data, LAST_ASSIGNED_WORLD_TIME, Long.MIN_VALUE);
				JsonElement questElement = data.get(QUESTS);
				if (questElement != null && questElement.isJsonArray()) {
					for (JsonElement element : questElement.getAsJsonArray()) {
						if (!element.isJsonObject() || quests.size() >= MAX_QUESTS_PER_CATEGORY * CATEGORY_DEFINITIONS.size()) continue;
						QuestRecord quest = readQuest(element.getAsJsonObject());
						if (quest == null
							|| containsDefinition(quests, quest.definitionId())
							|| count(quests, quest.definition().categoryId()) >= MAX_QUESTS_PER_CATEGORY) continue;
						quests.add(quest);
					}
				}
			}
		} catch (RuntimeException exception) {
			LOGGER.warn("Failed to load the persisted quest state for {}.", player.getUUID(), exception);
		}
		return new PlayerQuestState(lastAssignedWorldTime, quests);
	}

	private static QuestRecord readQuest(JsonObject source) {
		String id = readString(source, ID, "");
		QuestDefinition definition = QuestRegistry.get(id);
		QuestDifficulty difficulty = QuestDifficulty.fromId(readString(source, DIFFICULTY, ""));
		QuestRarity rarity = QuestRarity.fromId(readString(
			source,
			RARITY,
			definition == null ? QuestRarity.COMMON.id() : definition.rarity().id()
		));
		if (definition == null || difficulty == null || rarity == null) return null;
		int[] progress = new int[definition.objectives().size()];
		JsonElement progressElement = source.get(PROGRESS);
		if (progressElement != null && progressElement.isJsonArray()) {
			JsonArray values = progressElement.getAsJsonArray();
			for (int index = 0; index < progress.length && index < values.size(); index++) {
				progress[index] = clampProgress(values.get(index), difficulty.scaledCount(definition.objectives().get(index).requiredCount()));
			}
		}
		return new QuestRecord(definition.id(), difficulty, rarity, progress);
	}

	private static boolean containsDefinition(List<QuestRecord> quests, String definitionId) {
		for (QuestRecord quest : quests) {
			if (definitionId.equals(quest.definitionId())) return true;
		}
		return false;
	}

	private static int clampProgress(JsonElement element, int requiredCount) {
		try {
			return Math.max(0, Math.min(requiredCount, element.getAsInt()));
		} catch (RuntimeException exception) {
			return 0;
		}
	}

	private static void persistState(ServerPlayer player, PlayerQuestState state) {
		JsonObject data = new JsonObject();
		data.addProperty(LAST_ASSIGNED_WORLD_TIME, state.lastAssignedWorldTime());
		JsonArray quests = new JsonArray();
		for (QuestRecord quest : state.quests()) {
			QuestDefinition definition = quest.definition();
			if (definition == null) continue;
			JsonObject entry = new JsonObject();
			entry.addProperty(ID, definition.id());
			entry.addProperty(CATEGORY, definition.categoryId());
			entry.addProperty(DIFFICULTY, quest.difficulty().id());
			entry.addProperty(RARITY, quest.rarity().id());
			JsonArray progress = new JsonArray();
			for (int value : quest.progress()) progress.add(value);
			entry.add(PROGRESS, progress);
			quests.add(entry);
		}
		data.add(QUESTS, quests);
		PlayerDataAPIManager.setSystemDataForPlayer(player, SYSTEM_ID, data);
	}

	private static void markProgressChanged(ServerPlayer player) {
		DIRTY_PERSISTENCE.add(player.getUUID());
		DIRTY_SYNCS.add(player.getUUID());
	}

	private static void flushDirtyPlayerStates(MinecraftServer server) {
		if (server == null) return;
		for (UUID playerId : List.copyOf(DIRTY_PERSISTENCE)) {
			ServerPlayer player = server.getPlayerList().getPlayer(playerId);
			PlayerQuestState state = STATES_BY_PLAYER.get(playerId);
			if (player != null && state != null) persistState(player, state);
			DIRTY_PERSISTENCE.remove(playerId);
		}
	}

	private static long autosaveBucket(MinecraftServer server) {
		long interval = Math.max(1L, PlayerDataAPIManager.getAutoSaveIntervalTicks());
		return Math.floorDiv(server.overworld().getGameTime(), interval);
	}

	private static void send(ServerPlayer player, PlayerQuestState state) {
		SyncPlayerAPIManager.send(
			player,
			new QuestsPayloadAPIManager(nextAssignmentWorldTime(state.lastAssignedWorldTime()), encodeQuests(state.quests()))
		);
	}

	private static void sendImmediately(ServerPlayer player, PlayerQuestState state) {
		if (player == null || state == null) return;
		send(player, state);
		UUID playerId = player.getUUID();
		DIRTY_SYNCS.remove(playerId);
		NEXT_PROGRESS_SYNC_TICKS.put(playerId, player.level().getGameTime() + PROGRESS_SYNC_INTERVAL_TICKS);
	}

	private static String encodeQuests(List<QuestRecord> quests) {
		JsonArray encoded = new JsonArray();
		for (QuestRecord quest : quests) {
			QuestDefinition definition = quest.definition();
			if (definition == null) continue;
			JsonObject entry = new JsonObject();
			entry.addProperty(ID, definition.id());
			entry.addProperty(CATEGORY, definition.categoryId());
			entry.addProperty(DIFFICULTY, quest.difficulty().id());
			entry.addProperty(RARITY, quest.rarity().id());
			entry.addProperty(TITLE_KEY, definition.titleKey());
			entry.addProperty(DESCRIPTION_KEY, definition.descriptionKey());
			entry.addProperty("display-progress", quest.displayProgress());
			entry.addProperty("display-required", quest.displayRequired());
			entry.addProperty("complete", quest.isComplete());
			JsonArray objectives = new JsonArray();
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				JsonObject objectiveEntry = new JsonObject();
				objectiveEntry.addProperty(SUBCATEGORY, objective.subcategory().id());
				objectiveEntry.addProperty(OBJECTIVE_DESCRIPTION_KEY, objective.descriptionKey());
				objectiveEntry.addProperty(TARGET_KIND, objective.target().kind().name().toLowerCase(Locale.ROOT));
				objectiveEntry.addProperty(TARGET_ID, objective.target().id());
				JsonArray targetIds = new JsonArray();
				for (String targetId : objective.target().ids()) targetIds.add(targetId);
				objectiveEntry.add(TARGET_IDS, targetIds);
				JsonArray displayTargetIds = new JsonArray();
				for (String targetId : objective.displayTargetIds()) displayTargetIds.add(targetId);
				objectiveEntry.add(DISPLAY_TARGET_IDS, displayTargetIds);
				objectiveEntry.addProperty(PROGRESS_VALUE, quest.progress()[index]);
				objectiveEntry.addProperty(REQUIRED_VALUE, quest.requiredCount(definition, index));
				objectives.add(objectiveEntry);
			}
			entry.add(OBJECTIVES, objectives);
			encoded.add(entry);
		}
		return encoded.toString();
	}

	private static boolean matchesBlock(QuestTarget target, BlockState state) {
		if (target.kind() == QuestTarget.Kind.TAG) {
			ResourceLocation identifier = ResourceLocation.tryParse(target.id());
			return identifier != null && state.is(TagKey.create(Registries.BLOCK, identifier));
		}
		ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
		if (blockId == null) return false;
		for (String targetId : target.ids()) {
			ResourceLocation identifier = ResourceLocation.tryParse(targetId);
			if (identifier != null && identifier.equals(blockId)) return true;
		}
		return false;
	}

	private static boolean matchesItem(QuestTarget target, Item item) {
		if (item == null) return false;
		if (target.kind() == QuestTarget.Kind.TAG) {
			ResourceLocation identifier = ResourceLocation.tryParse(target.id());
			if (identifier == null) return false;
			return BuiltInRegistries.ITEM.wrapAsHolder(item).is(TagKey.create(Registries.ITEM, identifier));
		}
		ResourceLocation itemId = BuiltInRegistries.ITEM.getKey(item);
		if (itemId == null) return false;
		for (String targetId : target.ids()) {
			ResourceLocation identifier = ResourceLocation.tryParse(targetId);
			if (identifier != null && identifier.equals(itemId)) return true;
		}
		return false;
	}

	private static ResourceLocation targetIdentifier(String value) {
		if (value == null || value.isBlank()) return null;
		String normalized = value.trim().toLowerCase(Locale.ROOT);
		return TARGET_IDENTIFIERS.computeIfAbsent(normalized, ResourceLocation::tryParse);
	}

	private static final class KillMatchContext {
		private final LivingEntity entity;
		private final ResourceLocation entityTypeId;
		private boolean variantResolved;
		private ResourceLocation variantId;

		private KillMatchContext(LivingEntity entity) {
			this.entity = entity;
			this.entityTypeId = entity == null ? null : BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
		}

		private boolean matches(QuestTarget target) {
			if (target == null || entity == null) return false;
			boolean matchesTarget;
			if (target.kind() == QuestTarget.Kind.TAG) {
				ResourceLocation identifier = targetIdentifier(target.id());
				matchesTarget = identifier != null
					&& entity.getType().is(TagKey.create(Registries.ENTITY_TYPE, identifier));
			} else {
				if (entityTypeId == null) return false;
				matchesTarget = false;
				for (String targetId : target.ids()) {
					if (entityTypeId.equals(targetIdentifier(targetId))) {
						matchesTarget = true;
						break;
					}
				}
			}
			if (!matchesTarget) return false;
			if (target.variantId().isBlank()) return true;

			ResourceLocation expectedVariantId = targetIdentifier(target.variantId());
			if (expectedVariantId == null) return false;
			if (!variantResolved) {
				variantResolved = true;
				variantId = EntityVariantAPIManager.resolveVariant(entity)
					.map(identity -> identity.variantId())
					.orElse(null);
			}
			return expectedVariantId.equals(variantId)
				|| (variantId != null
					&& expectedVariantId.getNamespace().equals(variantId.getNamespace())
					&& variantId.getPath().startsWith(expectedVariantId.getPath() + "/"));
		}
	}

	private static void scheduleNextAssignment(ServerPlayer player, PlayerQuestState state) {
		if (player == null || state == null || state.lastAssignedWorldTime() == Long.MIN_VALUE) return;
		long dueWorldTime = nextAssignmentWorldTime(state.lastAssignedWorldTime());
		QuestScheduleEntry previous = SCHEDULE_BY_PLAYER.remove(player.getUUID());
		if (previous != null) ASSIGNMENT_SCHEDULE.remove(previous);
		if (dueWorldTime == Long.MAX_VALUE) return;
		QuestScheduleEntry next = new QuestScheduleEntry(
			player.getUUID(),
			dueWorldTime,
			state.lastAssignedWorldTime()
		);
		SCHEDULE_BY_PLAYER.put(player.getUUID(), next);
		ASSIGNMENT_SCHEDULE.add(next);
	}

	private static void removeScheduledAssignment(UUID playerId) {
		if (playerId == null) return;
		QuestScheduleEntry scheduled = SCHEDULE_BY_PLAYER.remove(playerId);
		if (scheduled != null) ASSIGNMENT_SCHEDULE.remove(scheduled);
	}

	private static long nextAssignmentWorldTime(long lastAssignedWorldTime) {
		if (lastAssignedWorldTime == Long.MIN_VALUE || lastAssignedWorldTime >= Long.MAX_VALUE - QUEST_INTERVAL_WORLD_TICKS) {
			return Long.MAX_VALUE;
		}
		return lastAssignedWorldTime + QUEST_INTERVAL_WORLD_TICKS;
	}

	private static long currentWorldTime(MinecraftServer server) {
		return Math.max(0L, TimeAPIManager.getCurrentAbsoluteDayTime(server == null ? null : server.overworld()));
	}

	private static void pruneKillAttributions(long currentGameTime) {
		while (!KILL_ATTRIBUTION_EXPIRIES.isEmpty()
			&& KILL_ATTRIBUTION_EXPIRIES.peek().expiresAtTick() <= currentGameTime) {
			KillAttribution expired = KILL_ATTRIBUTION_EXPIRIES.poll();
			if (KILL_ATTRIBUTIONS.get(expired.victimId()) == expired) {
				KILL_ATTRIBUTIONS.remove(expired.victimId());
			}
		}
	}

	private static long safeAdd(long value, long addition) {
		return value >= Long.MAX_VALUE - addition ? Long.MAX_VALUE : value + addition;
	}

	private static String readString(JsonObject source, String key, String fallback) {
		try {
			return source != null && source.has(key) ? source.get(key).getAsString() : fallback;
		} catch (RuntimeException exception) {
			return fallback;
		}
	}

	private static long readLong(JsonObject source, String key, long fallback) {
		try {
			return source != null && source.has(key) ? source.get(key).getAsLong() : fallback;
		} catch (RuntimeException exception) {
			return fallback;
		}
	}

	private record CategoryDefinition(String id, ResourceLocation moduleId) {
	}

	private record KillAttribution(UUID victimId, UUID playerId, long expiresAtTick) {
	}

	private static final class QuestRecord {
		private final String definitionId;
		private final QuestDifficulty difficulty;
		private final QuestRarity rarity;
		private final int[] progress;

		private QuestRecord(String definitionId, QuestDifficulty difficulty, QuestRarity rarity, int[] progress) {
			this.definitionId = definitionId;
			this.difficulty = difficulty;
			this.rarity = rarity;
			this.progress = progress;
		}

		private static QuestRecord create(QuestDefinition definition, QuestDifficulty difficulty) {
			return new QuestRecord(definition.id(), difficulty, definition.rarity(), new int[definition.objectives().size()]);
		}

		private QuestDefinition definition() {
			return QuestRegistry.get(definitionId);
		}

		private String definitionId() {
			return definitionId;
		}

		private int[] progress() {
			return progress;
		}

		private QuestDifficulty difficulty() {
			return difficulty;
		}

		private QuestRarity rarity() {
			return rarity;
		}

		private double rewardMultiplier() {
			QuestDefinition definition = definition();
			if (definition == null) return 1.0D;
		EnumSet<QuestSubcategory> appliedSubcategories = EnumSet.noneOf(QuestSubcategory.class);
			double subcategoryMultiplier = 1.0D;
			for (QuestObjective objective : definition.objectives()) {
				if (objective == null || objective.subcategory() == null || !appliedSubcategories.add(objective.subcategory())) {
					continue;
				}
				subcategoryMultiplier += objective.subcategory().rewardMultiplier() - 1.0D;
			}
			return Math.max(1.0D, subcategoryMultiplier + rarity.rewardMultiplier() - 1.0D);
		}

		private int requiredCount(QuestDefinition definition, int index) {
			return difficulty.scaledCount(definition.objectives().get(index).requiredCount());
		}

		private boolean addBroken(BlockState state) {
			QuestDefinition definition = definition();
			if (definition == null) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.BREAK) continue;
				int required = requiredCount(definition, index);
				boolean matches = matchesBlock(objective.target(), state);
				if (progress[index] >= required || !matches) continue;
				progress[index]++;
				changed = true;
			}
			return changed;
		}

		private boolean addStripped(BlockState state) {
			QuestDefinition definition = definition();
			if (definition == null) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.STRIP) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchesBlock(objective.target(), state)) continue;
				progress[index]++;
				changed = true;
			}
			return changed;
		}

		private boolean addCollected(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.COLLECT) continue;
				int required = requiredCount(definition, index);
				boolean matches = matchesItem(objective.target(), item);
				if (progress[index] >= required || !matches) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean addCrafted(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.CRAFTING) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchesItem(objective.target(), item)) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean addEnchanted(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.ENCHANT) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchesItem(objective.target(), item)) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean addSmelted(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.SMELT) continue;
				int required = requiredCount(definition, index);
				boolean matches = matchesItem(objective.target(), item);
				if (progress[index] >= required || !matches) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean addUsed(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.USE) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchesItem(objective.target(), item)) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean addHarvested(Item item, int amount) {
			QuestDefinition definition = definition();
			if (definition == null || amount <= 0) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.HARVEST) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchesItem(objective.target(), item)) continue;
				int next = (int) Math.min(required, (long) progress[index] + amount);
				changed |= next != progress[index];
				progress[index] = next;
			}
			return changed;
		}

		private boolean hasMatchingKillObjective(KillMatchContext matchContext) {
			QuestDefinition definition = definition();
			if (definition == null || matchContext == null) return false;
			for (QuestObjective objective : definition.objectives()) {
				if (objective.subcategory() == QuestSubcategory.KILL && matchContext.matches(objective.target())) {
					return true;
				}
			}
			return false;
		}

		private boolean addKilled(KillMatchContext matchContext) {
			QuestDefinition definition = definition();
			if (definition == null || matchContext == null) return false;
			boolean changed = false;
			for (int index = 0; index < definition.objectives().size(); index++) {
				QuestObjective objective = definition.objectives().get(index);
				if (objective.subcategory() != QuestSubcategory.KILL) continue;
				int required = requiredCount(definition, index);
				if (progress[index] >= required || !matchContext.matches(objective.target())) continue;
				progress[index]++;
				changed = true;
			}
			return changed;
		}

		private int displayProgress() {
			QuestDefinition definition = definition();
			if (definition == null || progress.length == 0) return 0;
			int displayRequired = displayRequired();
			if (displayRequired <= 0) return 0;
			double lowestRatio = 1.0D;
			for (int index = 0; index < progress.length; index++) {
				int required = requiredCount(definition, index);
				if (required <= 0) continue;
				int objectiveProgress = Math.min(progress[index], required);
				lowestRatio = Math.min(lowestRatio, (double) objectiveProgress / required);
			}
			return Math.max(0, Math.min(displayRequired, (int) Math.floor(lowestRatio * displayRequired)));
		}

		private int displayRequired() {
			QuestDefinition definition = definition();
			if (definition == null || definition.objectives().isEmpty()) return 0;
			int maximum = 0;
			for (int index = 0; index < definition.objectives().size(); index++) {
				maximum = Math.max(maximum, requiredCount(definition, index));
			}
			return maximum;
		}

		private boolean isComplete() {
			QuestDefinition definition = definition();
			if (definition == null || progress.length != definition.objectives().size()) return false;
			for (int index = 0; index < progress.length; index++) {
				if (progress[index] < requiredCount(definition, index)) return false;
			}
			return true;
		}
	}

	private record QuestScheduleEntry(UUID playerId, long dueWorldTime, long cursorWorldTime) {
	}

	private static final class PlayerQuestState {
		private long lastAssignedWorldTime;
		private final List<QuestRecord> quests;
		private final Map<String, QuestRecord> questsById;

		private PlayerQuestState(long lastAssignedWorldTime, List<QuestRecord> quests) {
			this.lastAssignedWorldTime = lastAssignedWorldTime;
			this.quests = quests;
			this.questsById = new HashMap<>();
			for (QuestRecord quest : quests) this.questsById.put(quest.definitionId(), quest);
		}

		private long lastAssignedWorldTime() { return lastAssignedWorldTime; }
		private void lastAssignedWorldTime(long value) { lastAssignedWorldTime = value; }
		private List<QuestRecord> quests() { return quests; }
		private void addQuest(QuestRecord quest) {
			if (quest == null || questsById.containsKey(quest.definitionId())) return;
			quests.add(quest);
			questsById.put(quest.definitionId(), quest);
		}
		private QuestRecord quest(String definitionId) { return questsById.get(definitionId); }
		private void removeQuest(String definitionId) {
			QuestRecord quest = questsById.remove(definitionId);
			if (quest != null) quests.remove(quest);
		}
		private boolean containsDefinition(String definitionId) { return questsById.containsKey(definitionId); }
		private Set<String> definitionIds() {
			return new HashSet<>(questsById.keySet());
		}

		private boolean addBroken(BlockState state) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addBroken(state);
			return changed;
		}

		private boolean addStripped(BlockState state) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addStripped(state);
			return changed;
		}

		private boolean addCollected(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addCollected(item, amount);
			return changed;
		}

		private boolean addCrafted(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addCrafted(item, amount);
			return changed;
		}

		private boolean addEnchanted(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addEnchanted(item, amount);
			return changed;
		}

		private boolean addSmelted(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addSmelted(item, amount);
			return changed;
		}

		private boolean addUsed(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addUsed(item, amount);
			return changed;
		}

		private boolean addHarvested(Item item, int amount) {
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addHarvested(item, amount);
			return changed;
		}

		private boolean hasMatchingKillObjective(LivingEntity entity) {
			KillMatchContext matchContext = new KillMatchContext(entity);
			for (QuestRecord quest : quests) {
				if (quest.hasMatchingKillObjective(matchContext)) return true;
			}
			return false;
		}

		private boolean addKilled(LivingEntity entity) {
			KillMatchContext matchContext = new KillMatchContext(entity);
			boolean changed = false;
			for (QuestRecord quest : quests) changed |= quest.addKilled(matchContext);
			return changed;
		}
	}
}
