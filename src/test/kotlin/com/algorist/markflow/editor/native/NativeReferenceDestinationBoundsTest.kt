package com.algorist.markflow.editor.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeReferenceDestinationBoundsTest {
    @Test
    fun extractsOnlyTargetsWithinExistingImageAndExternalLimits() {
        for (image in listOf(false, true)) {
            val prefix = if (image) "images/" else "https://example.invalid/"
            val target = prefix.padEnd(4096, 'a')
            for (bracketed in listOf(false, true)) {
                fun wrap(value: String): String = if (bracketed) "<$value>" else value
                val accepted = wrap(target)
                val acceptedSource = "prefix" + accepted + "suffix"
                assertEquals(
                    target,
                    NativeHostResourceProjectionPlanner.exactReferenceDestination(
                        acceptedSource, ProjectionRange(6, 6 + accepted.length), image,
                    ),
                )
                val rejected = wrap(target + "x")
                val rejectedSource = "prefix" + rejected + "suffix"
                assertNull(
                    NativeHostResourceProjectionPlanner.exactReferenceDestination(
                        rejectedSource, ProjectionRange(6, 6 + rejected.length), image,
                    ),
                )
            }
            val oversized = "prefix" + "a".repeat(8192) + "suffix"
            repeat(32) {
                assertNull(NativeHostResourceProjectionPlanner.exactReferenceDestination(
                    oversized, ProjectionRange(6, 6 + 8192), image,
                ))
            }
            assertEquals("", NativeHostResourceProjectionPlanner.exactReferenceDestination(
                "<>", ProjectionRange(0, 2), image,
            ))
            assertNull(NativeHostResourceProjectionPlanner.exactReferenceDestination(
                "short", ProjectionRange(0, 6), image,
            ))
        }
    }
}
