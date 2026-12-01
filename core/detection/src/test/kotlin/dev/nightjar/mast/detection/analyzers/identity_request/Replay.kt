package dev.nightjar.mast.detection.analyzers.identity_request

import dev.nightjar.mast.detection.analyzers.support.FixtureReplay

/** Replays the fixtures of this folder through the shipped descriptor (see [FixtureReplay]). */
internal val Replay: FixtureReplay = FixtureReplay("identity-request")
