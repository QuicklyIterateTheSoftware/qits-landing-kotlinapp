package eu.wohlben.qits.landing.work

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WorkBoardTest {
    private fun entry(number: Int, archetype: String, status: String?, parent: Int? = null, priority: Int = 0) =
        WorkEntry("id-$number", "demo-$number", "Item $number", archetype, status, parent?.let { "id-$it" }, priority)

    private fun shown(vararg entries: WorkEntry, filter: WorkFilter = WorkFilter.IN_PROGRESS) =
        WorkBoard.rows(entries.toList(), filter).map { "${"  ".repeat(it.depth)}${it.entry.qualifiedId}${if (it.context) " (context)" else ""}" }

    @Test
    fun `an epic nests its features and tasks, and what is not in progress is left out`() {
        assertEquals(
            listOf("demo-1", "  demo-2", "    demo-4"),
            shown(
                entry(1, "EPIC", "IMPLEMENTING"),
                entry(2, "FEATURE", "IMPLEMENTED", parent = 1),
                entry(3, "TASK", "REPORTED", parent = 2),
                entry(4, "TASK", "VERIFYING", parent = 2),
                entry(5, "TICKET", "REFINED"),
            ),
        )
    }

    @Test
    fun `each filter shows its own statuses, and all open shows every one`() {
        val statuses = listOf("REPORTED", "REFINED", "READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED", "VERIFYING", "NEW_ONE")
        val work = statuses.mapIndexed { at, status -> entry(at + 1, "TICKET", status) }.toTypedArray()
        fun under(filter: WorkFilter) = WorkBoard.rows(work.toList(), filter).map { it.entry.status }

        assertEquals(listOf("IMPLEMENTING", "IMPLEMENTED", "VERIFYING"), under(WorkFilter.IN_PROGRESS))
        assertEquals(listOf("READY_FOR_DEV"), under(WorkFilter.READY))
        assertEquals(listOf("REPORTED", "REFINED"), under(WorkFilter.REPORTED))
        assertEquals(statuses, under(WorkFilter.ALL))
    }

    @Test
    fun `a parent under another status stays as context`() {
        assertEquals(
            listOf("demo-1 (context)", "  demo-2"),
            shown(entry(1, "EPIC", "IMPLEMENTING"), entry(2, "FEATURE", "READY_FOR_DEV", parent = 1), filter = WorkFilter.READY),
        )
    }

    @Test
    fun `a stored filter is found by its name, and what is in progress is the first choice`() {
        WorkFilter.entries.forEach { assertEquals(it, WorkFilter.of(it.name)) }
        assertEquals(WorkFilter.IN_PROGRESS, WorkFilter.of(null))
        assertEquals(WorkFilter.IN_PROGRESS, WorkFilter.of("GONE"))
    }

    @Test
    fun `an ancestor that is not in progress places what is`() {
        assertEquals(
            listOf("demo-1 (context)", "  demo-2 (context)", "    demo-3"),
            shown(
                entry(1, "EPIC", "REFINED"),
                entry(2, "FEATURE", "REPORTED", parent = 1),
                entry(3, "TASK", "VERIFYING", parent = 2),
            ),
        )
    }

    @Test
    fun `siblings go by priority, highest first, then by number`() {
        assertEquals(
            listOf("demo-10", "demo-2", "demo-9", "demo-11"),
            shown(
                entry(11, "TICKET", "IMPLEMENTING"),
                entry(9, "TICKET", "IMPLEMENTING"),
                entry(2, "TICKET", "IMPLEMENTING", priority = 1),
                entry(10, "TICKET", "IMPLEMENTING", priority = 5),
            ),
        )
    }

    @Test
    fun `issues, campaigns and the pieces of finished work are not shown`() {
        assertEquals(
            emptyList<String>(),
            shown(
                entry(1, "ISSUE", "IMPLEMENTING"),
                entry(2, "CAMPAIGN", "IMPLEMENTING"),
                // Its epic is DONE, so `active=true` left the epic out.
                entry(4, "TASK", "IMPLEMENTED", parent = 3),
            ),
        )
    }
}
