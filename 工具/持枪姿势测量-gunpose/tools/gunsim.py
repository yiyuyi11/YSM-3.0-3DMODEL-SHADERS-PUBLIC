#!/usr/bin/env python3
"""GunPose harness (private): YSM's player controllers with a TACZ gun, offline (v20sim), scripted through standing,
aiming, walking, sprinting, crouching, two jumps and prone; frames for contact sheets.

Controllers in PlayerControllerCollection's order: main (TACZ's main channel: tac:<state> where the model has it,
else the state's clip; StagePlayback.gait keeps the ground gait while airborne; loco starts/stops not simulated: they
key legs only), ysm_air_legs and ysm_air_arms (StagePlayback.airFactory / armFactory, ported; variant "m14" flips the
side at every takeoff and plays <clip>_r where the model has it, "m11" never does), hold_offhand (empty), hold_mainhand
(TacCompatInner.playGunHoldAnimation: crawling tac:climb / tac:climbing, aiming tac:aim, sprinting on the ground
tac:run, else tac:hold, per class), fire (no shot), the parallel layers (additive loops). Molang: a gun in the main hand
(ysm.has_mainhand, ctrl.tac_hold_gun, ctrl.tac_is_aim), ctrl.<state> as ControllerPredicateBuiltins.classify, head
pitch and yaw 0.

    frames = run(clips, model_json, variant, cls)   # [(seconds, label, world matrices (bones, 4, 4), clips per controller)]
"""
import math
import os
import sys

import numpy as np

sys.path.insert(0, os.path.expanduser("~/ysm/tools/v20fix"))
from v20sim import Sim  # noqa: E402

FPS = int(os.environ.get("GS_FPS", "20"))
MIN_SPEED = 0.05


class Player:
    """Minecraft's side of one local player facing +Z (scen.Player physics plus crouching and BFM prone)."""

    def __init__(self):
        self.x = self.y = self.z = 0.0
        self.xo = self.yo = self.zo = 0.0
        self.vy = self.vz = 0.0
        self.on_ground = True
        self.limb = self.limb_old = 0.0
        self.tick_count = 0
        self.forward = 0
        self.sprint = False
        self.sneak = False
        self.crawl = False
        self.aiming = False
        self.jump_next = False

    def step(self):
        self.xo, self.yo, self.zo = self.x, self.y, self.z
        self.tick_count += 1
        impulse = 0.98 * self.forward
        if self.sneak or self.crawl:
            impulse *= 0.3
        sprinting = self.sprinting()
        if self.on_ground:
            speed = 0.1 * (1.3 if sprinting else 1.0)
            if self.jump_next:
                self.vy = 0.42
                self.on_ground = False
                self.jump_next = False
                if sprinting:
                    self.vz += 0.2
        else:
            speed = 0.02 * (1.3 if sprinting else 1.0)
        self.vz += impulse * speed
        self.z += self.vz
        if not self.on_ground or self.vy > 0:
            self.y += self.vy
            if self.y <= 0:
                self.y = 0.0
                self.vy = 0.0
                self.on_ground = True
            else:
                self.on_ground = False
                self.vy = (self.vy - 0.08) * 0.98
        self.vz *= 0.546 if self.on_ground else 0.91
        dist = math.hypot(self.x - self.xo, self.z - self.zo)
        self.limb_old = self.limb
        self.limb += (min(dist * 4.0, 1.0) - self.limb) * 0.4

    def sprinting(self):
        return self.sprint and self.forward > 0 and not self.sneak and not self.crawl

    def limb_swing(self, partial):
        return self.limb_old + (self.limb - self.limb_old) * partial

    def moving(self, partial):
        return self.limb_swing(partial) > MIN_SPEED


