package dev.nightjar.mast.app.wiring.export

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.text.TextUtils
import android.view.View
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.ExportFormat
import dev.nightjar.mast.enforcement.backup.ModemBuildSource
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.export.bundle.ExportBundleAssembler
import dev.nightjar.mast.store.export.bundle.ExportContextSource
import dev.nightjar.mast.store.export.bundle.ExportFiles
import dev.nightjar.mast.store.export.bundle.ExportDeviceInfo
import dev.nightjar.mast.store.export.bundle.ShareHelper
import dev.nightjar.mast.store.export.collect.RecordCollector
import dev.nightjar.mast.store.export.html.ResourceSummaryStrings
import dev.nightjar.mast.store.export.html.SummaryCss
import dev.nightjar.mast.store.export.pdf.PdfPalette
import dev.nightjar.mast.store.export.pdf.SummaryPdfRenderer
import dev.nightjar.mast.store.export.qmdl.QmdlFilterMode
import dev.nightjar.mast.store.export.qmdl.QmdlSliceExporter
import dev.nightjar.mast.store.export.redact.OwnIdentifiers
import dev.nightjar.mast.ui.incident.export.ExportProgressSource
import dev.nightjar.mast.ui.incident.export.ExportSizeEstimator
import dev.nightjar.mast.ui.incident.export.RecentExports
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the evidence export: the [Exporter] that the export sheet uses, over the store's bundle
 * assembler and the export formats of other modules (the PCAP format), the size estimate of the
 * sheet, and the [ExportContextSource] that the assembler needs. Raw files, when asked for, come
 * from the QMDL slice exporter: filtered with masking on, as recorded with masking off.
 *
 * The assembler is built at the first export, not when the export sheet opens.
 */
@Module
@InstallIn(SingletonComponent::class)
object ExportWiringModule {

    /**
     * Deletes the exports that passed their age limit at each cold start. No timer and no
     * background job does it: the other deletion is at the start of each new export.
     */
    @Provides
    @IntoSet
    fun exportCleanupTask(files: Provider<ExportFiles>): AppStartTask = object : AppStartTask {
        override val name: String = "export_cleanup"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            files.get().deleteExpired(System.currentTimeMillis())
        }
    }

    @Provides
    @Singleton
    fun exporter(
        @ApplicationContext context: Context,
        assembler: Provider<ExportBundleAssembler>,
        slices: Provider<QmdlSliceExporter>,
        formats: Set<@JvmSuppressWildcards ExportFormat>,
        exportLog: Provider<ExportLogDao>,
        hub: ExportProgressHub,
    ): Exporter =
        StoreExporter(
            assemble = { request -> withContext(Dispatchers.IO) { assembler.get() }.assemble(request) },
            locationOf = { file -> ShareHelper.uriFor(context, file).toString() },
            rawFiles = { fromMs, toMs, incidentIds, filtered ->
                val mode = if (filtered) QmdlFilterMode.IDENTIFIERS_REMOVED else QmdlFilterMode.AS_RECORDED
                withContext(Dispatchers.IO) { slices.get() }.select(fromMs, toMs, incidentIds, mode).files
            },
            formats = formats.associateBy { it.id },
            io = Dispatchers.IO,
            recordFile = { exportId, file ->
                val sha = StoreRecentExports.sha256Hex(file) ?: throw IOException("The kept file cannot be read")
                exportLog.get().updateExportFile(exportId, sha, file.length())
            },
            log = { line -> NjLog.i(EXPORT_LOG_TAG, line) },
            progress = hub::report,
            saveCopy = DocumentsExportSaver(context.contentResolver)::save,
        )

    @Provides
    @Singleton
    fun progressHub(): ExportProgressHub = ExportProgressHub()

    @Provides
    @Singleton
    fun progressSource(hub: ExportProgressHub): ExportProgressSource = hub

    @Provides
    @Singleton
    fun recentExports(@ApplicationContext context: Context, exportLog: Provider<ExportLogDao>): RecentExports =
        StoreRecentExports(
            rows = { exportLog.get().observeExports().first() },
            // The folder is resolved on the IO dispatcher at the first read: the cache directory call touches the disk.
            dir = { ShareHelper.exportDir(context) },
            locationOf = { file -> ShareHelper.uriFor(context, file).toString() },
            io = Dispatchers.IO,
        )

    @Provides
    @Singleton
    fun exportSizeEstimator(
        @ApplicationContext context: Context,
        collector: Provider<RecordCollector>,
        raw: Provider<RawDao>,
    ): ExportSizeEstimator = StoreExportSizeEstimator(
        records = { selection, nowMs -> collector.get().collect(selection, nowMs) },
        qmdlSizes = { fromMs, toMs, incidentIds ->
            val dao = raw.get()
            val rows = if (incidentIds.isEmpty()) dao.slicesBetween(fromMs, toMs) else incidentIds.sorted().flatMap { dao.slicesForIncident(it) }
            StoreExportSizeEstimator.qmdlBytes(rows)
        },
        summaryPdf = { model, out -> summaryPdfRenderer(context).write(model, out) },
        io = Dispatchers.IO,
    )

    @Provides
    @Singleton
    fun exportContextSource(
        @ApplicationContext context: Context,
        modemBuild: Provider<ModemBuildSource>,
        profile: Provider<MatchedDeviceProfile>,
    ): ExportContextSource = AppExportContext(
        context = context,
        modemBuild = { modemBuild.get().currentBuild() },
        profile = { profile.get().profile?.let { it.profile to it.version.toLong() } },
    )
}

