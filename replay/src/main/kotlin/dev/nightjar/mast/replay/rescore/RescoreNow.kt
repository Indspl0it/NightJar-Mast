package dev.nightjar.mast.replay.rescore

import dev.nightjar.mast.replay.engine.ReplaySource

/**
 * Re-scores the events of [source] and writes the result at once, for a caller that has no user to
 * accept a plan (the database recovery, after it rebuilt the events from the bridge ring).
 *
 * It is [Rescorer.recompute] followed by [Rescorer.accept], so every rule of the re-scorer holds:
 * an incident that is still open, or that changed after the plan, stays as it is and is reported as
 * a conflict; a removed incident keeps its record with the verdict Info; each change is recorded in
 * the re-score log. A source that cannot be read throws [dev.nightjar.mast.replay.engine.ReplayException]
 * before anything is written.
 */
suspend fun Rescorer.rescoreNow(request: RescoreRequest, source: ReplaySource): AcceptResult =
    accept(recompute(request, source))
