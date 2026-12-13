package dev.hizpo.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Physics-based car entrance animations (206-sized FWD car: roll, handbrake, jturn,
 * sideways, emergency, sweep, drop). Ported from arrivals.js for native Filament rendering.
 */
final class CarArrivals {
    static final int RATE = 120;
    private static final float G = 9.81f, MASS = 1150f, INERTIA = 1500f;
    private static final float FRONT = 1.0f, REAR = 1.44f, BASE = FRONT + REAR;
    private static final float HEIGHT = 0.5f, GRIP = 0.95f, SLIDE = 0.8f, RADIUS = 0.298f;
    private static final String[] NAMES = {"roll", "handbrake", "jturn", "sideways", "emergency", "sweep", "drop"};

    /** What a tap on the car can set off; the car is front wheel drive. Each starts and ends parked, so the car never jumps into place. */
    static final String[] STUNTS = {"lowrider", "jturn2", "handbrake2", "burnout", "parallel", "twowheels"};

    static final class Sample {
        float x, y, z, h, steer, heave, pitch, roll, tilt, bank;
        float spinFront, spinRear;
        float warp; // wheels on their suspension: front left and rear right up by this, the other two down
        boolean slideFront, slideRear, landed;
        /** The lamps the manoeuvre asks for: brake while slowing (or the pedal), reversing while going backwards. */
        boolean brake, reverse;
    }

    static final class Move {
        final List<Sample> samples;
        final float back, view;
        float rampSide; // which side has a ramp, +1 or -1, or 0 for none
        int rampGone; // the sample by which the car is off it
        Move(List<Sample> samples, float back, float view) {
            this.samples = samples;
            this.back = back;
            this.view = view;
            lamps(samples);
        }
    }

    /**
     * Brake and reversing lamps from how the car moves, so that every move has them whether it was driven
     * or scripted: the speed along its heading, and whether that is falling (the pedal, in a driven one, adds to it).
     */
    private static void lamps(List<Sample> samples) {
        int n = samples.size();
        if (n < 3) return;
        float[] u = new float[n];
        for (int i = 0; i < n - 1; i++) {
            Sample a = samples.get(i), b = samples.get(i + 1);
            u[i] = ((b.x - a.x) * (float) Math.sin(a.h) + (b.z - a.z) * (float) Math.cos(a.h)) * RATE;
        }
        u[n - 1] = u[n - 2];
        int w = RATE / 6; // a sixth of a second either side: no flicker from the simulation's noise
        for (int i = 0; i < n; i++) {
            int lo = Math.max(0, i - w), hi = Math.min(n - 1, i + w);
            float a = (u[hi] - u[lo]) * RATE / Math.max(1, hi - lo);
            Sample s = samples.get(i);
            s.reverse = u[i] < -0.4f;
            s.brake |= (u[i] > 0.3f && a < -1.5f) || (u[i] < -0.3f && a > 1.5f);
        }
    }

    // Tuned so that the handbrake's half turn comes out close to 180 degrees; each run varies a little
    private static final float HB_RUN = 1.727f, HB_POWER = 1.584f, HB_TURN_IN = 0.484f, HB_LOCK = 0.506f;
    private static final float HB_FLICK = 2.653f, HB_CATCH = -0.248f, HB_BRAKE = 0.562f;

    // Where the two-wheel stunt's ramp stands, ahead of the car and under one side's wheels
    static final float RAMP_FROM = 2f, RAMP_LENGTH = 2.8f, RAMP_HEIGHT = 0.6f, TRACK = 1.438f;
    private static final Random CHANCE = new Random();

    private static float between(float low, float high) {
        return low + (high - low) * CHANCE.nextFloat();
    }

    private interface Driver {
        void control(float time, float u, float v, float r, float turned, float[] out);
    }

