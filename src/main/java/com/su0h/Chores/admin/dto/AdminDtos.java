package com.su0h.Chores.admin.dto;

import com.su0h.Chores.entities.TaskAssignment;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

public final class AdminDtos {
    private AdminDtos() {}

    public record AdminPersonDto(
            Long id,
            String name,
            Long assignmentId,
            Long assignedTaskId,
            String assignedTaskName
    ) {}

    public record AdminTaskDto(
            Long id,
            String name,
            int sequence,
            Long assignmentId,
            Long assignedPersonId,
            String assignedPersonName
    ) {}

    public record AdminTaskAssignmentDto(
            Long id,
            Long personId,
            String personName,
            Long taskId,
            String taskName,
            TaskAssignment.Status status
    ) {}

    public record AdminTaskAssignmentListResponse(
            LocalDateTime lastModified,
            List<AdminTaskAssignmentDto> assignments
    ) {}

    public record PersonUpsertRequest(
            @NotBlank(message = "Assignee name is required")
            @Size(max = 100, message = "Assignee name must be at most 100 characters")
            String name
    ) {}

    public record TaskCreateRequest(
            @NotBlank(message = "Chore name is required")
            @Size(max = 100, message = "Chore name must be at most 100 characters")
            String name
    ) {}

    public record TaskUpdateRequest(
            @NotBlank(message = "Chore name is required")
            @Size(max = 100, message = "Chore name must be at most 100 characters")
            String name,
            @Min(value = 0, message = "Sequence must be 0 or greater")
            Integer sequence
    ) {}

    public record TaskAssignmentCreateRequest(
            @NotNull(message = "personId is required")
            Long personId,
            @NotNull(message = "taskId is required")
            Long taskId
    ) {}

    public record TaskAssignmentUpdateRequest(
            @NotNull(message = "personId is required")
            Long personId,
            @NotNull(message = "taskId is required")
            Long taskId,
            TaskAssignment.Status status
    ) {}

    public record SwapTaskAssignmentsRequest(
            @NotNull(message = "assignmentIdA is required")
            Long assignmentIdA,
            @NotNull(message = "assignmentIdB is required")
            Long assignmentIdB
    ) {}
}
