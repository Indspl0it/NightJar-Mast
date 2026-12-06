package dev.nightjar.mast.app.wiring.detectioninputs

import android.content.pm.PackageManager
import android.content.pm.Signature
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierApp
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.CarrierInventory
import dev.nightjar.mast.enforcement.actions.carrier_app_inventory.PrivilegeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import java.io.ByteArrayInputStream
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal
import kotlin.coroutines.cancellation.CancellationException

/**
 * The carrier privilege events, from the carrier app inventory.
 *
 * The inventory (the carrier app inventory action) asks the phone service through the root helper,
 * for each installed package and each SIM, whether the SIM access rules or the carrier
 * configuration give it carrier privileges. This input runs the inventory at start and then at each
 * event that can change the answer (the carrier privileges of a SIM change, the subscription list
 * changes, an app is added or removed, the app resumes; see [TelephonyChangeEvents]). No timer runs
 * it. The inventory itself runs again only when the subscriptions, the build or the package list
 * changed. This input publishes one `CarrierPrivilegeObserved` event for each privileged app
 * on each SIM that it did not publish before.
 *
 * - An app is published again when its signer or its rule source changes, and when it drops out of
 *   a complete inventory and comes back. An incomplete inventory (a check gave no answer) removes no
 *   app from the memory, so a missed answer does not publish an app twice.
 * - `aosp_test_key`: the signing certificate is the public AOSP test key (subject and issuer are
 *   the AOSP test-key name). Any app signed with it can be built by anyone.
 * - `read_privileged_phone_state`: the app holds the privileged phone-state permission.
 * - `unknown_signer` is always false: the app has no list of known carrier signers yet, so it does
 *   not judge the signer.
 * - The capability claim stays with the carrier privilege control claim (root needed, binder
 *   method present), so this input claims nothing itself.
 *
 * No identifier is in an event: a package name and a certificate hash are not personal data.
 */
internal object CarrierPrivilegeInput {
    /** The most app keys kept in the memory of published apps. */
    const val MAX_KEPT: Int = 1_024

    private const val SEQ_PER_MS: Long = 1_000L
    private const val SEQ_OFFSET: Long = 100L
    private const val SHA256_HEX_LENGTH: Int = 64

    /** What the package manager tells about one app. */
    data class SignerFacts(val aospTestKey: Boolean, val readPrivilegedPhoneState: Boolean)

    private const val TAG = "CarrierPrivilegeInput"

    /**
     * The log line for one inventory result: counts only. An inventory with no privileged app is
     * the normal result on a phone whose SIM gives no app a privilege, and it publishes nothing.
     * The line makes that visible, and shows an incomplete inventory (a check gave no answer).
     */
    fun summaryLine(inventory: CarrierInventory, published: Int): String =
        "The carrier privilege inventory has ${inventory.apps.size} privileged app entries on " +
            "${inventory.apps.mapTo(HashSet()) { it.slot }.size} SIMs, " +
            (if (inventory.complete) "complete" else "incomplete") +
            ", $published published."

    /** The key of one published app: package, SIM, signer and rule source. */
    fun keyOf(app: CarrierApp): String = "${app.packageName}@${app.slot}|${app.certSha256.orEmpty()}|${app.source}"

    /** The rule source of the contract for the inventory [source]. */
    fun ruleSourceOf(source: PrivilegeSource): CarrierPrivilegeObserved.RuleSource = when (source) {
        PrivilegeSource.SIM_RULES -> CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UICC_ARA
        PrivilegeSource.CARRIER_CONFIG -> CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_CARRIER_CONFIG
        PrivilegeSource.UNKNOWN -> CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UNSPECIFIED
    }

    /** The 32 bytes of a SHA-256 hash in hex, or empty when [hex] is not one. */
    fun signerBytes(hex: String?): ByteString {
        val clean = hex?.replace(":", "")?.trim()?.lowercase() ?: return ByteString.EMPTY
        if (clean.length != SHA256_HEX_LENGTH || clean.any { it !in '0'..'9' && it !in 'a'..'f' }) return ByteString.EMPTY
        return clean.decodeHex()
    }