    private static final class Spring {
        private final float w, damping;
        private float at, speed;
        Spring(float hz, float damping) {
            this.w = (float) (hz * 2 * Math.PI);
            this.damping = damping;
        }
        float step(float target, float dt) {
            speed += (w * w * (target - at) - 2 * damping * w * speed) * dt;
            at += speed * dt;
            return at;
        }
        void kick(float by) { speed += by; }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(v, hi));
    }

    private static float cornering(float slip, float load, float spare) {
        return (float) (-GRIP * load * spare * Math.sin(1.4 * Math.atan(8 * slip)));
    }

    private static float rollSign(float value) {
        return value / (Math.abs(value) + 0.2f);
    }

    private static List<Sample> drive(float speed, Driver driver) {
        return park(simulate(speed, driver, true));
    }

    /**
     * The car driven from the origin. `out` is steer, throttle, brake, handbrake, wheelspin, done.
     * An arriving car eases its steering as it slows and the run ends once it has stopped; a stunt
     * starts at rest, so it steers freely and says itself when it is done.
     */
    private static List<Sample> simulate(float speed, Driver driver, boolean arriving) {
        float dt = 1f / RATE;
        List<Sample> samples = new ArrayList<>(1100);
        float u = speed, v = 0, r = 0, turned = 0;
        float x = 0, z = 0, steer = 0, ax = 0, still = 0;
        Spring pitching = new Spring(1.7f, 0.3f), rolling = new Spring(1.6f, 0.28f);
        float[] in = new float[6];

        for (float time = 0; time < 12f && !(arriving && still >= 0.9f); time += dt) {
            Arrays.fill(in, 0f);
            driver.control(time, u, v, r, turned, in);
            if (in[5] > 0.5f) break;
            boolean spinning = in[4] > 0.5f; // front wheels spinning against a dragging back end
            float inSteer = in[0], inThrottle = in[1], inBrake = in[2];
            boolean hand = in[3] > 0.5f;

            float pace = (float) Math.hypot(u, v);
            boolean slowing = arriving && time > 1f && pace < 3f;
            float wanted = slowing ? inSteer * pace / 3f : inSteer;
            float quick = (slowing ? 0.9f : 3.5f) * dt;
            steer += clamp(wanted - steer, -quick, quick);

            float loadFront = MASS * (G * REAR - ax * HEIGHT) / BASE;
            float loadRear = MASS * G - loadFront;

            float cos = (float) Math.cos(steer), sin = (float) Math.sin(steer);
            float side = v + FRONT * r;
            float along = u * cos + side * sin, across = side * cos - u * sin;
            float push = clamp(inThrottle * 0.45f * MASS * G - inBrake * GRIP * loadFront * rollSign(along),
                    -GRIP * loadFront, GRIP * loadFront);
            float slipFront = (float) Math.atan2(across, Math.abs(along) + 1f);
            float ratioF = push / (GRIP * loadFront);
            float grabFront = cornering(slipFront, loadFront, (float) Math.sqrt(Math.max(0f, 1f - 0.8f * ratioF * ratioF)));
            if (spinning) push = SLIDE * loadFront;
            float fxFront = push * cos - grabFront * sin, fyFront = push * sin + grabFront * cos;

            float rearSide = v - REAR * r, rearSpeed = (float) Math.hypot(u, rearSide);
            float fxRear, fyRear;
            if (spinning && hand) { // held where it is, but for the least creep
                fxRear = -(push - 0.15f * MASS);
                fyRear = cornering((float) Math.atan2(rearSide, Math.abs(u) + 1f), loadRear, 1f);
            } else if (spinning) { // let go, the back still dragging
                fxRear = -(push - 0.7f * MASS) * rollSign(u + 0.05f);
                fyRear = cornering((float) Math.atan2(rearSide, Math.abs(u) + 1f), loadRear, 1f);
            } else if (hand) {
                float drag = SLIDE * loadRear / Math.max(rearSpeed, 0.4f);
                fxRear = -drag * u;
                fyRear = -drag * rearSide;
            } else {
                fxRear = -inBrake * GRIP * loadRear * rollSign(u);
                float ratioR = fxRear / (GRIP * loadRear);
                fyRear = cornering((float) Math.atan2(rearSide, Math.abs(u) + 1f), loadRear,
                        (float) Math.sqrt(Math.max(0f, 1f - 0.8f * ratioR * ratioR)));
            }

            ax = (fxFront + fxRear) / MASS - 0.15f * rollSign(u);
            float ay = (fyFront + fyRear) / MASS;
            u += (ax + v * r) * dt;
            v += (ay - u * r) * dt;
            r += (FRONT * fyFront - REAR * fyRear) / INERTIA * dt;

            boolean crawling = inBrake > 0 && Math.hypot(u, v) < 0.25 && Math.abs(r) < 0.25;
            if (crawling) { u *= 0.9f; v *= 0.9f; r *= 0.9f; }
            still = crawling ? still + dt : 0f;
            turned += r * dt;
            float h = turned;
            x += (u * Math.sin(h) + v * Math.cos(h)) * dt;
            z += (u * Math.cos(h) - v * Math.sin(h)) * dt;

            Sample s = new Sample();
            s.x = x; s.z = z; s.h = h; s.steer = steer;
            s.pitch = pitching.step(crawling ? 0f : -ax * 0.0065f, dt);
            s.roll = rolling.step(crawling ? 0f : ay * 0.0085f, dt);
            s.spinFront = spinning ? 30f : along / RADIUS;
            s.spinRear = hand ? 0f : u / RADIUS;
            s.slideFront = spinning || (Math.abs(across) > 2.2f && Math.hypot(along, across) > 3f);
            s.slideRear = hand ? rearSpeed > 1.5f : Math.abs(rearSide) > 2.2f;
            s.brake = inBrake > 0.05f;
            samples.add(s);
        }
        return samples;
    }

    private static List<Sample> park(List<Sample> samples) {
        Sample end = samples.get(samples.size() - 1);
        float cos = (float) Math.cos(end.h), sin = (float) Math.sin(end.h);
        for (Sample s : samples) {
            float dx = s.x - end.x, dz = s.z - end.z;
            s.x = dx * cos - dz * sin;
            s.z = dx * sin + dz * cos;
            s.h -= end.h;
        }
        return samples;
    }

    /** Where a scripted car is at a given time: x, z, heading. */
    private interface Path {
        void at(float time, float[] out);
    }

    /** 0 before `from`, 1 after `to`, easing in and out between them. */
    private static float ease(float time, float from, float to) {
        float t = clamp((time - from) / (to - from), 0f, 1f);
        return t * t * t * (t * (6f * t - 15f) + 10f); // no jolt: the pull also builds up and dies away
    }

    /** Brings the body fully to rest by the last sample, so that nothing snaps when the move is over. */
    private static List<Sample> rested(List<Sample> samples) {
        int last = samples.size() - 1;
        for (int n = 0; n <= last; n++) {
            float keep = 1f - ease(n, last - 0.5f * RATE, last);
            Sample s = samples.get(n);
            s.heave *= keep; s.pitch *= keep; s.roll *= keep;
        }
        return samples;
    }

    /** Samples a path; the wheels' spin and the body's lean follow from how it moves. */
    private static List<Sample> follow(float seconds, Path path) {
        float dt = 1f / RATE;
        List<Sample> samples = new ArrayList<>();
        Spring pitching = new Spring(1.7f, 0.4f), rolling = new Spring(1.6f, 0.4f);
        float[] before = new float[3], now = new float[3], after = new float[3];
        for (int n = 0; n <= (int) (seconds * RATE); n++) {
            float t = n * dt;
            path.at(t - dt, before);
            path.at(t, now);
            path.at(t + dt, after);
            float sin = (float) Math.sin(now[2]), cos = (float) Math.cos(now[2]);
            float vx = (after[0] - before[0]) / (2 * dt), vz = (after[1] - before[1]) / (2 * dt);
            float ax = (after[0] - 2 * now[0] + before[0]) / (dt * dt), az = (after[1] - 2 * now[1] + before[1]) / (dt * dt);
            Sample s = new Sample();
            s.x = now[0]; s.z = now[1]; s.h = now[2];
            s.spinFront = s.spinRear = (vx * sin + vz * cos) / RADIUS;
            s.pitch = clamp(pitching.step(-(ax * sin + az * cos) * 0.0065f, dt), -0.07f, 0.07f);
            s.roll = clamp(rolling.step((ax * cos - az * sin) * 0.0085f, dt), -0.08f, 0.08f);
            samples.add(s);
        }
        return samples;
    }

    /**
     * Makes a manoeuvre that turns the car half way round into one that brings it home: done twice,
     * the second lands exactly where the first began. What the driver missed the half turn by is
     * spread over the distance driven.
     */
    private static List<Sample> thereAndBack(List<Sample> leg) {
        Sample end = leg.get(leg.size() - 1);
        float miss = (float) (Math.copySign(Math.PI, end.h) - end.h), total = 0f, gone = 0f;
        for (int n = 1; n < leg.size(); n++) total += Math.hypot(leg.get(n).x - leg.get(n - 1).x, leg.get(n).z - leg.get(n - 1).z);
        float lastX = 0f, lastZ = 0f;
        for (Sample s : leg) {
            gone += Math.hypot(s.x - lastX, s.z - lastZ);
            lastX = s.x; lastZ = s.z;
            s.h += miss * Math.min(1f, gone / total);
        }
        // It stops while still leaning on its springs: let those come level, as the copy starts level
        for (int n = 1; n <= RATE / 2; n++) {
            float keep = 1f - ease(n, 0, RATE / 2);
            Sample s = new Sample();
            s.x = end.x; s.z = end.z; s.h = end.h;
            s.pitch = end.pitch * keep; s.roll = end.roll * keep; s.steer = end.steer * keep;
            leg.add(s);
        }
        List<Sample> both = new ArrayList<>(leg);
        for (Sample s : leg) {
            Sample back = new Sample();
            back.x = end.x - s.x; back.z = end.z - s.z; back.h = end.h + s.h;
            back.steer = s.steer; back.pitch = s.pitch; back.roll = s.roll;
            back.spinFront = s.spinFront; back.spinRear = s.spinRear;
            back.slideFront = s.slideFront; back.slideRear = s.slideRear;
            both.add(back);
        }
        return both;
    }

    /** Whether a half turn came out close enough to one, in little enough room, to be used. */
    private static boolean tidy(List<Sample> leg, float room) {
        Sample end = leg.get(leg.size() - 1);
        for (Sample s : leg) if (Math.hypot(s.x, s.z) > room) return false;
        return Math.abs(Math.PI - Math.abs(end.h)) < 0.15;
    }

    private static List<Sample> jTurn(float run, float power, float flick, float away) {
        float[] stopped = {0f};
        return simulate(0f, (t, u, v, r, turned, out) -> {
            float angle = Math.abs(turned);
            if (angle < flick && t < 4f) {
                out[1] = -power;
                out[0] = t > run ? -0.7f : 0f;
            } else {
                out[0] = clamp((float) (Math.PI - angle) * 0.9f, -0.5f, 0.5f);
                if (u < away && stopped[0] == 0f) out[1] = 0.6f;
                else { stopped[0] = 1f; out[2] = 0.7f; }
                if (stopped[0] > 0f && Math.hypot(u, v) < 0.15f) out[5] = 1f;
            }
        }, false);
    }

    private static List<Sample> doubleJTurn() {
        for (int tries = 0; tries < 30; tries++) {
            List<Sample> leg = jTurn(between(0.4f, 0.7f), between(0.8f, 1.15f), between(1.45f, 1.85f), between(1f, 3f));
            if (tidy(leg, 10f)) return thereAndBack(leg);
        }
        return thereAndBack(jTurn(0.45f, 1f, 1.6f, 2f));
    }

    private static List<Sample> handbrakeTurn(float run, float turnIn, float lock, float brake) {
        float[] caught = {0f};
        return simulate(0f, (t, u, v, r, turned, out) -> {
            float angle = Math.abs(turned);
            if (t < run) {
                out[1] = HB_POWER;
            } else if (t < run + turnIn) {
                out[0] = lock;
            } else if (angle < HB_FLICK && caught[0] == 0f && (t < run + 0.7f || Math.abs(r) > 0.5f)) {
                out[0] = lock;
                out[3] = 1f;
            } else {
                caught[0] = 1f;
                out[0] = clamp((float) (Math.PI - angle) * (u < 0 ? -HB_CATCH : HB_CATCH), -0.7f, 0.7f);
                out[2] = brake;
                if (Math.hypot(u, v) < 0.15f) out[5] = 1f;
            }
        }, false);
    }

    private static List<Sample> doubleHandbrake() {
        for (int tries = 0; tries < 60; tries++) {
            List<Sample> leg = handbrakeTurn(HB_RUN * between(0.93f, 1.05f), HB_TURN_IN + between(-0.07f, 0.05f),
                    HB_LOCK + between(-0.03f, 0.08f), HB_BRAKE + between(-0.15f, 0.15f));
            if (tidy(leg, 15f)) return thereAndBack(leg);
        }
        return thereAndBack(handbrakeTurn(HB_RUN, HB_TURN_IN, HB_LOCK, HB_BRAKE));
    }

    /** Throttle that brings a car going straight to rest at `to`. */
    private static float towards(float to, float at, float u) {
        return clamp((3.5f * (to - at) - 3.2f * u) / (0.45f * G), -0.6f, 0.6f);
    }

    /** Spins its front wheels against the handbrake, lets go, brakes and reverses back to its place. */
    private static List<Sample> burnout() {
        float[] at = {0f}, phase = {0f}, still = {0f};
        float dt = 1f / RATE;
        float held = between(1.6f, 2.6f), away = between(3.2f, 4.5f), spinUntil = between(2f, 3f);
        float weave = between(0.05f, 0.14f) * (CHANCE.nextBoolean() ? 1f : -1f), wave = between(2.2f, 4.5f);
        return home(simulate(0f, (t, u, v, r, turned, out) -> {
            at[0] += u * dt;
            out[0] = weave * (float) Math.sin(2 * Math.PI * Math.max(0f, at[0]) / wave);
            if (t < held) out[3] = out[4] = 1f;
            else if (phase[0] == 0f && u < away) { out[1] = 0.8f; out[4] = u < spinUntil ? 1f : 0f; }
            else if (phase[0] < 2f) {
                phase[0] = 1f;
                out[2] = 0.8f;
                if (u < 0.1f) phase[0] = 2f;
            } else {
                out[1] = towards(0f, at[0], u);
                still[0] = Math.abs(at[0]) < 0.12f && Math.abs(u) < 0.1f ? still[0] + dt : 0f;
                if (still[0] > 0.2f) out[5] = 1f;
            }
        }, false));
    }

    /**
     * Pulls out of its space in an S, then reverses back into it. The wheel is turned by distance
     * covered rather than by time, so that reversing retraces the way out.
     */
    private static List<Sample> parallelPark() {
        float length = between(5.3f, 6.3f), lockOn = between(0.48f, 0.65f), dt = 1f / RATE;
        float[] at = {0f}, phase = {0f}, still = {0f};
        List<Sample> samples = simulate(0f, (t, u, v, r, turned, out) -> {
            at[0] += u * dt;
            out[0] = lockOn * (float) Math.sin(2 * Math.PI * clamp(at[0] / length, 0f, 1f));
            float to = phase[0] == 0f ? length : 0f;
            out[1] = towards(to, at[0], u);
            still[0] = Math.abs(to - at[0]) < 0.12f && Math.abs(u) < 0.1f ? still[0] + dt : 0f;
            if (still[0] > 0.3f) {
                if (phase[0] == 0f) { phase[0] = 1f; still[0] = 0f; }
                else out[5] = 1f;
            }
        }, false);
        return home(samples);
    }

    /** What little a run lands off its spot by is taken out over its second half. */
    private static List<Sample> home(List<Sample> samples) {
        Sample end = samples.get(samples.size() - 1);
        float x = end.x, z = end.z, h = end.h;
        for (int n = 0; n < samples.size(); n++) {
            float share = ease(n, samples.size() * 0.5f, samples.size() - 1);
            Sample s = samples.get(n);
            s.x -= x * share; s.z -= z * share; s.h -= h * share;
        }
        return samples;
    }

    /** How far up the ramp a wheel at `z` has climbed; past its end the wheel stays up, in the air. */
    private static float climbed(float z) {
        return RAMP_HEIGHT * clamp((z - RAMP_FROM) / RAMP_LENGTH, 0f, 1f);
    }

    /**
     * Runs one side up a ramp, carries on along on the other two wheels, drops back and reverses to
     * its place. The ramp is gone by then.
     */
    private static Move twoWheels() {
        float far = between(10f, 11.5f), top = between(0.62f, 0.72f), wobbles = between(1.2f, 2f);
        List<Sample> samples = follow(9f, (t, out) -> {
            out[0] = 0f;
            out[1] = far * (ease(t, 0.7f, 5f) - ease(t, 5.6f, 8.6f));
            out[2] = 0f;
        });
        Spring heave = new Spring(2.3f, 0.3f), lean = new Spring(2.0f, 0.3f);
        float offAt = -1f; // when the back wheel left the ramp
        float rampLean = (float) Math.asin(RAMP_HEIGHT / TRACK);
        boolean down = false;
        int gone = 0;
        for (int n = 0; n < samples.size(); n++) {
            float t = (float) n / RATE;
            Sample s = samples.get(n);
            float up = 0f;
            if (t < 5.3f) {
                // A little ahead of the axle: a round tyre meets a slope before its lowest point does
                float front = climbed(s.z + 1.251f), rear = climbed(s.z - 1.191f);
                if (offAt < 0f && s.z - 1.221f >= RAMP_FROM + RAMP_LENGTH) {
                    offAt = t;
                    gone = n + RATE / 4;
                }
                up = (float) Math.asin((front + rear) / 2f / TRACK);
                s.tilt = -(float) Math.atan((front - rear) / 2f / 2.442f);
                // The body takes half the difference between the ramp's two wheels, the suspension the rest
                s.warp = (front - rear) / 4f;
                if (offAt >= 0f) {
                    float since = t - offAt;
                    float wobble = 0.05f * (float) Math.sin(2 * Math.PI * wobbles * since) * ease(since, 0.4f, 0.7f);
                    up = (rampLean + (top - rampLean) * ease(since, 0f, 0.5f) + wobble) * (1f - ease(since, 1.2f, 1.75f));
                    if (!down && since >= 1.75f) {
                        down = true;
                        heave.kick(-1.4f);
                        lean.kick(-0.4f);
                    }
                }
            }
            // Turned about where the wheels of the side that stays down touch the ground
            s.bank = up;
            s.x -= 0.719f * (1f - (float) Math.cos(up));
            s.y = 0.719f * (float) Math.sin(up);
            s.heave = clamp(heave.step(0f, 1f / RATE), -0.1f, 0.08f);
            s.roll += lean.step(0f, 1f / RATE);
        }
        Move move = new Move(rested(samples), 1.2f, Float.NaN);
        move.rampSide = 1f;
        move.rampGone = gone;
        return move;
    }

    /**
     * Hydraulics, as on an American lowrider: drops low, pumps its nose, hops the front wheels off the
     * ground ever higher, then rocks from side to side and comes back up to its usual height.
     */
    private static List<Sample> lowrider() {
        float dt = 1f / RATE, beat = between(0.6f, 0.72f);
        int hops = 4 + CHANCE.nextInt(2);
        float hopFrom = 1.9f, rockFrom = hopFrom + hops * beat + 0.4f, end = rockFrom + 2.6f;
        List<Sample> samples = new ArrayList<>();
        Spring squat = new Spring(2.6f, 0.35f);
        int landed = 0;
        for (int n = 0; n <= (int) (end * RATE); n++) {
            float t = n * dt;
            Sample s = new Sample();
            float low = ease(t, 0f, 0.45f) * (1f - ease(t, end - 0.8f, end - 0.2f));
            s.heave = -0.07f * low;
            // Two pumps of the front, wheels still down
            if (t > 0.6f && t < 1.8f) {
                float pump = (float) Math.sin(Math.PI * (t - 0.6f) / 0.6f);
                s.pitch = -0.065f * pump * pump;
                s.heave += 0.05f * pump * pump;
            }
            // The hops: the whole car rears up about where its back wheels stand
            float into = (t - hopFrom) / beat;
            if (into >= 0f && into < hops) {
                int hop = (int) into;
                float part = into - hop, height = 0.13f + 0.19f * hop / (hops - 1);
                float air = clamp((part - 0.2f) / 0.68f, 0f, 1f);
                float up = height * 4f * air * (1f - air);
                s.tilt = -up;
                s.y = 1.221f * (float) Math.sin(up);
                s.z = -1.221f * (1f - (float) Math.cos(up));
                // pumped down just before it fires, and thrown up as it does
                s.pitch = 0.035f * (float) Math.sin(Math.PI * clamp(part / 0.2f, 0f, 1f))
                        - 0.05f * (float) Math.sin(Math.PI * air);
            }
            if (landed < hops && t >= hopFrom + (landed + 0.88f) * beat) { // the slam
                landed++;
                squat.kick(-0.7f);
            }
            s.heave += squat.step(0f, dt);
            // Side to side
            float rocking = ease(t, rockFrom, rockFrom + 0.3f) * (1f - ease(t, end - 1f, end - 0.5f));
            float sway = (float) Math.sin(2 * Math.PI * 1.5f * (t - rockFrom));
            s.roll = 0.095f * sway * rocking;
            s.heave += 0.035f * sway * sway * rocking;
            samples.add(s);
        }
        return samples;
    }

    // How far from the middle of the view a stunt may take the car, across it and away from the camera
    private static final float ACROSS = 0.6f, AWAY = 0.8f;

    /**
     * Where the camera looks during a stunt, so that the car stays on screen: it hardly moves for a
     * small manoeuvre, and trails a big one by no more than the limits above. The path is smoothed
     * around the present moment, not just behind it, so that the camera never falls behind.
     */
    static void frame(List<Sample> samples, float at, float yaw, float[] pan) {
        int i = (int) at, last = samples.size() - 1, reach = RATE / 4;
        float part = at - i, x = 0f, z = 0f;
        for (int k = -reach; k <= reach; k++) {
            Sample a = samples.get(Math.max(0, Math.min(i + k, last)));
            Sample b = samples.get(Math.max(0, Math.min(i + k + 1, last)));
            x += a.x + (b.x - a.x) * part;
            z += a.z + (b.z - a.z) * part;
        }
        x /= 2 * reach + 1;
        z /= 2 * reach + 1;
        float sin = (float) Math.sin(yaw), cos = (float) Math.cos(yaw);
        float across = x * cos - z * sin, away = -x * sin - z * cos;
        across -= ACROSS * (float) Math.tanh(across / ACROSS);
        away -= AWAY * (float) Math.tanh(away / AWAY);
        pan[0] = across * cos - away * sin;
        pan[1] = -across * sin - away * cos;
    }

    /** A stunt for a tap: as build, and half the time the other way round. */
    static Move stunt(String name) {
        Move move = build(name);
        if (CHANCE.nextBoolean()) {
            for (Sample s : move.samples) {
                s.x = -s.x; s.h = -s.h; s.steer = -s.steer; s.roll = -s.roll; s.bank = -s.bank; s.warp = -s.warp;
            }
            move.rampSide = -move.rampSide;
        }
        return move;
    }

    static String pickMove(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("car", Context.MODE_PRIVATE);
        String last = prefs.getString("arrival", "");
        List<String> choices = new ArrayList<>();
        for (String n : NAMES) if (!n.equals(last)) choices.add(n);
        String picked = choices.get(new Random().nextInt(choices.size()));
        prefs.edit().putString("arrival", picked).apply();
        return picked;
    }

    static Move build(String name) {
        switch (name) {
            case "handbrake": {
                List<Sample> s = drive(11f, (t, u, v, r, turned, out) -> {
                    if (t > 0.35f && Math.abs(turned) < 2.25f) { out[0] = 0.72f; out[3] = 1f; }
                    else if (Math.abs(turned) >= 2.25f) {
                        out[0] = clamp((float) (Math.PI - Math.abs(turned)) * 1.1f, -0.55f, 0.55f);
                        out[2] = u < 3.5f ? 0.8f : 0.35f;
                    }
                });
                return new Move(s, 1.3f, Float.NaN);
            }
            case "jturn": {
                List<Sample> s = drive(-10.5f, (t, u, v, r, turned, out) -> {
                    if (t > 0.3f && Math.abs(turned) < 2.15f) out[0] = -0.7f;
                    else if (Math.abs(turned) >= 2.15f) {
                        out[0] = clamp((float) (Math.PI - Math.abs(turned)) * 0.9f, -0.5f, 0.5f);
                        out[2] = t > 1.25f ? 0.7f : 0f;
                    }
                });
                return new Move(s, 1.25f, Float.NaN);
            }
            case "sideways": {
                List<Sample> s = drive(10.5f, (t, u, v, r, turned, out) -> {
                    if (t > 0.3f && Math.abs(turned) < 1.15f) { out[0] = 0.65f; out[3] = 1f; }
                    else if (Math.abs(turned) >= 1.15f) { out[0] = -0.5f; out[2] = 0.75f; }
                });
                return new Move(s, 1.3f, Float.NaN);
            }
            case "emergency": {
                List<Sample> s = drive(11f, (t, u, v, r, turned, out) -> {
                    out[2] = t > 0.45f ? 1f : 0f;
                });
                return new Move(s, 1.1f, Float.NaN);
            }
            case "sweep": {
                List<Sample> s = drive(12f, (t, u, v, r, turned, out) -> {
                    if (t < 1.35f) { out[0] = 0.45f; out[1] = 0.2f; }
                    else { out[0] = -0.15f * clamp(u / 4f, 0f, 1f); out[2] = t > 1.55f ? 0.75f : 0f; }
                });
                return new Move(s, 1.45f, 0.25f);
            }
            case "drop": {
                float dt = 1f / RATE;
                List<Sample> samples = new ArrayList<>();
                float y = 7.5f, vy = 0f, roll = 0.09f;
                Spring heave = new Spring(2.3f, 0.36f), pitch = new Spring(1.9f, 0.35f), lean = new Spring(2.0f, 0.38f);
                boolean hit = false;
                for (int n = 0; n < (int) (2.3f * RATE); n++) {
                    Sample s = new Sample();
                    if (!hit) {
                        vy -= G * dt;
                        y += vy * dt;
                        if (y <= 0f) {
                            y = 0f;
                            hit = true;
                            heave.kick(-2.2f);
                            pitch.kick(0.45f);
                            lean.kick(-0.35f);
                            s.landed = true;
                        }
                        s.y = y;
                        s.roll = roll * (1f - Math.min(n / (0.6f * RATE), 1f) * 0.5f);
                        s.pitch = -0.04f;
                    } else {
                        s.heave = clamp(heave.step(0f, dt), -0.12f, 0.08f);
                        s.pitch = pitch.step(0f, dt);
                        s.roll = lean.step(0f, dt);
                    }
                    samples.add(s);
                }
                return new Move(samples, 1.15f, Float.NaN);
            }
            case "lowrider": return new Move(rested(lowrider()), 1.05f, Float.NaN);
            case "jturn2": return new Move(rested(doubleJTurn()), 1.35f, Float.NaN);
            case "handbrake2": return new Move(rested(doubleHandbrake()), 1.35f, Float.NaN);
            case "parallel": return new Move(rested(parallelPark()), 1.25f, Float.NaN);
            case "twowheels": return twoWheels();
            case "burnout": return new Move(rested(burnout()), 1.15f, Float.NaN);
            default: { // roll
                List<Sample> s = drive(5.5f, (t, u, v, r, turned, out) -> {
                    // coasts a moment first, to start from behind the side panel
                    out[2] = t > 1.05f ? 0.38f : 0f;
                });
                return new Move(s, 1f, Float.NaN);
            }
        }
    }
}
