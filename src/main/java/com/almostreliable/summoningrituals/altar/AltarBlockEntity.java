package com.almostreliable.summoningrituals.altar;

import com.almostreliable.summoningrituals.SummoningRituals;
import com.almostreliable.summoningrituals.altar.base.TickableBlockEntity;
import com.almostreliable.summoningrituals.altar.inventory.AltarInventory;
import com.almostreliable.summoningrituals.altar.inventory.AltarInventoryHost;
import com.almostreliable.summoningrituals.compat.AltarObservable;
import com.almostreliable.summoningrituals.core.Constants;
import com.almostreliable.summoningrituals.core.ModRegistration;
import com.almostreliable.summoningrituals.data.SummoningLang;
import com.almostreliable.summoningrituals.data.SummoningLang.LangEntry;
import com.almostreliable.summoningrituals.network.AltarInventorySyncPacket;
import com.almostreliable.summoningrituals.network.AltarRecipeSyncPacket;
import com.almostreliable.summoningrituals.network.PacketHandler;
import com.almostreliable.summoningrituals.recipe.AltarRecipe;
import com.almostreliable.summoningrituals.recipe.container.RecipeInfo;
import com.almostreliable.summoningrituals.recipe.container.RecipeMatch;
import com.almostreliable.summoningrituals.recipe.container.RecipeOutputs;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.context.ContextKeySet;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeMap;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;

public class AltarBlockEntity extends BlockEntity implements TickableBlockEntity, AltarInventoryHost {

    public static final AltarObservable SUMMONING_START = new AltarObservable();
    public static final AltarObservable SUMMONING_COMPLETE = new AltarObservable();
    public static final String SACRIFICE_TAG = SummoningRituals.getRL("marker").toString();
    private static final ContextKeySet CONTEXT_KEY_SET = new ContextKeySet.Builder()
        .required(LootContextParams.BLOCK_STATE)
        .required(LootContextParams.BLOCK_ENTITY)
        .required(LootContextParams.ORIGIN)
        .build();

    private final AltarInventory inventory;

    @Nullable
    private RecipeInfo currentRecipeInfo;
    @Nullable
    private ServerPlayer invokingPlayer;
    private int recipeProgress;
    private int recipeTime;

    // client render animation
    private long craftStartTick = -1;
    private long resetStartTick = -1;
    private float lastWaveAnchor;

    public AltarBlockEntity(BlockPos pos, BlockState state) {
        super(ModRegistration.ALTAR_BLOCK_ENTITY.get(), pos, state);
        this.inventory = new AltarInventory(this);
    }

    @Override
    protected void saveAdditional(ValueOutput output) {
        super.saveAdditional(output);
        inventory.save(output.child(Constants.INVENTORY));
    }

    @Override
    protected void loadAdditional(ValueInput input) {
        super.loadAdditional(input);
        input.child(Constants.INVENTORY).ifPresent(inventory::load);
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        return saveCustomOnly(registries);
    }

    @Override
    public void preRemoveSideEffects(BlockPos pos, BlockState state) {
        if (level instanceof ServerLevel serverLevel) {
            inventory.dropContents(serverLevel, pos);
        }

        super.preRemoveSideEffects(pos, state);
    }

    @Override
    public void tick(ServerLevel level) {
        if (currentRecipeInfo == null) return;

        if (recipeProgress >= recipeTime) {
            var recipe = currentRecipeInfo.getRecipe();
            if (inventory.consumeRecipeInputs(recipe)) {
                recipe.invokeCommands(level, worldPosition, invokingPlayer);
                var itemOutputs = recipe.spawnOutputs(level, worldPosition, RecipeOutputs::itemOutputs);
                var entityOutputs = recipe.spawnOutputs(level, worldPosition, RecipeOutputs::entityOutputs);
                var recipeInfo = RecipeInfo.outputInfo(currentRecipeInfo, itemOutputs, entityOutputs);
                SUMMONING_COMPLETE.invoke(this, recipeInfo, invokingPlayer);
                playOptionalPlayerSound(level, invokingPlayer, false, SoundEvents.EXPERIENCE_ORB_PICKUP);
            } else {
                sendOptionalPlayerMessage(invokingPlayer, false, SummoningLang.MISSING_INPUTS, ChatFormatting.RED);
            }

            reset(level);
            return;
        }

        recipeProgress++;
        syncAltarRecipeProgress(level);
    }

    @Override
    public void onInventoryChanged() {
        if (!(level instanceof ServerLevel serverLevel)) return;

        setChanged();
        var updateTag = getUpdateTag(serverLevel.registryAccess());
        var syncPacket = new AltarInventorySyncPacket(worldPosition, updateTag);
        PacketHandler.sendToTrackingChunk(serverLevel, worldPosition, syncPacket);
    }

    private void removeLastInsertedItem() {
        inventory.removeLastInsertedItem();
    }

    @Override
    public void spawnItemAboveAltar(ItemStack stack) {
        if (!(level instanceof ServerLevel serverLevel)) return;

        var itemEntity = new ItemEntity(level, 0, 0, 0, stack);
        var pos = Vec3.atCenterOf(worldPosition.above());
        itemEntity.setPos(pos);
        serverLevel.addFreshEntity(itemEntity);
    }

