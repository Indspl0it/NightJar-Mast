package dev.nightjar.mast.dal.registry.compat

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureCategory
import dev.nightjar.mast.core.api.feature.FeatureKind
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.StringRef
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.resolve.FeatureMatrix
import dev.nightjar.mast.dal.registry.resolve.FeatureMatrixRow
import dev.nightjar.mast.dal.registry.resolve.Resolution
import org.junit.Test
import java.io.IOException

/** Cells, the probe report format, the bundled matrix and the in-app view. Synthetic data only. */
class CompatibilityMatrixTest {

    private val available = Resolution.Available(emptyList())
    private val needsL2 = Resolution.Blocked(
        null,
        AvailabilityStatus.NEEDS_INSTALL,
        CapabilityReasons.NEEDS_BOOT_MODULE,
        InstallLevel.L2,
    )
    private val needsL3 = Resolution.Blocked(
        null,
        AvailabilityStatus.NEEDS_INSTALL,
        CapabilityReasons.NEEDS_LSPOSED,
        InstallLevel.L3,
    )
    private val needsRoot = Resolution.Blocked(
        null,
        AvailabilityStatus.NEEDS_INSTALL,
        CapabilityReasons.NEEDS_ROOT,
        InstallLevel.L1,
    )
    private val unavailable = Resolution.Blocked(
        CapabilityId("data.f3_map"),
        AvailabilityStatus.UNAVAILABLE,
        CapabilityReasons.QDB_MISMATCH,
        null,
    )

    private fun row(id: String, resolution: Resolution) = FeatureMatrixRow(
        id,
        FeatureKind.entries.first(),
        FeatureCategory.entries.first(),
        StringRef("@string/$id"),
        resolution,
    )

    private val statuses = mapOf(
        "block_2g" to FeatureStatus.PROVEN,
        "null_cipher" to FeatureStatus.FEASIBLE,
        "presecurity_redirect" to FeatureStatus.INVESTIGATE,
    )

    // Cells

    @Test
    fun `available features show their maturity`() {
        assertThat(CompatCells.fromResolution(available, FeatureStatus.PROVEN).text).isEqualTo("Proven")
        assertThat(CompatCells.fromResolution(available, FeatureStatus.FEASIBLE).text).isEqualTo("Feasible")
        assertThat(CompatCells.fromResolution(available, FeatureStatus.INVESTIGATE).text).isEqualTo("Investigate")
        assertThat(CompatCells.fromResolution(available, FeatureStatus.T2_ONLY).text).isEqualTo("Feasible")
        assertThat(CompatCells.fromResolution(available, FeatureStatus.DESIGN).text).isEqualTo("Investigate")
        assertThat(CompatCells.fromResolution(available, null).text).isEqualTo("Investigate")
    }

    @Test
    fun `missing install levels show Needs L2 and Needs L3`() {
        assertThat(CompatCells.fromResolution(needsL2, FeatureStatus.PROVEN).text).isEqualTo("Needs L2")
        assertThat(CompatCells.fromResolution(needsL3, FeatureStatus.PROVEN).text).isEqualTo("Needs L3")
    }

    @Test
    fun `other blocks show not available with the short reason`() {
        assertThat(
            CompatCells.fromResolution(needsRoot, FeatureStatus.PROVEN).text,
        ).isEqualTo("Not available (needs_root)")
        assertThat(
            CompatCells.fromResolution(unavailable, FeatureStatus.PROVEN).text,
        ).isEqualTo("Not available (qdb_mismatch)")
    }

    @Test
    fun `declared cells say they are not probed`() {
        val cell = CompatCells.fromResolution(needsL2, FeatureStatus.PROVEN, declared = true)
        assertThat(cell.text).isEqualTo("Needs L2 (declared, not probed)")
    }

