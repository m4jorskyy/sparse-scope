package dev.sparsecheckout.model

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ConeSelectionEngineTest {

    private val sampleTree = DirectoryTree.fromPaths(
        listOf(
            "services/auth",
            "services/billing/api",
            "services/billing/core",
            "services/billing/worker",
            "services/orders",
            "libs/common",
            "libs/logging",
            "docs",
        )
    )

    @Test
    fun `normalize collapses redundant descendants and cleans slashes`() {
        val normalized = ConeSelectionEngine.normalize(
            setOf("/services/", "services/billing/api", "libs/common/", "")
        )
        assertEquals(setOf("services", "libs/common"), normalized)
    }

    @Test
    fun `checkStateOf reports checked, indeterminate, and unchecked accurately`() {
        val state = ConeSelectionState.fromRoots(setOf("services/billing"))

        assertEquals(CheckState.INDETERMINATE, state.checkStateOf("services"))
        assertEquals(CheckState.CHECKED, state.checkStateOf("services/billing"))
        assertEquals(CheckState.CHECKED, state.checkStateOf("services/billing/api"))
        assertEquals(CheckState.UNCHECKED, state.checkStateOf("services/orders"))
        assertEquals(CheckState.UNCHECKED, state.checkStateOf("libs"))
    }

    @Test
    fun `selecting parent replaces previously selected children`() {
        val initial = ConeSelectionState.fromRoots(setOf("services/auth", "services/billing/api"))
        val updated = ConeSelectionEngine.select("services", initial)

        assertEquals(setOf("services"), updated.selectedRoots)
        assertEquals(CheckState.CHECKED, updated.checkStateOf("services/orders"))
    }

    @Test
    fun `unchecking child of checked parent performs 1-level sibling expansion`() {
        val initial = ConeSelectionState.fromRoots(setOf("services"))
        val updated = ConeSelectionEngine.deselect("services/orders", initial, sampleTree)

        assertEquals(setOf("services/auth", "services/billing"), updated.selectedRoots)
        assertEquals(CheckState.INDETERMINATE, updated.checkStateOf("services"))
        assertEquals(CheckState.UNCHECKED, updated.checkStateOf("services/orders"))
        assertEquals(CheckState.CHECKED, updated.checkStateOf("services/billing/api"))
    }

    @Test
    fun `unchecking deep descendant expands siblings along full ancestor chain`() {
        val initial = ConeSelectionState.fromRoots(setOf("services"))
        val updated = ConeSelectionEngine.deselect("services/billing/worker", initial, sampleTree)

        assertEquals(
            setOf(
                "services/auth",
                "services/orders",
                "services/billing/api",
                "services/billing/core",
            ),
            updated.selectedRoots,
        )
        assertEquals(CheckState.INDETERMINATE, updated.checkStateOf("services"))
        assertEquals(CheckState.INDETERMINATE, updated.checkStateOf("services/billing"))
        assertEquals(CheckState.UNCHECKED, updated.checkStateOf("services/billing/worker"))
        assertEquals(CheckState.CHECKED, updated.checkStateOf("services/billing/api"))
    }

    @Test
    fun `deselecting indeterminate parent clears entire subtree`() {
        val initial = ConeSelectionState.fromRoots(setOf("services/billing/api", "services/auth", "docs"))
        val updated = ConeSelectionEngine.deselect("services", initial, sampleTree)

        assertEquals(setOf("docs"), updated.selectedRoots)
        assertEquals(CheckState.UNCHECKED, updated.checkStateOf("services"))
    }

    @Test
    fun `toggle on indeterminate node selects full node`() {
        val initial = ConeSelectionState.fromRoots(setOf("services/auth"))
        val updated = ConeSelectionEngine.toggle("services", initial, sampleTree)

        assertEquals(setOf("services"), updated.selectedRoots)
    }

    @Test
    fun `computeDiff reports minimal removed directory on sibling expansion`() {
        val baseline = ConeSelectionState.fromRoots(setOf("services"))
        val target = ConeSelectionEngine.deselect("services/orders", baseline, sampleTree)

        val diff = ConeSelectionEngine.computeDiff(baseline, target, sampleTree)

        assertTrue(diff.hasChanges)
        assertFalse(diff.isPurelyAdditive)
        assertEquals(emptySet<String>(), diff.addedPaths)
        assertEquals(setOf("services/orders"), diff.removedPaths)
        assertEquals(setOf("services/auth", "services/billing"), diff.targetConePaths)
    }

    @Test
    fun `computeDiff reports purely additive when only adding new folders`() {
        val baseline = ConeSelectionState.fromRoots(setOf("services/auth"))
        val target = ConeSelectionEngine.select("libs/core", ConeSelectionEngine.select("docs", baseline))

        val diff = ConeSelectionEngine.computeDiff(baseline, target, sampleTree)

        assertTrue(diff.hasChanges)
        assertTrue(diff.isPurelyAdditive)
        assertEquals(setOf("docs", "libs/core"), diff.addedPaths)
        assertEquals(emptySet<String>(), diff.removedPaths)
    }

    @Test
    fun `computeDiff when promoting partial parent to full parent lists only newly added siblings and minimal addedConeRoots`() {
        val baseline = ConeSelectionState.fromRoots(setOf("services/auth"))
        val target = ConeSelectionEngine.select("services", baseline)

        val diff = ConeSelectionEngine.computeDiff(baseline, target, sampleTree)

        assertTrue(diff.isPurelyAdditive)
        assertEquals(setOf("services/billing", "services/orders"), diff.addedPaths)
        assertEquals(setOf("services"), diff.addedConeRoots)
        assertEquals(setOf("services"), diff.targetConePaths)
        assertEquals(emptySet<String>(), diff.removedPaths)
    }

    @Test
    fun `promoting root folder with 500 siblings keeps addedConeRoots as single root`() {
        val paths = (0 until 500).map { "monorepo/svc_%03d".format(it) }
        val largeTree = DirectoryTree.fromPaths(paths)
        val baseline = ConeSelectionState.fromRoots(setOf("monorepo/svc_000"))
        val target = ConeSelectionEngine.select("monorepo", baseline)

        val diff = ConeSelectionEngine.computeDiff(baseline, target, largeTree)

        assertTrue(diff.isPurelyAdditive)
        assertEquals(499, diff.addedPaths.size)
        assertEquals(setOf("monorepo"), diff.addedConeRoots)
        assertEquals(setOf("monorepo"), diff.targetConePaths)
    }

    @Test
    fun `selectAll collapses overlapping descendants into canonical roots in one pass`() {
        val baseline = ConeSelectionState.fromRoots(setOf("services/auth"))
        val updated = ConeSelectionEngine.selectAll(
            listOf("services", "services/billing/api", "docs", "libs/common"),
            baseline,
        )

        assertEquals(setOf("services", "docs", "libs/common"), updated.selectedRoots)
    }

    @Test
    fun `resolveVisibleRange handles forward, backward, and missing anchor ranges`() {
        val visible = listOf(
            "services",
            "services/auth",
            "services/billing",
            "services/orders",
            "libs",
            "docs",
        )

        assertEquals(
            listOf("services/auth", "services/billing", "services/orders"),
            ConeSelectionEngine.resolveVisibleRange(visible, "services/auth", "services/orders"),
        )
        assertEquals(
            listOf("services/auth", "services/billing", "services/orders"),
            ConeSelectionEngine.resolveVisibleRange(visible, "services/orders", "services/auth"),
        )
        assertEquals(
            listOf("libs"),
            ConeSelectionEngine.resolveVisibleRange(visible, null, "libs"),
        )
        assertEquals(
            listOf("libs"),
            ConeSelectionEngine.resolveVisibleRange(visible, "nonexistent", "libs"),
        )
        assertEquals(
            emptyList<String>(),
            ConeSelectionEngine.resolveVisibleRange(visible, "services", "nonexistent"),
        )
    }

    @Test
    fun `deselectAll and applyGroupSelection toggle groups cleanly with sibling expansion`() {
        val initial = ConeSelectionState.fromRoots(setOf("services", "docs"))

        val afterGroupUncheck = ConeSelectionEngine.applyGroupSelection(
            paths = listOf("services/auth", "services/orders"),
            check = false,
            current = initial,
            tree = sampleTree,
        )
        assertEquals(setOf("services/billing", "docs"), afterGroupUncheck.selectedRoots)

        val afterGroupCheck = ConeSelectionEngine.applyGroupSelection(
            paths = listOf("services/auth", "libs/common", "libs/logging"),
            check = true,
            current = afterGroupUncheck,
            tree = sampleTree,
        )
        assertEquals(
            setOf("services/auth", "services/billing", "docs", "libs/common", "libs/logging"),
            afterGroupCheck.selectedRoots,
        )

        // Parent + child together in deselectAll should collapse cleanly without leaving orphans
        val cleared = ConeSelectionEngine.deselectAll(
            listOf("services", "services/billing", "libs/common"),
            afterGroupCheck,
            sampleTree,
        )
        assertEquals(setOf("docs", "libs/logging"), cleared.selectedRoots)
    }
}
