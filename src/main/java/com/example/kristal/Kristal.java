package com.example.kristal;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.RespawnAnchorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class Kristal implements ClientModInitializer {
    private static final int SPAWN_WAIT_TICKS = 20;
    private static final int HIT_RETRY_TICKS = 10;
    private static final int HIT_COOLDOWN_TICKS = 2;
    private static final int TOTEM_PROCESS_TICKS = 2;
    private static final int ANCHOR_STEP_DELAY = 4;

    private static final int MIN_CPS = 1;
    private static final int MAX_CPS = 25;

    private enum ClickButtonMode {
        RMB("RMB", GLFW.GLFW_MOUSE_BUTTON_RIGHT),
        LMB("LMB", GLFW.GLFW_MOUSE_BUTTON_LEFT);

        final String label;
        final int glfwButton;

        ClickButtonMode(String label, int glfwButton) {
            this.label = label;
            this.glfwButton = glfwButton;
        }

        ClickButtonMode next() {
            return this == RMB ? LMB : RMB;
        }
    }

    private enum ClickerMode {
        PULSE,
        HOLD;

        ClickerMode next() {
            return this == PULSE ? HOLD : PULSE;
        }
    }

    private static boolean autoCrystalEnabled = true;
    private static boolean autoAnchorEnabled = true;
    private static boolean autoTotemEnabled = true;
    private static boolean autoClickerEnabled = false;
    private static ClickButtonMode clickButtonMode = ClickButtonMode.RMB;
    private static ClickerMode clickerMode = ClickerMode.PULSE;
    private static int clickerCps = 12;

    private long nextClickTimeMs = 0L;
    private boolean clickPulseActive = false;
    private KeyBinding activeClickKey = null;

    private record ServerPlaced(ServerWorld world, ServerPlayerEntity player, BlockPos crystalCenter, int waitTicks, int hitsLeft, int cooldown) {
        ServerPlaced tickWait() {
            return new ServerPlaced(world, player, crystalCenter, waitTicks - 1, hitsLeft, 0);
        }

        ServerPlaced afterHit() {
            return new ServerPlaced(world, player, crystalCenter, waitTicks, hitsLeft - 1, HIT_COOLDOWN_TICKS);
        }

        ServerPlaced tickCooldown() {
            return new ServerPlaced(world, player, crystalCenter, waitTicks, hitsLeft, cooldown - 1);
        }
    }

    private record ClientPlaced(ClientWorld world, BlockPos crystalCenter, int waitTicks, int hitsLeft, int cooldown) {
        ClientPlaced tickWait() {
            return new ClientPlaced(world, crystalCenter, waitTicks - 1, hitsLeft, 0);
        }

        ClientPlaced afterHit() {
            return new ClientPlaced(world, crystalCenter, waitTicks, hitsLeft - 1, HIT_COOLDOWN_TICKS);
        }

        ClientPlaced tickCooldown() {
            return new ClientPlaced(world, crystalCenter, waitTicks, hitsLeft, cooldown - 1);
        }
    }

    private enum AnchorStep {
        SWITCH_GLOWSTONE,
        CHARGE_ANCHOR,
        WAIT_CHARGE_SYNC,
        SWITCH_TOTEM,
        DETONATE_ANCHOR
    }

    private static class AnchorTask {
        final BlockPos pos;
        final Direction side;
        AnchorStep step = AnchorStep.SWITCH_GLOWSTONE;
        int waitSpawnTicks = 25;
        int stepDelayTicks = ANCHOR_STEP_DELAY;
        int chargeAttempts = 8;
        int detonateAttempts = 3;
        int timeoutTicks = 160;
        int lastSeenCharges = -1;

        AnchorTask(BlockPos pos, Direction side) {
            this.pos = pos;
            this.side = side;
        }
    }

    private enum TotemStep {
        OPEN_INVENTORY,
        SWAP_AND_CLOSE
    }

    private static class TotemTask {
        TotemStep step = TotemStep.OPEN_INVENTORY;
        int ticksRemaining = TOTEM_PROCESS_TICKS;
        boolean swapped = false;
    }

    private record ModuleEntry(
            String name,
            String description,
            BooleanSupplier getter,
            Consumer<Boolean> setter,
            boolean hasClickerControls
    ) {
        boolean isEnabled() {
            return getter.getAsBoolean();
        }

        void toggle() {
            setter.accept(!isEnabled());
        }
    }

    private final List<ServerPlaced> serverQueue = new ArrayList<>();
    private final List<ClientPlaced> clientQueue = new ArrayList<>();
    private AnchorTask activeAnchorTask = null;
    private TotemTask activeTotemTask = null;

    private static final KeyBinding.Category CATEGORY =
            KeyBinding.Category.create(Identifier.of("kristal", "main"));

    private static KeyBinding MENU_KEY;

    private static boolean allowServer(MinecraftServer server) {
        return server != null;
    }

    @Override
    public void onInitializeClient() {
        MENU_KEY = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.kristal.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_P, CATEGORY));

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getEntityWorld().isClient()) return ActionResult.PASS;

            BlockPos clickedPos = hit.getBlockPos();

            if (autoAnchorEnabled && world instanceof ClientWorld && player.getStackInHand(hand).isOf(Items.RESPAWN_ANCHOR)) {
                BlockPos placedPos = clickedPos.offset(hit.getSide());
                activeAnchorTask = new AnchorTask(placedPos, hit.getSide().getOpposite());
            }

            if (autoCrystalEnabled && player.getStackInHand(hand).isOf(Items.END_CRYSTAL)) {
                BlockState clickedState = world.getBlockState(clickedPos);
                if (clickedState.isOf(Blocks.OBSIDIAN) || clickedState.isOf(Blocks.BEDROCK)) {
                    BlockPos above = clickedPos.up();
                    if (world.getBlockState(above).isAir()) {
                        BlockPos crystalCenter = above;
                        if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp && allowServer(sw.getServer())) {
                            serverQueue.removeIf(p -> p.crystalCenter().equals(crystalCenter) && p.world() == sw);
                            serverQueue.add(new ServerPlaced(sw, sp, crystalCenter, SPAWN_WAIT_TICKS, HIT_RETRY_TICKS, 0));
                        } else if (world instanceof ClientWorld cw) {
                            clientQueue.removeIf(p -> p.crystalCenter().equals(crystalCenter) && p.world() == cw);
                            clientQueue.add(new ClientPlaced(cw, crystalCenter, SPAWN_WAIT_TICKS, HIT_RETRY_TICKS, 0));
                        }
                    }
                }
            }

            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!autoCrystalEnabled) {
                serverQueue.clear();
                return;
            }

            List<ServerPlaced> nextServer = new ArrayList<>();
            for (ServerPlaced p : serverQueue) {
                if (p.world().getServer() != server || !allowServer(server)) continue;

                if (p.cooldown() > 0) {
                    nextServer.add(p.tickCooldown());
                    continue;
                }

                Box box = new Box(p.crystalCenter()).expand(0.35);
                List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                        EndCrystalEntity.class, box, e -> e.isAlive() && !e.isRemoved()
                );

                if (!crystals.isEmpty()) {
                    EndCrystalEntity target = crystals.get(0);
                    target.damage(p.world(), p.world().getDamageSources().playerAttack(p.player()), 1.0F);
                    if (!target.isRemoved()) {
                        target.kill(p.world());
                    }
                    if (p.hitsLeft() > 1) {
                        nextServer.add(p.afterHit());
                    }
                } else if (p.waitTicks() > 0) {
                    nextServer.add(p.tickWait());
                }
            }
            serverQueue.clear();
            serverQueue.addAll(nextServer);
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options == null) return;

            while (MENU_KEY.wasPressed()) {
                if (client.currentScreen instanceof MeteorMenuScreen) {
                    client.setScreen(null);
                } else if (client.player != null) {
                    client.setScreen(new MeteorMenuScreen(List.of(
                            new ModuleEntry(
                                    "Auto Crystal",
                                    "Sadece kendi koyduğun kristali patlatır",
                                    () -> autoCrystalEnabled,
                                    v -> autoCrystalEnabled = v,
                                    false
                            ),
                            new ModuleEntry(
                                    "Auto Anchor",
                                    "Anchor koyunca doldurup patlatır",
                                    () -> autoAnchorEnabled,
                                    v -> autoAnchorEnabled = v,
                                    false
                            ),
                            new ModuleEntry(
                                    "Auto Totem",
                                    "Envanteri açıp totemi anında yan ele alır",
                                    () -> autoTotemEnabled,
                                    v -> autoTotemEnabled = v,
                                    false
                            ),
                            new ModuleEntry(
                                    "Auto Clicker",
                                    "Seçili tuş, mod ve CPS ile tıklar",
                                    () -> autoClickerEnabled,
                                    v -> autoClickerEnabled = v,
                                    true
                            )
                    )));
                }
            }

            if (client.player == null || client.interactionManager == null || client.world == null) {
                clientQueue.clear();
                activeAnchorTask = null;
                activeTotemTask = null;
                releaseClickPulse(client);
                return;
            }

            tickAutoTotem(client);
            tickAutoAnchor(client);
            tickAutoCrystal(client);
            tickAutoClicker(client);
        });
    }

    private void tickAutoClicker(MinecraftClient client) {
        KeyBinding targetKey = clickButtonMode == ClickButtonMode.LMB
                ? client.options.attackKey
                : client.options.useKey;

        if (activeClickKey != null && activeClickKey != targetKey) {
            activeClickKey.setPressed(false);
            activeClickKey = null;
            clickPulseActive = false;
        }

        if (!autoClickerEnabled || client.currentScreen != null) {
            releaseClickPulse(client);
            return;
        }

        long handle = client.getWindow().getHandle();
        boolean buttonHeld = GLFW.glfwGetMouseButton(handle, clickButtonMode.glfwButton) == GLFW.GLFW_PRESS;
        if (!buttonHeld) {
            releaseClickPulse(client);
            return;
        }

        if (clickerMode == ClickerMode.HOLD) {
            targetKey.setPressed(true);
            activeClickKey = targetKey;
            clickPulseActive = true;
            return;
        }

        if (clickPulseActive && activeClickKey != null) {
            activeClickKey.setPressed(false);
            clickPulseActive = false;
        }

        long now = System.currentTimeMillis();
        long intervalMs = Math.max(20L, 1000L / Math.max(MIN_CPS, Math.min(MAX_CPS, clickerCps)));
        if (now >= nextClickTimeMs) {
            targetKey.setPressed(true);
            activeClickKey = targetKey;
            clickPulseActive = true;
            nextClickTimeMs = now + intervalMs;
        }
    }

    private void releaseClickPulse(MinecraftClient client) {
        if (clickPulseActive && activeClickKey != null) {
            activeClickKey.setPressed(false);
        } else if (clickPulseActive && client.options != null) {
            client.options.useKey.setPressed(false);
            client.options.attackKey.setPressed(false);
        }
        activeClickKey = null;
        clickPulseActive = false;
    }

    private void selectHotbarSlotSynced(MinecraftClient client, int slot) {
        if (client.player == null || slot < 0 || slot >= 9) return;
        PlayerInventory inv = client.player.getInventory();
        if (inv.getSelectedSlot() != slot) {
            inv.setSelectedSlot(slot);
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(slot));
            }
        }
    }

    private void tickAutoTotem(MinecraftClient client) {
        if (!autoTotemEnabled) {
            if (activeTotemTask != null && client.currentScreen instanceof InventoryScreen) {
                client.setScreen(null);
            }
            activeTotemTask = null;
            return;
        }

        boolean offhandHasTotem = client.player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING);
        PlayerInventory inv = client.player.getInventory();

        if (!offhandHasTotem && activeTotemTask == null && findTotemInPlayerScreen(inv) != -1) {
            activeTotemTask = new TotemTask();
        }

        if (activeTotemTask == null) return;

        if (client.currentScreen != null && !(client.currentScreen instanceof InventoryScreen)) {
            client.setScreen(null);
        }

        switch (activeTotemTask.step) {
            case OPEN_INVENTORY -> {
                if (!(client.currentScreen instanceof InventoryScreen)) {
                    client.setScreen(new InventoryScreen(client.player));
                }
                activeTotemTask.ticksRemaining = TOTEM_PROCESS_TICKS;
                activeTotemTask.step = TotemStep.SWAP_AND_CLOSE;
            }
            case SWAP_AND_CLOSE -> {
                if (!(client.currentScreen instanceof InventoryScreen)) {
                    client.setScreen(new InventoryScreen(client.player));
                }
                if (!activeTotemTask.swapped && client.player.playerScreenHandler instanceof PlayerScreenHandler handler) {
                    int handlerSlot = findTotemInPlayerScreen(inv);
                    if (handlerSlot != -1 && !client.player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
                        client.interactionManager.clickSlot(
                                handler.syncId,
                                handlerSlot,
                                40,
                                SlotActionType.SWAP,
                                client.player
                        );
                        activeTotemTask.swapped = true;
                    }
                }
                if (--activeTotemTask.ticksRemaining <= 0) {
                    if (client.currentScreen instanceof InventoryScreen) {
                        client.setScreen(null);
                    }
                    activeTotemTask = null;
                }
            }
        }
    }

    private int getAnchorCharges(MinecraftClient client, BlockPos pos) {
        if (client.world == null) return 0;
        BlockState state = client.world.getBlockState(pos);
        if (!state.isOf(Blocks.RESPAWN_ANCHOR)) return 0;
        if (state.contains(RespawnAnchorBlock.CHARGES)) {
            return state.get(RespawnAnchorBlock.CHARGES);
        }
        return 0;
    }

    private void tickAutoAnchor(MinecraftClient client) {
        if (!autoAnchorEnabled) {
            activeAnchorTask = null;
            return;
        }

        if (activeAnchorTask == null) return;

        if (--activeAnchorTask.timeoutTicks <= 0) {
            activeAnchorTask = null;
            return;
        }

        BlockState anchorState = client.world.getBlockState(activeAnchorTask.pos);
        if (!anchorState.isOf(Blocks.RESPAWN_ANCHOR)) {
            if (--activeAnchorTask.waitSpawnTicks <= 0) {
                activeAnchorTask = null;
            }
            return;
        }

        if (activeAnchorTask.stepDelayTicks > 0) {
            activeAnchorTask.stepDelayTicks--;
            return;
        }

        PlayerInventory inv = client.player.getInventory();
        Vec3d hitVec = Vec3d.ofCenter(activeAnchorTask.pos);
        BlockHitResult hitResult = new BlockHitResult(
                hitVec,
                activeAnchorTask.side,
                activeAnchorTask.pos,
                false
        );

        int charges = getAnchorCharges(client, activeAnchorTask.pos);

        switch (activeAnchorTask.step) {
            case SWITCH_GLOWSTONE -> {
                if (charges >= RespawnAnchorBlock.MAX_CHARGES) {
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                    return;
                }
                int glowSlot = findHotbarItem(inv, Items.GLOWSTONE);
                if (glowSlot != -1) {
                    selectHotbarSlotSynced(client, glowSlot);
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.CHARGE_ANCHOR;
                } else {
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                }
            }
            case CHARGE_ANCHOR -> {
                if (charges >= RespawnAnchorBlock.MAX_CHARGES || activeAnchorTask.chargeAttempts <= 0) {
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                    return;
                }
                int glowSlot = findHotbarItem(inv, Items.GLOWSTONE);
                if (glowSlot == -1) {
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                    return;
                }
                if (inv.getSelectedSlot() != glowSlot) {
                    selectHotbarSlotSynced(client, glowSlot);
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    return;
                }

                activeAnchorTask.lastSeenCharges = charges;
                activeAnchorTask.chargeAttempts--;
                ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                if (res.isAccepted()) {
                    client.player.swingHand(Hand.MAIN_HAND);
                }
                activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                activeAnchorTask.step = AnchorStep.WAIT_CHARGE_SYNC;
            }
            case WAIT_CHARGE_SYNC -> {
                int updatedCharges = getAnchorCharges(client, activeAnchorTask.pos);
                if (updatedCharges >= RespawnAnchorBlock.MAX_CHARGES) {
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                    return;
                }
                if (updatedCharges > activeAnchorTask.lastSeenCharges || activeAnchorTask.chargeAttempts > 0) {
                    activeAnchorTask.step = AnchorStep.CHARGE_ANCHOR;
                } else {
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                }
            }
            case SWITCH_TOTEM -> {
                int totemSlot = findHotbarItem(inv, Items.TOTEM_OF_UNDYING);
                if (totemSlot != -1) {
                    selectHotbarSlotSynced(client, totemSlot);
                }
                activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                activeAnchorTask.step = AnchorStep.DETONATE_ANCHOR;
            }
            case DETONATE_ANCHOR -> {
                if (client.world.getBlockState(activeAnchorTask.pos).isOf(Blocks.RESPAWN_ANCHOR)) {
                    ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                    if (res.isAccepted()) {
                        client.player.swingHand(Hand.MAIN_HAND);
                    }
                    if (--activeAnchorTask.detonateAttempts > 0 && client.world.getBlockState(activeAnchorTask.pos).isOf(Blocks.RESPAWN_ANCHOR)) {
                        activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                        return;
                    }
                }
                activeAnchorTask = null;
            }
        }
    }

    private void tickAutoCrystal(MinecraftClient client) {
        if (!autoCrystalEnabled || client.isInSingleplayer()) {
            clientQueue.clear();
            return;
        }

        List<ClientPlaced> nextClient = new ArrayList<>();
        Iterator<ClientPlaced> it = clientQueue.iterator();
        while (it.hasNext()) {
            ClientPlaced p = it.next();
            if (client.world != p.world()) continue;

            if (p.cooldown() > 0) {
                nextClient.add(p.tickCooldown());
                continue;
            }

            Box box = new Box(p.crystalCenter()).expand(0.35);
            List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                    EndCrystalEntity.class, box, e -> e.isAlive() && !e.isRemoved()
            );

            if (!crystals.isEmpty()) {
                EndCrystalEntity target = crystals.get(0);
                client.interactionManager.attackEntity(client.player, target);
                client.player.swingHand(Hand.MAIN_HAND);

                if (p.hitsLeft() > 1) {
                    nextClient.add(p.afterHit());
                }
            } else if (p.waitTicks() > 0) {
                nextClient.add(p.tickWait());
            }
        }
        clientQueue.clear();
        clientQueue.addAll(nextClient);
    }

    private static int findHotbarItem(PlayerInventory inv, Item item) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(item)) {
                return i;
            }
        }
        return -1;
    }

    private static int findTotemInPlayerScreen(PlayerInventory inv) {
        for (int i = 9; i < 36; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return 36 + i;
            }
        }
        return -1;
    }

    private static final class MeteorMenuScreen extends Screen {
        private static final int PANEL_WIDTH = 286;
        private static final int HEADER_HEIGHT = 24;
        private static final int MODULE_HEIGHT = 32;
        private static final int START_X = 24;
        private static final int START_Y = 28;

        private final List<ModuleEntry> modules;
        private boolean wasMouseDown = false;

        private MeteorMenuScreen(List<ModuleEntry> modules) {
            super(Text.literal("Kristal Menu"));
            this.modules = modules;
        }

        private record ClickerControlBounds(
                int btnY, int btnSize,
                int btnModeX, int btnModeW,
                int modeX, int modeW,
                int minusX,
                int plusX
        ) {}

        private ClickerControlBounds computeClickerBounds(int currentY) {
            int btnSize = 14;
            int plusX = START_X + PANEL_WIDTH - 10 - btnSize;
            int cpsLabelWidth = 22;
            int cpsX = plusX - cpsLabelWidth - 2;
            int minusX = cpsX - btnSize - 2;

            String modeText = clickerMode.name();
            int modeW = this.textRenderer.getWidth(modeText) + 8;
            int modeX = minusX - modeW - 3;

            String btnModeText = clickButtonMode.label;
            int btnModeW = this.textRenderer.getWidth(btnModeText) + 8;
            int btnModeX = modeX - btnModeW - 3;

            int btnY = currentY + 8;
            return new ClickerControlBounds(btnY, btnSize, btnModeX, btnModeW, modeX, modeW, minusX, plusX);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            long windowHandle = MinecraftClient.getInstance().getWindow().getHandle();
            boolean isMouseDown = GLFW.glfwGetMouseButton(windowHandle, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;

            if (isMouseDown && !wasMouseDown) {
                handleLeftClick(mouseX, mouseY);
            }
            wasMouseDown = isMouseDown;

            context.fill(0, 0, this.width, this.height, 0x88090B10);

            int totalHeight = HEADER_HEIGHT + (modules.size() * MODULE_HEIGHT) + 6;

            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + totalHeight, 0xE612151C);
            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + 2, 0xFF9B5DE5);
            drawBorder(context, START_X, START_Y, PANEL_WIDTH, totalHeight, 0xFF252A36);

            context.drawTextWithShadow(this.textRenderer, Text.literal("KRISTAL // MENU"), START_X + 10, START_Y + 8, 0xFFFFFF);
            context.drawTextWithShadow(this.textRenderer, Text.literal("[P]"), START_X + PANEL_WIDTH - 26, START_Y + 8, 0xFF9B5DE5);

            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                boolean hovered = mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2;
                boolean active = mod.isEnabled();

                int rowBg = active
                        ? (hovered ? 0xFF3A225A : 0xFF2B1944)
                        : (hovered ? 0xFF1E2330 : 0xFF171B24);

                context.fill(START_X + 4, currentY, START_X + PANEL_WIDTH - 4, currentY + MODULE_HEIGHT - 2, rowBg);
                if (active) {
                    context.fill(START_X + 4, currentY, START_X + 7, currentY + MODULE_HEIGHT - 2, 0xFF9B5DE5);
                }

                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.name()),
                        START_X + 13,
                        currentY + 5,
                        active ? 0xFFD8B4FE : 0xFFE5E7EB
                );
                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.description()),
                        START_X + 13,
                        currentY + 17,
                        0xFF9CA3AF
                );

                if (mod.hasClickerControls()) {
                    ClickerControlBounds b = computeClickerBounds(currentY);

                    context.fill(b.btnModeX, b.btnY, b.btnModeX + b.btnModeW, b.btnY + b.btnSize, 0xFF1E3A5F);
                    context.drawTextWithShadow(this.textRenderer, Text.literal(clickButtonMode.label), b.btnModeX + 4, b.btnY + 3, 0xFF7DD3FC);

                    context.fill(b.modeX, b.btnY, b.modeX + b.modeW, b.btnY + b.btnSize, 0xFF31224B);
                    context.drawTextWithShadow(this.textRenderer, Text.literal(clickerMode.name()), b.modeX + 4, b.btnY + 3, 0xFFE9D5FF);

                    context.fill(b.minusX, b.btnY, b.minusX + b.btnSize, b.btnY + b.btnSize, 0xFF272C3A);
                    context.drawTextWithShadow(this.textRenderer, Text.literal("-"), b.minusX + 4, b.btnY + 3, 0xFFE5E7EB);

                    String cpsText = clickerCps + "c";
                    int cpsLabelWidth = 22;
                    int cpsX = b.plusX - cpsLabelWidth - 2;
                    int textWidth = this.textRenderer.getWidth(cpsText);
                    int textX = cpsX + (cpsLabelWidth - textWidth) / 2;
                    context.drawTextWithShadow(this.textRenderer, Text.literal(cpsText), textX, b.btnY + 3, 0xFF93C5FD);

                    context.fill(b.plusX, b.btnY, b.plusX + b.btnSize, b.btnY + b.btnSize, 0xFF272C3A);
                    context.drawTextWithShadow(this.textRenderer, Text.literal("+"), b.plusX + 4, b.btnY + 3, 0xFFE5E7EB);
                } else {
                    String status = active ? "ON" : "OFF";
                    int statusColor = active ? 0xFF4ADE80 : 0xFFF87171;
                    context.drawTextWithShadow(
                            this.textRenderer,
                            Text.literal(status),
                            START_X + PANEL_WIDTH - 12 - this.textRenderer.getWidth(status),
                            currentY + 11,
                            statusColor
                    );
                }

                currentY += MODULE_HEIGHT;
            }

            super.render(context, mouseX, mouseY, delta);
        }

        private void handleLeftClick(int mouseX, int mouseY) {
            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                if (mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2) {
                    if (mod.hasClickerControls()) {
                        ClickerControlBounds b = computeClickerBounds(currentY);

                        if (mouseX >= b.btnModeX && mouseX <= b.btnModeX + b.btnModeW && mouseY >= b.btnY && mouseY <= b.btnY + b.btnSize) {
                            clickButtonMode = clickButtonMode.next();
                            return;
                        }
                        if (mouseX >= b.modeX && mouseX <= b.modeX + b.modeW && mouseY >= b.btnY && mouseY <= b.btnY + b.btnSize) {
                            clickerMode = clickerMode.next();
                            return;
                        }
                        if (mouseX >= b.minusX && mouseX <= b.minusX + b.btnSize && mouseY >= b.btnY && mouseY <= b.btnY + b.btnSize) {
                            clickerCps = Math.max(MIN_CPS, clickerCps - 1);
                            return;
                        }
                        if (mouseX >= b.plusX && mouseX <= b.plusX + b.btnSize && mouseY >= b.btnY && mouseY <= b.btnY + b.btnSize) {
                            clickerCps = Math.min(MAX_CPS, clickerCps + 1);
                            return;
                        }
                    }
                    mod.toggle();
                    return;
                }
                currentY += MODULE_HEIGHT;
            }
        }

        @Override
        public boolean shouldPause() {
            return false;
        }

        private static void drawBorder(DrawContext context, int x, int y, int width, int height, int color) {
            context.fill(x, y, x + width, y + 1, color);
            context.fill(x, y + height - 1, x + width, y + height, color);
            context.fill(x, y, x + 1, y + height, color);
            context.fill(x + width - 1, y, x + width, y + height, color);
        }
    }
}