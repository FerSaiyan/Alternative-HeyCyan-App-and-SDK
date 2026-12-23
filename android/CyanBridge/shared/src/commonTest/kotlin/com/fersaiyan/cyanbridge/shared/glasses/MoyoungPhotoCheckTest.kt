package com.fersaiyan.cyanbridge.shared.glasses

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoyoungPhotoCheckTest {
    private suspend fun taken(before: Int?, vararg counts: Int?): Boolean {
        val left = counts.toMutableList()
        return MoyoungPhotoCheck.wasTaken(before, { left.removeFirstOrNull() }, {})
    }

    @Test
    fun aHigherCountMeansTheGlassesTookThePhoto() = runTest {
        assertTrue(taken(3, 3, null, 4))
        assertTrue(taken(null, 1))
    }

    @Test
    fun anUnchangedOrMissingCountMeansTheyDidNot() = runTest {
        assertFalse(taken(3, 3, 3, 3, 3, 3, 4))
        assertFalse(taken(3))
    }

    @Test
    fun theCountIsReadOnlyAfterAPause() = runTest {
        val steps = mutableListOf<String>()
        MoyoungPhotoCheck.wasTaken(0, { steps += "count"; 1 }, { steps += "pause" })
        assertEquals(listOf("pause", "count"), steps)
    }
}
