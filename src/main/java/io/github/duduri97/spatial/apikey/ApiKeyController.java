package io.github.duduri97.spatial.apikey;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/keys")
public class ApiKeyController {

    private final ApiKeyService apiKeyService;

    public ApiKeyController(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    public record ApplyKeyRequest(
            @NotBlank @Size(max = 100) String applicationName,
            @NotBlank @Size(max = 100) String ownerName,
            @Min(1) @Max(100_000) Integer dailyQuota
    ) {}

    @PostMapping("/apply")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyService.IssuedApiKey apply(@Valid @RequestBody ApplyKeyRequest request) {
        return apiKeyService.apply(request.applicationName(), request.ownerName(), request.dailyQuota());
    }

    @PostMapping("/{id}/approve")
    public ApiKeyService.ApiKeySummary approve(@PathVariable Long id) {
        return apiKeyService.approve(id);
    }

    @PostMapping("/{id}/revoke")
    public ApiKeyService.ApiKeySummary revoke(@PathVariable Long id) {
        return apiKeyService.revoke(id);
    }

    @GetMapping
    public List<ApiKeyService.ApiKeySummary> listAll() {
        return apiKeyService.listAll();
    }
}
