package com.rajat.spinletter;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

import java.util.*;

public class SpinLetterMod implements ModInitializer {

    private static final char[] ALL_LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
    private static final char[] FALLBACK_LETTERS = "GSTCDWPBLOA".toCharArray();
    private static final Random RANDOM = new Random();

    private enum Phase {
        STOPPED,
        WAITING,    // 50s between rounds
        SPINNING,   // 3s letter roulette animation
        COUNTDOWN,  // 10s to find/stand on a matching block
        VANISHED    // 5s with non-matching blocks gone before restoring
    }

    // Active by default so /spinletter start is not needed every time
    private static Phase currentPhase = Phase.WAITING;
    private static int phaseTicks = 50 * 20;

    // Timings (20 ticks = 1 second)
    private static int waitIntervalTicks = 50 * 20;      // 50 seconds
    private static final int SPIN_TICKS = 3 * 20;        // 3 seconds
    private static final int COUNTDOWN_TICKS = 10 * 20;  // 10 seconds
    private static final int VANISHED_TICKS = 5 * 20;    // 5 seconds

    // 1 chunk (16 blocks) + 3 blocks around = 19 blocks horizontally, down to bedrock vertically
    private static int scanRadius = 19;
    private static final int VERTICAL_UP = 16;

    private static char activeLetter = 'G';
    private static char displayLetter = 'G';

