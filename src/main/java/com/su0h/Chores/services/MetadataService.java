package com.su0h.Chores.services;

import com.su0h.Chores.entities.Metadata;
import com.su0h.Chores.repositories.MetadataRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Service
public class MetadataService {
    private final MetadataRepository metadataRepository;

    public MetadataService (MetadataRepository metadataRepository) {
        this.metadataRepository = metadataRepository;
    }

    public LocalDateTime getLastModifiedDate() {
        String value = this.metadataRepository.findValueByKey(Metadata.Key.LAST_MODIFIED.name());
        return value != null ? LocalDateTime.parse(value) : null;
    }

    public LocalDate getLastUnshifted() {
        String value = this.metadataRepository.findValueByKey(Metadata.Key.LAST_UNSHIFTED.name());
        return value != null ? LocalDate.parse(value) : null;
    }
}
