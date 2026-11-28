package com.zjgsu.wch.reader.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

@Entity
@Table(name = "readers")
public class Reader {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(nullable = false, length = 50)
    public String name;

    @Column(nullable = false)
    public boolean active = true;

    @Column(unique = true, length = 50)
    public String username;

    @JsonIgnore
    @Column(name = "password_hash", length = 100)
    public String passwordHash;

    @Column(length = 20)
    public String role = "READER";

    protected Reader() {}

    public Reader(String name) {
        this.name = name;
    }

    public Reader(String name, String username, String passwordHash, String role) {
        this.name = name;
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
    }
}
