package com.zjgsu.wch.reader.config;

import com.zjgsu.wch.reader.model.Reader;
import com.zjgsu.wch.reader.repository.ReaderRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Seeds initial ADMIN and READER accounts idempotently using pre-computed BCrypt password hashes.
 */
@Component
public class AuthAccountInitializer implements ApplicationRunner {
    private static final String DEFAULT_ADMIN_BCRYPT =
            "$2a$10$6gYcyu.7ZOJ00eZXCHAsCe/qd8Eb6PWME3oa0p3eVUqdJXfPg6Wtm";
    private static final String DEFAULT_READER_BCRYPT =
            "$2a$10$XV4SJvibWAzNvH8i3H8d0OvpEbsbHBtexjFEuS5RNBeYZ05t38V7q";

    private final ReaderRepository readers;
    private final String adminPasswordHash;
    private final String readerPasswordHash;

    public AuthAccountInitializer(
            ReaderRepository readers,
            @Value("${app.auth.admin-password-hash:" + DEFAULT_ADMIN_BCRYPT + "}") String adminPasswordHash,
            @Value("${app.auth.reader-password-hash:" + DEFAULT_READER_BCRYPT + "}") String readerPasswordHash) {
        this.readers = readers;
        this.adminPasswordHash = requireBcryptHash("app.auth.admin-password-hash", adminPasswordHash);
        this.readerPasswordHash = requireBcryptHash("app.auth.reader-password-hash", readerPasswordHash);
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seedIfMissing("admin", "系统管理员", adminPasswordHash, "ADMIN");
        seedIfMissing("reader", "普通读者", readerPasswordHash, "READER");
    }

    private void seedIfMissing(String username, String name, String passwordHash, String role) {
        if (readers.findByUsername(username).isEmpty()) {
            readers.save(new Reader(name, username, passwordHash, role));
        }
    }

    private static String requireBcryptHash(String propertyName, String hash) {
        if (hash == null
                || !(hash.startsWith("$2a$") || hash.startsWith("$2b$") || hash.startsWith("$2y$"))) {
            throw new IllegalStateException(propertyName + " must be a valid BCrypt hash");
        }
        return hash;
    }
}
