package com.su0h.Chores.services;

import com.su0h.Chores.entities.*;
import com.su0h.Chores.repositories.MetadataRepository;
import com.su0h.Chores.repositories.TaskAssignmentRepository;
import com.su0h.Chores.repositories.TaskRepository;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
@EnableScheduling
public class TaskAssignmentService {
    private final TaskAssignmentRepository taskAssignmentRepository;
    private final TaskRepository taskRepository;
    private final MetadataRepository metadataRepository;
    private final MetadataService metadataService;
    private final Logger logger = LoggerFactory.getLogger(TaskAssignmentService.class);

    public TaskAssignmentService(
            TaskAssignmentRepository taskAssignmentRepository,
            TaskRepository taskRepository,
            MetadataRepository metadataRepository,
            MetadataService metadataService
    ) {
        this.taskAssignmentRepository = taskAssignmentRepository;
        this.taskRepository = taskRepository;
        this.metadataRepository = metadataRepository;
        this.metadataService = metadataService;
    }

    public TaskAssignmentResponse fetchAllTaskAssignments() {
        this.logger.info("Returning current task assignments");
        return new TaskAssignmentResponse(
                metadataService.getLastModifiedDate(),
                this.fetchSimplifiedTaskAssignments()
        );
    }

    // Useful References on Spring Scheduling w/ CRON:
    // https://www.baeldung.com/spring-scheduled-tasks
    // https://stackoverflow.com/questions/60662943/spring-scheduled-cron-job-running-too-many-times
//    @Scheduled(cron = "0 0 0 * * *") // Runs every 12:00 AM
    @Scheduled(cron = "${env.cron.first-rotation}")
    void performDailyScheduledShifting() {
        this.logger.info("12:00 AM scheduled shifting triggered");
        this.shiftTaskAssignments(true);
    }

//    @Scheduled(cron = "0 0 17 * * *") // Runs every 5:00 PM
    @Scheduled(cron = "${env.cron.second-rotation}")
    void performSecondScheduledShifting() {
        this.logger.info("5:00 PM scheduled shifting triggered");
        if (taskAssignmentRepository.existsByStatus(TaskAssignment.Status.DONE)) {
            this.logger.info("Performing 5:00 PM shifting — afternoon activity detected");
            this.shiftTaskAssignments(true);
        } else {
            this.logger.info("Task assignments not shifted (no afternoon activity)");
        }
    }

    @Transactional
    public TaskAssignmentResponse shiftTaskAssignments(boolean shiftForward) {
        List<Task> tasks = taskRepository.findAllByOrderBySequenceAsc();
        int cycleSize = tasks.size();

        List<TaskAssignment> taskAssignments = taskAssignmentRepository.findAllByOrderByPersonIdAsc();

        if (cycleSize == 0 || taskAssignments.isEmpty()) {
            this.logger.info("Skipping task assignment shift (tasks={}, assignments={})", cycleSize, taskAssignments.size());
            return new TaskAssignmentResponse(
                    metadataService.getLastModifiedDate(),
                    this.fetchSimplifiedTaskAssignments()
            );
        }

        List<Task> nextTasks = new ArrayList<>(taskAssignments.size());
        for (TaskAssignment ta : taskAssignments) {
            int currentIndex = findTaskIndex(tasks, ta.getTask());
            int nextIndex = Math.floorMod(currentIndex + (shiftForward ? 1 : -1), cycleSize);
            nextTasks.add(tasks.get(nextIndex));
        }

        // Clear task references and flush first so JPA/SQL unique constraints on task_id never collide during rotation.
        if (taskAssignments.size() > 1) {
            for (TaskAssignment ta : taskAssignments) {
                if (ta.getId() != null) {
                    ta.setTask(null);
                }
            }
            boolean hasPersistedRows = taskAssignments.stream().anyMatch(ta -> ta.getId() != null);
            if (hasPersistedRows) {
                taskAssignmentRepository.saveAllAndFlush(taskAssignments);
            }
        }

        for (int i = 0; i < taskAssignments.size(); i++) {
            TaskAssignment ta = taskAssignments.get(i);
            ta.setTask(nextTasks.get(i));
            ta.setStatus(TaskAssignment.Status.PENDING);
        }

        // Update Last Modified date
        metadataRepository.save(new Metadata(Metadata.Key.LAST_MODIFIED, LocalDateTime.now().toString()));

        if (!shiftForward) {
            metadataRepository.save(new Metadata(Metadata.Key.LAST_UNSHIFTED, LocalDate.now().toString()));
        }

        // Save updated task assignments
        taskAssignmentRepository.saveAll(taskAssignments);

        if (shiftForward) {
            this.logger.info("Task assignments shifted successfully");
        } else {
            this.logger.info("Task assignments unshifted successfully");
        }

        return new TaskAssignmentResponse(
                metadataService.getLastModifiedDate(),
                this.fetchSimplifiedTaskAssignments()
        );
    }

