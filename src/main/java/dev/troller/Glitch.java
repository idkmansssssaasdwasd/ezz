package dev.troller;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Input;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * "Glitch control": the target keeps full control of their character, but the prankster can
 * nudge them with their own keys so it feels like lag / a bug. Chat, dropping, attacking,
 * mining etc. are never touched. Pushes are skipped near lava, fire, cacti or drops.
 *
 *   W/A/S/D  = gentle push in the direction the prankster is facing
 *   Space    = hop
 *   Sneak    = rubberband back to where they were ~1.5s ago
 *   Sprint   = lag spike (they freeze for ~1.2s)
 */
public final class Glitch implements Listener {

    private static final Set<Material> HAZARDS = EnumSet.of(
            Material.LAVA, Material.FIRE, Material.SOUL_FIRE, Material.MAGMA_BLOCK,
            Material.CACTUS, Material.CAMPFIRE, Material.SOUL_CAMPFIRE,
            Material.SWEET_BERRY_BUSH, Material.POWDER_SNOW, Material.WITHER_ROSE);

    private final TrollerPlugin plugin;
    private final Map<UUID, Session> sessions = new HashMap<>(); // keyed by prankster

    public Glitch(TrollerPlugin plugin) {
        this.plugin = plugin;
    }

    /** @return true if control started, false if it was stopped. */
    public boolean toggle(Player prankster, Player target) {
        Session existing = sessions.get(prankster.getUniqueId());
        if (existing != null) {
            stop(existing);
            return false;
        }
        Session s = new Session(prankster, target);
        sessions.put(prankster.getUniqueId(), s);
        return true;
    }

    public void shutdown() {
        new ArrayList<>(sessions.values()).forEach(this::stop);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        for (Session s : new ArrayList<>(sessions.values())) {
            if (s.p.getUniqueId().equals(id) || s.t.getUniqueId().equals(id)) stop(s);
        }
    }

    private void stop(Session s) {
        sessions.remove(s.p.getUniqueId());
        if (s.task != null) s.task.cancel();
        s.p.setWalkSpeed(s.walk);
        s.p.setFlySpeed(s.fly);
        if (s.p.isOnline()) {
            s.p.sendActionBar(Component.text("Glitch control ended", NamedTextColor.GRAY));
        }
    }

    private boolean hazard(Block b) {
        return HAZARDS.contains(b.getType());
    }

    /** Is it safe to push the target one block in this direction? */
    private boolean safe(Player t, Vector dir) {
        Location ahead = t.getLocation().add(dir.clone().normalize());
        Block feet = ahead.getBlock();
        if (hazard(feet) || hazard(feet.getRelative(BlockFace.UP)) || hazard(feet.getRelative(BlockFace.DOWN))) {
            return false;
        }
        for (int i = 1; i <= 3; i++) {
            Block b = feet.getRelative(0, -i, 0);
            if (hazard(b)) return false;
            if (!b.isPassable()) return true; // solid ground within 3 blocks
        }
        return false;
    }

    private final class Session {
        final Player p, t;
        final float walk, fly;
        BukkitTask task;

        int ticks = 0;
        final int limit;
        int freeze = 0;
        Location freezeLoc;
        int jumpCd = 0, rubberCd = 0, lagCd = 0;
        boolean lastJump, lastSneak, lastSprint;
        final Deque<Location> history = new ArrayDeque<>();

        Session(Player p, Player t) {
            this.p = p;
            this.t = t;
            this.walk = p.getWalkSpeed();
            this.fly = p.getFlySpeed();
            this.limit = 20 * plugin.getConfig().getInt("glitch-seconds", 30);

            // keep the prankster's own body still so their keys only steer the target
            p.setWalkSpeed(0f);
            p.setFlySpeed(0f);

            this.task = new BukkitRunnable() {
                @Override
                public void run() {
                    tick();
                }
            }.runTaskTimer(plugin, 1L, 1L);
        }

        void tick() {
            if (!p.isOnline() || !t.isOnline() || ++ticks > limit) {
                stop(this);
                return;
            }
            if (ticks % 20 == 1) {
                int left = (limit - ticks) / 20;
                p.sendActionBar(Component.text("Controlling " + t.getName() + " (" + left + "s)  "
                        + "WASD push | Space hop | Sneak rubberband | Sprint lag", NamedTextColor.GRAY));
            }
            if (ticks % 5 == 0) {
                history.addLast(t.getLocation().clone());
                if (history.size() > 8) history.removeFirst();
            }
            if (jumpCd > 0) jumpCd--;
            if (rubberCd > 0) rubberCd--;
            if (lagCd > 0) lagCd--;

            Input in = p.getCurrentInput();

            if (freeze > 0) {
                freeze--;
                if (freeze % 2 == 0 && freezeLoc != null) {
                    Location fl = freezeLoc.clone();
                    fl.setYaw(t.getYaw());
                    fl.setPitch(t.getPitch());
                    t.teleport(fl);
                }
                t.setVelocity(new Vector(0, 0, 0));
                lastJump = in.isJump();
                lastSneak = in.isSneak();
                lastSprint = in.isSprint();
                return;
            }

            boolean ok = !t.isInsideVehicle() && !t.isFlying() && !t.isGliding() && !t.isDead();
            if (ok) {
                // push
                double yaw = Math.toRadians(p.getYaw());
                Vector fwd = new Vector(-Math.sin(yaw), 0, Math.cos(yaw));
                Vector right = new Vector(-Math.cos(yaw), 0, -Math.sin(yaw));
                Vector dir = new Vector();
                if (in.isForward()) dir.add(fwd);
                if (in.isBackward()) dir.subtract(fwd);
                if (in.isRight()) dir.add(right);
                if (in.isLeft()) dir.subtract(right);
                if (dir.lengthSquared() > 1.0E-4 && safe(t, dir)) {
                    Vector v = t.getVelocity().add(dir.normalize().multiply(0.09));
                    t.setVelocity(v);
                }

                // hop
                if (in.isJump() && !lastJump && jumpCd == 0 && t.isOnGround()) {
                    Vector v = t.getVelocity();
                    v.setY(0.42);
                    t.setVelocity(v);
                    jumpCd = 10;
                }

                // rubberband
                if (in.isSneak() && !lastSneak && rubberCd == 0 && !history.isEmpty()) {
                    Location back = history.peekFirst().clone();
                    if (back.getWorld().equals(t.getWorld()) && back.distanceSquared(t.getLocation()) < 400) {
                        back.setYaw(t.getYaw());
                        back.setPitch(t.getPitch());
                        t.teleport(back);
                    }
                    history.clear();
                    rubberCd = 40;
                }

                // lag spike
                if (in.isSprint() && !lastSprint && lagCd == 0) {
                    freeze = 24;
                    freezeLoc = t.getLocation().clone();
                    lagCd = 80;
                }
            }
            lastJump = in.isJump();
            lastSneak = in.isSneak();
            lastSprint = in.isSprint();
        }
    }
}
