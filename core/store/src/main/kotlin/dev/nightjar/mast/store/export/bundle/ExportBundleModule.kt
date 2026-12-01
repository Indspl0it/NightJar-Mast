package dev.nightjar.mast.store.export.bundle

import android.content.Context
import android.text.TextUtils
import android.view.View
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.export.collect.RecordCollector
import dev.nightjar.mast.store.export.html.ResourceSummaryStrings
import dev.nightjar.mast.store.export.html.SummaryCss
import dev.nightjar.mast.store.export.html.SummaryHtmlRenderer
import dev.nightjar.mast.store.export.pdf.PdfPalette
import dev.nightjar.mast.store.export.pdf.SummaryPdfRenderer
import dev.nightjar.mast.store.lock.AppLockManager
import kotlinx.coroutines.Dispatchers
import java.security.SecureRandom
import java.time.ZoneId
import java.util.Locale
import javax.inject.Singleton

/**
 * The evidence bundle parts. The app binds [ExportContextSource] (device facts and the own
 * identifiers of the SIMs).
 */
@Module
@InstallIn(SingletonComponent::class)
object ExportBundleModule {
    @Provides
    @Singleton
    fun exportFiles(@ApplicationContext context: Context): ExportFiles = ExportFiles(ShareHelper.exportDir(context))

    @Provides
    @Singleton
    fun exportSigner(): ExportSigner = AndroidKeystoreExportSigner()

    @Provides
    @Singleton
    fun evidenceBundleWriter(@ApplicationContext context: Context, signer: ExportSigner): EvidenceBundleWriter =
        EvidenceBundleWriter(
            // The renderers are made for each bundle, so a language change between exports applies.
            summaryHtml = { model ->
                val locale = Locale.getDefault()
                val tag = locale.toLanguageTag().takeIf { LANGUAGE.matches(it) } ?: DEFAULT_LANGUAGE
                SummaryHtmlRenderer(SummaryCss.load(context.assets), ResourceSummaryStrings(context), tag).render(model)
            },
            summaryPdf = { model, out ->
                val rtl = TextUtils.getLayoutDirectionFromLocale(Locale.getDefault()) == View.LAYOUT_DIRECTION_RTL
                val css = SummaryCss.load(context.assets)
                SummaryPdfRenderer(ResourceSummaryStrings(context), PdfPalette.fromCss(css), rtl).write(model, out)
            },
            verifyScript = { context.assets.open(VERIFY_ASSET).use { it.readBytes() } },
            signer = signer,
        )

    @Provides
    @Singleton
    fun exportBundleAssembler(
        collector: RecordCollector,
        contextSource: ExportContextSource,
        lock: AppLockManager,
        writer: EvidenceBundleWriter,
        files: ExportFiles,
        exportLog: ExportLogDao,
    ): ExportBundleAssembler = ExportBundleAssembler(
        records = collector::collect,
        context = contextSource,
        freshAuth = { operation -> lock.requireFreshAuth(operation) },
        writer = writer,
        files = files,
        exportLog = exportLog,
        wallMs = System::currentTimeMillis,
        zone = ZoneId::systemDefault,
        random = SecureRandom(),
        ioDispatcher = Dispatchers.IO,
    )

    private const val VERIFY_ASSET = "export/verify_chain.py"
    private const val DEFAULT_LANGUAGE = "en"
    private val LANGUAGE = Regex("^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$")
}
