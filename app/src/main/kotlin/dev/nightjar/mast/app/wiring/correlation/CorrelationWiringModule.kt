package dev.nightjar.mast.app.wiring.correlation

import android.content.Context
import android.content.res.AssetManager
import android.os.SystemClock
import dagger.BindsOptionalOf
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.ExtraGate
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.gates.WitnessQuery
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.rules.CorrelationRuleLoader
import dev.nightjar.mast.correlation.types.IncidentTypeCardLoader
import dev.nightjar.mast.detection.runtime.compile.AssetManagerAnalyzerSource
import dev.nightjar.mast.replay.pipeline.correlation.ContextGateStates
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationInputs
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationPipeline
import dev.nightjar.mast.replay.pipeline.correlation.DescriptorIndex
import dev.nightjar.mast.replay.pipeline.correlation.NotificationIntentPort
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Singleton
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * Wires the correlator pipeline into the app.
 *
 * - The detector scheduler hands its findings to the pipeline (the correlator intake), so the
 *   store fallback of the scheduler is used only when this module is missing.
 * - The pipeline publishes the incident stream and the incident feed.
 * - Gate states come from the gate checks of the context module, with the travel gates and any
 *   other contributed gate (`@IntoSet ExtraGate`).
 * - Notification intents go to the alert pipeline when a [NotificationIntentPort] is bound.
 *   Until then they are kept and Health says that alerts are not connected.
 * - It starts as an app-start task before the detector scheduler.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CorrelationWiringModule {

    /** The alert pipeline that takes notification intents, once it is wired. */
    @BindsOptionalOf
    abstract fun optionalIntentPort(): NotificationIntentPort

    /** Gates that other parts of the app evaluate, for example the travel gates. */
    @Multibinds
    abstract fun extraGates(): Set<ExtraGate>

    companion object {
        private const val TAG = "NightJarCorrelation"
        private const val MAX_LOGGED_RULE_ERRORS = 16

        /** The app-start position: after the recorder, before the detector scheduler. */
        const val CORRELATOR_ORDER: Int = AppStartOrder.RECORDER + 40

        /**
         * The one second SIM witness log of the app. The detection sink writes every finding into
         * it, and the gate checks of detection and correlation read it.
         */
        @Provides
        @Singleton
        fun witnessLog(): WitnessLog = WitnessLog()

        /** The gate checks of every SIM, shared by the detector scheduler and the correlator. */
        @Provides
        @Singleton
        fun contextGateProvider(
            records: ContextRecords,
            witnesses: WitnessLog,
            extras: Set<@JvmSuppressWildcards ExtraGate>,
            witnessQuery: WitnessQuery,
        ): ContextGateProvider = ContextGateProvider(records, witnesses, extras, witnessQuery)

        @Provides
        @Singleton
        fun correlationPipeline(
            @ApplicationContext context: Context,
            store: IncidentStore,
            gateProvider: ContextGateProvider,
            intentPort: Optional<NotificationIntentPort>,
            health: HealthRegistry,
            servingFixes: ServingFixSource,
            baselineQuery: Lazy<BaselineQuery>,
        ): CorrelationPipeline {
            val elapsed = ElapsedClock { SystemClock.elapsedRealtimeNanos() }
            val assets = context.assets
            return CorrelationPipeline(
                store = store,
                load = { loadInputs(assets) },
                gateStates = ContextGateStates(gateProvider, elapsed),
                intentPort = intentPort.orElse(null),
                health = health,
                elapsed = elapsed,
                wall = WallClock { System.currentTimeMillis() },
                // Own fixes while each cell served: the incident location and the 5G site groups.
                servingFixes = servingFixes,
                // The learning cap reads the state of each rate finding's baseline. The pipeline
                // makes the baselines once at its start, on its own coroutine and outside its locks.
                baselines = baselineQuery::get,
            )
        }

        @Provides
        fun correlatorSink(pipeline: CorrelationPipeline): CorrelatorSink = pipeline

        @Provides
        fun incidentStream(pipeline: CorrelationPipeline): IncidentStream = pipeline

        @Provides
        fun incidentFeed(pipeline: CorrelationPipeline): IncidentFeed = pipeline

        @Provides
        @IntoSet
        fun correlatorTask(pipeline: Lazy<CorrelationPipeline>): AppStartTask = object : AppStartTask {
            override val name: String = "correlator"
            override val order: Int = CORRELATOR_ORDER

            override fun start() {
                pipeline.get().start(correlationScope())
            }
        }

        /** Loads the descriptors and the cards off the main thread and names what did not load. */
        internal suspend fun loadInputs(assets: AssetManager): CorrelationInputs = withContext(Dispatchers.IO) {
            val descriptors = DescriptorIndex.build(AssetManagerAnalyzerSource(assets))
            val cards = IncidentTypeCardLoader.fromAssets(assets)
            val rules = CorrelationRuleLoader.fromAssets(assets)
            val problem = when {
                descriptors.listingFailed -> "correlator_descriptors_unreadable"
                cards.errors.isNotEmpty() ||
                    cards.cards.size < IncidentTypeCardLoader.TABLE_ORDER.size -> "correlator_cards_incomplete"
                rules.errors.isNotEmpty() -> "correlator_rules_incomplete"
                else -> null
            }
            if (descriptors.skipped > 0) NjLog.w(TAG, "Skipped ${descriptors.skipped} analyzer descriptors.")
            rules.errors.take(MAX_LOGGED_RULE_ERRORS).forEach { NjLog.w(TAG, "Correlation rule ${it.file}: ${it.message}") }
            CorrelationInputs(descriptors, cards.cards, problem, rules.rules)
        }

        private fun correlationScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
                NjLog.e(TAG, "A correlation job failed.", error)
            },
        )
    }
}
