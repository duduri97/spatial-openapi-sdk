package io.github.duduri97.spatial.common;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** An image tag accepts only pictures. It still has to be told why there is none and when to come back. */
class GlobalExceptionHandlerTest {

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new Pictures())
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @Test
    void whoAcceptsOnlyPicturesGetsTheRealReason() throws Exception {
        refused("full", 429, "MAP_BUSY");
        refused("late", 503, "MAP_BUSY");
        refused("slow", 503, "QUERY_TIMEOUT");
    }

    private void refused(String why, int status, String code) throws Exception {
        mockMvc.perform(get("/picture/" + why).accept(MediaType.IMAGE_PNG))
                .andExpect(status().is(status))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(jsonPath("$.code").value(code));
    }

    @RestController
    static class Pictures {

        @GetMapping("/picture/{why}")
        byte[] picture(@PathVariable("why") String why) {
            throw switch (why) {
                case "full" -> new BusyException("MAP_BUSY", HttpStatus.TOO_MANY_REQUESTS, "full");
                case "late" -> new BusyException("MAP_BUSY", HttpStatus.SERVICE_UNAVAILABLE, "late");
                default -> new QueryTimeoutException("slow");
            };
        }
    }
}