    @Override
    public InsertionResult handleItemInsertion(@Nullable ServerPlayer player, ItemStack stack, boolean simulate) {
        var rejected = new InsertionResult(stack, false);
        if (!(level instanceof ServerLevel serverLevel)) return rejected;

        if (currentRecipeInfo != null) {
            sendOptionalPlayerMessage(player, simulate, SummoningLang.IN_PROGRESS, ChatFormatting.YELLOW);
            return rejected;
        }

        if (player != null && player.isShiftKeyDown()) {
            removeLastInsertedItem();
            return rejected;
        }

        var recipeMap = serverLevel.recipeAccess().recipeMap();
        RecipeMatch matchResult = null;
        if (AltarRecipe.isInitiator(recipeMap, stack.getItem())) {
            matchResult = handleInitiatorInsertion(serverLevel, player, stack, simulate);
            if (matchResult.getInteractionRemainder() != null) {
                return new InsertionResult(matchResult.getInteractionRemainder(), true);
            }
        }

        if (AltarRecipe.isInput(recipeMap, stack.getItem())) {
            var remainder = handleInputInsertion(serverLevel, player, stack, simulate);
            return new InsertionResult(remainder, false);
        }

        if (!simulate && matchResult != null && matchResult.hasIssue()) {
            // if this is true, the item wasn't an input and the initiator insertion failed
            playOptionalPlayerSound(serverLevel, player, false, SoundEvents.CHAIN_BREAK);
            sendOptionalPlayerMessage(player, false, matchResult.getMatchIssue().getIssueMessage(), ChatFormatting.RED);
        }

        return rejected;
    }

    private RecipeMatch handleInitiatorInsertion(
        ServerLevel level, @Nullable ServerPlayer player, ItemStack stack, boolean simulate
    ) {
        var drawHighlights = player != null && !simulate;
        var recipeMatch = getMatchingRecipes(level, player, stack, drawHighlights);
        if (recipeMatch.hasIssue()) return recipeMatch;

        if (!simulate) inventory.setInitiator(stack.copyWithCount(1));
        var remainder = stack.copyWithCount(stack.getCount() - 1);
        remainder = remainder.isEmpty() ? ItemStack.EMPTY : remainder;
        recipeMatch.setInteractionRemainder(remainder);

        if (simulate) return recipeMatch;

        var recipeInfo = recipeMatch.getRecipeInfo();
        if (!SUMMONING_START.invoke(this, recipeInfo, player)) {
            reset(level);
            removeLastInsertedItem();
            return recipeMatch;
        }

        for (var entityInput : recipeInfo.getInputEntities()) {
            entityInput.addTag(SACRIFICE_TAG);
            entityInput.kill(level);
        }

        currentRecipeInfo = recipeInfo;
        invokingPlayer = player;
        recipeTime = recipeInfo.getRecipe().ticks();
        invalidateCapabilities();
        playOptionalPlayerSound(level, player, false, SoundEvents.BEACON_ACTIVATE);
        changeActivityState(true, level);
        syncAltarRecipeStart(level);

        return recipeMatch;
    }

    private ItemStack handleInputInsertion(ServerLevel level, @Nullable ServerPlayer player, ItemStack stack, boolean simulate) {
        var remaining = inventory.insertInputTracked(stack, simulate);
        if (remaining.isEmpty() || stack.getCount() != remaining.getCount()) {
            playOptionalPlayerSound(level, player, simulate, SoundEvents.ITEM_PICKUP);
        }
        return remaining;
    }

    private RecipeMatch getMatchingRecipes(ServerLevel level, @Nullable ServerPlayer player, ItemStack stack, boolean drawHighlights) {
        var altarRecipes = level.recipeAccess().recipeMap().byType(ModRegistration.ALTAR_RECIPE_TYPE.get());
        var recipeHolders = new ArrayList<RecipeHolder<AltarRecipe>>();

        for (var recipeHolder : altarRecipes) {
            var recipe = recipeHolder.value();
            if (recipe.initiator().test(stack) && recipe.matches(inventory, level)) {
                recipeHolders.add(recipeHolder);
            }
        }

        if (recipeHolders.isEmpty()) return RecipeMatch.INVALID_INITIATOR;

        var lootParams = new LootParams.Builder(level)
            .withParameter(LootContextParams.BLOCK_STATE, getBlockState())
            .withParameter(LootContextParams.BLOCK_ENTITY, this)
            .withParameter(LootContextParams.ORIGIN, Vec3.atCenterOf(worldPosition))
            .create(CONTEXT_KEY_SET);
        var lootContext = new LootContext.Builder(lootParams).create(Optional.empty());

        var matchingRecipes = new HashSet<RecipeInfo>();
        for (var recipeHolder : recipeHolders) {
            var recipeId = recipeHolder.id().identifier();
            var recipe = recipeHolder.value();
            var entityInputs = recipe.getSacrifices(worldPosition, recipeId, region -> level.getEntities(player, region));
            if (entityInputs == null) continue;

            var recipeInfo = RecipeInfo.inputInfo(recipeHolder, stack.copy(), entityInputs);

            var blockPatternExtension = recipe.blockPatternExtension();
            if (blockPatternExtension.isPresent()) {
                var blockPattern = blockPatternExtension.get();
                var blockPatternMatch = blockPattern.test(lootContext, false);
                recipeInfo = RecipeInfo.blockPatternInfo(recipeInfo, blockPatternMatch);
            }

            matchingRecipes.add(recipeInfo);
        }
        if (matchingRecipes.isEmpty()) return RecipeMatch.MISSING_SACRIFICES;

        matchingRecipes.removeIf(recipeInfo -> {
            var recipe = recipeInfo.getRecipe();
            return !recipe.conditions().stream().allMatch(condition -> condition.test(lootContext));
        });
        if (matchingRecipes.isEmpty()) return RecipeMatch.FAILED_CONDITIONS;

        matchingRecipes.removeIf(recipeInfo -> {
            var recipe = recipeInfo.getRecipe();
            var blockPattern = recipe.blockPattern();
            var recipes = matchingRecipes.size();

            return blockPattern.filter(p -> !p.test(lootContext, drawHighlights && recipes == 1)).isPresent();
        });
        if (matchingRecipes.isEmpty()) return RecipeMatch.WRONG_PATTERN;

        if (matchingRecipes.size() > 1) return RecipeMatch.MULTI_MATCH;

        return RecipeMatch.of(matchingRecipes);
    }

