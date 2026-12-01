package dev.nightjar.mast.detection.dsl

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.EmitSeverity
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.dsl.GuardFixtures.IDENTITY
import dev.nightjar.mast.detection.dsl.GuardFixtures.SCHEMA
import dev.nightjar.mast.detection.dsl.GuardFixtures.error
import dev.nightjar.mast.detection.dsl.GuardFixtures.guard
import org.junit.Assert.assertThrows
import org.junit.Test

class GuardCompilerTest {

    // The whole language compiles

    @Test
    fun `literals, fields, comparisons, boolean operators and the ternary compile`() {
        guard("event.identity_type == IMSI && event.security_state == NONE && !attachWindow()")
        guard("event.identity_type != IMEI || false")
        guard("ctx.cell.pci >= 3 && ctx.cell.pci < 504.5")
        guard("ctx.cell.plmn == '001-01'")
        guard("ctx.attached ? ctx.cell.pci > 1 : true")
        guard("(event.identity_type == IMSI) == true")
        guard("event.age > 30s", setOf("RegistrationState"))
        guard("event.net_type == NR_SA", setOf("RegistrationState"))
    }

    @Test
    fun `every guard function compiles with its arguments`() {
        guard("seen(IdentityRequested)")
        guard("seen(SecurityModeObserved, 10m)")
        guard("count(IdentityRequested, 10m) >= 3")
        guard("homePlmn(event.cell)")
        guard("homePlmn(ctx.serving)")
        guard("homeNetwork() && !roaming()")
        guard("recentLongDisconnect(30)")
        guard("twoGNormalHere() || familiarArea() || attachWindow()")
        guard("securityState() == NAS_SECURE")
        guard("selfInducedNetTypeChange(60)")
        guard("baseline(identity_requests).tail(4) < 0.01")
        guard("baseline(paging_rate).ratio(ctx.cell.pci) > 3")
    }

    @Test
    fun `a field present with one type in every event of the transition compiles`() {
        guard("homePlmn(event.cell)", setOf("IdentityRequested", "SecurityModeObserved", "RegistrationState"))
        guard("event.plmn == '001-01'", setOf("IdentityRequested", "RegistrationState"))
    }

    // Type errors

    @Test
    fun `a guard must be true or false`() {
        assertThat(error("ctx.cell.pci").detail).contains("true or false")
        assertThat(error("count(IdentityRequested, 5m)").detail).contains("true or false")
        assertThat(error("IMSI").detail).contains("true or false")
        assertThat(error("ctx.attached ? 1 : 2").detail).contains("true or false")
    }

    @Test
    fun `operands of boolean operators must be true or false`() {
        assertThat(error("ctx.cell.pci && true").detail).contains("left operand of &&")
        assertThat(error("true || 'x'").detail).contains("right operand of ||")
        assertThat(error("!ctx.cell.pci").detail).contains("operand of !")
        assertThat(error("ctx.cell.pci ? true : false").detail).contains("condition of a ternary")
    }

    @Test
    fun `comparisons need operands of one type`() {
        assertThat(error("ctx.cell.pci == '3'").detail).contains("cannot compare")
        assertThat(error("ctx.cell.pci == 10m").detail).contains("cannot compare")
        assertThat(error("ctx.attached == 1").detail).contains("cannot compare")
        assertThat(error("ctx.cell.plmn == IMSI").detail).contains("cannot compare")
        assertThat(error("event.identity_type == event.security_state").detail).contains("cannot compare")
    }

    @Test
    fun `order comparisons need two numbers or two durations`() {
        assertThat(error("ctx.cell.plmn < 'b'").detail).contains("two numbers or two durations")
        assertThat(error("ctx.attached > false").detail).contains("two numbers or two durations")
        assertThat(error("event.identity_type > IMSI").detail).contains("two numbers or two durations")
        assertThat(error("event.age > 3", setOf("RegistrationState")).detail).contains("two numbers or two durations")
    }