    private static final Map<ServerLevel, Map<BlockPos, BlockState>> savedBlocks = new HashMap<>();

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            if (currentPhase == Phase.WAITING && phaseTicks <= 0) {
                phaseTicks = waitIntervalTicks;
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(this::onServerTick);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::restoreAllBlocks);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(Commands.literal("spinletter")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("start")
                    .executes(ctx -> {
                        startGame(ctx.getSource().getServer());
                        ctx.getSource().sendSuccess(() -> Component.literal("§a[SpinLetter] Active! Interval: " + (waitIntervalTicks / 20) + "s, Radius: " + scanRadius + " (1 chunk +3, down to bedrock)."), true);
                        return 1;
                    }))
                .then(Commands.literal("stop")
                    .executes(ctx -> {
                        restoreAllBlocks(ctx.getSource().getServer());
                        currentPhase = Phase.STOPPED;
                        ctx.getSource().sendSuccess(() -> Component.literal("§c[SpinLetter] Stopped and restored all blocks."), true);
                        return 1;
                    }))
                .then(Commands.literal("spinnow")
                    .executes(ctx -> {
                        if (currentPhase == Phase.VANISHED) {
                            restoreAllBlocks(ctx.getSource().getServer());
                        }
                        beginSpin(ctx.getSource().getServer());
                        ctx.getSource().sendSuccess(() -> Component.literal("§e[SpinLetter] Spinning based on inventory, biome, blocks & crafting!"), true);
                        return 1;
                    }))
                .then(Commands.literal("interval")
                    .then(Commands.argument("seconds", IntegerArgumentType.integer(5, 600))
                        .executes(ctx -> {
                            int sec = IntegerArgumentType.getInteger(ctx, "seconds");
                            waitIntervalTicks = sec * 20;
                            if (currentPhase == Phase.WAITING && phaseTicks > waitIntervalTicks) {
                                phaseTicks = waitIntervalTicks;
                            }
                            ctx.getSource().sendSuccess(() -> Component.literal("§b[SpinLetter] Interval set to " + sec + "s."), true);
                            return 1;
                        })))
                .then(Commands.literal("radius")
                    .then(Commands.argument("blocks", IntegerArgumentType.integer(8, 32))
                        .executes(ctx -> {
                            scanRadius = IntegerArgumentType.getInteger(ctx, "blocks");
                            ctx.getSource().sendSuccess(() -> Component.literal("§b[SpinLetter] Scan radius set to " + scanRadius + " blocks."), true);
                            return 1;
                        })))
            );
        });
    }

    private void startGame(MinecraftServer server) {
        restoreAllBlocks(server);
        currentPhase = Phase.WAITING;
        phaseTicks = waitIntervalTicks;
    }

    private void beginSpin(MinecraftServer server) {
        currentPhase = Phase.SPINNING;
        phaseTicks = SPIN_TICKS;
        activeLetter = pickContextualLetter(server);
        displayLetter = activeLetter;
    }

    private char pickContextualLetter(MinecraftServer server) {
        List<ServerPlayer> survivalPlayers = getSurvivalPlayers(server);
        if (survivalPlayers.isEmpty()) {
            return FALLBACK_LETTERS[RANDOM.nextInt(FALLBACK_LETTERS.length)];
        }

        Set<Character> validLetters = new LinkedHashSet<>();
        Set<String> heldItemIds = new HashSet<>();

        for (ServerPlayer player : survivalPlayers) {
            Inventory inv = player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (stack.isEmpty()) continue;

                Item item = stack.getItem();
                String itemPath = BuiltInRegistries.ITEM.getKey(item).getPath();
                String itemName = stack.getHoverName().getString();
                addFirstChar(validLetters, itemPath);
                addFirstChar(validLetters, itemName);
                heldItemIds.add(itemPath.toLowerCase(Locale.ROOT));
            }

            ServerLevel level = player.level();
            BlockPos pPos = player.blockPosition();

            // Check current biome name letters as well
            Holder<Biome> biomeHolder = level.getBiome(pPos);
            biomeHolder.unwrapKey().ifPresent(key -> addFirstChar(validLetters, key.location().getPath()));

            // Check blocks from bedrock up to playerY + VERTICAL_UP within scanRadius
            int minY = level.getMinY();
            int maxY = Math.min(level.getMaxY() - 1, pPos.getY() + VERTICAL_UP);
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

            for (int x = pPos.getX() - scanRadius; x <= pPos.getX() + scanRadius; x++) {
                for (int z = pPos.getZ() - scanRadius; z <= pPos.getZ() + scanRadius; z++) {
                    for (int y = minY; y <= maxY; y++) {
                        cursor.set(x, y, z);
                        BlockState state = level.getBlockState(cursor);
                        if (state.isAir()) continue;
                        Block block = state.getBlock();
                        addFirstChar(validLetters, BuiltInRegistries.BLOCK.getKey(block).getPath());
                        addFirstChar(validLetters, block.getName().getString());
                    }
                }
            }
        }

        // Check recipe outputs that can be crafted with held items
        for (RecipeHolder<?> holder : server.getRecipeManager().getRecipes()) {
            ItemStack result = holder.value().getResultItem(server.registryAccess());
            if (!result.isEmpty() && canPotentiallyCraftFromInventory(result, heldItemIds)) {
                addFirstChar(validLetters, BuiltInRegistries.ITEM.getKey(result.getItem()).getPath());
                addFirstChar(validLetters, result.getHoverName().getString());
            }
        }

        // Prefer letters that correspond to actual blocks/items/biomes available
        List<Character> candidates = new ArrayList<>();
        for (char c : ALL_LETTERS) {
            if (validLetters.contains(c) && hasAnyBlockStartingWith(server, survivalPlayers, c)) {
                candidates.add(c);
            }
        }

        if (!candidates.isEmpty()) {
            return candidates.get(RANDOM.nextInt(candidates.size()));
        }
        if (!validLetters.isEmpty()) {
            List<Character> invOrBiomeList = new ArrayList<>(validLetters);
            return invOrBiomeList.get(RANDOM.nextInt(invOrBiomeList.size()));
        }
        return FALLBACK_LETTERS[RANDOM.nextInt(FALLBACK_LETTERS.length)];
    }

    private boolean canPotentiallyCraftFromInventory(ItemStack result, Set<String> heldItemIds) {
        if (heldItemIds.isEmpty()) return false;
        String resPath = BuiltInRegistries.ITEM.getKey(result.getItem()).getPath();
        for (String held : heldItemIds) {
            if (held.contains("log") || held.contains("planks") || held.contains("cobblestone")
                || held.contains("stone") || held.contains("stick") || held.contains("ingot")
                || held.contains("wool") || held.contains("sand")) {
                if (!resPath.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasAnyBlockStartingWith(MinecraftServer server, List<ServerPlayer> players, char letter) {
        for (ServerPlayer player : players) {
            ServerLevel level = player.level();
            BlockPos pPos = player.blockPosition();
            int minY = level.getMinY();
            int maxY = Math.min(level.getMaxY() - 1, pPos.getY() + VERTICAL_UP);
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

            for (int x = pPos.getX() - scanRadius; x <= pPos.getX() + scanRadius; x++) {
                for (int z = pPos.getZ() - scanRadius; z <= pPos.getZ() + scanRadius; z++) {
                    for (int y = minY; y <= maxY; y++) {
                        cursor.set(x, y, z);
                        BlockState state = level.getBlockState(cursor);
                        if (!state.isAir() && startsWithLetter(state.getBlock(), letter)) {
                            return true;
                        }
                    }
                }
            }
        }
        for (ServerPlayer player : players) {
            Inventory inv = player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (!stack.isEmpty() && stack.getItem() instanceof BlockItem blockItem) {
                    if (startsWithLetter(blockItem.getBlock(), letter)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void addFirstChar(Set<Character> set, String text) {
        if (text == null || text.isEmpty()) return;
        for (int i = 0; i < text.length(); i++) {
            char ch = Character.toUpperCase(text.charAt(i));
            if (ch >= 'A' && ch <= 'Z') {
                set.add(ch);
                return;
            }
        }
    }

    private List<ServerPlayer> getSurvivalPlayers(MinecraftServer server) {
        List<ServerPlayer> list = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.gameMode.getGameModeForPlayer() == GameType.SURVIVAL) {
                list.add(player);
            }
        }
        return list;
    }

    private void onServerTick(MinecraftServer server) {
        if (currentPhase == Phase.STOPPED) return;
        if (getSurvivalPlayers(server).isEmpty()) return;

        phaseTicks--;

        switch (currentPhase) {
            case WAITING -> {
                if (phaseTicks <= 0) {
                    beginSpin(server);
                } else if (phaseTicks % 20 == 0) {
                    int secLeft = phaseTicks / 20;
                    if (secLeft <= 5 || secLeft == 10 || secLeft == 25 || secLeft == 50) {
                        sendActionBar(server, "§7Next letter spin in §e" + secLeft + "s");
                    }
                }
            }

            case SPINNING -> {
                if (phaseTicks % 3 == 0) {
                    displayLetter = ALL_LETTERS[RANDOM.nextInt(ALL_LETTERS.length)];
                    sendTitle(server, "§e§l[ " + displayLetter + " ]", "§7Spinning letter...", 0, 10, 0);
                    playSound(server, SoundEvents.UI_BUTTON_CLICK.value(), 0.5f, 1.5f);
                }
                if (phaseTicks <= 0) {
                    currentPhase = Phase.COUNTDOWN;
                    phaseTicks = COUNTDOWN_TICKS;
                    sendTitle(server, "§a§lLETTER: " + activeLetter, "§fUse/stand on §e" + activeLetter + " §fblock/item! Gone in 10s", 0, 30, 10);
                    playSound(server, SoundEvents.PLAYER_LEVELUP, 1.0f, 1.2f);
                }
            }

            case COUNTDOWN -> {
                if (phaseTicks % 20 == 0 && phaseTicks > 0) {
                    int secLeft = phaseTicks / 20;
                    String color = secLeft <= 3 ? "§c§l" : "§e§l";
                    sendActionBar(server, "§fLetter: §a§l" + activeLetter + " §8| §fBlocks gone in " + color + secLeft + "s");
                    if (secLeft <= 5) {
                        sendTitle(server, "§a§l" + activeLetter, "§cGone in " + secLeft + "s!", 0, 22, 0);
                        playSound(server, SoundEvents.NOTE_BLOCK_HAT.value(), 0.8f, 1.0f + (5 - secLeft) * 0.15f);
                    }
                }
                if (phaseTicks <= 0) {
                    vanishNonMatchingBlocks(server);
                    currentPhase = Phase.VANISHED;
                    phaseTicks = VANISHED_TICKS;
                    sendTitle(server, "§c§lGONE!", "§7Only §a" + activeLetter + " §7blocks remain! Back in 5s", 0, 30, 10);
                    playSound(server, SoundEvents.ENDERMAN_TELEPORT, 1.0f, 0.7f);
                }
            }

            case VANISHED -> {
                if (phaseTicks % 20 == 0 && phaseTicks > 0) {
                    int secLeft = phaseTicks / 20;
                    sendActionBar(server, "§cNon-" + activeLetter + " blocks vanished! §aRestoring in " + secLeft + "s...");
                }
                if (phaseTicks <= 0) {
                    restoreAllBlocks(server);
                    currentPhase = Phase.WAITING;
                    phaseTicks = waitIntervalTicks;
                    sendTitle(server, "§a§lBLOCKS BACK!", "§7Next spin in " + (waitIntervalTicks / 20) + "s", 0, 25, 10);
                    playSound(server, SoundEvents.BEACON_ACTIVATE, 0.8f, 1.3f);
                }
            }
        }
    }

    private void vanishNonMatchingBlocks(MinecraftServer server) {
        savedBlocks.clear();
        char target = Character.toUpperCase(activeLetter);

        for (ServerLevel level : server.getAllLevels()) {
            List<ServerPlayer> survivalPlayers = new ArrayList<>();
            for (ServerPlayer p : level.players()) {
                if (p.gameMode.getGameModeForPlayer() == GameType.SURVIVAL) {
                    survivalPlayers.add(p);
                }
            }
            if (survivalPlayers.isEmpty()) continue;

            Map<BlockPos, BlockState> levelMap = new HashMap<>();
            Set<Long> visited = new HashSet<>();

            // Scan from world bottom (bedrock) up to playerY + VERTICAL_UP
            int minY = level.getMinY();

            for (ServerPlayer player : survivalPlayers) {
                BlockPos center = player.blockPosition();
                int cX = center.getX();
                int cY = center.getY();
                int cZ = center.getZ();

                int maxY = Math.min(level.getMaxY() - 1, cY + VERTICAL_UP);

                BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

                for (int x = cX - scanRadius; x <= cX + scanRadius; x++) {
                    for (int z = cZ - scanRadius; z <= cZ + scanRadius; z++) {
                        for (int y = minY; y <= maxY; y++) {
                            long packed = BlockPos.asLong(x, y, z);
                            if (!visited.add(packed)) continue;

                            cursor.set(x, y, z);
                            BlockState state = level.getBlockState(cursor);
                            if (state.isAir()) continue;

                            Block block = state.getBlock();
                            if (block == Blocks.BEDROCK || block instanceof EntityBlock) continue;

                            if (!startsWithLetter(block, target)) {
                                BlockPos immutablePos = cursor.immutable();
                                levelMap.put(immutablePos, state);
                                level.setBlock(immutablePos, Blocks.AIR.defaultBlockState(), 2);
                            }
                        }
                    }
                }
            }

            if (!levelMap.isEmpty()) {
                savedBlocks.put(level, levelMap);
            }
        }
    }

    private void restoreAllBlocks(MinecraftServer server) {
        if (savedBlocks.isEmpty()) return;

        for (Map.Entry<ServerLevel, Map<BlockPos, BlockState>> entry : savedBlocks.entrySet()) {
            ServerLevel level = entry.getKey();
            List<ServerPlayer> levelPlayers = level.players();

            for (Map.Entry<BlockPos, BlockState> blockEntry : entry.getValue().entrySet()) {
                BlockPos pos = blockEntry.getKey();
                BlockState savedState = blockEntry.getValue();

                if (isInsidePlayerSafeSpace(pos, levelPlayers)) {
                    continue;
                }

                if (isDangerousAbovePlayer(pos, savedState, levelPlayers)) {
                    continue;
                }

                if (level.getBlockState(pos).isAir()) {
                    level.setBlock(pos, savedState, 2);
                }
            }
        }
        savedBlocks.clear();
    }

    private boolean isInsidePlayerSafeSpace(BlockPos pos, List<ServerPlayer> players) {
        for (ServerPlayer player : players) {
            BlockPos pPos = player.blockPosition();
            int dx = Math.abs(pos.getX() - pPos.getX());
            int dz = Math.abs(pos.getZ() - pPos.getZ());
            int dy = pos.getY() - pPos.getY();

            if (dx <= 1 && dz <= 1 && dy >= 0 && dy <= 2) {
                return true;
            }
        }
        return false;
    }

    private boolean isDangerousAbovePlayer(BlockPos pos, BlockState state, List<ServerPlayer> players) {
        Block block = state.getBlock();
        boolean isGravityOrLava = (block instanceof FallingBlock)
            || (block == Blocks.LAVA)
            || state.getFluidState().is(Fluids.LAVA)
            || state.getFluidState().is(Fluids.FLOWING_LAVA);

        if (!isGravityOrLava) return false;

        for (ServerPlayer player : players) {
            BlockPos pPos = player.blockPosition();
            int dx = Math.abs(pos.getX() - pPos.getX());
            int dz = Math.abs(pos.getZ() - pPos.getZ());

            if (dx <= 2 && dz <= 2 && pos.getY() >= pPos.getY()) {
                return true;
            }
        }
        return false;
    }

    private boolean startsWithLetter(Block block, char targetUpper) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        String path = id.getPath();
        if (!path.isEmpty() && Character.toUpperCase(path.charAt(0)) == targetUpper) {
            return true;
        }
        String translated = block.getName().getString();
        return !translated.isEmpty() && Character.toUpperCase(translated.charAt(0)) == targetUpper;
    }

    private void sendTitle(MinecraftServer server, String title, String subtitle, int fadeIn, int stay, int fadeOut) {
        ClientboundSetTitlesAnimationPacket anim = new ClientboundSetTitlesAnimationPacket(fadeIn, stay, fadeOut);
        ClientboundSetTitleTextPacket titlePkt = new ClientboundSetTitleTextPacket(Component.literal(title));
        ClientboundSetSubtitleTextPacket subPkt = new ClientboundSetSubtitleTextPacket(Component.literal(subtitle));

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.connection.send(anim);
            player.connection.send(titlePkt);
            player.connection.send(subPkt);
        }
    }

    private void sendActionBar(MinecraftServer server, String text) {
        Component msg = Component.literal(text);
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.sendSystemMessage(msg, true);
        }
    }

    private void playSound(MinecraftServer server, net.minecraft.sounds.SoundEvent sound, float volume, float pitch) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            player.level().playSound(null, player.getX(), player.getY(), player.getZ(), sound, SoundSource.MASTER, volume, pitch);
        }
    }
}