    @Test
    fun `reason names are cleaned and never empty`() {
        assertThat(CompatCells.reasonName("cap_reason_oem_absent")).isEqualTo("oem_absent")
        assertThat(CompatCells.reasonName("Weird Key!")).isEqualTo("weirdkey")
        assertThat(CompatCells.reasonName("!!!")).isEqualTo(CompatCells.UNKNOWN_REASON)
        assertThat(CompatCells.reasonName("x".repeat(200))).hasLength(64)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a not available cell needs a reason`() {
        CompatCell(CompatValue.NOT_AVAILABLE)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an available cell has no reason`() {
        CompatCell(CompatValue.PROVEN, reason = "x")
    }

    // Probe report

    @Test
    fun `the probe report is sorted and holds only feature cells`() {
        val text = CompatJson.writeReport(
            "test-phone",
            mapOf(
                "null_cipher" to CompatCell(CompatValue.NEEDS_L2),
                "block_2g" to CompatCell(CompatValue.NOT_AVAILABLE, "needs_root"),
                "Bad Id" to CompatCell(CompatValue.PROVEN),
            ),
        )

        assertThat(text).isEqualTo(
            "{\n  \"schemaVersion\": 1,\n  \"profile\": \"test-phone\",\n  \"features\": {\n" +
                "    \"block_2g\": {\"value\": \"Not available\", \"reason\": \"needs_root\"},\n" +
                "    \"null_cipher\": {\"value\": \"Needs L2\"}\n  }\n}\n",
        )
    }

    @Test
    fun `an empty probe report is valid JSON`() {
        val text = CompatJson.writeReport("test-phone", emptyMap())
        assertThat(
            text,
        ).isEqualTo("{\n  \"schemaVersion\": 1,\n  \"profile\": \"test-phone\",\n  \"features\": {}\n}\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a bad profile id is refused`() {
        CompatJson.writeReport("Bad Id", emptyMap())
    }

    @Test
    fun `json strings are escaped`() {
        assertThat(CompatJson.quote("a\"b\\c\nd\u0001")).isEqualTo("\"a\\\"b\\\\c\\nd\\u0001\"")
    }

    // Bundled matrix

    private val bundledText = """
        {
          "schemaVersion": 1,
          "features": ["block_2g", "null_cipher", "presecurity_redirect"],
          "devices": [
            {"profile": "other-phone", "probed": false, "cells": {"block_2g": {"value": "Proven", "declared": true}}},
            {"profile": "test-phone", "probed": true, "cells": {
              "block_2g": {"value": "Proven", "declared": false},
              "null_cipher": {"value": "Needs L2", "declared": true},
              "presecurity_redirect": {"value": "Not available", "reason": "oem_absent", "declared": true},
              "unknown_feature": {"value": "Proven", "declared": true}
            }}
          ]
        }
    """.trimIndent()

    @Test
    fun `the bundled matrix reads rows and ignores unknown features`() {
        val file = CompatJson.readMatrix(bundledText.toByteArray())

        assertThat(file.features).containsExactly("block_2g", "null_cipher", "presecurity_redirect").inOrder()
        val row = file.rows.single { it.profileId == "test-phone" }
        assertThat(row.probed).isTrue()
        assertThat(row.cells.keys).containsExactly("block_2g", "null_cipher", "presecurity_redirect")
        assertThat(
            row.cells.getValue("presecurity_redirect"),
        ).isEqualTo(CompatCell(CompatValue.NOT_AVAILABLE, "oem_absent", declared = true))
    }

    @Test
    fun `bad cells are left out and bad files are refused`() {
        val badCell = bundledText.replace("\"Needs L2\"", "\"Maybe\"")
        assertThat(CompatJson.readMatrix(badCell.toByteArray()).rows.single { it.profileId == "test-phone" }.cells)
            .doesNotContainKey("null_cipher")

        for (text in listOf("{", "[]", """{"schemaVersion": 2, "devices": []}""", """{"schemaVersion": 1}""")) {
            var refused = false
            try {
                CompatJson.readMatrix(text.toByteArray())
            } catch (e: IllegalArgumentException) {
                refused = true
            }
            assertThat(refused).isTrue()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an oversize matrix file is refused`() {
        CompatJson.readMatrix(ByteArray(CompatJson.MAX_BYTES + 1) { ' '.code.toByte() })
    }

    // In-app view

    private fun matrix(bytes: () -> ByteArray? = { bundledText.toByteArray() }, profile: String? = "test-phone") =
        CompatibilityMatrix(
            bundledBytes = bytes,
            liveMatrix = {
                FeatureMatrix(
                    listOf(row("block_2g", available), row("null_cipher", available), row("presecurity_redirect", needsL3)),
                    droppedCount = 0,
                )
            },
            statusOf = { statuses[it] },
            profileId = { profile },
        )

    @Test
    fun `this device gets the live matrix, the bundled row and the differences`() {
        val view = matrix().forThisDevice()

        assertThat(view.profileId).isEqualTo("test-phone")
        assertThat(view.measured.getValue("block_2g").text).isEqualTo("Proven")
        assertThat(view.measured.getValue("null_cipher").text).isEqualTo("Feasible")
        assertThat(view.bundled!!.profileId).isEqualTo("test-phone")
        assertThat(view.differences.map { it.featureId }).containsExactly("null_cipher", "presecurity_redirect").inOrder()
        assertThat(view.bundleProblem).isNull()
    }

    @Test
    fun `no bundled asset gives the live matrix alone`() {
        val view = matrix(bytes = { null }).forThisDevice()

        assertThat(view.bundled).isNull()
        assertThat(view.differences).isEmpty()
        assertThat(view.measured).hasSize(3)
        assertThat(view.bundleProblem).isNull()
    }

    @Test
    fun `a damaged or unreadable asset is reported and does not throw`() {
        val damaged = matrix(bytes = { "{".toByteArray() }).forThisDevice()
        assertThat(damaged.bundled).isNull()
        assertThat(damaged.bundleProblem).isNotNull()

        val unreadable = matrix(bytes = { throw IOException("asset gone") }).forThisDevice()
        assertThat(unreadable.bundleProblem).isEqualTo("asset gone")
    }

    @Test
    fun `the asset is read once`() {
        var reads = 0
        val m = matrix(bytes = {
            reads++
            bundledText.toByteArray()
        })

        m.forThisDevice()
        m.forThisDevice()

        assertThat(reads).isEqualTo(1)
    }

    @Test
    fun `no profile or a profile without a row gives no bundled row`() {
        assertThat(matrix(profile = null).forThisDevice().bundled).isNull()
        assertThat(matrix(profile = "unknown-phone").forThisDevice().bundled).isNull()
    }

    @Test
    fun `the probe report of this device uses the live cells`() {
        val text = matrix().probeReport()!!

        assertThat(text).contains("\"profile\": \"test-phone\"")
        assertThat(text).contains("\"presecurity_redirect\": {\"value\": \"Needs L3\"}")
        assertThat(matrix(profile = null).probeReport()).isNull()
    }

    @Test
    fun `differences cover features on one side only`() {
        val diffs = CompatibilityMatrix.differences(
            mapOf("a" to CompatCell(CompatValue.PROVEN, declared = true)),
            mapOf("a" to CompatCell(CompatValue.PROVEN), "b" to CompatCell(CompatValue.NEEDS_L2)),
        )

        assertThat(diffs).containsExactly(CompatDifference("b", null, CompatCell(CompatValue.NEEDS_L2)))
    }
}