    @Test
    fun `an enum constant must be a value of the enum it meets`() {
        val e = error("event.identity_type == NR_SA")
        assertThat(e.detail).contains("\"NR_SA\" is not a value of IdentityType")
        assertThat(error("securityState() == IMSI").detail).contains("not a value of SecurityState")
        assertThat(error("event.identity_type == (ctx.attached ? IMSI : LTE)").detail).contains("\"LTE\"")
    }

    @Test
    fun `the security state type uses the short protobuf names and leaves out the zero value`() {
        assertThat(GuardType.SECURITY_STATE.values)
            .containsExactly("NONE", "AUTH_IN_PROGRESS", "NAS_SECURE", "AS_SECURE")
    }

    @Test
    fun `a guard cannot test for an unknown enum value`() {
        assertThat(error("securityState() == UNKNOWN").detail).contains("\"UNKNOWN\" is not a value of SecurityState")
        assertThat(error("event.security_state != UNKNOWN").detail).contains("not a value of SecurityState")
        assertThat(error("event.security_state == UNSPECIFIED").detail).contains("not a value of SecurityState")
    }

    @Test
    fun `an enum type cannot hold the zero value or a blank name`() {
        listOf("UNKNOWN", "UNSPECIFIED", "NET_TYPE_UNSPECIFIED", "", " ").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { GuardType.Enum("NetType", setOf("LTE", bad)) }
        }
        val proto = GuardType.Enum.fromProto("NetType", "NET_TYPE_", listOf("NET_TYPE_UNSPECIFIED", "NET_TYPE_LTE"))
        assertThat(proto.values).containsExactly("LTE")
    }

    @Test
    fun `two bare constants cannot be compared`() {
        assertThat(error("IMSI == IMSI").detail).contains("cannot compare two constants")
        assertThat(error("IMSI != IMEI").detail).contains("cannot compare two constants")
        assertThat(error("(ctx.attached ? IMSI : IMEI) == IMSI").detail).contains("cannot compare two constants")
        // A ternary of constants is fine when it meets a typed side.
        guard("event.identity_type == (ctx.attached ? IMSI : IMEI)")
    }

    @Test
    fun `the results of a ternary must have one type`() {
        assertThat(error("(ctx.attached ? 1 : 'a') == 1").detail).contains("same type")
        assertThat(error("(ctx.attached ? IMSI : 1) == 1").detail).contains("same type")
    }

    @Test
    fun `unknown names are errors with their position`() {
        val field = error("ctx.cell.pci > 1 && ctx.nope == 1")
        assertThat(field.detail).contains("Unknown context field ctx.nope")
        assertThat(field.position).isEqualTo(20)

        assertThat(error("event.nope == 1").detail).contains("has no field event.nope")
        assertThat(error("seen(NoSuchEvent)").detail).contains("Unknown event type \"NoSuchEvent\"")
        assertThat(error("count(NoSuchEvent, 1m) > 1").detail).contains("Unknown event type")
        assertThat(error("baseline(no_metric).tail(1) < 1").detail).contains("Unknown metric \"no_metric\"")
    }

    @Test
    fun `an event field needs an event that has it with one type`() {
        assertThat(error("event.identity_type == IMSI", emptySet()).detail).contains("has no event")
        assertThat(error("event.identity_type == IMSI", setOf("IdentityRequested", "RegistrationState")).detail)
            .contains("The event RegistrationState has no field event.identity_type")
        assertThat(error("event.plmn == '001-01'", setOf("RegistrationState", "CellChanged")).detail)
            .contains("different types")
    }

    @Test
    fun `a guard without event fields compiles without an event`() {
        guard("seen(IdentityRequested, 5m) && !roaming()", emptySet())
    }

    @Test
    fun `a tower is allowed only in homePlmn`() {
        assertThat(error("homePlmn(ctx.cell.pci)").detail).contains("needs a tower field")
        assertThat(error("event.cell == event.cell").detail).contains("only as the argument of homePlmn")
        assertThat(error("homePlmn(ctx.nope)").detail).contains("Unknown context field")
    }

    @Test
    fun `the value of a baseline function must be a number`() {
        assertThat(error("baseline(paging_rate).ratio(ctx.cell.plmn) > 1").detail).contains("must be a number")
    }

    @Test
    fun `syntax and limit errors come from the reference parser`() {
        assertThat(error("event.identity_type ==").detail).contains("ends too early")
        assertThat(error("").detail).contains("empty")
        assertThat(error("frobnicate()").detail).contains("Unknown function")
        assertThat(error("a < b < c").position).isAtLeast(0)
    }

    // Severity expressions

    @Test
    fun `a fixed severity compiles without parsing`() {
        val result = GuardCompiler.severity(EmitSeverity.Fixed(RawSeverity.LOW), SCHEMA, IDENTITY)
        assertThat(result).isEqualTo(GuardCompileResult.Ok(CompiledSeverity.Fixed(RawSeverity.LOW)))
    }

    @Test
    fun `a conditional severity compiles and knows its leaves`() {
        val result = GuardCompiler.severity(
            EmitSeverity.Conditional("count(IdentityRequested, 10m) >= 3 ? HIGH : (roaming() ? INFO : LOW)"),
            SCHEMA,
            IDENTITY,
        )
        val compiled = (result as GuardCompileResult.Ok).value
        assertThat(compiled.leaves).containsExactly(RawSeverity.HIGH, RawSeverity.INFO, RawSeverity.LOW)
    }

    @Test
    fun `a severity expression gives a severity constant in every result`() {
        fun severityError(text: String): GuardCompileError =
            (GuardCompiler.severity(EmitSeverity.Conditional(text), SCHEMA, IDENTITY) as GuardCompileResult.Failed)
                .error

        assertThat(severityError("roaming() ? HIGH : MEDIUM").detail).contains("\"MEDIUM\" is not HIGH, LOW or INFO")
        assertThat(severityError("roaming() ? HIGH : 3").detail).contains("in every result")
        assertThat(severityError("roaming()").detail).contains("in every result")
        assertThat(severityError("ctx.cell.pci ? HIGH : LOW").detail).contains("condition of a severity ternary")
        assertThat(severityError("ctx.nope ? HIGH : LOW").detail).contains("Unknown context field")
        assertThat(severityError("roaming() ? HIGH").detail).contains("\":\"")
    }

    @Test
    fun `a schema that throws rejects the expression and does not throw`() {
        val broken = object : GuardSchema {
            override fun isEventType(name: String): Boolean = throw IllegalStateException("catalog not loaded")
            override fun eventFieldType(eventType: String, path: List<String>): GuardType? =
                throw IllegalStateException("catalog not loaded")
            override fun contextFieldType(path: List<String>): GuardType? =
                throw IllegalStateException("catalog not loaded")
            override fun isMetric(name: String): Boolean = throw IllegalStateException("catalog not loaded")
        }
        val result = GuardCompiler.condition("ctx.attached && seen(IdentityRequested)", broken, IDENTITY)
        assertThat((result as GuardCompileResult.Failed).error.detail).contains("catalog not loaded")
    }

    @Test
    fun `the compiler never throws for any text`() {
        val texts = listOf(
            "", " ", "(", ")", "((", "!", "?", ":", "&&", "'", "\"", "1..2", "-", "--1", "event.", "ctx..a",
            "baseline(", "baseline(x).", "seen(", "count(IdentityRequested)", "homePlmn(1)", "\u0000", "￿",
            "event.identity_type == IMSI)", "1e5", "9".repeat(400), "true ? true", "a".repeat(2000),
        )
        texts.forEach { text ->
            val result = GuardCompiler.condition(text, SCHEMA, IDENTITY)
            assertThat(result).isInstanceOf(GuardCompileResult.Failed::class.java)
        }
    }
}
