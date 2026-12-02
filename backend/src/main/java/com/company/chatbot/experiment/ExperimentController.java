package com.company.chatbot.experiment;

import com.company.chatbot.web.AdminGuard;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/experiments")
public class ExperimentController {

    private final OptimizationExperimentService experiments;
    private final ValidationSet validationSet;
    private final AdminGuard adminGuard;

    public ExperimentController(OptimizationExperimentService experiments, ValidationSet validationSet, AdminGuard adminGuard) {
        this.experiments = experiments;
        this.validationSet = validationSet;
        this.adminGuard = adminGuard;
    }

    /** Runs all validation questions in BASELINE and OPTIMIZED mode (40 chat turns) and returns the comparison. */
    @PostMapping("/optimization")
    public OptimizationExperimentService.ExperimentReport run(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        adminGuard.check(token);
        return experiments.run();
    }

    @GetMapping("/optimization/latest")
    public org.springframework.http.ResponseEntity<OptimizationExperimentService.ExperimentReport> latest() {
        OptimizationExperimentService.ExperimentReport r = experiments.latest();
        // 204 (not 404) when nothing has run yet: "no result" is a normal state, not an error
        return r == null ? org.springframework.http.ResponseEntity.noContent().build()
                : org.springframework.http.ResponseEntity.ok(r);
    }

    @GetMapping("/validation-questions")
    public List<ValidationSet.ValidationQuestion> questions() {
        return validationSet.questions();
    }
}