    private void sendOptionalPlayerMessage(@Nullable ServerPlayer player, boolean simulate, LangEntry langEntry, ChatFormatting color) {
        if (player == null || simulate) return;
        player.sendSystemMessage(langEntry.get().withStyle(color));
    }

    private void playOptionalPlayerSound(ServerLevel level, @Nullable ServerPlayer player, boolean simulate, SoundEvent sound) {
        if (player == null || simulate) return;
        level.playSound(null, worldPosition, sound, SoundSource.BLOCKS, 0.5f, 1f);
    }

    private void reset(ServerLevel level) {
        currentRecipeInfo = null;
        invokingPlayer = null;
        recipeProgress = 0;
        recipeTime = 0;
        invalidateCapabilities();
        changeActivityState(false, level);
        syncAltarRecipeProgress(level);
    }

    private void syncAltarRecipeStart(ServerLevel level) {
        PacketHandler.sendToTrackingChunk(
            level,
            worldPosition,
            new AltarRecipeSyncPacket(worldPosition, Optional.ofNullable(currentRecipeInfo), recipeProgress, recipeTime)
        );
    }

    private void syncAltarRecipeProgress(ServerLevel level) {
        PacketHandler.sendToTrackingChunk(
            level,
            worldPosition,
            new AltarRecipeSyncPacket(worldPosition, Optional.empty(), recipeProgress, recipeTime)
        );
    }

    private void changeActivityState(boolean state, ServerLevel level) {
        var oldState = level.getBlockState(worldPosition);
        if (!oldState.getValue(AltarBlock.ACTIVE).equals(state)) {
            level.setBlockAndUpdate(worldPosition, oldState.setValue(AltarBlock.ACTIVE, state));
        }
    }

    @Nullable
    public ResourceHandler<ItemResource> getCapability(@Nullable Direction ignoredSide) {
        // hidden during rituals, start and reset invalidate the capability caches
        if (remove || currentRecipeInfo != null) return null;
        return inventory;
    }

    @Nullable
    @Override
    public RecipeMap getRecipeMap() {
        if (!(level instanceof ServerLevel serverLevel)) return null;
        return serverLevel.recipeAccess().recipeMap();
    }

    public AltarInventory getInventory() {
        return inventory;
    }

    @Nullable
    public RecipeInfo getCurrentRecipeInfo() {
        return currentRecipeInfo;
    }

    public int getRecipeProgress() {
        return recipeProgress;
    }

    public int getRecipeTime() {
        return recipeTime;
    }

    public void receiveRecipeInfoFromServer(@Nullable RecipeInfo currentRecipeInfo) {
        this.currentRecipeInfo = currentRecipeInfo;
    }

    public void receiveRecipeProgressFromServer(int recipeProgress, int recipeTime) {
        var hasRitualEnded = this.recipeTime > 0 && recipeTime <= 0;
        this.recipeProgress = recipeProgress;
        this.recipeTime = recipeTime;

        if (recipeTime <= 0) {
            craftStartTick = -1;
            if (hasRitualEnded && level != null) {
                // starts the scale-in animation of the remaining inputs
                resetStartTick = level.getGameTime();
            }

            return;
        }

        if (level == null) return;
        var gameTime = level.getGameTime();
        craftStartTick = gameTime - recipeProgress;
    }

    public long getCraftStartTick() {
        return craftStartTick;
    }

    public long getResetStartTick() {
        return resetStartTick;
    }

    public float getLastWaveAnchor() {
        return lastWaveAnchor;
    }

    public void setLastWaveAnchor(float lastWaveAnchor) {
        this.lastWaveAnchor = lastWaveAnchor;
    }
}
