package com.pete.epiccombo;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.IGuiOverlay;
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.living.LivingHurtEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.lwjgl.glfw.GLFW;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * ม็อดระบบ QTE จังหวะคอมโบ 5 ฮิต สำหรับ Minecraft Forge 1.20.1
 * - ตีศัตรูครบ 5 ครั้ง จะส่งแพ็กเก็ตไป Client เพื่อเปิดหลอด QTE บนหน้าจอ
 * - ขีดเลื่อนขึ้น-ลง 2 รอบ (0 -> 1 -> 0 -> 1 -> 0)
 * - มีโซนเป้าหมายเล็กๆ ตรงกลาง (0.45 - 0.55)
 * - กดปุ่มที่ตั้งไว้ (ค่าเริ่มต้น: R) ตอนขีดอยู่ในโซนเป้าหมาย เพื่อสร้างดาเมจเพิ่ม 9% ของดาเมจล่าสุด
 */
@Mod(ComboTimingBarMod.MOD_ID)
public class ComboTimingBarMod {

    public static final String MOD_ID = "epic_combo_qte";
    public static final int HITS_REQUIRED = 5;
    public static final float BONUS_DAMAGE_PERCENT = 0.09f; // 9% ของดาเมจล่าสุด

    // =========================================================
    // 1. Network Channel & Packets (Forge 1.20.1 SimpleChannel)
    // =========================================================

