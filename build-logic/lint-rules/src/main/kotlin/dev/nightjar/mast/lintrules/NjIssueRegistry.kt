package dev.nightjar.mast.lintrules

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

/** The NightJar lint rules. Every issue has error severity, so a violation fails the build. */
class NjIssueRegistry : IssueRegistry() {
    override val issues: List<Issue> = listOf(
        NjNetworkApiDetector.ISSUE,
        NjColorLiteralDetector.CODE_ISSUE,
        NjColorLiteralDetector.RESOURCE_ISSUE,
        NjNoExecDetector.ISSUE,
        NjNoRawLogDetector.ISSUE,
        NjNoQipcrtrDetector.ISSUE,
    )

    override val api: Int = CURRENT_API

    override val vendor: Vendor = Vendor(vendorName = "NightJar Mast")
}
