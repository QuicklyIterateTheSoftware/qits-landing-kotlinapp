package eu.wohlben.qits.landing.work

/**
 * One line of the in-progress list: [entry] at [depth] below its root. [context]: shown only to
 * place what is under it, its own status is not in progress.
 */
data class WorkRow(val entry: WorkEntry, val depth: Int, val context: Boolean)

/**
 * What is in progress, as qits-landing-app draws it below its `md` width (`WorkGraph.tree('board')`):
 * every item from READY_FOR_DEV to VERIFYING, nested epic › feature › task, with its ancestors as
 * context; siblings by priority, highest first, then by number.
 */
object WorkBoard {
    private val ON_BOARD = setOf("READY_FOR_DEV", "IMPLEMENTING", "IMPLEMENTED", "VERIFYING")
    private val WORK = setOf("EPIC", "FEATURE", "TASK", "TICKET")

    /**
     * [entries] is `listProjectWork?active=true`, which leaves VERIFIED, DONE and DROPPED items out.
     * A piece whose parent is not among them belongs to finished work and is left out too.
     */
    fun rows(entries: List<WorkEntry>): List<WorkRow> {
        val work = entries.filter { it.archetype in WORK }
        val children = work.filter { it.parent != null }.groupBy { it.parent }
        fun walk(entry: WorkEntry, depth: Int): List<WorkRow> {
            val below = children[entry.id].orEmpty().sortedWith(ORDER).flatMap { walk(it, depth + 1) }
            val onBoard = entry.status in ON_BOARD
            return if (onBoard || below.isNotEmpty()) listOf(WorkRow(entry, depth, context = !onBoard)) + below else emptyList()
        }
        return work.filter { it.parent == null }.sortedWith(ORDER).flatMap { walk(it, 0) }
    }

    private val ORDER = compareByDescending<WorkEntry> { it.priority }.thenBy { numberOf(it.qualifiedId) }

    private fun numberOf(qualifiedId: String): Int = qualifiedId.substringAfterLast('-').toIntOrNull() ?: Int.MAX_VALUE
}
