package com.cart3r.bubbleasmr.luminous

import kotlin.math.sqrt

/**
 * Small fixed-capacity touch field. Released effects remain alive and decay
 * gradually. All public methods are synchronized because Android touch input
 * and the GL render loop may run on different threads.
 */
class PersistentTouchField(private val capacity: Int = 8) {
    private data class Slot(
        var x: Float = 0f, var y: Float = 0f, var radius: Float = 0.02f,
        var energy: Float = 0f, var age: Float = 0f,
        var realm: RealmType = RealmType.LANDSCAPE,
        var dx: Float = 0f, var dy: Float = 0f,
        var occupied: Boolean = false, var held: Boolean = false
    )

    private val slots = Array(capacity.coerceIn(1, 8)) { Slot() }
    private var active = -1
    private var realm = RealmType.LANDSCAPE
    private var traceClock = 0f

    @Synchronized fun setRealm(value: RealmType) { realm = value }

    @Synchronized fun begin(x: Float, y: Float) {
        val i = acquire()
        active = i
        val s = slots[i]
        s.x = x.clamp01(); s.y = y.clamp01()
        s.radius = 0.025f; s.energy = 1f; s.age = 0f
        s.realm = realm; s.dx = 0f; s.dy = 0f
        s.occupied = true; s.held = true
        traceClock = 0f
    }

    @Synchronized fun move(x: Float, y: Float, dx: Float, dy: Float, dt: Float) {
        if (active !in slots.indices) return
        val s = slots[active]
        if (!s.held) return
        s.x = x.clamp01(); s.y = y.clamp01()
        s.dx = dx.coerceIn(-1f, 1f); s.dy = dy.coerceIn(-1f, 1f)
        s.energy = 1f
        traceClock += dt.coerceIn(0f, 0.05f)
        if (sqrt(dx * dx + dy * dy) > 0.008f && traceClock >= 0.12f) {
            val t = slots[acquire(exclude = active)]
            t.x = s.x; t.y = s.y; t.radius = 0.016f
            t.energy = 0.62f; t.age = 0f; t.realm = realm
            t.dx = s.dx; t.dy = s.dy; t.occupied = true; t.held = false
            traceClock = 0f
        }
    }

    @Synchronized fun end(x: Float, y: Float) {
        if (active !in slots.indices) return
        val s = slots[active]
        s.x = x.clamp01(); s.y = y.clamp01()
        s.held = false
        active = -1
    }

    @Synchronized fun cancel() { endCurrent() }

    @Synchronized fun update(deltaSeconds: Float) {
        val dt = deltaSeconds.coerceIn(0f, 0.05f)
        for (s in slots) {
            if (!s.occupied || s.held) continue
            s.age += dt
            val decay = when (s.realm) {
                RealmType.LANDSCAPE -> 0.045f
                RealmType.FOREST -> 0.022f
                RealmType.GEOMETRY -> 0.035f
                RealmType.MANDELBULB -> 0.05f
            }
            s.energy = (s.energy - decay * dt).coerceAtLeast(0f)
            s.radius += dt * when (s.realm) {
                RealmType.LANDSCAPE -> 0.03f
                RealmType.FOREST -> 0.012f
                RealmType.GEOMETRY -> 0.02f
                RealmType.MANDELBULB -> 0.026f
            }
            s.dx *= (1f - dt * 1.5f).coerceAtLeast(0f)
            s.dy *= (1f - dt * 1.5f).coerceAtLeast(0f)
            if (s.energy < 0.015f || s.age > 30f) s.occupied = false
        }
    }

    @Synchronized fun snapshot(): List<TouchEffect> {
        val out = ArrayList<TouchEffect>(capacity)
        for (s in slots) if (s.occupied) {
            out.add(TouchEffect(s.x, s.y, s.radius, s.energy, s.age,
                                s.realm, s.dx, s.dy))
        }
        return out
    }

    private fun endCurrent() {
        if (active in slots.indices) slots[active].held = false
        active = -1
    }

    private fun acquire(exclude: Int = -1): Int {
        for (i in slots.indices) if (i != exclude && !slots[i].occupied) return i
        var chosen = -1
        var weakest = Float.MAX_VALUE
        for (i in slots.indices) {
            val s = slots[i]
            if (i != exclude && !s.held && s.energy < weakest) {
                weakest = s.energy; chosen = i
            }
        }
        return if (chosen >= 0) chosen else (0 until slots.size).first { it != exclude }
    }
}