    /** The event for [app] with [facts] (null when the package manager gave no answer). */
    fun event(app: CarrierApp, facts: SignerFacts?, seq: Long, wallMs: Long, elapsedNs: Long): NormalizedEvent =
        NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = elapsedNs,
            sim = app.slot,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = AppInputClaims.BACKEND,
            ts_wall_ms = wallMs,
            carrier_privilege_observed = CarrierPrivilegeObserved(
                package_ = app.packageName,
                signer_sha256 = signerBytes(app.certSha256),
                rule_source = ruleSourceOf(app.source),
                aosp_test_key = facts?.aospTestKey == true,
                unknown_signer = false,
                read_privileged_phone_state = facts?.readPrivilegedPhoneState == true,
            ),
        )

    /**
     * The apps of [inventory] to publish, and the next memory. [published] holds the keys already
     * published. A complete inventory keeps only its own keys; an incomplete one adds to the
     * memory. The memory keeps at most [MAX_KEPT] keys (the oldest go first).
     */
    fun diff(inventory: CarrierInventory, published: Set<String>): Pair<List<CarrierApp>, Set<String>> {
        val fresh = inventory.apps.filter { keyOf(it) !in published }
        val now = inventory.apps.mapTo(LinkedHashSet()) { keyOf(it) }
        val next = LinkedHashSet<String>()
        if (!inventory.complete) next += published
        next += now
        val trimmed = if (next.size <= MAX_KEPT) next else next.toList().takeLast(MAX_KEPT).toCollection(LinkedHashSet())
        return fresh to trimmed
    }

    /**
     * The events. [inventory] is the inventory state of the action, [refresh] runs the inventory
     * (a failure is skipped; the next event runs it again), [signer] reads the facts of a package.
     * [refreshOn] gives one value at start and one at each event that can change the answer.
     */
    fun events(
        inventory: Flow<CarrierInventory?>,
        refresh: suspend () -> Unit,
        signer: suspend (String) -> SignerFacts?,
        wallMs: () -> Long,
        elapsedNs: () -> Long,
        refreshOn: Flow<Unit>,
    ): Flow<NormalizedEvent> = channelFlow {
        launch {
            // A burst of events runs the inventory once more at most.
            refreshOn.conflate().collect {
                NjLog.d(TAG, "The carrier privilege inventory runs.")
                try {
                    refresh()
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    // The next event runs it again.
                    NjLog.w(TAG, "The carrier privilege inventory failed (${e::class.java.simpleName}).")
                }
            }
        }
        var published: Set<String> = emptySet()
        var lastSeq = 0L
        inventory.filterNotNull().collect { current ->
            val (fresh, next) = diff(current, published)
            published = next
            NjLog.i(TAG, summaryLine(current, fresh.size))
            for (app in fresh) {
                val facts = try {
                    signer(app.packageName)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    null
                }
                if (facts == null) {
                    NjLog.w(TAG, "The signing facts of a carrier privileged app are not readable: ${app.packageName}.")
                }
                val now = wallMs()
                val base = if (now > (Long.MAX_VALUE - SEQ_OFFSET) / SEQ_PER_MS) Long.MAX_VALUE else now * SEQ_PER_MS + SEQ_OFFSET
                lastSeq = if (lastSeq == Long.MAX_VALUE) lastSeq else maxOf(lastSeq + 1, base)
                send(event(app, facts, lastSeq, now, elapsedNs()))
            }
        }
    }

    /** The names in the subject of the public AOSP test keys (testkey, platform, shared, media). */
    private val AOSP_TEST_KEY_NAMES: Set<String> = setOf(
        "c=us",
        "st=california",
        "l=mountain view",
        "o=android",
        "ou=android",
        "cn=android",
    )

    /**
     * True when a certificate is an AOSP test key: self-signed (subject is the issuer) and its
     * subject has every name of the AOSP test keys. False when the bytes are not a certificate.
     */
    fun isAospTestKey(certificate: ByteArray): Boolean {
        val cert = try {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificate)) as? X509Certificate
        } catch (e: CertificateException) {
            null
        } ?: return false
        if (cert.subjectX500Principal != cert.issuerX500Principal) return false
        val parts = cert.subjectX500Principal.getName(X500Principal.CANONICAL).split(',').map { it.trim() }.toSet()
        return parts.containsAll(AOSP_TEST_KEY_NAMES)
    }

    /**
     * The facts of [packageName] from [packageManager], or null when the package is gone or the
     * package manager gives no signing information.
     */
    fun signerFacts(packageManager: PackageManager, packageName: String): SignerFacts? {
        val info = try {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        val signing = info.signingInfo ?: return null
        val signers: Array<Signature> = (
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
            ) ?: return null
        val testKey = signers.any { isAospTestKey(it.toByteArray()) }
        val privileged = packageManager.checkPermission(READ_PRIVILEGED_PHONE_STATE, packageName) ==
            PackageManager.PERMISSION_GRANTED
        return SignerFacts(aospTestKey = testKey, readPrivilegedPhoneState = privileged)
    }

    private const val READ_PRIVILEGED_PHONE_STATE: String = "android.permission.READ_PRIVILEGED_PHONE_STATE"
}
