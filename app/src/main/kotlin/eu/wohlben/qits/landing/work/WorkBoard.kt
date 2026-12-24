package eu.wohlben.qits.landing.work

/**
 * Which work the Work pane lists, by status (qits-5024). [statuses] null: every item that is open.
 * The names are stored on the phone: do not rename them.
 */
enum class WorkFilter(private val statuses: Set<String>?) {
    IN_PROGRESS(setOf("IMPLEMENTING", "IMPLEMENTED", "VERIFYING")),
    READY(setOf("READY_FOR_DEV")),
    REPORTED(setOf("REPORTED", "REFINED")),
    ALL(null);

    fun admits(status: String?): Boolean = statuses == null || status in statuses

    companion object {
        /** The filter stored as [name]; what is in progress when none or an unknown one is stored. */
        fun of(name: String?): WorkFilter = entries.firstOrNull { it.name == name } ?: IN_PROGRESS
    }
}

/**
 * One line of the work list: [entry] at [depth] below its root. [context]: shown only to place what
 * is under it, the filter does not admit its own status.
 */
data class WorkRow(val entry: WorkEntry, val depth: Int, val context: Boolean)

/**
 * The open work a [WorkFilter] admits, nested as qits-landing-app draws it below its `md` width
 * (`WorkGraph.tree('board')`): epic › feature › task, with the ancestors as context; siblings by
 * priority, highest first, then by number.
 */
object WorkBoard {
    private val WORK = setOf("EPIC", "FEATURE", "TASK", "TICKET")

    /**
     * [entries] is `listProjectWork?active=true`, which leaves VERIFIED, DONE and DROPPED items out.
     * A piece whose parent is not among them belongs to finished work and is left out too.
     */
    fun rows(entries: List<WorkEntry>, filter: WorkFilter): List<WorkRow> {
        val work = entries.filter { it.archetype in WORK }
        val children = work.filter { it.parentQualifiedId != null }.groupBy { it.parentQualifiedId }
        fun walk(entry: WorkEntry, depth: Int): List<WorkRow> {
            val below = children[entry.qualifiedId].orEmpty().sortedWith(ORDER).flatMap { walk(it, depth + 1) }
            val admitted = filter.admits(entry.status)
            return if (admitted || below.isNotEmpty()) listOf(WorkRow(entry, depth, context = !admitted)) + below else emptyList()
        }
        return work.filter { it.parentQualifiedId == null }.sortedWith(ORDER).flatMap { walk(it, 0) }
    }

    private val ORDER = compareByDescending<WorkEntry> { it.priority }.thenBy { numberOf(it.qualifiedId) }

    private fun numberOf(qualifiedId: String): Int = qualifiedId.substringAfterLast('-').toIntOrNull() ?: Int.MAX_VALUE
}