    private static final String PROTOCOL_VERSION = "1";
    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(MOD_ID, "main"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    /** ส่งจาก Server -> Client เพื่อเริ่มแสดงหลอด QTE */
    public static class StartQtePacket {
        public final int targetEntityId;
        public final float lastDamage;

        public StartQtePacket(int targetEntityId, float lastDamage) {
            this.targetEntityId = targetEntityId;
            this.lastDamage = lastDamage;
        }

        public static void encode(StartQtePacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.targetEntityId);
            buf.writeFloat(msg.lastDamage);
        }

        public static StartQtePacket decode(FriendlyByteBuf buf) {
            return new StartQtePacket(buf.readInt(), buf.readFloat());
        }

        public static void handle(StartQtePacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> ClientEvents.startQte(msg.targetEntityId));
            ctx.setPacketHandled(true);
        }
    }

    /** ส่งจาก Client -> Server เมื่อผู้เล่นกดปุ่มตรงจังหวะหรือหมดเวลา */
    public static class QteResultPacket {
        public final int targetEntityId;
        public final boolean success;

        public QteResultPacket(int targetEntityId, boolean success) {
            this.targetEntityId = targetEntityId;
            this.success = success;
        }

        public static void encode(QteResultPacket msg, FriendlyByteBuf buf) {
            buf.writeInt(msg.targetEntityId);
            buf.writeBoolean(msg.success);
        }

        public static QteResultPacket decode(FriendlyByteBuf buf) {
            return new QteResultPacket(buf.readInt(), buf.readBoolean());
        }

        public static void handle(QteResultPacket msg, Supplier<NetworkEvent.Context> ctxSupplier) {
            NetworkEvent.Context ctx = ctxSupplier.get();
            ctx.enqueueWork(() -> {
                ServerPlayer player = ctx.getSender();
                if (player == null || !msg.success) {
                    return;
                }

                PlayerComboState state = SERVER_STATES.get(player.getUUID());
                if (state == null || player.level().getGameTime() > state.qteExpireTick) {
                    return;
                }

                Entity entity = player.level().getEntity(msg.targetEntityId);
                if (entity instanceof LivingEntity target
                        && target.isAlive()
                        && target.getUUID().equals(state.lastTargetUuid)) {

                    // คำนวณดาเมจโบนัส 9% ของดาเมจล่าสุด
                    float bonusDamage = state.lastDamage * BONUS_DAMAGE_PERCENT;
                    DamageSource damageSource = player.damageSources().playerAttack(player);

                    // ปิดสถานะ QTE และติดแฟล็กกันไม่ให้ดาเมจโบนัสไปนับคอมโบซ้ำ
                    state.qteExpireTick = 0L;
                    state.applyingBonusDamage = true;
                    try {
                        target.hurt(damageSource, bonusDamage);
                    } finally {
                        state.applyingBonusDamage = false;
                    }

                    player.displayClientMessage(
                            Component.literal(String.format("§6[PERFECT!] §eโบนัสดาเมจ +%.2f (9%%)", bonusDamage)),
                            true
                    );
                }
            });
            ctx.setPacketHandled(true);
        }
    }

    // =========================================================
    // 2. Server State & Events
    // =========================================================

    private static class PlayerComboState {
        int hitCount = 0;
        UUID lastTargetUuid = null;
        float lastDamage = 0f;
        long qteExpireTick = 0L;
        boolean applyingBonusDamage = false;
    }

    private static final Map<UUID, PlayerComboState> SERVER_STATES = new ConcurrentHashMap<>();

    public ComboTimingBarMod() {
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();

        // ลงทะเบียนแพ็กเก็ต Server <-> Client
        int packetId = 0;
        CHANNEL.registerMessage(packetId++, StartQtePacket.class,
                StartQtePacket::encode, StartQtePacket::decode, StartQtePacket::handle,
                java.util.Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(packetId++, QteResultPacket.class,
                QteResultPacket::encode, QteResultPacket::decode, QteResultPacket::handle,
                java.util.Optional.of(NetworkDirection.PLAY_TO_SERVER));

        // ลงทะเบียน Event ฝั่ง Server
        MinecraftForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onLivingHurt(LivingHurtEvent event) {
        LivingEntity target = event.getEntity();
        if (target.level().isClientSide() || event.getAmount() <= 0f) {
            return;
        }
        if (!(event.getSource().getEntity() instanceof ServerPlayer player)) {
            return;
        }

        PlayerComboState state = SERVER_STATES.computeIfAbsent(player.getUUID(), id -> new PlayerComboState());

        // ข้ามการนับฮิตถ้าดาเมจนี้มาจากโบนัส 9% ของ QTE เอง
        if (state.applyingBonusDamage) {
            return;
        }

        state.hitCount++;
        state.lastTargetUuid = target.getUUID();
        state.lastDamage = event.getAmount();

        if (state.hitCount >= HITS_REQUIRED) {
            state.hitCount = 0;
            // เปิดหน้าต่างเวลาฝั่งเซิร์ฟเวอร์ 5 วินาที (100 ticks)
            state.qteExpireTick = player.level().getGameTime() + 100L;

            CHANNEL.send(
                    PacketDistributor.PLAYER.with(() -> player),
                    new StartQtePacket(target.getId(), event.getAmount())
            );
        }
    }

    // =========================================================
    // 3. Client Mod Bus Events (KeyMapping & HUD Overlay)
    // =========================================================

    @Mod.EventBusSubscriber(modid = MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
    public static class ClientModEvents {

        public static KeyMapping QTE_KEY;

        @SubscribeEvent
        public static void registerKeys(RegisterKeyMappingsEvent event) {
            // ตั้งค่าปุ่มกด (ผู้เล่นเปลี่ยนปุ่มเองได้ใน Controls)
            QTE_KEY = new KeyMapping(
                    "key." + MOD_ID + ".trigger",
                    InputConstants.Type.KEYSYM,
                    GLFW.GLFW_KEY_R,
                    "key.categories." + MOD_ID
            );
            event.register(QTE_KEY);
        }

        @SubscribeEvent
        public static void registerOverlays(RegisterGuiOverlaysEvent event) {
            event.registerAbove(VanillaGuiOverlay.CROSSHAIR.id(), "qte_timing_bar", ClientEvents.QTE_OVERLAY);
        }
    }

    // =========================================================
    // 4. Client Forge Bus Events (Tick & Rendering)
    // =========================================================

    @Mod.EventBusSubscriber(modid = MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE, value = Dist.CLIENT)
    public static class ClientEvents {

        private static boolean qteActive = false;
        private static int activeTargetId = -1;
        private static float markerProgress = 0f;   // 0.0 ถึง 1.0
        private static int direction = 1;           // 1 = ขึ้น, -1 = ลง
        private static int completedCycles = 0;     // นับรอบขึ้น-ลง (ครบ 2 รอบแล้วปิด)

        // ความเร็วในการเลื่อนของขีด (ปรับได้ตามความยาก)
        private static final float MARKER_SPEED_PER_TICK = 0.065f;
        // โซนขีดเล็กๆ ตรงกลางหลอด (0.45 ถึง 0.55)
        private static final float TARGET_ZONE_MIN = 0.45f;
        private static final float TARGET_ZONE_MAX = 0.55f;

        public static void startQte(int targetId) {
            qteActive = true;
            activeTargetId = targetId;
            markerProgress = 0f;
            direction = 1;
            completedCycles = 0;
        }

        @SubscribeEvent
        public static void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END || !qteActive) {
                return;
            }

            Minecraft mc = Minecraft.getInstance();
            if (mc.isPaused()) {
                return;
            }

            // ตรวจจับการกดปุ่มที่ผู้เล่นตั้งไว้
            while (ClientModEvents.QTE_KEY != null && ClientModEvents.QTE_KEY.consumeClick()) {
                boolean isPerfect = (markerProgress >= TARGET_ZONE_MIN && markerProgress <= TARGET_ZONE_MAX);
                qteActive = false;
                CHANNEL.sendToServer(new QteResultPacket(activeTargetId, isPerfect));
                return;
            }

            // เลื่อนขีดขึ้น-ลง
            markerProgress += direction * MARKER_SPEED_PER_TICK;

            if (markerProgress >= 1.0f) {
                markerProgress = 1.0f;
                direction = -1;
            } else if (markerProgress <= 0.0f) {
                markerProgress = 0.0f;
                direction = 1;
                completedCycles++;

                // ครบ 2 รอบขึ้น-ลงแล้วให้ปิดหลอด
                if (completedCycles >= 2) {
                    qteActive = false;
                    CHANNEL.sendToServer(new QteResultPacket(activeTargetId, false));
                }
            }
        }

        public static final IGuiOverlay QTE_OVERLAY = (ForgeGui gui, GuiGraphics guiGraphics, float partialTick, int screenWidth, int screenHeight) -> {
            if (!qteActive) {
                return;
            }

            // ขนาดและตำแหน่งหลอด (แนวตั้งข้างขวาของเป้าเล็งกลางจอ)
            int barWidth = 10;
            int barHeight = 90;
            int barX = (screenWidth / 2) + 28;
            int barY = (screenHeight - barHeight) / 2;

            // 1. พื้นหลังหลอดและกรอบ
            guiGraphics.fill(barX - 2, barY - 2, barX + barWidth + 2, barY + barHeight + 2, 0xCC111111);
            guiGraphics.fill(barX, barY, barX + barWidth, barY + barHeight, 0xAA333333);

            // 2. ขีดเล็กๆ ตรงกลาง (โซนเป้าหมายสีทอง)
            int zoneTop = barY + (int) ((1.0f - TARGET_ZONE_MAX) * barHeight);
            int zoneBottom = barY + (int) ((1.0f - TARGET_ZONE_MIN) * barHeight);
            guiGraphics.fill(barX - 1, zoneTop, barX + barWidth + 1, zoneBottom, 0xFFFFD700);

            // 3. ขีดวิ่งขึ้น-ลง (สีเขียวเมื่ออยู่ในโซนเป้าหมาย, สีขาวเมื่ออยู่นอกโซน)
            boolean inZone = (markerProgress >= TARGET_ZONE_MIN && markerProgress <= TARGET_ZONE_MAX);
            int markerColor = inZone ? 0xFF00FF66 : 0xFFFFFFFF;
            int markerY = barY + (int) ((1.0f - markerProgress) * barHeight);
            guiGraphics.fill(barX - 3, markerY - 2, barX + barWidth + 3, markerY + 2, markerColor);
        };
    }
}
