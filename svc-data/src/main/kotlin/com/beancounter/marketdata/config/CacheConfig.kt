package com.beancounter.marketdata.config

import com.beancounter.marketdata.macro.EconomicCalendarService
import com.beancounter.marketdata.macro.FredSeriesFetcher
import com.beancounter.marketdata.macro.RateExpectationsService
import com.github.benmanes.caffeine.cache.Caffeine
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cache.CacheManager
import org.springframework.cache.annotation.EnableCaching
import org.springframework.cache.concurrent.ConcurrentMapCache
import org.springframework.cache.support.SimpleCacheManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * Cache Enablement configuration.
 *
 * Defines the cache manager programmatically so each cache can pick its own backing store
 * (concurrent map for cheap reference data; Caffeine with TTL for provider-fetched data that
 * needs freshness). Because the bean is explicit, the `spring.cache.cache-names` property in
 * `application.yml` is ignored — every cache used via `@Cacheable` must be listed here.
 */
@Configuration
@EnableCaching
@ConditionalOnProperty(
    value = ["cache.enabled"],
    matchIfMissing = true
)
class CacheConfig {
    @PostConstruct
    fun status() {
        log.info("Caching enabled")
    }

    @Bean
    fun cacheManager(): CacheManager {
        val caches =
            DEFAULT_CACHES.map { name ->
                ConcurrentMapCache(name)
            } + CaffeineCache("alpha.asset.event", ASSET_EVENT_TTL, ASSET_EVENT_MAX_ENTRIES) +
                CaffeineCache("eodhd.asset.event", ASSET_EVENT_TTL, ASSET_EVENT_MAX_ENTRIES) +
                CaffeineCache("eodhd.asset.split", ASSET_EVENT_TTL, ASSET_EVENT_MAX_ENTRIES) +
                CaffeineCache("news.sentiment", NEWS_SENTIMENT_TTL, NEWS_SENTIMENT_MAX_ENTRIES) +
                // FRED series — treasury yields (/macro/indicators) and monthly payrolls,
                // unemployment and CPI (/macro/calendar), plus MacroRefreshSchedule's warm-up
                // fetch, keyed by FRED series id. TTL matches the news-refresh cadence: intraday
                // requests shouldn't re-download a CSV for a series that moves at most once a day.
                CaffeineCache(FredSeriesFetcher.CACHE_NAME, FRED_SERIES_TTL, FRED_SERIES_MAX_ENTRIES) +
                // Fed rate-decision odds — avoids one Kalshi /markets call per open event on
                // every /macro/rate-expectations request. Small size: at most one open
                // KXFEDDECISION event is realistically live at a time.
                CaffeineCache(
                    RateExpectationsService.CACHE_NAME,
                    RATE_EXPECTATIONS_TTL,
                    RATE_EXPECTATIONS_MAX_ENTRIES
                ) +
                // US economic calendar — a miss costs one Kalshi /markets call per open event across
                // five series. Releases are days apart, so an hour is fresh enough. One entry.
                CaffeineCache(EconomicCalendarService.CACHE_NAME, ECONOMIC_CALENDAR_TTL, 1) +
                // Auth0 M2M client-credentials tokens carry a 24h TTL. A ConcurrentMapCache never
                // expires entries, so a pod living longer than that serves a stale token forever -
                // every setAuthContext() call then throws JwtException. Expire well inside the
                // token's TTL so LoginService always re-authenticates before that happens.
                CaffeineCache("auth.m2m", M2M_TOKEN_TTL, 2) +
                // SEC company_tickers.json (~10k rows) parsed once into a ticker->CIK map. The
                // index changes rarely; a day is plenty and a single entry is all it ever holds.
                CaffeineCache("sec.tickers", Duration.ofDays(1), 1)
        // Note: EODHD news is no longer cached in-memory — it persists to `news_article` and is
        // served from there. See EodhdNewsService + V19 migration.

        return SimpleCacheManager().apply {
            setCaches(caches)
            afterPropertiesSet()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(CacheConfig::class.java)

        private val ASSET_EVENT_TTL = Duration.ofMinutes(10)
        private const val ASSET_EVENT_MAX_ENTRIES = 200L
        private val NEWS_SENTIMENT_TTL = Duration.ofMinutes(30)
        private const val NEWS_SENTIMENT_MAX_ENTRIES = 100L
        private val FRED_SERIES_TTL = Duration.ofHours(6)
        private const val FRED_SERIES_MAX_ENTRIES = 20L
        private val RATE_EXPECTATIONS_TTL = Duration.ofMinutes(10)
        private const val RATE_EXPECTATIONS_MAX_ENTRIES = 5L
        private val ECONOMIC_CALENDAR_TTL = Duration.ofHours(1)
        private val M2M_TOKEN_TTL = Duration.ofHours(12)

        private val DEFAULT_CACHES =
            listOf(
                "system.user",
                "asset.prices",
                "asset.search",
                "asset.mstack.search",
                "fx.rates",
                "provider",
                "providers",
                "asset.ext",
                "currency.code",
                "currency.all",
                "jwt.token",
                "market.holidays"
            )
    }
}

/**
 * Spring Cache backed by Caffeine with configurable TTL.
 */
class CaffeineCache(
    private val cacheName: String,
    expireAfterWrite: Duration,
    maximumSize: Long
) : org.springframework.cache.Cache {
    val nativeCache: com.github.benmanes.caffeine.cache.Cache<Any, Any> =
        Caffeine
            .newBuilder()
            .expireAfterWrite(expireAfterWrite)
            .maximumSize(maximumSize)
            .build()

    override fun getName(): String = cacheName

    override fun getNativeCache(): Any = nativeCache

    override fun get(key: Any): org.springframework.cache.Cache.ValueWrapper? {
        val value = nativeCache.getIfPresent(key) ?: return null
        return org.springframework.cache.support
            .SimpleValueWrapper(value)
    }

    override fun <T : Any> get(
        key: Any,
        type: Class<T>?
    ): T? {
        @Suppress("UNCHECKED_CAST")
        return nativeCache.getIfPresent(key) as? T
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> get(
        key: Any,
        valueLoader: java.util.concurrent.Callable<T>
    ): T? {
        val result = nativeCache.get(key) { valueLoader.call() as Any }
        return result as? T
    }

    override fun put(
        key: Any,
        value: Any?
    ) {
        if (value != null) {
            nativeCache.put(key, value)
        } else {
            nativeCache.invalidate(key)
        }
    }

    override fun evict(key: Any) {
        nativeCache.invalidate(key)
    }

    override fun clear() {
        nativeCache.invalidateAll()
    }
}