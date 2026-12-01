package dev.nightjar.mast.hook.lint

import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.Vendor
import com.android.tools.lint.detector.api.CURRENT_API
import com.android.tools.lint.detector.api.Issue

/** The lint rules of the hook module. Every issue has error severity, so a violation fails the build. */
class HookLintRegistry : IssueRegistry() {
    override val issues: List<Issue> = listOf(PayloadIsolationDetector.ISSUE)

    override val api: Int = CURRENT_API

    override val vendor: Vendor = Vendor(vendorName = "NightJar Mast")
}
