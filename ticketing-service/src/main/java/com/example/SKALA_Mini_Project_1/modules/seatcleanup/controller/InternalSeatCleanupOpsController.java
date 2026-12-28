package com.example.SKALA_Mini_Project_1.modules.seatcleanup.controller;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.SKALA_Mini_Project_1.modules.finalization.service.InternalApiGuard;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto.SeatCleanupSummaryResponse;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.dto.SeatCleanupTaskResponse;
import com.example.SKALA_Mini_Project_1.modules.seatcleanup.service.SeatCleanupService;

import lombok.RequiredArgsConstructor;

@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/ops/seat-cleanups")
public class InternalSeatCleanupOpsController {

    private final InternalApiGuard internalApiGuard;
    private final SeatCleanupService seatCleanupService;

    @GetMapping("/summary")
    public ResponseEntity<SeatCleanupSummaryResponse> getSummary(
            @RequestHeader(InternalApiGuard.HEADER_NAME) String apiKey
    ) {
        internalApiGuard.validate(apiKey);
        return ResponseEntity.ok(seatCleanupService.getSummary());
    }

    @GetMapping("/failed-tasks")
    public ResponseEntity<List<SeatCleanupTaskResponse>> getFailedTasks(
            @RequestHeader(InternalApiGuard.HEADER_NAME) String apiKey
    ) {
        internalApiGuard.validate(apiKey);
        return ResponseEntity.ok(seatCleanupService.getFailedTasks());
    }

    @PostMapping("/failed-tasks/{taskId}/retry")
    public ResponseEntity<SeatCleanupTaskResponse> retryFailedTask(
            @RequestHeader(InternalApiGuard.HEADER_NAME) String apiKey,
            @PathVariable UUID taskId
    ) {
        internalApiGuard.validate(apiKey);
        return ResponseEntity.ok(seatCleanupService.retryFailedTask(taskId));
    }
}
