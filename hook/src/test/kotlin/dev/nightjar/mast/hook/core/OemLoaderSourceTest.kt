package dev.nightjar.mast.hook.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Member
import java.lang.reflect.Method

/** A class loader with a public constructor, for the `Class#<init>` source. */
class FakeOemLoader(parent: ClassLoader?) : ClassLoader(parent)

/** Stands in for the factory that creates the OEM loader. */
@Suppress("ktlint:standard:property-naming")
object FakeLoaderFactory {
    @JvmField
    val LOADER: ClassLoader = FakeOemLoader(FakeLoaderFactory::class.java.classLoader)

    /** An object of the factory class itself: its loader is the loader of the source class. */
    @JvmField
    val OWN_OBJECT: Any = FakeLoaderFactory

    @JvmField
    var EMPTY: ClassLoader? = null

    @JvmField
    val NOT_A_LOADER_HOLDER: Any = Any()

    @JvmStatic
    fun createLoader(): ClassLoader = LOADER
}

class OemLoaderSourceTest {
    private class Sink : HookSink {
        val unresolved = mutableListOf<Pair<String, String>>()
        val hooked = mutableListOf<Member>()
        val callbacks = mutableListOf<HookCallback>()
        override val hookId: String = "oplus_keylog"

        override fun findMethod(className: String, methodName: String, vararg parameterTypes: Any): Method? = null
        override fun findConstructor(className: String, vararg parameterTypes: Any): Constructor<*>? = null

        override fun safeHook(target: Member, callback: HookCallback): Boolean {
            hooked += target
            callbacks += callback
            return true
        }

        override fun background(work: () -> Unit): Boolean {
            work()
            return true
        }

        override fun markUnresolved(target: String, reason: String) {
            unresolved += target to reason
        }
    }

    private val sink = Sink()
    private val loaders = mutableListOf<ClassLoader>()
    private val source = OemLoaderSource(sink) { loaders += it }
    private val base = javaClass.classLoader!!
    private val factory = FakeLoaderFactory::class.java.name

    @Test
    fun aStaticFieldGivesItsLoaderAtOnce() {
        assertThat(source.arm("$factory#LOADER", base)).isTrue()

        assertThat(loaders).containsExactly(FakeLoaderFactory.LOADER)
        assertThat(sink.hooked).isEmpty()
        assertThat(source.isArmed("$factory#LOADER")).isTrue()
    }

    @Test
    fun anEmptyStaticFieldIsReportedAndGivesNoLoader() {
        assertThat(source.arm("$factory#EMPTY", base)).isFalse()

        assertThat(loaders).isEmpty()
        assertThat(sink.unresolved.single().second).isEqualTo("static field holds no OEM class loader")
        assertThat(source.isArmed("$factory#EMPTY")).isFalse()
    }

    @Test
    fun anObjectFromTheBootLoaderGivesNoLoader() {
        assertThat(source.arm("$factory#NOT_A_LOADER_HOLDER", base)).isFalse()

        // java.lang.Object has the boot loader (null): no loader to give.
        assertThat(loaders).isEmpty()
    }

    @Test
    fun anObjectOfTheFactoryItselfMeansNoOemLoader() {
        assertThat(source.arm("$factory#OWN_OBJECT", base)).isFalse()

        assertThat(loaders).isEmpty()
        assertThat(sink.unresolved.single().second).isEqualTo("static field holds no OEM class loader")
    }

    @Test
    fun theNextSourceIsTriedWhenTheFieldIsEmpty() {
        assertThat(source.armAll(listOf("$factory#EMPTY", "$factory#createLoader"), base)).isTrue()

        assertThat(sink.hooked.map { it.name }).containsExactly("createLoader")
        assertThat(sink.unresolved.map { it.second }).containsExactly("static field holds no OEM class loader")
    }

    @Test
    fun theFirstSourceThatGivesALoaderStopsTheList() {
        assertThat(source.armAll(listOf("$factory#LOADER", "$factory#createLoader"), base)).isTrue()

        assertThat(loaders).containsExactly(FakeLoaderFactory.LOADER)
        assertThat(sink.hooked).isEmpty()
    }

    @Test
    fun aMethodSourceIsHookedAndTheResultIsTheLoader() {
        assertThat(source.arm("$factory#createLoader", base)).isTrue()

        assertThat(sink.hooked.map { it.name }).containsExactly("createLoader")
        assertThat(loaders).isEmpty()

        val target = sink.hooked.single()
        val frame = FakeFrame(target, null, arrayOf()).also { it.resultValue = FakeLoaderFactory.LOADER }
        sink.callbacks.single().after(HookCall(frame, HookPhase.AFTER))

        assertThat(loaders).containsExactly(FakeLoaderFactory.LOADER)
    }

    @Test
    fun aConstructorSourceTakesTheNewInstanceAsTheLoader() {
        val name = FakeOemLoader::class.java.name
        assertThat(source.arm("$name#<init>", base)).isTrue()

        val created = FakeOemLoader(null)
        val frame = FakeFrame(sink.hooked.single(), created, arrayOf(null))
        sink.callbacks.single().after(HookCall(frame, HookPhase.AFTER))

        assertThat(loaders).containsExactly(created)
    }

    @Test
    fun theSameLoaderIsPassedOnce() {
        source.arm("$factory#createLoader", base)
        val frame = FakeFrame(sink.hooked.single(), null, arrayOf()).also { it.resultValue = FakeLoaderFactory.LOADER }

        repeat(3) { sink.callbacks.single().after(HookCall(frame, HookPhase.AFTER)) }

        assertThat(loaders).hasSize(1)
        assertThat(source.loaderCount).isEqualTo(1)
    }

    @Test
    fun aCallThatThrewGivesNoLoader() {
        source.arm("$factory#createLoader", base)
        val frame = FakeFrame(sink.hooked.single(), null, arrayOf()).also {
            it.resultValue = FakeLoaderFactory.LOADER
            it.throwableValue = IllegalStateException("x")
        }

        sink.callbacks.single().after(HookCall(frame, HookPhase.AFTER))

        assertThat(loaders).isEmpty()
    }

    @Test
    fun noMoreThanTheCapOfLoadersIsPassed() {
        val created = List(OemLoaderSource.MAX_LOADERS + 4) { FakeOemLoader(null) }

        created.forEach { source.accept(it) }

        assertThat(loaders).hasSize(OemLoaderSource.MAX_LOADERS)
    }

    @Test
    fun aMissingClassAMissingMemberAndABadNameAreReported() {
        assertThat(source.arm("com.example.Gone#x", base)).isFalse()
        assertThat(source.arm("$factory#nothing", base)).isFalse()
        assertThat(source.arm(factory, base)).isFalse()

        assertThat(sink.unresolved.map { it.second }).containsExactly(
            "ClassNotFoundException",
            "no method or field of this name",
            "not a Class#member name",
        ).inOrder()
        assertThat(sink.unresolved.all { it.first.startsWith("oplus_keylog.loader_source:") }).isTrue()
    }
}
