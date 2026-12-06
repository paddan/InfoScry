package infoscry.jobs

import infoscry.domain.JobType
import kotlin.test.Test
import kotlin.test.assertEquals

class JobLanesTest {

    @Test
    fun `an entity extraction never occupies an import slot`() {
        val lanes = JobRunner.LANE_TYPES
        assertEquals(listOf(setOf(JobType.ENTITY_EXTRACTION)), lanes.filter { JobType.ENTITY_EXTRACTION in it })
        assertEquals(JobType.entries.toSet(), lanes.flatten().toSet())
        assertEquals(JobType.entries.size, lanes.sumOf { it.size }, "each type runs in exactly one lane")
    }

    @Test
    fun `entity extractions run one at a time by default`() {
        assertEquals(1, JobConcurrency.defaults().entityExtractions)
    }
}