class Stage:
    """StagePlayback's airborne bookkeeping and air controllers, per entity (gun in hand: airHands false)."""

    MIRRORED = ("jump_up", "fall", "plain_jump_body", "held_air_up", "held_air_fall", "jump_arms", "fall_arms",
                "plain_jump_arms")

    def __init__(self, variant):
        self.variant = variant
        self.air = self.last_air = -1000
        self.plain_jump = False
        self.mirror = False
        self.ground_gait = "idle"

    def gait(self, p, name, now):
        grounded = p.on_ground
        moving_state = name in ("walk", "idle", "jump")
        running = name == "run" or (moving_state and p.sprinting())
        if grounded and now - self.last_air <= 2 and running:
            name = "run"
        if grounded and name == "jump":
            name = "idle"
        if name == "jump":
            if now - self.last_air > 2:
                self.air = now
                self.plain_jump = False  # p.getY() > p.yo && airHands(p): a gun is no air hand
                if self.variant != "m11":
                    self.mirror = not self.mirror
            self.last_air = now
            return self.ground_gait
        if p.on_ground:
            self.ground_gait = name if name in ("walk", "run") else "idle"
        if name not in ("idle", "walk", "run"):
            self.last_air = -1000
        return name

    def side(self, clips, cid):
        if cid is None or not self.mirror or cid not in self.MIRRORED:
            return cid
        return cid + "_r" if "stage:" + cid + "_r" in clips else cid

    def air_legs(self, clips, p, now):
        if "stage:fall" not in clips or p.on_ground or now != self.last_air:
            return None
        cid = "jump_up" if p.y - p.yo > .015 and now - self.air < 12 else "fall"
        return self.side(clips, cid)

    def air_arms(self, clips, p, now):
        if p.on_ground or "stage:jump_arms" not in clips or now != self.last_air:
            return None
        torso = "held_air_up" if p.y - p.yo > .015 and now - self.air < 12 else "held_air_fall"
        # "fix": a gun's air torso is never the mirror image (only the legs alternate)
        return torso if self.variant == "fix" else self.side(clips, torso)


class RenderedSim(Sim):
    """v20sim's Sim with Java's transition start: a clip's beginning transition starts from the bone's last committed
    (rendered) pose (BoneAnimationQueue.setActive copies AnimatedGeoBone, which AnimationProcessor commits after all
    controllers), not from what earlier controllers wrote this frame."""

    def frame(self, now):
        self._rendered = [{ch: v.copy() for ch, v in s.value.items()} for s in self.snap]
        super().frame(now)

    def committed(self, i):
        rendered = getattr(self, "_rendered", None)
        if rendered is None:
            return super().committed(i)
        return {ch: v.copy() for ch, v in rendered[i].items()}


