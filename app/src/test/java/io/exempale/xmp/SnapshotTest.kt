package io.exempale.xmp

import io.exempale.provider.ProviderException
import org.junit.Test

class SnapshotTest {
    private val ids = (1..100).map(Int::toString)

    @Test(expected = ProviderException::class)
    fun emptyResponseCannotClearOneLike() = guardSnapshot(listOf("1"), emptySet())

    @Test(expected = ProviderException::class)
    fun missingLastPage() = guardSnapshot(ids, ids.take(90).toSet())

    @Test(expected = ProviderException::class)
    fun unrelatedReplacementsCannotMaskLoss() =
        guardSnapshot(ids.take(4), ids.drop(2).toSet())

    @Test fun firstImport() = guardSnapshot(emptyList(), ids.toSet())
    @Test fun singleRemoval() = guardSnapshot(ids, ids.drop(1).toSet())
    @Test fun reorder() = guardSnapshot(ids, ids.reversed().toSet())
}
