package com.company.chatbot.evaluation;

import com.company.chatbot.web.AdminGuard;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Continuous RAG evaluation API. Starting a run and the threshold sweep are admin operations (X-Admin-Token, as for
 * the optimization experiment); reading runs, comparisons and the dataset is open, like the experiment results.
 * Evaluation data contains only the dataset's own questions, never user conversations.
 */
@RestController
@RequestMapping("/api/evaluations")
public class EvaluationController {

    private final EvaluationService evaluations;
    private final AdminGuard adminGuard;

    public EvaluationController(EvaluationService evaluations, AdminGuard adminGuard) {
        this.evaluations = evaluations;
        this.adminGuard = adminGuard;
    }

    @GetMapping("/dataset")
    public Map<String, Object> dataset(@RequestParam(defaultValue = "false") boolean cases) {
        return evaluations.datasetInfo(cases);
    }

    /** Starts a run in the background (202); poll {@code GET /runs/{id}} for progress and results. */
    @PostMapping("/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public EvaluationService.RunSummary start(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                              @RequestBody(required = false) EvaluationService.StartRequest request) {
        adminGuard.check(token);
        return evaluations.start(request);
    }

    @GetMapping("/runs")
    public List<EvaluationService.RunSummary> runs(@RequestParam(defaultValue = "20") int limit) {
        return evaluations.list(limit);
    }

    @GetMapping("/runs/{id}")
    public EvaluationService.RunDetail run(@PathVariable String id) {
        return evaluations.get(id);
    }

    @GetMapping("/compare")
    public RunComparison.Result compare(@RequestParam String baseline, @RequestParam String candidate) {
        return evaluations.compare(baseline, candidate);
    }

    /** Offline calibration of the relevance gate on the CALIBRATION split (no LLM calls, nothing persisted). */
    @PostMapping("/calibration/threshold-sweep")
    public EvaluationService.SweepResult sweep(@RequestHeader(value = "X-Admin-Token", required = false) String token) {
        adminGuard.check(token);
        return evaluations.thresholdSweep();
    }
}