class GunWorld:
    def __init__(self, clips, model_json, variant, cls):
        self.clips = clips
        self.sim = RenderedSim(model_json, clips)
        self.p = Player()
        self.stage = Stage(variant)
        self.cls = cls
        self.partial = 0.0
        sim = self.sim
        sim.add("main", 0.1, self.main)
        sim.add("ysm_air_legs", 0.12, self.air_legs)
        sim.add("hold_offhand", 0.1, lambda s, c: "stop")
        sim.add("hold_mainhand", 0.1, self.hold_mainhand)
        sim.add("ysm_air_arms", 0.12, self.air_arms)
        sim.add("fire", 0.0, lambda s, c: "stop")
        for n in sorted(clips):
            if n.startswith("parallel") and n[8:].isdigit():
                sim.add(n, 0.0, lambda s, c, n=n: (c.set(n, "loop"), "continue")[1], additive=True)
        self.env()

    def state(self):
        """ControllerPredicateBuiltins.classify / AnimationRegister's main state."""
        p = self.p
        if p.crawl:
            return "climb" if p.moving(self.partial) else "climbing"
        if not p.on_ground:
            return "jump"
        if p.sneak:
            return "sneak" if p.moving(self.partial) else "sneaking"
        if p.sprinting():
            return "run"
        if p.moving(self.partial):
            return "walk"
        return "idle"

    def env(self):
        p, sim = self.p, self.sim
        ctrl = {n: (lambda n=n: 1.0 if self.state() == n else 0.0) for n in
                ("climb", "climbing", "jump", "sneak", "sneaking", "run", "walk", "idle")}
        sim.env.update({f"ctrl.{n}": f for n, f in ctrl.items()})
        sim.env.update({
            "ysm.has_mainhand": 1.0, "ysm.has_offhand": 0.0,
            "ctrl.hold": lambda *a: 0.0, "ctrl.swing": lambda *a: 0.0, "ctrl.use": lambda *a: 0.0,
            "ctrl.tac_hold_gun": 1.0,
            "ctrl.tac_is_aim": lambda: 1.0 if p.aiming else 0.0,
            "query.life_time": lambda: (p.tick_count + self.partial) / 20.0,
            "query.ground_speed": lambda: math.hypot(p.x - p.xo, p.z - p.zo) * 20,
            "query.is_on_ground": lambda: 1.0 if p.on_ground else 0.0,
            "ysm.head_pitch": 0.0, "ysm.head_yaw": 0.0,
        })

    def main(self, sim, c):
        p = self.p
        now = p.tick_count
        name = self.state()
        if name in ("idle", "walk", "run", "jump"):
            name = self.stage.gait(p, name, now)
        else:
            self.stage.gait(p, name, now)
        tac = "tac:" + name
        clip = tac if tac in self.clips else name
        self.main_clip = clip
        c.set(clip, "loop")
        return "continue"

    def air_legs(self, sim, c):
        cid = self.stage.air_legs(self.clips, self.p, self.p.tick_count)
        if cid and "stage:" + cid in self.clips:
            c.set("stage:" + cid)
            return "continue"
        return "stop"

    # StagePlayback.GUN_SHARE / GUN_CAP: a TACZ gun's hold keeps its chest and head through the air clip, which only
    # sways them this share of its turn since its first key, capped (variant "fix").
    GUN_SHARE = float(os.environ.get("GS_GUN_SHARE", "0.15"))
    GUN_CAP = math.radians(float(os.environ.get("GS_GUN_CAP", "3")))

    def air_arms(self, sim, c):
        cid = self.stage.air_arms(self.clips, self.p, self.p.tick_count)
        if cid and "stage:" + cid in self.clips:
            if self.stage.variant == "fix":
                layers = self.__dict__.setdefault("_gun_layers", {i: "relative" for i in range(len(sim.names))})
                if c.layers is not layers:
                    c.layers, c.shape = layers, (self.GUN_SHARE, self.GUN_CAP, {})
                    c.player.indicate_reload()
            c.set("stage:" + cid)
            return "continue"
        return "stop"

    def hold_mainhand(self, sim, c):
        p = self.p
        if p.crawl:
            prefix = "tac:climb:" if p.moving(self.partial) else "tac:climbing:"
        elif p.aiming:
            prefix = "tac:aim:"
        elif p.on_ground and p.sprinting():
            prefix = "tac:run:"
        else:
            prefix = "tac:hold:"
        c.set(prefix + self.cls, "loop")
        return "continue"

    def run(self, script):
        """script: [(label or None, seconds, {player fields})]; returns frames (seconds, label, world, clips)."""
        p, sim = self.p, self.sim
        out = []
        for label, seconds, fields in script:
            for k, v in fields.items():
                setattr(p, k, v)
            for _ in range(int(round(seconds * 20))):
                p.step()
                for f in range(FPS // 20):
                    self.partial = f / (FPS / 20)
                    now = p.tick_count + self.partial
                    sim.frame(now)
                    out.append((now / 20.0, label, sim.world(), [ctl.player.clip.name if ctl.player.clip else None
                                                                  for ctl in sim.controllers[:6]],
                                (p.y, p.on_ground, self.stage.mirror)))
        return out
