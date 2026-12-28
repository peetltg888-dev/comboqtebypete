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
                QteResultPacket::encode, Qte
