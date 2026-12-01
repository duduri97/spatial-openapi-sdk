package io.github.duduri97.spatial.gis;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/openapi/v1/subsurface")
public class SubsurfaceCorridorController {

    private final SubsurfaceCorridorService corridorService;

    public SubsurfaceCorridorController(SubsurfaceCorridorService corridorService) {
        this.corridorService = corridorService;
    }

    @GetMapping("/corridors")
    public List<SubsurfaceCorridorService.UtilityCorridor> listCorridors() {
        return corridorService.listCorridors();
    }

    @PostMapping("/cross-section")
    public SubsurfaceCorridorService.CrossSectionReport analyzeCrossSection(
            @RequestBody SubsurfaceCorridorService.CrossSectionRequest request) {
        return corridorService.analyzeCrossSection(request);
    }
}
