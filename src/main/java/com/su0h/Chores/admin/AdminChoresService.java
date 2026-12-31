package com.su0h.Chores.admin;

import com.su0h.Chores.admin.dto.AdminDtos.*;
import com.su0h.Chores.entities.Metadata;
import com.su0h.Chores.entities.Person;
import com.su0h.Chores.entities.Task;
import com.su0h.Chores.entities.TaskAssignment;
import com.su0h.Chores.exceptions.BadRequestException;
import com.su0h.Chores.exceptions.ConflictException;
import com.su0h.Chores.exceptions.ResourceNotFoundException;
import com.su0h.Chores.repositories.MetadataRepository;
import com.su0h.Chores.repositories.PersonRepository;
import com.su0h.Chores.repositories.TaskAssignmentRepository;
import com.su0h.Chores.repositories.TaskRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class AdminChoresService {
    private final PersonRepository personRepository;
    private final TaskRepository taskRepository;
    private final TaskAssignmentRepository taskAssignmentRepository;
    private final MetadataRepository metadataRepository;

    public AdminChoresService(
            PersonRepository personRepository,
            TaskRepository taskRepository,
            TaskAssignmentRepository taskAssignmentRepository,
            MetadataRepository metadataRepository
    ) {
        this.personRepository = personRepository;
        this.taskRepository = taskRepository;
        this.taskAssignmentRepository = taskAssignmentRepository;
        this.metadataRepository = metadataRepository;
    }

    // --- Persons (Assignees) ---

    @Transactional(readOnly = true)
    public List<AdminPersonDto> listPersons() {
        return personRepository.findAllByOrderByIdAsc().stream()
                .map(this::toPersonDto)
                .toList();
    }

    @Transactional
    public AdminPersonDto createPerson(String rawName) {
        String name = normalizeName(rawName, "Assignee name");
        if (personRepository.existsByNameIgnoreCase(name)) {
            throw new ConflictException("Assignee '" + name + "' already exists");
        }
        Person saved = personRepository.save(new Person(name));
        return toPersonDto(saved);
    }

    @Transactional
    public AdminPersonDto updatePerson(Long id, String rawName) {
        Person person = personRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Assignee not found with ID: " + id));
        String name = normalizeName(rawName, "Assignee name");
        if (personRepository.existsByNameIgnoreCaseAndIdNot(name, id)) {
            throw new ConflictException("Assignee '" + name + "' already exists");
        }
        person.setName(name);
        Person saved = personRepository.save(person);
        return toPersonDto(saved);
    }

    @Transactional
    public void deletePerson(Long id, boolean unassign) {
        Person person = personRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Assignee not found with ID: " + id));

        Optional<TaskAssignment> assignmentOpt = taskAssignmentRepository.findByPersonId(id);
        if (assignmentOpt.isPresent()) {
            if (!unassign) {
                throw new ConflictException(
                        "Assignee '" + person.getName() + "' is currently assigned to a chore. Unassign first or confirm with unassign=true."
                );
            }
            detachAndDeleteAssignment(assignmentOpt.get());
            touchLastModified();
        }
        personRepository.delete(person);
    }

    // --- Tasks (Chores) ---

    @Transactional(readOnly = true)
    public List<AdminTaskDto> listTasks() {
        return taskRepository.findAllByOrderBySequenceAscIdAsc().stream()
                .map(this::toTaskDto)
                .toList();
    }

    @Transactional
    public AdminTaskDto createTask(String rawName) {
        String name = normalizeName(rawName, "Chore name");
        if (taskRepository.existsByNameIgnoreCase(name)) {
            throw new ConflictException("Chore '" + name + "' already exists");
        }
        List<Task> existing = taskRepository.findAllByOrderBySequenceAscIdAsc();
        normalizeSequences(existing);
        Task saved = taskRepository.save(new Task(name, existing.size()));
        return toTaskDto(saved);
    }

    @Transactional
    public AdminTaskDto updateTask(Long id, String rawName, Integer requestedSequence) {
        Task task = taskRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chore not found with ID: " + id));
        String name = normalizeName(rawName, "Chore name");
        if (taskRepository.existsByNameIgnoreCaseAndIdNot(name, id)) {
            throw new ConflictException("Chore '" + name + "' already exists");
        }
        task.setName(name);

        if (requestedSequence != null) {
            List<Task> ordered = new ArrayList<>(taskRepository.findAllByOrderBySequenceAscIdAsc());
            ordered.removeIf(t -> t.getId().equals(id));
            int clamped = Math.max(0, Math.min(requestedSequence, ordered.size()));
            ordered.add(clamped, task);
            normalizeSequences(ordered);
        } else {
            taskRepository.save(task);
        }

        return toTaskDto(taskRepository.findById(id).orElse(task));
    }

    @Transactional
    public void deleteTask(Long id, boolean unassign) {
        Task task = taskRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chore not found with ID: " + id));

        Optional<TaskAssignment> assignmentOpt = taskAssignmentRepository.findByTaskId(id);
        if (assignmentOpt.isPresent()) {
            if (!unassign) {
                throw new ConflictException(
                        "Chore '" + task.getName() + "' is currently assigned to a person. Unassign first or confirm with unassign=true."
                );
            }
            detachAndDeleteAssignment(assignmentOpt.get());
            touchLastModified();
        }
        taskRepository.delete(task);
        taskRepository.flush();

        List<Task> remaining = taskRepository.findAllByOrderBySequenceAscIdAsc();
        normalizeSequences(remaining);
    }

    // --- Task Assignments ---

    @Transactional(readOnly = true)
    public AdminTaskAssignmentListResponse listAssignments() {
        LocalDateTime lastModified = getLastModified();
        List<AdminTaskAssignmentDto> items = taskAssignmentRepository.findAllByOrderByPersonIdAsc().stream()
                .map(this::toAssignmentDto)
                .toList();
        return new AdminTaskAssignmentListResponse(lastModified, items);
    }

    @Transactional
    public AdminTaskAssignmentDto createAssignment(Long personId, Long taskId) {
        Person person = personRepository.findById(personId)
                .orElseThrow(() -> new ResourceNotFoundException("Assignee not found with ID: " + personId));
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Chore not found with ID: " + taskId));

        if (taskAssignmentRepository.existsByPersonId(personId)) {
            throw new ConflictException("Assignee '" + person.getName() + "' already has an assignment");
        }
        if (taskAssignmentRepository.existsByTaskId(taskId)) {
            throw new ConflictException("Chore '" + task.getName() + "' is already assigned");
        }

        TaskAssignment saved = taskAssignmentRepository.save(new TaskAssignment(person, task));
        touchLastModified();
        return toAssignmentDto(saved);
    }

    @Transactional
    public AdminTaskAssignmentDto updateAssignment(
            Long assignmentId,
            Long personId,
            Long taskId,
            TaskAssignment.Status status
    ) {
        TaskAssignment assignment = taskAssignmentRepository.findById(assignmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found with ID: " + assignmentId));

        Person person = personRepository.findById(personId)
                .orElseThrow(() -> new ResourceNotFoundException("Assignee not found with ID: " + personId));
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> new ResourceNotFoundException("Chore not found with ID: " + taskId));

        taskAssignmentRepository.findByPersonId(personId)
                .filter(existing -> !existing.getId().equals(assignmentId))
                .ifPresent(existing -> {
                    throw new ConflictException("Assignee '" + person.getName() + "' already has another assignment");
                });

        taskAssignmentRepository.findByTaskId(taskId)
                .filter(existing -> !existing.getId().equals(assignmentId))
                .ifPresent(existing -> {
                    throw new ConflictException("Chore '" + task.getName() + "' is already assigned elsewhere");
                });

        if (assignment.getPerson() != null && !assignment.getPerson().getId().equals(personId)) {
            assignment.getPerson().setTaskAssignment(null);
        }
        if (assignment.getTask() != null && !assignment.getTask().getId().equals(taskId)) {
            assignment.getTask().setTaskAssignment(null);
        }

        assignment.setPerson(person);
        person.setTaskAssignment(assignment);
        assignment.setTask(task);
        task.setTaskAssignment(assignment);

        if (status != null) {
            assignment.setStatus(status);
        }

        TaskAssignment saved = taskAssignmentRepository.save(assignment);
        touchLastModified();
        return toAssignmentDto(saved);
    }

    @Transactional
    public AdminTaskAssignmentListResponse swapAssignments(Long assignmentIdA, Long assignmentIdB) {
        if (assignmentIdA.equals(assignmentIdB)) {
            throw new BadRequestException("Select two different assignments to swap");
        }

        TaskAssignment assignmentA = taskAssignmentRepository.findById(assignmentIdA)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found with ID: " + assignmentIdA));
        TaskAssignment assignmentB = taskAssignmentRepository.findById(assignmentIdB)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found with ID: " + assignmentIdB));

        Task taskA = assignmentA.getTask();
        Task taskB = assignmentB.getTask();

        // Clear taskA's FK first so the unique constraint on task_id never collides mid-swap.
        assignmentA.setTask(null);
        taskAssignmentRepository.saveAndFlush(assignmentA);

        assignmentB.setTask(taskA);
        assignmentB.setStatus(TaskAssignment.Status.PENDING);
        taskAssignmentRepository.saveAndFlush(assignmentB);

        assignmentA.setTask(taskB);
        assignmentA.setStatus(TaskAssignment.Status.PENDING);
        taskAssignmentRepository.saveAndFlush(assignmentA);

        if (taskA != null) {
            taskA.setTaskAssignment(assignmentB);
        }
        if (taskB != null) {
            taskB.setTaskAssignment(assignmentA);
        }

        touchLastModified();
        return listAssignments();
    }

    @Transactional
    public void deleteAssignment(Long id) {
        TaskAssignment assignment = taskAssignmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Assignment not found with ID: " + id));
        detachAndDeleteAssignment(assignment);
        touchLastModified();
    }

    // --- Helpers ---

    private void detachAndDeleteAssignment(TaskAssignment assignment) {
        if (assignment.getPerson() != null) {
            assignment.getPerson().setTaskAssignment(null);
        }
        if (assignment.getTask() != null) {
            assignment.getTask().setTaskAssignment(null);
        }
        taskAssignmentRepository.delete(assignment);
        taskAssignmentRepository.flush();
    }

    private void normalizeSequences(List<Task> tasks) {
        boolean changed = false;
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).getSequence() != i) {
                tasks.get(i).setSequence(i);
                changed = true;
            }
        }
        if (changed) {
            taskRepository.saveAll(tasks);
        }
    }

    private LocalDateTime touchLastModified() {
        LocalDateTime now = LocalDateTime.now();
        metadataRepository.save(new Metadata(Metadata.Key.LAST_MODIFIED, now.toString()));
        return now;
    }

    private LocalDateTime getLastModified() {
        return metadataRepository.findById(Metadata.Key.LAST_MODIFIED.name())
                .map(Metadata::getValue)
                .map(LocalDateTime::parse)
                .orElseGet(this::touchLastModified);
    }

    private static String normalizeName(String raw, String fieldLabel) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new BadRequestException(fieldLabel + " is required");
        }
        return raw.trim();
    }

    private AdminPersonDto toPersonDto(Person person) {
        TaskAssignment ta = person.getTaskAssignment();
        return new AdminPersonDto(
                person.getId(),
                person.getName(),
                ta != null ? ta.getId() : null,
                ta != null && ta.getTask() != null ? ta.getTask().getId() : null,
                ta != null && ta.getTask() != null ? ta.getTask().getName() : null
        );
    }

    private AdminTaskDto toTaskDto(Task task) {
        TaskAssignment ta = task.getTaskAssignment();
        return new AdminTaskDto(
                task.getId(),
                task.getName(),
                task.getSequence(),
                ta != null ? ta.getId() : null,
                ta != null && ta.getPerson() != null ? ta.getPerson().getId() : null,
                ta != null && ta.getPerson() != null ? ta.getPerson().getName() : null
        );
    }

    private AdminTaskAssignmentDto toAssignmentDto(TaskAssignment ta) {
        return new AdminTaskAssignmentDto(
                ta.getId(),
                ta.getPerson().getId(),
                ta.getPerson().getName(),
                ta.getTask().getId(),
                ta.getTask().getName(),
                ta.getStatus()
        );
    }
}
