package com.su0h.Chores;

import com.su0h.Chores.entities.*;
import com.su0h.Chores.repositories.*;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Component
@Profile({"dev", "DEV"})
public class DataInitializer implements CommandLineRunner {

    @Autowired
    private PersonRepository personRepository;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private TaskAssignmentRepository taskAssignmentRepository;

    @Autowired
    private MetadataRepository metadataRepository;

    private final Logger logger = LoggerFactory.getLogger(DataInitializer.class);

    @Override
    @Transactional
    public void run(String... args) {
        this.logger.info("Checking database seed state...");

        if (personRepository.count() == 0 && taskRepository.count() == 0 && taskAssignmentRepository.count() == 0) {
            this.logger.info("Adding demo persons...");
            List<Person> personList = new ArrayList<>();
            personList.add(new Person("Alice"));
            personList.add(new Person("Bob"));
            personList.add(new Person("Charlie"));
            personRepository.saveAll(personList);

            this.logger.info("Adding demo tasks with explicit rotation sequences...");
            List<Task> taskList = new ArrayList<>();
            taskList.add(new Task("Hain", 0));
            taskList.add(new Task("Ligpit", 1));
            taskList.add(new Task("Hugas", 2));
            taskRepository.saveAll(taskList);

            this.logger.info("Adding demo task assignments...");
            for (int i = 0; i < personList.size(); i++) {
                TaskAssignment taskAssignment = new TaskAssignment(personList.get(i), taskList.get(i));
                taskAssignmentRepository.save(taskAssignment);
            }
        } else {
            this.logger.info("Skipping demo persons/tasks/assignments seed (tables not empty)");
        }

        if (!metadataRepository.existsById(Metadata.Key.LAST_MODIFIED.name())) {
            metadataRepository.save(new Metadata(Metadata.Key.LAST_MODIFIED, LocalDateTime.now().toString()));
        }
        if (!metadataRepository.existsById(Metadata.Key.LAST_UNSHIFTED.name())) {
            metadataRepository.save(new Metadata(Metadata.Key.LAST_UNSHIFTED, LocalDate.of(2024, 1, 1).toString()));
        }

        this.logger.info("Database seed check done");
    }
}