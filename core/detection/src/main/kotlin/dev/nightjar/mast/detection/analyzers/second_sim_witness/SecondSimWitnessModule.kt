package dev.nightjar.mast.detection.analyzers.second_sim_witness

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Provides the one second-SIM witness of the app, with the rules of the bundled witness config.
 * When the config cannot be read or does not parse, the witness has no rules: every result is
 * unknown and nothing is lowered.
 */
@Module
@InstallIn(SingletonComponent::class)
object SecondSimWitnessModule {
    @Provides
    @Singleton
    fun witness(@ApplicationContext context: Context): SecondSimWitness {
        val text = try {
            context.assets.open(WitnessRules.ASSET).use { String(it.readBytes(), Charsets.UTF_8) }
        } catch (_: Exception) {
            null
        }
        val rules = text?.let { (WitnessRules.parse(it) as? WitnessRulesResult.Ok)?.rules }
        return SecondSimWitness(rules)
    }
}
