package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.home.HomeFeedRepository
import com.yuanyuan.movie.ui.home.HomeRankRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DiscoveryFreshnessTest {
    private val source = Source("a", "Test", "https://a.example/api", true)
    private val movie = Movie(name = "Synthetic", vodId = "one", sourceKey = source.key)
    private val items = listOf(MovieGroup(movie, listOf(movie)))
    private val feed = HomeFeed(items = items, firstPages = mapOf("a" to false))

    private fun init() {
        Prefs.init(ApplicationProvider.getApplicationContext<Context>())
        Prefs.saveSources(listOf(source))
        HomeCacheStore.clear()
    }

    @Test fun rankOnlyDoesNotRedateTheCatalog() {
        init()
        val at = System.currentTimeMillis() - HomeCacheStore.FRESH_AGE_MS - 1000
        assertTrue(HomeCacheStore.commit(HomeCacheStore.beginRequest(), feed, at))
        val rank = Rail("test", "test", "", items)
        assertNotNull(HomeRankRepository().mergeRail(feed, rank))
        assertEquals(at, Prefs.homeCacheAt())
        assertFalse(HomeCacheStore.isFresh(HomeCacheStore.read()!!))
    }

    @Test fun lateEmptyAndInvalidatedRequestsCannotRenewTheCache() {
        init()
        val late = HomeCacheStore.beginRequest()
        val latest = HomeCacheStore.beginRequest()
        val at = System.currentTimeMillis()
        assertTrue(HomeCacheStore.commit(latest, feed, at))
        assertFalse(HomeCacheStore.commit(late, feed, at + 1))
        assertFalse(HomeCacheStore.commit(latest, HomeFeed(), at + 2))
        Prefs.saveSources(listOf(source.copy(api = "https://b.example/api")))
        assertFalse(HomeCacheStore.commit(latest, feed, at + 3))
        assertEquals(at, Prefs.homeCacheAt())
        HomeCacheStore.clear()
        assertFalse(HomeCacheStore.commit(latest, feed, at + 4))
    }

    @Test fun hasMoreFalseIsASuccessNotAFailedSource() {
        init()
        val repo = HomeFeedRepository()
        assertFalse(repo.partial(feed))
        assertTrue(repo.partial(feed.copy(firstPages = emptyMap())))
    }

    @Test fun onlyPartialOrFailedMatchesRetryBeforeNormalExpiry() {
        val at = 1_800_000_000_000L
        val minute = 60_000L
        val snapshot = PremiereCatalog.Snapshot("sources", items, at)
        val batch = PremiereCatalog.Batch(listOf(PremiereCatalog.Release("Synthetic", null)), at)
        assertFalse(PremiereCatalog.due(snapshot, at + 10 * minute))
        assertTrue(PremiereCatalog.due(snapshot.copy(partial = true), at + 10 * minute))
        assertFalse(PremiereCatalog.due(snapshot.copy(partial = true), at + 9 * minute))
        assertTrue(batch.fresh(at + 10 * minute))
        assertFalse(batch.fresh(at + 30 * minute))
        assertTrue(PremiereCatalog.due(snapshot, at + 30 * minute))
        assertTrue(PremiereCatalog.due(snapshot, at - 1))
        assertTrue(PremiereCatalog.due(snapshot.copy(failed = true), at + 10 * minute))
    }
}
