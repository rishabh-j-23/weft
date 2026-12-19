package dev.weft.run;

import jakarta.validation.constraints.NotBlank;
import java.util.Map;

public record CreateRunRequest(@NotBlank(message = "must not be blank") String workflow, Map<String, Object> input) {
}
