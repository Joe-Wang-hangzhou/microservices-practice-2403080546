package com.zjgsu.wch.reader.repository;

import com.zjgsu.wch.reader.model.Reader;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReaderRepository extends JpaRepository<Reader, Long> {
    Optional<Reader> findByUsername(String username);

    boolean existsByUsername(String username);
}
