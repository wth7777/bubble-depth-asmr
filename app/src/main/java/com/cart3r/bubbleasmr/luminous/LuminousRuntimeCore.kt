package com.cart3r.bubbleasmr.luminous

/**
 * Renderer-independent runtime core. Android host code feeds audio and touch
 * events, then consumes immutable snapshots on the GL thread.
 */
class LuminousRuntimeCore(seed: Int = 0x51A7) {
    private val journey = RealmJourneyEngine(seed)
    private val touches = PersistentTouchField(8)
    private var audio = AudioBands()
    private var disposed = false

    @Synchronized fun setAudio(bass: Float, mids: Float, highs: Float, beat: Float = 0f) {
        check(!disposed)
        audio = AudioBands(bass, mids, highs, beat).normalized()
        journey.setAudio(audio)
    }

    @Synchronized fun setRealm(realm: RealmType) {
        check(!disposed)
        touches.setRealm(realm)
    }

    @Synchronized fun touchDown(x: Float, y: Float) {
        check(!disposed)
        touches.begin(x, y)
    }

    @Synchronized fun touchMove(x: Float, y: Float, dx: Float, dy: Float, dt: Float) {
        check(!disposed)
        journey.steer(dx * 1.15f, dy * 1.15f)
        touches.move(x, y, dx, dy, dt)
    }

    @Synchronized fun touchUp(x: Float, y: Float) {
        check(!disposed)
        touches.end(x, y)
    }

    @Synchronized fun cancelTouch() {
        if (!disposed) touches.cancel()
    }

    @Synchronized fun update(deltaSeconds: Float): JourneySnapshot {
        check(!disposed)
        touches.update(deltaSeconds)
        val frame = journey.update(deltaSeconds)
        return frame.copy(touches = touches.snapshot())
    }

    @Synchronized fun holdJourneyAtSafeBoundary(hold: Boolean) {
        check(!disposed)
        journey.holdAtSafeBoundary(hold)
    }

    @Synchronized fun dispose() {
        disposed = true
        touches.cancel()
    }
}
