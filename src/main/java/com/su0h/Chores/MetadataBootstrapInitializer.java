package com.su0h.Chores;

import com.su0h.Chores.entities.Metadata;
import com.su0h.Chores.repositories.MetadataRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Component
public class MetadataBootstrapInitializer implements ApplicationRunner {
    private static final Logger logger = LoggerFactory.getLogger(MetadataBootstrapInitializer.class);

    private final MetadataRepository metadataRepository;

    public MetadataBootstrapInitializer(MetadataRepository metadataRepository) {
        this.metadataRepository = metadataRepository;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!metadataRepository.existsById(Metadata.Key.LAST_MODIFIED.name())) {
            metadataRepository.save(new Metadata(Metadata.Key.LAST_MODIFIED, LocalDateTime.now().toString()));
            logger.info("Seeded missing metadata key '{}'.", Metadata.Key.LAST_MODIFIED.name());
        }
        if (!metadataRepository.existsById(Metadata.Key.LAST_UNSHIFTED.name())) {
            metadataRepository.save(new Metadata(Metadata.Key.LAST_UNSHIFTED, LocalDate.of(2024, 1, 1).toString()));
            logger.info("Seeded missing metadata key '{}'.", Metadata.Key.LAST_UNSHIFTED.name());
        }
    }
}
