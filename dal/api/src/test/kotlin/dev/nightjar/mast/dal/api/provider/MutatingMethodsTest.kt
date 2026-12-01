package dev.nightjar.mast.dal.api.provider

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import org.junit.Test
import kotlin.reflect.KFunction
import kotlin.reflect.full.declaredMemberFunctions

/**
 * Checks by reflection that every method that changes state takes a journal transaction and
 * returns a control result, and that no method without a transaction can change state.
 */
class MutatingMethodsTest {

    private val functions: List<Pair<String, KFunction<*>>> = PROVIDER_INTERFACES.flatMap { type ->
        type.declaredMemberFunctions.map { "${type.simpleName}.${it.name}" to it }
    }

    @Test
    fun theExpectedMutatingMethodsExist() {
        val mutating = functions.filter { (_, f) -> f.looksMutating() }.map { it.first }

        assertThat(mutating).containsExactlyElementsIn(EXPECTED_MUTATING)
    }

    @Test
    fun everyMutatingMethodTakesATxnIdAndReturnsAControlResult() {
        functions.filter { (_, f) -> f.looksMutating() }.forEach { (name, f) ->
            assertWithMessage("$name must take a non-null TxnId").that(f.takesTxnId()).isTrue()
            assertWithMessage("$name must return a ControlResult").that(f.returnsControlResult()).isTrue()
        }
    }

    @Test
    fun everyMethodThatReturnsAControlResultTakesATxnId() {
        functions.filter { (_, f) -> f.returnsControlResult() }.forEach { (name, f) ->
            assertWithMessage("$name returns a ControlResult without a TxnId").that(f.takesTxnId()).isTrue()
        }
    }

    @Test
    fun everyMethodThatTakesATxnIdReturnsAControlResult() {
        functions.filter { (_, f) -> f.valueParameters.any { it.type.classifier == TxnId::class } }
            .forEach { (name, f) ->
                assertWithMessage("$name takes a TxnId but does not return a ControlResult")
                    .that(f.returnsControlResult())
                    .isTrue()
            }
    }

    @Test
    fun noReadMethodTakesATxnId() {
        functions.filterNot { (_, f) -> f.looksMutating() }.forEach { (name, f) ->
            assertWithMessage("$name reads, so it must not take a TxnId").that(f.takesTxnId()).isFalse()
        }
    }

    private fun KFunction<*>.looksMutating(): Boolean = MUTATING_PREFIXES.any { name.startsWith(it) }

    private fun KFunction<*>.takesTxnId(): Boolean =
        valueParameters.count { it.type.classifier == TxnId::class && !it.type.isMarkedNullable } == 1

    private fun KFunction<*>.returnsControlResult(): Boolean =
        returnType.classifier == ControlResult::class && !returnType.isMarkedNullable

    private companion object {
        /** Name prefixes of methods that change modem, network or location state. */
        val MUTATING_PREFIXES: List<String> =
            listOf("set", "write", "delete", "request", "avoid", "clear", "restart", "apply", "remove", "reset")

        val EXPECTED_MUTATING: List<String> = listOf(
            "NvStore.write",
            "NvStore.delete",
            "RadioPolicyProvider.setAllowedNetTypes",
            "RadioPolicyProvider.setNullCipherAllowed",
            "RadioPolicyProvider.setTransparency",
            "RadioPolicyProvider.setN1Mode",
            "RadioPolicyProvider.setBandPreference",
            "RadioPolicyProvider.setAirplaneMode",
            "RadioPolicyProvider.requestReselection",
            "RadioPolicyProvider.avoidCell",
            "RadioPolicyProvider.clearAvoidCell",
            "RadioPolicyProvider.restartModem",
            "LocationControlProvider.setSupl",
            "LocationControlProvider.setXtra",
            "LocationControlProvider.setLppEnabled",
            "LocationControlProvider.setMdtDisabled",
            "LocationControlProvider.setLegacyKnob",
        )
    }
}