/** The logcat tag of the one line that each export writes: the format and the outcome. */
private const val EXPORT_LOG_TAG = "NightJarExport"

/** The summary PDF renderer with the same strings, colours and text direction as the bundle's summary. */
private fun summaryPdfRenderer(context: Context): SummaryPdfRenderer {
    val rtl = TextUtils.getLayoutDirectionFromLocale(Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL
    val css = SummaryCss.load(context.assets)
    return SummaryPdfRenderer(ResourceSummaryStrings(context), PdfPalette.fromCss(css), rtl)
}

/**
 * The device facts for the export manifest. Values this class cannot read are null, and the
 * manifest writes null. The data-source tier is not read here.
 *
 * - The modem build comes from the same source that the backup uses. A read that fails or does not
 *   answer gives null: an export never waits on the modem for long and never fails because of it.
 * - The profile ID and version come from the bundled profile that matches this phone, or null when
 *   none matches.
 *
 * The own identifiers are not read ([OwnIdentifiers.NONE]): reading the IMSI, IMEI, ICCID and
 * phone number needs privileged phone access. The redaction then removes every byte field, and
 * the manifest states that the own identifiers were unknown.
 */
internal class AppExportContext(
    private val context: Context,
    private val modemBuild: suspend () -> String?,
    private val profile: () -> Pair<String, Long>?,
) : ExportContextSource {

    override suspend fun deviceInfo(): ExportDeviceInfo = withContext(Dispatchers.IO) {
        val matched = try {
            profile()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        ExportDeviceInfo(
            appVersion = appVersion(),
            deviceModel = Build.MODEL?.takeIf { it.isNotBlank() },
            buildFingerprint = Build.FINGERPRINT?.takeIf { it.isNotBlank() },
            modemBuild = readModemBuild(),
            tier = null,
            profileId = matched?.first,
            profileVersion = matched?.second,
        )
    }

    private suspend fun readModemBuild(): String? = try {
        withTimeoutOrNull(MODEM_BUILD_TIMEOUT_MS) { modemBuild() }?.takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    override suspend fun ownIdentifiers(): OwnIdentifiers = OwnIdentifiers.NONE

    private fun appVersion(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: UNKNOWN_VERSION
    } catch (e: PackageManager.NameNotFoundException) {
        UNKNOWN_VERSION
    }

    private companion object {
        const val UNKNOWN_VERSION = "unknown"
        const val MODEM_BUILD_TIMEOUT_MS = 3_000L
    }
}
