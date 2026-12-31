package io.github.duduri97.spatial.gis;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface SpatialFeatureRepository extends JpaRepository<SpatialFeature, Long> {

    List<SpatialFeature> findByLayerCode(String layerCode);

    @Query("SELECT f.layerCode, COUNT(f) FROM SpatialFeature f GROUP BY f.layerCode ORDER BY f.layerCode")
    List<Object[]> countByLayer();
}
