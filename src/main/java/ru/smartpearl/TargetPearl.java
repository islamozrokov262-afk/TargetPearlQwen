package ru.smartpearl;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.projectile.thrown.EnderPearlEntity;
import net.minecraft.item.EnderPearlItem;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class TargetPearl {
    private final MinecraftClient mc = MinecraftClient.getInstance();
    
    private static final float RADIUS = 30.0f;
    private Vec3d lastTargetPos = null;
    private long targetTime = 0;
    private static final long TARGET_EXPIRE_MS = 2000; 
    
    private final Set<UUID> seenPearls = new HashSet<>();
    
    // Машина состояний
    private int throwStage = 0; 
    private int pearlSlot = -1;
    private int oldSlot = -1;
    private float targetYaw = 0f;
    private float targetPitch = 0f;
    
    private long processStartTime = 0;
    private static final int MAX_PROCESS_TIME_MS = 5000;

    public TargetPearl() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> this.onTick());
    }

    public void onTick() {
        if (mc.player == null || mc.world == null) return;

        // 1. ОБРАБОТКА КНОПКИ (РУЧНОЙ БРОСОК)
        if (SmartPearlMod.throwKey.wasPressed() && throwStage == 0) {
            if (lastTargetPos != null && (System.currentTimeMillis() - targetTime < TARGET_EXPIRE_MS)) {
                startThrowSequence(lastTargetPos);
            } else {
                mc.player.sendMessage(Text.literal("§c[SmartPearl] Нет активной цели!"), true);
            }
            return;
        }

        // Если идет процесс броска - обрабатываем его
        if (throwStage > 0) {
            handleThrowSequence();
            return;
        }

        // 2. ПОИСК ЦЕЛЕЙ (ПОСТОЯННО РАБОТАЕТ)
        for (Entity entity : mc.world.getEntities()) {
            if (entity instanceof EnderPearlEntity pearl) {
                UUID pearlId = pearl.getUuid();
                
                if (seenPearls.contains(pearlId) || pearl.age > 5) continue;

                Entity owner = pearl.getOwner();
                
                if (owner instanceof PlayerEntity player && player != mc.player) {
                    if (mc.player.distanceTo(player) > RADIUS) continue;

                    Vec3d predictedLandingPos = predictPearlLanding(pearl);
                    if (predictedLandingPos == null) continue;

                    lastTargetPos = predictedLandingPos;
                    targetTime = System.currentTimeMillis();
                    seenPearls.add(pearlId);
                }
            }
        }
        
        if (seenPearls.size() > 100) seenPearls.clear();
    }

    private void startThrowSequence(Vec3d targetPos) {
        int slot = findPearlSlot();
        if (slot == -1) {
            mc.player.sendMessage(Text.literal("§c[SmartPearl] Нет перлов!"), true);
            return;
        }

        float[] angles = calculateThrowAngles(targetPos);

        this.pearlSlot = slot;
        this.oldSlot = mc.player.getInventory().getSelectedSlot();
        this.targetYaw = angles[0];
        this.targetPitch = angles[1];

        resetThrowState();
        
        throwStage = 1;
        processStartTime = System.currentTimeMillis();
        
        mc.player.sendMessage(Text.literal("§a[SmartPearl] Бросок!"), true);
    }

    private void handleThrowSequence() {
        if (System.currentTimeMillis() - processStartTime > MAX_PROCESS_TIME_MS) {
            forceReset();
            return;
        }

        switch (throwStage) {
            case 1:
                if (oldSlot != pearlSlot) {
                    mc.player.getInventory().setSelectedSlot(pearlSlot);
                    if (mc.getNetworkHandler() != null) {
                        mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(pearlSlot));
                    }
                }
                mc.player.setYaw(targetYaw);
                mc.player.setPitch(targetPitch);
                throwStage = 2;
                break;

            case 2:
                ItemStack stack = mc.player.getMainHandStack();
                if (stack.getItem() instanceof EnderPearlItem && mc.interactionManager != null) {
                    mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND);
                    mc.player.swingHand(Hand.MAIN_HAND);
                } else {
                    forceReset();
                    return;
                }
                throwStage = 3;
                break;

            case 3:
                if (oldSlot != -1 && oldSlot != pearlSlot) {
                    mc.player.getInventory().setSelectedSlot(oldSlot);
                    if (mc.getNetworkHandler() != null) {
                        mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(oldSlot));
                    }
                }
                resetThrowState();
                break;
        }
    }

    private Vec3d predictPearlLanding(EnderPearlEntity pearl) {
        // Mojang mappings: getX/Y/Z вместо getPos()
        Vec3d pos = new Vec3d(pearl.getX(), pearl.getY(), pearl.getZ());
        Vec3d vel = pearl.getVelocity();
        for (int i = 0; i < 200; i++) {
            Vec3d nextPos = pos.add(vel);
            HitResult hit = mc.world.raycast(new RaycastContext(
                    pos, nextPos, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, pearl));
            if (hit.getType() != HitResult.Type.MISS) return hit.getPos();
            pos = nextPos;
            vel = new Vec3d(vel.x * 0.99, vel.y * 0.99 - 0.03, vel.z * 0.99);
        }
        return pos;
    }

    private float[] calculateThrowAngles(Vec3d targetLandPos) {
        Vec3d eyePos = mc.player.getEyePos();
        double dx = targetLandPos.x - eyePos.x;
        double dz = targetLandPos.z - eyePos.z;
        double dy = targetLandPos.y - eyePos.y;
        double distXZ = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0F);
        float directPitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));
        float bestPitch = directPitch;
        double minDiff = Double.MAX_VALUE;
        for (float pitch = directPitch; pitch >= -85.0f && pitch >= directPitch - 50.0f; pitch -= 0.5f) {
            Vec3d land = simulatePlayerThrow(eyePos, yaw, pitch);
            double dist = land.distanceTo(targetLandPos);
            if (dist < minDiff) {
                minDiff = dist;
                bestPitch = pitch;
            }
        }
        return new float[]{yaw, bestPitch};
    }

    private Vec3d simulatePlayerThrow(Vec3d eyePos, float yaw, float pitch) {
        double f = 1.5;
        double vx = -Math.sin(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) * f;
        double vy = -Math.sin(Math.toRadians(pitch)) * f;
        double vz = Math.cos(Math.toRadians(yaw)) * Math.cos(Math.toRadians(pitch)) * f;
        Vec3d vel = new Vec3d(vx, vy, vz);
        Vec3d pos = eyePos;
        for (int i = 0; i < 200; i++) {
            Vec3d nextPos = pos.add(vel);
            HitResult hit = mc.world.raycast(new RaycastContext(
                    pos, nextPos, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, mc.player));
            if (hit.getType() != HitResult.Type.MISS) return hit.getPos();
            pos = nextPos;
            vel = new Vec3d(vel.x * 0.99, vel.y * 0.99 - 0.03, vel.z * 0.99);
        }
        return pos;
    }

    private int findPearlSlot() {
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).getItem() instanceof EnderPearlItem) return i;
        }
        return -1;
    }

    private void resetThrowState() {
        throwStage = 0;
        pearlSlot = -1;
        oldSlot = -1;
        targetYaw = 0f;
        targetPitch = 0f;
        processStartTime = 0;
    }

    private void forceReset() {
        resetThrowState();
        if (oldSlot != -1 && oldSlot != pearlSlot && mc.player != null) {
             mc.player.getInventory().setSelectedSlot(oldSlot);
             if (mc.getNetworkHandler() != null) {
                 mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(oldSlot));
             }
        }
    }
}
