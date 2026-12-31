package com.su0h.Chores.admin;

import com.su0h.Chores.admin.dto.AdminDtos.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1.0/admin")
public class AdminChoresController {
    private final AdminChoresService adminChoresService;

    public AdminChoresController(AdminChoresService adminChoresService) {
        this.adminChoresService = adminChoresService;
    }

    // --- Persons (Assignees) ---

    @GetMapping("/persons")
    public ResponseEntity<List<AdminPersonDto>> listPersons() {
        return ResponseEntity.ok(adminChoresService.listPersons());
    }

    @PostMapping("/persons")
    public ResponseEntity<AdminPersonDto> createPerson(@Valid @RequestBody PersonUpsertRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminChoresService.createPerson(request.name()));
    }

    @PutMapping("/persons/{id}")
    public ResponseEntity<AdminPersonDto> updatePerson(
            @PathVariable Long id,
            @Valid @RequestBody PersonUpsertRequest request
    ) {
        return ResponseEntity.ok(adminChoresService.updatePerson(id, request.name()));
    }

    @DeleteMapping("/persons/{id}")
    public ResponseEntity<Void> deletePerson(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean unassign
    ) {
        adminChoresService.deletePerson(id, unassign);
        return ResponseEntity.noContent().build();
    }

    // --- Tasks (Chores) ---

    @GetMapping("/tasks")
    public ResponseEntity<List<AdminTaskDto>> listTasks() {
        return ResponseEntity.ok(adminChoresService.listTasks());
    }

    @PostMapping("/tasks")
    public ResponseEntity<AdminTaskDto> createTask(@Valid @RequestBody TaskCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminChoresService.createTask(request.name()));
    }

    @PutMapping("/tasks/{id}")
    public ResponseEntity<AdminTaskDto> updateTask(
            @PathVariable Long id,
            @Valid @RequestBody TaskUpdateRequest request
    ) {
        return ResponseEntity.ok(adminChoresService.updateTask(id, request.name(), request.sequence()));
    }

    @DeleteMapping("/tasks/{id}")
    public ResponseEntity<Void> deleteTask(
            @PathVariable Long id,
            @RequestParam(defaultValue = "false") boolean unassign
    ) {
        adminChoresService.deleteTask(id, unassign);
        return ResponseEntity.noContent().build();
    }

    // --- Task Assignments ---

    @GetMapping("/task-assignments")
    public ResponseEntity<AdminTaskAssignmentListResponse> listAssignments() {
        return ResponseEntity.ok(adminChoresService.listAssignments());
    }

    @PostMapping("/task-assignments")
    public ResponseEntity<AdminTaskAssignmentDto> createAssignment(
            @Valid @RequestBody TaskAssignmentCreateRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminChoresService.createAssignment(request.personId(), request.taskId()));
    }

    @PutMapping("/task-assignments/{id}")
    public ResponseEntity<AdminTaskAssignmentDto> updateAssignment(
            @PathVariable Long id,
            @Valid @RequestBody TaskAssignmentUpdateRequest request
    ) {
        return ResponseEntity.ok(adminChoresService.updateAssignment(
                id,
                request.personId(),
                request.taskId(),
                request.status()
        ));
    }

    @PostMapping("/task-assignments/swap")
    public ResponseEntity<AdminTaskAssignmentListResponse> swapAssignments(
            @Valid @RequestBody SwapTaskAssignmentsRequest request
    ) {
        return ResponseEntity.ok(adminChoresService.swapAssignments(
                request.assignmentIdA(),
                request.assignmentIdB()
        ));
    }

    @DeleteMapping("/task-assignments/{id}")
    public ResponseEntity<Void> deleteAssignment(@PathVariable Long id) {
        adminChoresService.deleteAssignment(id);
        return ResponseEntity.noContent().build();
    }
}
