package dev.nightjar.mast.core.api.read.fakes

/**
 * One fake for each read interface, all seeded with the design mockup data, for screen previews and
 * screenshot tests. Each call to [create] returns new fakes, so tests do not share state.
 */
public class DesignReadFakes private constructor(
    public val verdictFeed: FakeVerdictFeed,
    public val incidentReader: FakeIncidentReader,
    public val incidentStream: FakeIncidentStream,
    public val timelineReader: FakeTimelineReader,
    public val weekSummaryReader: FakeWeekSummaryReader,
    public val towerReader: FakeTowerReader,
    public val radioLiveFeed: FakeRadioLiveFeed,
    public val healthFeed: FakeHealthFeed,
    public val protectionStateReader: FakeProtectionStateReader,
    public val journalReader: FakeJournalReader,
    public val downloadLogReader: FakeDownloadLogReader,
) {
    public companion object {
        /** Returns a new set of seeded fakes. */
        public fun create(): DesignReadFakes = DesignReadFakes(
            verdictFeed = FakeVerdictFeed.seeded(),
            incidentReader = FakeIncidentReader.seeded(),
            incidentStream = FakeIncidentStream(),
            timelineReader = FakeTimelineReader.seeded(),
            weekSummaryReader = FakeWeekSummaryReader.seeded(),
            towerReader = FakeTowerReader.seeded(),
            radioLiveFeed = FakeRadioLiveFeed.seeded(),
            healthFeed = FakeHealthFeed.seeded(),
            protectionStateReader = FakeProtectionStateReader.seeded(),
            journalReader = FakeJournalReader.seeded(),
            downloadLogReader = FakeDownloadLogReader.seeded(),
        )
    }
}
