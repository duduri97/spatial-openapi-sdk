package io.github.duduri97.spatial.gis;

import io.github.duduri97.spatial.common.BusyException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WmsTileCacheServiceTest {

    private static final int MB = 1024 * 1024;

    @Test
    void bigPicturesPushOutTheOldestOnes() {
        WmsTileCacheService cache = new WmsTileCacheService(() -> 0, 1_000);
        for (int i = 0; i < 10; i++) {
            cache.putTile(cache.currentEpoch(), null, "picture " + i, "tag", new byte[10 * MB]);
        }
        assertThat(cache.getStats().cachedTileCount()).isEqualTo((int) (WmsTileCacheService.MAX_CACHED_BYTES / (10 * MB)));
        assertThat(cache.getIfFresh("picture 3")).isNull();
        assertThat(cache.getIfFresh("picture 9")).isNotNull();
        cache.putTile(cache.currentEpoch(), null, "too big to keep", "tag", new byte[65 * MB]);
        assertThat(cache.getStats().cachedTileCount()).isZero();
    }

    @Test
    void onlySoManyMayWaitForAPictureThatSomeoneElseAskedFor() throws Exception {
        WmsTileCacheService cache = new WmsTileCacheService(() -> 0, 20_000);
        CountDownLatch drawing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger refused = new AtomicInteger();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            threads.submit(() -> cache.getOrRenderSingleflight(1, null, "same", "tag", () -> {
                drawing.countDown();
                finish.await(30, TimeUnit.SECONDS);
                return new byte[1];
            }));
            assertThat(drawing.await(10, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < WmsTileCacheService.MAX_FOLLOWERS + 7; i++) {
                threads.submit(() -> {
                    try {
                        return cache.getOrRenderSingleflight(1, null, "same", "tag", () -> new byte[2]);
                    } catch (BusyException ex) {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        return refused.incrementAndGet();
                    }
                });
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (refused.get() < 7 && System.nanoTime() < end) {
                Thread.sleep(5);
            }
            finish.countDown();
        }
        assertThat(refused.get()).isEqualTo(7);
        assertThat(cache.getStats().coalescedHits()).isEqualTo(WmsTileCacheService.MAX_FOLLOWERS);
    }

    @Test
    void whoMayNotWaitGetsThePictureFromBefore() throws Exception {
        AtomicLong now = new AtomicLong();
        WmsTileCacheService cache = new WmsTileCacheService(now::get, 30);
        cache.putTile(cache.currentEpoch(), null, "same", "tag", new byte[]{7});
        now.set(WmsTileCacheService.FRESH_TTL_MILLIS + 1);
        CountDownLatch drawing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            threads.submit(() -> cache.getOrRenderSingleflight(1, null, "same", "tag", () -> {
                drawing.countDown();
                finish.await(30, TimeUnit.SECONDS);
                return new byte[1];
            }));
            assertThat(drawing.await(10, TimeUnit.SECONDS)).isTrue();
            List<Callable<WmsTileCacheService.TileResolution>> many = Collections.nCopies(WmsTileCacheService.MAX_FOLLOWERS + 7,
                    () -> cache.getOrRenderSingleflight(1, null, "same", "tag", () -> new byte[2]));
            for (var answer : threads.invokeAll(many)) {
                assertThat(answer.get().cacheHeader()).isEqualTo("STALE_IF_ERROR");
                assertThat(answer.get().tile().pngBytes()).containsExactly(7);
            }
            finish.countDown();
        }
    }

    @Test
    void whoWaitsTooLongForTheSamePictureIsToldToComeBack() throws Exception {
        WmsTileCacheService cache = new WmsTileCacheService(() -> 0, 30);
        CountDownLatch drawing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> cache.getOrRenderSingleflight(1, null, "same", "tag", () -> {
                drawing.countDown();
                finish.await(30, TimeUnit.SECONDS);
                return new byte[1];
            }));
            assertThat(drawing.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> cache.getOrRenderSingleflight(1, null, "same", "tag", () -> new byte[2]))
                    .isInstanceOfSatisfying(BusyException.class, ex -> {
                        assertThat(ex.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                        assertThat(ex.getCode()).isEqualTo("MAP_BUSY");
                    });
            finish.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).cacheHeader()).isEqualTo("MISS");
        }
    }
}
