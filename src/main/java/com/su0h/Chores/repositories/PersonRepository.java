package com.su0h.Chores.repositories;

import com.su0h.Chores.entities.Person;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface PersonRepository extends JpaRepository<Person, Long> {
    List<Person> findByName(String name);

    Person findById(long id);

    Optional<Person> findByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCaseAndIdNot(String name, Long id);

    List<Person> findAllByOrderByIdAsc();
}
