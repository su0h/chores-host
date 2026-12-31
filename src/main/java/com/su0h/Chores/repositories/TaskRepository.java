package com.su0h.Chores.repositories;

import com.su0h.Chores.entities.Task;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TaskRepository extends JpaRepository<Task, Long> {
    List<Task> findByName(String name);

    Task findById(long id);

    Optional<Task> findByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCaseAndIdNot(String name, Long id);

    List<Task> findAllByOrderBySequenceAsc();

    List<Task> findAllByOrderBySequenceAscIdAsc();
}
