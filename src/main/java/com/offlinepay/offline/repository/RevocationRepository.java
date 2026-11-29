package com.offlinepay.offline.repository;

import com.offlinepay.offline.model.Revocation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RevocationRepository extends JpaRepository<Revocation, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Revocation r WHERE r.id = :id")
    Optional<Revocation> findByIdForUpdate(@Param("id") Long id);
}
