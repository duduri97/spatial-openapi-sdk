package io.github.duduri97.spatial.gis;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Different pictures and tiles at the same time: only a few are made at once, the others wait and get theirs too. */
class DrawingLimitTest {

    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger most = new AtomicInteger();

    @Test
    void fourPicturesAtOnce() throws Exception {
        MapPictureRenderer renderer = mock(MapPictureRenderer.class);
        when(renderer.render(any(), nullable(String.class), anyBoolean())).thenAnswer(call -> slowly(new byte[1]));
        WmsImageController controller = new WmsImageController(renderer, mock(NearbySearch.class),
                new CoordinateTransformService(), new WmsTileCacheService());
        together(i -> controller.handleWms(Map.of("CRS", "EPSG:4326", "BBOX", i + ",1," + (i + 1) + ",2"), null).getStatusCode().value());
        assertThat(most.get()).isEqualTo(4);
    }

    @Test
    void asManyTilesAtOnceAsTheSettingSays() throws Exception {
        FeatureReader features = mock(FeatureReader.class);
        when(features.upTo(any(), anyInt())).thenAnswer(call -> slowly(new FeatureReader.Slice(List.of(), false)));
        SubsurfaceCorridorService corridors = mock(SubsurfaceCorridorService.class);
        WmsImageController wms = mock(WmsImageController.class);
        MvtVectorTileController controller = new MvtVectorTileController(features, mock(PointDensity.class), corridors,
                wms, 20_000, 3);
        together(i -> controller.getVectorTile(10, i, 1, null).getStatusCode().value());
        assertThat(most.get()).isEqualTo(3);

        most.set(0);
        when(wms.handleWms(any(), any())).thenAnswer(call -> ResponseEntity.ok(new byte[1]));
        together(i -> controller.compareWmsVsMvtBandwidth(10, i, 1).isEmpty() ? 500 : 200);
        assertThat(most.get()).isEqualTo(3);
    }

    private interface Request {
        int send(int number) throws Exception;
    }

    private void together(Request request) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Integer>> all = IntStream.range(0, 20).<Callable<Integer>>mapToObj(i -> () -> request.send(i)).toList();
            for (var answer : threads.invokeAll(all)) {
                assertThat(answer.get()).isEqualTo(200);
            }
        }
    }

    private <T> T slowly(T answer) throws InterruptedException {
        most.accumulateAndGet(running.incrementAndGet(), Math::max);
        Thread.sleep(30);
        running.decrementAndGet();
        return answer;
    }
}
