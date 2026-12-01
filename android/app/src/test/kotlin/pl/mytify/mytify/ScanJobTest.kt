package pl.mytify.mytify

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScanJobTest {
    @Test fun detachedActivityDoesNotCancelJobAndNewActivityGetsCurrentProgress() {
        val job = ScanJob(RuntimeEnvironment.getApplication(), "nas", false)
        try {
            var oldCalls = 0
            val old = ScanObserver({ _, _, _ -> oldCalls++ }, { _, _ -> oldCalls++ })
            job.observe(old)
            job.remove(old)
            job.update(12, 42, "track.flac")
            job.publish()
            assertEquals(1, oldCalls)
            assertFalse(job.catalog.cancelled.get())
            var done = 0
            var finished = false
            val fresh = ScanObserver({ n, _, _ -> done = n }, { report, error ->
                assertNull(error)
                assertEquals(42, report!!.optInt("added"))
                finished = true
            })
            job.observe(fresh)
            assertEquals(12, done)
            job.finish(JSONObject().put("added", 42), null)
            assertTrue(finished)
            assertEquals(1, oldCalls)
        } finally { job.catalog.close() }
    }

    @Test fun cancellationIsExplicitAndResultCanBeObservedAfterCompletion() {
        val job = ScanJob(RuntimeEnvironment.getApplication(), null, false)
        try {
            job.cancel()
            assertTrue(job.catalog.cancelled.get())
            job.finish(JSONObject().put("cancelled", true), null)
            var seen = false
            job.observe(ScanObserver({ _, _, _ -> fail("Completed scan has no progress") }, { report, _ ->
                seen = report!!.optBoolean("cancelled")
            }))
            assertTrue(seen)
        } finally { job.catalog.close() }
    }
}