    private int findTaskIndex(List<Task> tasks, Task currentTask) {
        if (currentTask == null) {
            return 0;
        }
        if (currentTask.getId() != null) {
            for (int i = 0; i < tasks.size(); i++) {
                if (currentTask.getId().equals(tasks.get(i).getId())) {
                    return i;
                }
            }
        }
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i) == currentTask) {
                return i;
            }
        }
        return currentTask.getSequence();
    }

    public TaskAcknowledgeResponse getAcknowledgeInfo(Long taskId) {
        TaskAssignment taskAssignment = taskAssignmentRepository.findByTaskId(taskId)
                .orElseThrow(() -> new TaskAssignmentNotFoundException(taskId));

        return new TaskAcknowledgeResponse(
                taskAssignment.getTask().getId(),
                taskAssignment.getTask().getName(),
                taskAssignment.getPerson().getName(),
                taskAssignment.getStatus()
        );
    }

    @Transactional
    public TaskAcknowledgeResponse acknowledgeTask(Long taskId) {
        TaskAssignment taskAssignment = taskAssignmentRepository.findByTaskId(taskId)
                .orElseThrow(() -> new TaskAssignmentNotFoundException(taskId));

        if (taskAssignment.getStatus() != TaskAssignment.Status.DONE) {
            taskAssignment.setStatus(TaskAssignment.Status.DONE);
            taskAssignmentRepository.save(taskAssignment);
            this.logger.info("Task #{} [{}] assigned to {} acknowledged as done", taskId, taskAssignment.getTask().getName(), taskAssignment.getPerson().getName());
        } else {
            this.logger.info("Task #{} [{}] assigned to {} was already marked done", taskId, taskAssignment.getTask().getName(), taskAssignment.getPerson().getName());
        }

        return new TaskAcknowledgeResponse(
                taskAssignment.getTask().getId(),
                taskAssignment.getTask().getName(),
                taskAssignment.getPerson().getName(),
                taskAssignment.getStatus()
        );
    }
// Note: Condition checking temporarily removed; an honesty system is temporarily in place
//    public TaskAssignmentResponse unshiftTaskAssignments() {
//        LocalDate dateToday = LocalDate.now();
//        LocalTime timeNow = LocalTime.now();
//        LocalDate lastUnshifted = metadataService.getLastUnshifted();
//
//        /*
//            Unshift only if:
//            (1) Today is a double task day
//            (2) DB has not been unshifted today yet
//            (3) It is after 5:00 PM already
//         */
//        if (
//                dateService.isDoubleTaskDay(LocalDate.now()) &&
//                !dateToday.isEqual(lastUnshifted) &&
//                timeNow.isAfter(LocalTime.of(17, 0))
//        ) {
//            // Save all task assignments
//            List<TaskAssignment> taskAssignments = taskAssignmentRepository.findAll();
//
//            // Empty table of task assignments
//            // Note: ensure that cascade is not set to ALL
//            taskAssignmentRepository.deleteAll();
//
//            // Retrieve tasks stored in task assignments
//            ArrayList<Task> tasks = new ArrayList<>();
//            for (TaskAssignment taskAssignment : taskAssignments) {
//                tasks.add(taskAssignment.getTask());
//            }
//
//            // Unshift list of tasks
//            this.shiftTasks(tasks, 1, true);
//
//            // Update task assignments
//            for (int i = 0; i < taskAssignments.size(); i++) {
//                taskAssignments.get(i).setTask(tasks.get(i));
//            }
//
//            // Update Last Modified date
//            metadataRepository.save(new Metadata(Metadata.Key.LAST_MODIFIED, LocalDateTime.now().toString()));
//            metadataRepository.save(new Metadata(Metadata.Key.LAST_UNSHIFTED, LocalDate.now().toString()));
//
//            // Save updated task assignments
//            taskAssignmentRepository.saveAll(taskAssignments);
//
//            this.logger.info("Task assignments unshifted successfully");
//
//            return new TaskAssignmentResponse(
//                    metadataService.getLastModifiedDate(),
//                    this.fetchSimplifiedTaskAssignments()
//            );
//        }
//
//        String message = "Unable to unshift. Condition not met: ";
//
//        if (dateToday.isEqual(lastUnshifted)) {
//            message += "Tasks for today must have not been shifted yet";
//        } else if (!timeNow.isAfter(LocalTime.of(17, 0))) {
//            message += "Unshift requests should be made past 5:00 PM";
//        } else {
//            message += "Today is not a double task day";
//        }
//
//        this.logger.info(message);
//
//        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
//    }

    private List<TaskAssignmentResponse.SimplifiedTaskAssignment> fetchSimplifiedTaskAssignments() {
        List<TaskAssignment> taskAssignments = taskAssignmentRepository.findAllByOrderByPersonIdAsc();
        List<TaskAssignmentResponse.SimplifiedTaskAssignment> simplifiedTaskAssignments = new ArrayList<>();

        taskAssignments.forEach(taskAssignment -> simplifiedTaskAssignments.add(
                new TaskAssignmentResponse.SimplifiedTaskAssignment(
                        taskAssignment.getTask().getId(),
                        taskAssignment.getPerson().getName(),
                        taskAssignment.getTask().getName(),
                        taskAssignment.getStatus()
                )
        ));

        return simplifiedTaskAssignments;
    }
}
